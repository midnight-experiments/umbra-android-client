// The shielded half's part of an update against `mod-shielded` at one target height T, as the client documents give it
// (UmbraDB `07fe2633`, `docs/private-sync/common/public-files.md`, "Every file at one height"). Ported from the web
// wallet's `src/sync/shielded.ts`:
//
// 1. `file/commitments`, `file/nullifiers` and the group roots `file/paths`, each's missing bytes as of T
//    (`GET /shielded/<T>/file/<name>`, `Range: bytes=<held>-`, no precondition), at the same time; each copy held
//    from byte 0 checked against T's `ETag` of the answer that reached its end (`FileCheck.kt`); at a first sync with
//    a start date, the date map first, read whole as of T, for where each file starts;
// 2. the scan of the new commitment entries on the device (every match a candidate, found at T), and every coin's
//    nullifier compared with the new nullifier entries, with no request;
// 3. for a private read (a sync, or what was found due after the wallet's delay), or a wallet that knows no chain yet:
//    the manifest of T (`GET /shielded/<T>/manifest`), each file's count its count and each file held from byte 0
//    checked against its etag (a first sync's files, and the bytes the topic's messages appended, are checked here);
// 4. for a private read: the masks that changed at T, the candidates' records in a padded call to `commitments` at T
//    (each settled by decrypting the coin and recomputing its commitment), and one padded call to `paths` for the groups
//    of the coins it holds no record of a full group for (in the sync a spend runs for its paths, as many calls as those
//    groups take), each path checked against T's root. A coin whose group was read full has its path assembled again at
//    every later height from public data, with no call.
//
// A module whose files a topic message brought to T skips 1 and 2, and reads as of T, for a private read, the group
// roots, which a message does not carry. No update reads the latest manifest. Where a coin was spent (`nullifiers`'
// table) is read on demand, after the sync (`readSpendPlaces`), with the latest manifest. One rule differs from the web
// wallet at `912f19c`, which follows UmbraDB `ea2d629b`: as UmbraDB's documents at `a7bcd41e` say, a coin whose
// nullifier matched an entry is shown unspent only after two clean reads of the table at different heights, not after
// one.
// Ported from the iOS wallet's Sources/UmbraWallet/Sync/Shielded.swift.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.FileEtagContext
import umbra.client.GroupRoots
import umbra.client.Manifest
import umbra.client.MaskPart
import umbra.client.NullifierRecordAt
import umbra.client.NullifierRecordLayout
import umbra.client.PathOptions
import umbra.client.RangeError
import umbra.client.Restart
import umbra.client.RouteAnswerError
import umbra.client.SyncModule
import umbra.client.TreeId
import umbra.client.UpperMemo
import umbra.client.changesSince
import umbra.client.commitmentEntryBytes
import umbra.client.commitmentPointBytes
import umbra.client.decodeDateMap
import umbra.client.fileEtag
import umbra.client.groupSize
import umbra.client.groupsOf
import umbra.client.masksToDownload
import umbra.client.merklePath
import umbra.client.nodeBytes
import umbra.client.nullifierEntryBytes
import umbra.client.nullifierMatches
import umbra.client.nullifierReadMasks
import umbra.client.parseManifest
import umbra.client.pathOf
import umbra.client.readRecordBytes
import umbra.client.requestsPerTable
import umbra.client.settleNullifier
import umbra.client.writeManifest

private fun sameBytes(a: List<ByteArray>?, b: List<ByteArray>?): Boolean =
    if (a == null || b == null) a === b else a.size == b.size && a.indices.all { a[it].contentEquals(b[it]) }

private fun bytesHash(a: List<ByteArray>?): Int = a?.fold(1) { h, x -> 31 * h + x.contentHashCode() } ?: 0

internal fun sameByteLists(a: List<ByteArray>?, b: List<ByteArray>?): Boolean = sameBytes(a, b)

internal fun byteListsHash(a: List<ByteArray>?): Int = bytesHash(a)

/** A candidate of the scan not settled yet: its tree position and its 36-byte entry. */
@Serializable
data class ShieldedCandidate(
    val position: Long,
    val entry: ByteArray,
    /** Syncs whose read did not settle it. */
    val tries: Int,
    /**
     * The height it was found at (a topic message's, or the server's when the range reads that brought it answered):
     * the wallet's delay before reading it privately counts from there. Null when not known (an earlier build's store,
     * or a server that names no height): it is due at once.
     */
    val foundHeight: Long? = null,
) {
    override fun equals(other: Any?): Boolean = other is ShieldedCandidate && position == other.position &&
        entry.contentEquals(other.entry) && tries == other.tries && foundHeight == other.foundHeight

    override fun hashCode(): Int = listOf(position, entry.contentHashCode(), tries, foundHeight).hashCode()
}

/**
 * Where a coin was spent, once read from the nullifier table; `notSpent` when two clean reads at different heights found
 * every matching entry another's (the web wallet's `"none"`).
 */
@Serializable
sealed class SpendPlace {
    @Serializable
    @SerialName("placed")
    data class placed(val height: Long, val transactionIndex: Long, val entry: Long) : SpendPlace()

    @Serializable
    @SerialName("notSpent")
    data object notSpent : SpendPlace()
}

/** A coin of the wallet (the web wallet's `ShieldedCoin`; that name is the Rust bindings' ledger coin). */
@Serializable
data class WalletCoin(
    val position: Long,
    /** Hex, 32 bytes each. */
    val commitment: String,
    val nonce: String,
    val type: String,
    /** Base units, decimal. */
    val value: String,
    val nullifier: String,
    /** The height of the sync that settled it. */
    val foundAt: Long,
    /** The entries of `file/nullifiers` whose 7 bytes are its nullifier's: any makes the coin spent. */
    val spentEntries: List<Long>,
    /** Where it was spent, once read from the nullifier table. */
    val spend: SpendPlace? = null,
    /** The heights of the clean reads of the nullifier table since its last new matching entry. */
    val cleanReads: List<Long>,
    /** The height of the manifest whose root its path was last assembled against. */
    val pathHeight: Long? = null,
    /** The hash of a transaction this wallet sent that spends it, until a sync sees the spend. */
    val sentIn: String? = null,
) {
    val isSpent: Boolean get() = spentEntries.isNotEmpty() && spend != SpendPlace.notSpent
}

/** A coin's group as read by PIR: its 8,192-byte record, and whether the group was full at the read. */
@Serializable
data class GroupRecord(val record: ByteArray, val full: Boolean, val height: Long) {
    override fun equals(other: Any?): Boolean =
        other is GroupRecord && record.contentEquals(other.record) && full == other.full && height == other.height

    override fun hashCode(): Int = listOf(record.contentHashCode(), full, height).hashCode()
}

/** The first entry held of `commitments` and of `nullifiers` (Swift's named tuple). */
data class ShieldedStart(val commitments: Long, val nullifiers: Long)

/** What the shielded half holds besides its files. Swift's `var`s: change one with `copy(…)`. */
data class ShieldedState(
    val genesis: String = "",
    /** The manifest of the last private read, whose masks the wallet holds: the wallet's copy. */
    val manifest: Manifest? = null,
    /** The height every file is at: the target height of the last update, or of the last topic message applied. */
    val filesHeight: Long? = null,
    /**
     * The height the files were last read as of, every one of them, the group roots included (a topic message does not
     * carry them). In memory only.
     */
    val readAt: Long? = null,
    /**
     * The date map a first sync read before it knew its chain, kept to be checked against its answer's `ETag` once the
     * manifest of T gave the genesis. In memory only.
     */
    val uncheckedDateMap: FileTail? = null,
    /** The first entry held of `commitments` and of `nullifiers`: 0, or the date's pointer. */
    val start: ShieldedStart = ShieldedStart(0, 0),
    /** Entries of `commitments` scanned, from the file's start. */
    val scanned: Long = 0,
    val candidates: List<ShieldedCandidate> = emptyList(),
    val coins: List<WalletCoin> = emptyList(),
)

/** The shielded half's state in the wallet's state file. */
@Serializable
data class ShieldedStored(
    val genesis: String,
    /** The manifest copy's canonical text. */
    val manifest: String? = null,
    val start: List<Long>,
    val scanned: Long,
    val candidates: List<ShieldedCandidate>,
    val coins: List<WalletCoin>,
    val groups: Map<Long, GroupRecord>,
    /** The height the files are at. */
    val filesHeight: Long? = null,
    /**
     * The nullifier entries every coin was compared with when the state was written: the file is written first, so the
     * entries past this count are compared at load. Absent in a state of an earlier build: the whole file is compared
     * once (spec 00105, B8).
     */
    val nullifiersCompared: Long? = null,
)

/** What a sync did, for the report. */
@Serializable
data class ShieldedSummary(
    val height: Long,
    val blockTime: String,
    val entries: Long,
    val nullifiers: Long,
    val newEntries: Long,
    val newCandidates: Long,
    val settled: Long,
    val dropped: Long,
    val pending: Long,
    val first: Boolean,
) {
    /**
     * The same summary with the entries scanned and the candidates found over a whole sync or update, its passes added,
     * and what an `earlier` private read of the run settled and dropped (spec 00105, B3).
     */
    internal fun over(entries: Long, candidates: Long, earlier: ShieldedSummary? = null): ShieldedSummary = copy(
        newEntries = entries, newCandidates = candidates, settled = settled + (earlier?.settled ?: 0L), dropped = dropped + (earlier?.dropped ?: 0L),
        first = earlier?.first ?: first,
    )
}

/** The wallet's shielded half: what it holds, kept in storage between sessions. */
class ShieldedWallet internal constructor(
    val storage: Storage,
    /** `<wallet prefix>/shielded`. */
    val prefix: String,
    internal val stateFile: WalletStateFile,
) {
    var state = ShieldedState()

    /** `file/commitments` from entry `start.commitments`. Never changed in place: a new array takes its place. */
    var commitments: ByteArray = ByteArray(0)

    /** `file/nullifiers` from entry `start.nullifiers`. */
    var nullifiers: ByteArray = ByteArray(0)

    /** `file/paths`: the full groups' roots. */
    var roots: ByteArray = ByteArray(0)
    var masks: MaskStore = emptyMap()

    /** The group records read, by group. */
    var groups: Map<Long, GroupRecord> = emptyMap()

    /**
     * The running content hashes of the files held from byte 0 (`commitments` and `nullifiers` when not held from a
     * date's pointer, the group roots always), caught up at each check.
     */
    internal var commitmentsHash = RunningHash()
    internal var nullifiersHash = RunningHash()
    internal var rootsHash = RunningHash()
    private var memoHeld: UpperMemo? = null

    /** The lengths of the files as last written, so a save writes only what changed. */
    private var written: Map<String, Int> = emptyMap()

    val commitmentsHeld: Long get() = state.start.commitments + commitments.size / commitmentEntryBytes
    val nullifiersHeld: Long get() = state.start.nullifiers + nullifiers.size / nullifierEntryBytes
    val rootsHeld: Long get() = (roots.size / nodeBytes).toLong()

    /** The height every file is at (`ShieldedState.filesHeight`). */
    val filesHeight: Long? get() = state.filesHeight

    val tree: TreeId get() = TreeId.zswapCommitments(genesis = state.genesis)

    /** The `etag` context of one of `mod-shielded`'s files: the wallet's genesis, era 0. */
    internal fun context(name: String): FileEtagContext =
        FileEtagContext(genesis = state.genesis, era = 0, module = SyncModule.shielded.rawValue, name = name)

    internal fun memo(): UpperMemo {
        val held = memoHeld
        if (held != null && held.tree == tree.name) return held
        val m = UpperMemo(tree = tree)
        memoHeld = m
        return m
    }

    /**
     * What it held, to go back to after a sync that failed; with what its files held as last written, since storage
     * goes back too (`SyncJournal`).
     */
    internal class Snapshot(
        val state: ShieldedState,
        val commitments: ByteArray,
        val nullifiers: ByteArray,
        val roots: ByteArray,
        val masks: MaskStore,
        val groups: Map<Long, GroupRecord>,
        val hashes: List<RunningHash>,
        val memo: UpperMemo?,
        val written: Map<String, Int>,
    )

    internal fun snapshot(): Snapshot = Snapshot(
        state = state, commitments = commitments, nullifiers = nullifiers, roots = roots, masks = masks, groups = groups,
        hashes = listOf(commitmentsHash.copy(), nullifiersHash.copy(), rootsHash.copy()), memo = memoHeld, written = written,
    )

    internal fun restore(s: Snapshot) {
        state = s.state
        commitments = s.commitments
        nullifiers = s.nullifiers
        roots = s.roots
        masks = s.masks
        groups = s.groups
        commitmentsHash = s.hashes[0].copy()
        nullifiersHash = s.hashes[1].copy()
        rootsHash = s.hashes[2].copy()
        memoHeld = s.memo
        written = s.written
    }

    /** Reads what an earlier session stored. */
    internal fun load() {
        val stored = stateFile.record.shielded ?: return
        state = state.copy(
            genesis = stored.genesis,
            manifest = stored.manifest?.let { parseManifest(SyncModule.shielded, it) },
            filesHeight = stored.filesHeight,
            start = ShieldedStart(stored.start[0], stored.start[1]),
            scanned = stored.scanned,
            candidates = stored.candidates,
            coins = stored.coins,
        )
        groups = stored.groups
        commitments = storage.read("$prefix/commitments") ?: ByteArray(0)
        nullifiers = storage.read("$prefix/nullifiers") ?: ByteArray(0)
        roots = storage.read("$prefix/roots") ?: ByteArray(0)
        written = mapOf("commitments" to commitments.size, "nullifiers" to nullifiers.size, "roots" to roots.size)
        val loaded = HashMap<String, ByteArray>()
        for (key in storage.keys("$prefix/masks/")) {
            val name = key.substring("$prefix/masks/".length)
            val bytes = storage.read(key)
            if (bytes != null) loaded[name] = bytes
        }
        masks = loaded
        // A process ended between the nullifier file and the state: the entries the state was not compared with.
        markSpent(from = maxOf(stored.nullifiersCompared ?: 0L, state.start.nullifiers))
    }

    /**
     * Compares every coin's nullifier with the nullifier entries held from entry `from` on, with no request: a match
     * makes the coin spent. Returns how many coins became spent.
     */
    internal fun markSpent(from: Long): Int {
        if (nullifiersHeld <= from) return 0
        val range = nullifiers.copyOfRange(((from - state.start.nullifiers) * nullifierEntryBytes).toInt(), nullifiers.size)
        var spent = 0
        val coins = state.coins.toMutableList()
        for (i in coins.indices) {
            val matches = nullifierMatches(range, nullifier = Bytes.fromHex(coins[i].nullifier, length = 32), first = from)
                .filter { !coins[i].spentEntries.contains(it) }
            if (matches.isEmpty()) continue
            if (coins[i].spentEntries.isEmpty()) spent += 1
            var coin = coins[i].copy(spentEntries = coins[i].spentEntries + matches)
            // A new matching entry puts the question of where it was spent again.
            if (coin.spend == SpendPlace.notSpent) coin = coin.copy(spend = null)
            coins[i] = coin.copy(cleanReads = emptyList())
        }
        state = state.copy(coins = coins.toList())
        return spent
    }

    /** Writes the files that changed, every block of masks, then the state. */
    internal fun save() {
        writeFiles()
        val held = masks.keys.map { "$prefix/masks/$it" }.toSet()
        for (key in storage.keys("$prefix/masks/")) if (!held.contains(key)) storage.delete(key)
        for ((name, bytes) in masks) storage.write("$prefix/masks/$name", bytes)
        writeState()
    }

    /**
     * Between private reads: writes the files the topic's messages or the tail reads grew, then the state (the height
     * the files are at, the entries scanned, the candidates, the coins' spent entries go with them). Nothing before the
     * wallet knows its chain.
     */
    internal fun saveFiles() {
        if (state.genesis.isEmpty()) return
        writeFiles()
        writeState()
    }

    /**
     * A file read whole again in place of the copy: the next save writes it, though its length may be the copy's (spec
     * 00105, B7).
     */
    internal fun replaced(name: String) {
        written = written - name
    }

    private fun writeFiles() {
        for ((name, bytes) in listOf("commitments" to commitments, "nullifiers" to nullifiers, "roots" to roots)) {
            if (written[name] == bytes.size) continue
            storage.write("$prefix/$name", bytes)
            written = written + (name to bytes.size)
        }
    }

    private fun writeState() {
        val stored = ShieldedStored(
            genesis = state.genesis, manifest = state.manifest?.let { writeManifest(it) },
            start = listOf(state.start.commitments, state.start.nullifiers), scanned = state.scanned,
            candidates = state.candidates, coins = state.coins, groups = groups, filesHeight = state.filesHeight,
            nullifiersCompared = nullifiersHeld,
        )
        stateFile.update { it.copy(shielded = stored) }
    }

    /** Drops everything held in memory: a new chain. The next save writes over what is stored. */
    internal fun reset() {
        state = ShieldedState()
        commitments = ByteArray(0)
        nullifiers = ByteArray(0)
        roots = ByteArray(0)
        masks = emptyMap()
        groups = emptyMap()
        commitmentsHash = RunningHash()
        nullifiersHash = RunningHash()
        rootsHash = RunningHash()
        memoHeld = null
        written = emptyMap()
    }

    /** Drops everything held, in memory and in storage. */
    internal fun forget() {
        reset()
        for (key in storage.keys("$prefix/")) storage.delete(key)
        stateFile.update { it.copy(shielded = null) }
    }

    /** The unspent balance of each token type, in base units, in the order the coins are held. */
    fun balances(): List<TokenBalance> {
        val out = ArrayList<TokenBalance>()
        for (coin in state.coins) {
            if (coin.isSpent) continue
            val i = out.indexOfFirst { it.type == coin.type }
            if (i >= 0) out[i] = out[i].copy(value = addDecimal(out[i].value, coin.value)) else out.add(TokenBalance(type = coin.type, value = coin.value))
        }
        return out.toList()
    }
}

/** The sum of two non-negative decimal integers, as decimal. */
internal fun addDecimal(a: String, b: String): String {
    val x = a.reversed()
    val y = b.reversed()
    val out = StringBuilder()
    var carry = 0
    for (i in 0 until maxOf(x.length, y.length)) {
        val s = (if (i < x.length) x[i].code - 48 else 0) + (if (i < y.length) y[i].code - 48 else 0) + carry
        out.append((48 + s % 10).toChar())
        carry = s / 10
    }
    if (carry > 0) out.append((48 + carry).toChar())
    return out.reverse().toString()
}

/**
 * `a` (decimal digits) times `b`, in decimal digits: "0" for text that is not digits. Digits are ASCII's alone (Swift's
 * `wholeNumberValue` also reads other scripts' digits; the callers give `ULong.toString()`).
 */
fun multiplyDecimal(a: String, b: ULong): String {
    if (a.isEmpty() || !a.all { it in '0'..'9' }) return "0"
    val x = a.reversed().map { it - '0' }
    val y = b.toString().reversed().map { it - '0' }
    val out = IntArray(x.size + y.size + 1)
    for ((i, dx) in x.withIndex()) {
        for ((j, dy) in y.withIndex()) out[i + j] += dx * dy
    }
    var carry = 0
    for (k in out.indices) {
        val v = out[k] + carry
        out[k] = v % 10
        carry = v / 10
    }
    val text = out.reversed().joinToString("").dropWhile { it == '0' }
    return text.ifEmpty { "0" }
}

/** What a module's part of an update did. */
data class ModuleUpdate<Summary>(
    /** What it did at the manifest of T: null when it made no private read. */
    val summary: Summary?,
    /** The entries its files gained. */
    val gained: Long,
    /** The entries it scanned (the commitments, the first-coins map), and the candidates it found. */
    val scanned: Long,
    val found: Long,
)

/**
 * A copy that the bytes a topic message brought left unlike the file of T: the manifest of T names another etag. The
 * module's files are then at no known height, and the next update reads their tails, whose check reads it whole again.
 */
class ManifestMismatch(override val message: String) : Exception(message) {
    val description: String get() = message

    override fun toString(): String = message
}

/** Whether an answer was `404`: a name the manifest of the height does not hold. */
internal fun isNotFound(error: Throwable): Boolean = when (error) {
    is RouteAnswerError.refusal -> error.status == 404
    is RouteAnswerError.server -> error.status == 404
    else -> false
}

/** The shielded half's part of an update at the target height T (`UpdateHow`), again from nothing after a new chain. */
suspend fun updateShielded(ctx: SyncContext, wallet: ShieldedWallet, how: UpdateHow): ModuleUpdate<ShieldedSummary> =
    withRestarts(target = how.target, reset = { wallet.reset() }, once = { shieldedOnce(ctx, wallet, how) }, log = ctx.log)

private suspend fun shieldedOnce(ctx: SyncContext, wallet: ShieldedWallet, how: UpdateHow): ModuleUpdate<ShieldedSummary> {
    val client = ctx.client
    val meter = ctx.meter
    val options = ctx.options
    val target = how.target
    val copy = wallet.state.manifest
    val first = copy == null
    val heldBefore = Pair(wallet.commitmentsHeld, wallet.nullifiersHeld)
    val scannedBefore = wallet.state.scanned
    var found = 0L

    // (1) Every file's missing bytes as of T, at the same time, and (2) the scan of them and the spends the new nullifier
    // entries show. A module whose files are at T already (a topic message in step brought them) skips both.
    val readsFiles = how.tails || wallet.state.filesHeight != target
    if (readsFiles) {
        // A wallet with a start date, at its first sync: the date map, read whole as of T, gives where each file starts;
        // it is checked once the manifest of T gave the genesis. A server with no date map: the files from entry 0.
        val date = options.startDate
        if (first && wallet.state.genesis.isEmpty() && date != null && wallet.commitments.isEmpty() && wallet.nullifiers.isEmpty()) {
            val dateMap = meter.phase("shielded · date map") { note ->
                val read: FileTail
                try {
                    read = client.fileTail("date-map", from = 0, height = target)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (!isNotFound(error)) throw error
                    note("not served: the files are read from their first entry")
                    return@phase null
                }
                val map = decodeDateMap(read.bytes)
                val (commitments, nullifiers) = startPointer(map, date = date, stepBackDays = options.stepBackDays)
                wallet.state = wallet.state.copy(start = ShieldedStart(commitments, nullifiers), scanned = commitments)
                note(
                    "as of height $target: ${map.pointers.size} days; start at commitments $commitments, nullifiers $nullifiers; " +
                        "checked against the manifest of $target",
                )
                read
            }
            wallet.state = wallet.state.copy(uncheckedDateMap = dateMap)
        }
        val nullifiersFrom = wallet.nullifiersHeld
        val replaced = shieldedFiles(ctx, wallet, target = target, readsPaths = copy == null || copy.names["paths"] != null)
        wallet.state = wallet.state.copy(readAt = target)
        found = scanNew(ctx, wallet, foundAt = target)
        meter.phase("shielded · spends") { note ->
            // A nullifier file read whole again: every coin is compared with all of it.
            val from = if (replaced.second) wallet.state.start.nullifiers else nullifiersFrom
            note(spendsSince(ctx, wallet, from = from))
        }
    }
    wallet.state = wallet.state.copy(filesHeight = target)
    val gained = wallet.commitmentsHeld - heldBefore.first + wallet.nullifiersHeld - heldBefore.second
    val scanned = wallet.state.scanned - scannedBefore

    // No private read: no manifest, no masks, no call. A wallet with no genesis yet reads the manifest of T all the
    // same, unless a private read follows: its files' etags need it.
    if (!how.privateRead && (wallet.state.genesis.isNotEmpty() || !how.readsChain)) {
        wallet.saveFiles()
        return ModuleUpdate(summary = null, gained = gained, scanned = scanned, found = found)
    }

    // A private read that fails goes back to the files at T, for the update to go on from there.
    val atT = wallet.snapshot()
    try {
        return shieldedPrivate(ctx, wallet, how, copy = copy, gained = gained, scanned = scanned, found = found)
    } catch (error: Throwable) {
        wallet.restore(atT)
        throw error
    }
}

/**
 * (3) The manifest of T, each file held from byte 0 checked against it; (4) for a private read, the masks that changed
 * and the calls at T. A module whose files a topic message brought to T reads first, as of T, the group roots, which
 * a message does not carry.
 */
private suspend fun shieldedPrivate(
    ctx: SyncContext,
    wallet: ShieldedWallet,
    how: UpdateHow,
    copy: Manifest?,
    gained: Long,
    scanned: Long,
    found: Long,
): ModuleUpdate<ShieldedSummary> {
    val client = ctx.client
    val meter = ctx.meter
    val keys = ctx.keys
    val options = ctx.options
    val target = how.target
    val first = copy == null
    if (wallet.state.readAt != target && copy?.names?.get("paths") != null) {
        meter.phase("shielded · files") { note ->
            val before = wallet.rootsHeld
            val read = readTail(
                client, "paths", held = wallet.roots, align = nodeBytes, context = wallet.context("paths"), hash = wallet.rootsHash,
                height = target, identity = { shieldedIdentity(client, wallet, height = target) },
            )
            val (roots, hash) = apply(read, to = wallet.roots)
            wallet.roots = roots
            wallet.rootsHash = hash
            if (read.kind == TailRead.Kind.replace) wallet.replaced("roots")
            wallet.state = wallet.state.copy(readAt = target)
            note("as of height $target, what a topic message does not carry: group roots $before → ${wallet.rootsHeld}; ${checkWords(listOf(read))}")
        }
    }
    val manifest = meter.phase("shielded · manifest") { note ->
        val m = client.manifestAt(target, genesis = if (wallet.state.genesis.isEmpty()) null else wallet.state.genesis)
        checkGenesis(m, expected = options.expectedGenesis)
        if (wallet.state.genesis.isNotEmpty() && m.genesis != wallet.state.genesis) {
            throw SyncRestart(why = SyncRestart.Why.genesis, message = "the server's genesis is not the copy's")
        }
        servesShielded(m)
        if (m.height != target) throw WalletError("the manifest of height $target is of height ${m.height}")
        wallet.state = wallet.state.copy(genesis = m.genesis)
        note("height ${m.height}; the files against its etags: ${checkShieldedFiles(wallet, m)}")
        m
    }
    if (!how.privateRead) {
        wallet.saveFiles()
        return ModuleUpdate(summary = null, gained = gained, scanned = scanned, found = found)
    }

    // The masks of the names whose masks a wallet keeps current at a sync: `commitments` and `paths`.
    meter.phase("shielded · masks") { note ->
        val parts = masksToRead(copy, manifest, wallet)
        wallet.masks = downloadMasks(client, manifest, parts, into = wallet.masks)
        note("${parts.size} block${if (parts.size == 1) "" else "s"} at height ${manifest.height}")
    }

    // The candidates' records, in the call to `commitments` at T; a coin settled here is compared with the whole
    // nullifier file.
    var settled = 0L
    var dropped = 0L
    meter.phase("shielded · read coins") { note ->
        val pending = wallet.state.candidates
        val read = readRecords(
            client, manifest, masks = wallet.masks, name = "commitments", keys = pending.map { it.position },
            recordBytes = readRecordBytes.toLong(), options = ReadOptions(padding = options.padding, maxCalls = options.maxCalls),
        )
        val left = ArrayList<ShieldedCandidate>()
        val coins = ArrayList<WalletCoin>()
        for (candidate in pending) {
            val record = read.records[candidate.position]
            if (record == null) {
                left.add(candidate)
                continue
            }
            when (val result = settleOutput(entry = candidate.entry, record = record, keys = keys)) {
                is SettleResult.failure -> {
                    // Another's entry, or wrong cells: read again only inside the next syncs' own calls, then dropped.
                    val tried = candidate.copy(tries = candidate.tries + 1)
                    if (tried.tries < 3) left.add(tried) else dropped += 1
                }
                is SettleResult.success -> {
                    val c = result.value.coin
                    val nullifier = RustLibrary.coinNullifier(nonce = c.nonce, type = c.type, value = c.value.description, keys = keys)
                    val coin = WalletCoin(
                        position = candidate.position, commitment = Bytes.hex(result.value.commitment), nonce = Bytes.hex(c.nonce),
                        type = Bytes.hex(c.type), value = c.value.description, nullifier = Bytes.hex(nullifier),
                        foundAt = manifest.height, spentEntries = nullifierMatches(wallet.nullifiers, nullifier = nullifier, first = wallet.state.start.nullifiers),
                        spend = null, cleanReads = emptyList(), pathHeight = null, sentIn = null,
                    )
                    coins.add(coin)
                    settled += 1
                }
            }
        }
        wallet.state = wallet.state.copy(candidates = left.toList(), coins = (wallet.state.coins + coins).sortedBy { it.position })
        val spent = coins.count { it.spentEntries.isNotEmpty() }
        note(
            "${describeCalls(calls = read.calls, requests = read.requests)}, ${read.rows} of its rows the wallet's: $settled coin${if (settled == 1L) "" else "s"} settled" +
                (if (spent > 0) " ($spent spent already)" else "") + ", ${left.size} left for the next sync",
        )
    }

    // The paths: one padded call on the wallet's schedule, then every held path assembled against T's root.
    val pathsEntry = manifest.names["paths"]
    if (pathsEntry != null && manifest.servesTable("paths")) {
        meter.phase("shielded · paths") { note ->
            val hash = RustTreeHash()
            val groupsNow = manifest.groupsOf("paths")
            val size = groupsNow.treeSize
            val roots = GroupRoots(size = size, closedRoots = wallet.roots, openRoot = Bytes.fromHex(pathsEntry.openRoot!!, length = 32))
            val expectedRoot = Bytes.fromHex(pathsEntry.root!!, length = 32)
            val unspent = wallet.state.coins.indices.filter { !wallet.state.coins[it].isSpent && wallet.state.coins[it].position < size }
            var read = 0
            var sent = Pair(0L, 0L)
            if ((options.readShieldedPaths && how.callsPaths) || how.allPaths) {
                // The groups the wallet holds no full record of, as many as one call carries; the rest wait for the next read.
                // In a spend's sync (`allPaths`), every one of them, in as many calls as they take.
                val room = if (how.allPaths) Long.MAX_VALUE else manifest.profile.requestsPerTable(tables = pathsEntry.tables!!)
                val taken = HashMap<Long, Set<Long>>()
                val wanted = ArrayList<Long>()
                for (i in unspent) {
                    val place = manifest.pathOf("paths", position = wallet.state.coins[i].position)
                    if (wallet.groups[place.group]?.full == true || wanted.contains(place.group)) continue
                    val rows = taken[place.place.table] ?: emptySet()
                    if (!rows.contains(place.place.row) && rows.size >= room) continue
                    taken[place.place.table] = rows + place.place.row
                    wanted.add(place.group)
                }
                val result = readRecords(
                    client, manifest, masks = wallet.masks, name = "paths", keys = wanted.toList(), recordBytes = (groupSize * nodeBytes).toLong(),
                    options = ReadOptions(padding = options.padding, maxCalls = if (how.allPaths) Long.MAX_VALUE else 1),
                )
                sent = Pair(result.calls, result.requests)
                for (group in wanted) {
                    val record = result.records[group] ?: continue
                    // Kept only once a coin's path through it leads to the manifest's root (below).
                    wallet.groups = wallet.groups + (group to GroupRecord(record = record, full = groupsNow.openGroup != group, height = manifest.height))
                    read += 1
                }
            }
            val memo = wallet.memo()
            val tree = wallet.tree
            val paths = assemblePaths(wallet.state.coins, groups = wallet.groups, unspent = unspent, height = manifest.height, log = ctx.log) { position, record ->
                merklePath(hash, roots = roots, position = position, record = record, options = PathOptions(expectedRoot = expectedRoot, memo = memo, tree = tree))
            }
            wallet.state = wallet.state.copy(coins = paths.coins)
            wallet.groups = paths.groups
            val assembled = paths.assembled
            val failed = paths.failed
            note(
                "${describeCalls(calls = sent.first, requests = sent.second)} reading $read group${if (read == 1) "" else "s"}; $assembled " +
                    "path${if (assembled == 1) "" else "s"} lead to the root of height ${manifest.height}" + (if (failed > 0) "; $failed failed their check" else ""),
            )
        }
    }

    // The manifest whose masks the wallet holds: the copy a later sync's `changesSince` starts from.
    wallet.state = wallet.state.copy(manifest = manifest)
    meter.phase("shielded · save") { wallet.save() }
    return ModuleUpdate(
        summary = ShieldedSummary(
            height = manifest.height, blockTime = manifest.blockTime, entries = manifest.names["commitments"]!!.entries!!,
            nullifiers = manifest.names["nullifiers"]!!.entries!!, newEntries = scanned, newCandidates = found, settled = settled,
            dropped = dropped, pending = wallet.state.candidates.size.toLong(), first = first,
        ),
        gained = gained, scanned = scanned, found = found,
    )
}

/** What `assemblePaths` left: the coins and the group records, and the paths assembled and the ones that failed. */
internal class AssembledPaths(val coins: List<WalletCoin>, val groups: Map<Long, GroupRecord>, val assembled: Int, val failed: Int)

/**
 * The paths of the coins at `unspent` (indices in `coins`) through the group records held: a coin whose group's slot
 * holds its commitment and whose path `check` takes (it throws when the path does not lead to the root) is at `height`.
 */
internal fun assemblePaths(
    coins: List<WalletCoin>,
    groups: Map<Long, GroupRecord>,
    unspent: List<Int>,
    height: Long,
    log: (String) -> Unit,
    check: (position: Long, record: ByteArray) -> Unit,
): AssembledPaths {
    val out = coins.toMutableList()
    var held = groups
    var assembled = 0
    var failed = 0
    for (i in unspent) {
        val position = out[i].position
        val group = position / groupSize
        // A group read while filling leads only to the root of the height it was read at.
        val record = held[group] ?: continue
        if (!(record.full || record.height == height)) continue
        try {
            val slot = (position % groupSize).toInt()
            if (!record.record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes).contentEquals(Bytes.fromHex(out[i].commitment, length = 32))) {
                throw WalletError("the group's slot does not hold the coin's commitment")
            }
            check(position, record.record)
            out[i] = out[i].copy(pathHeight = height)
            assembled += 1
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Wrong cells or roots: the record is not kept, and the next scheduled read reads the group again. Every coin
            // in it loses its height, as its path came from that record (spec 00105, B2).
            failed += 1
            if (record.height == height) {
                held = held - group
                for (j in out.indices) if (out[j].position / groupSize == group) out[j] = out[j].copy(pathHeight = null)
            }
            log("shielded path of position $position: ${errorMessage(error)}")
        }
    }
    return AssembledPaths(coins = out.toList(), groups = held, assembled = assembled, failed = failed)
}

/**
 * The files as of T against the manifest of T: each count exactly the manifest's (the files are at its height), and each
 * file held from byte 0 hashed to its etag (a first sync's, read before the genesis was known, and the bytes topic
 * messages appended, checked here first), the date map of a first sync against its own answer's. Returns the names
 * checked; throws `ManifestMismatch` for a file that differs.
 */
internal fun checkShieldedFiles(wallet: ShieldedWallet, m: Manifest): String {
    val counts = Triple(
        m.names["commitments"]!!.entries!!, m.names["nullifiers"]!!.entries!!,
        if (m.names["paths"] == null) wallet.rootsHeld else m.groupsOf("paths").fullGroups,
    )
    if (wallet.commitmentsHeld != counts.first || wallet.nullifiersHeld != counts.second || wallet.rootsHeld != counts.third) {
        throw ManifestMismatch(
            "the files held as of height ${m.height} (commitments ${wallet.commitmentsHeld}, nullifiers ${wallet.nullifiersHeld}, " +
                "group roots ${wallet.rootsHeld}) are not its manifest's counts (${counts.first}, ${counts.second}, ${counts.third})",
        )
    }
    val checked = ArrayList<String>()
    try {
        if (wallet.state.start.commitments == 0L) checked.add(checkAgainstManifest("commitments", wallet.commitments, wallet.context("commitments"), wallet.commitmentsHash, m))
        if (wallet.state.start.nullifiers == 0L) checked.add(checkAgainstManifest("nullifiers", wallet.nullifiers, wallet.context("nullifiers"), wallet.nullifiersHash, m))
        if (m.names["paths"] != null) checked.add(checkAgainstManifest("paths", wallet.roots, wallet.context("paths"), wallet.rootsHash, m))
    } catch (error: WalletError) {
        throw ManifestMismatch(error.message)
    }
    val dateMap = wallet.state.uncheckedDateMap
    if (dateMap != null) {
        val etag = dateMap.etag
        if (etag == null || fileEtag(wallet.context("date-map"), bytes = dateMap.bytes) != etag) {
            throw WalletError("file/date-map does not hash to its ETag")
        }
        wallet.state = wallet.state.copy(uncheckedDateMap = null)
        checked.add("date-map")
    }
    return if (checked.isEmpty()) "none (held from a date)" else checked.joinToString(", ")
}

/**
 * The phase `shielded · files`: `file/commitments`, `file/nullifiers` and, when `readsPaths`, the group roots
 * `file/paths`, each's missing bytes as of T, at the same time (with no manifest to pin them, each file is read on its
 * own); each held from byte 0 checked against T's `ETag` of the answer that reached its end, once the wallet knows its
 * chain. A server that serves no `paths` (`404`) is read without it. Nothing of the wallet changes until all three are
 * in. Returns which files were read whole again in place of the copy: (commitments, nullifiers).
 */
internal suspend fun shieldedFiles(ctx: SyncContext, wallet: ShieldedWallet, target: Long, readsPaths: Boolean): Pair<Boolean, Boolean> {
    val client = ctx.client
    val identity: suspend () -> Unit = { shieldedIdentity(client, wallet, height = target) }
    return ctx.meter.phase("shielded · files") { note ->
        val heldBefore = Triple(wallet.commitmentsHeld, wallet.nullifiersHeld, wallet.rootsHeld)
        val start = wallet.state.start
        val commitments = wallet.commitments
        val nullifiers = wallet.nullifiers
        val roots = wallet.roots
        val commitmentsHash = wallet.commitmentsHash.copy()
        val nullifiersHash = wallet.nullifiersHash.copy()
        val rootsHash = wallet.rootsHash.copy()
        val known = wallet.state.genesis.isNotEmpty()
        val unchecked = if (known) "held from a date" else "checked against the manifest, the chain not known yet"
        val contexts = Triple(
            if (known && start.commitments == 0L) wallet.context("commitments") else null,
            if (known && start.nullifiers == 0L) wallet.context("nullifiers") else null,
            if (known) wallet.context("paths") else null,
        )
        val (c, n, p) = coroutineScope {
            val commitmentsRead = async {
                readTail(
                    client, "commitments", held = commitments, heldFrom = start.commitments * commitmentEntryBytes,
                    align = commitmentEntryBytes, context = contexts.first, hash = commitmentsHash, height = target, unchecked = unchecked,
                    identity = identity,
                )
            }
            val nullifiersRead = async {
                readTail(
                    client, "nullifiers", held = nullifiers, heldFrom = start.nullifiers * nullifierEntryBytes,
                    align = nullifierEntryBytes, context = contexts.second, hash = nullifiersHash, height = target, unchecked = unchecked,
                    identity = identity,
                )
            }
            val rootsRead = async {
                optionalRead {
                    readTailIf(
                        readsPaths, client, "paths", held = roots, align = nodeBytes, context = contexts.third, hash = rootsHash, height = target,
                        unchecked = unchecked, identity = identity,
                    )
                }
            }
            Triple(commitmentsRead.await(), nullifiersRead.await(), rootsRead.await())
        }
        apply(c, to = wallet.commitments).let { (bytes, hash) -> wallet.commitments = bytes; wallet.commitmentsHash = hash }
        apply(n, to = wallet.nullifiers).let { (bytes, hash) -> wallet.nullifiers = bytes; wallet.nullifiersHash = hash }
        if (p != null) apply(p, to = wallet.roots).let { (bytes, hash) -> wallet.roots = bytes; wallet.rootsHash = hash }
        for ((name, read) in listOf("commitments" to c, "nullifiers" to n, "roots" to p)) if (read?.kind == TailRead.Kind.replace) wallet.replaced(name)
        // A commitments file read whole again is scanned again from its start.
        if (c.kind == TailRead.Kind.replace) wallet.state = wallet.state.copy(scanned = wallet.state.start.commitments)
        note(
            "as of height $target: commitments ${heldBefore.first} → ${wallet.commitmentsHeld}, nullifiers ${heldBefore.second} → ${wallet.nullifiersHeld}, " +
                "group roots ${heldBefore.third} → ${wallet.rootsHeld}; ${checkWords(listOfNotNull(c, n, p))}",
        )
        Pair(c.kind == TailRead.Kind.replace, n.kind == TailRead.Kind.replace)
    }
}

/** A read of a file a server may not serve: null for a `404`. */
internal suspend fun <T> optionalRead(body: suspend () -> T?): T? {
    try {
        return body()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (isNotFound(error)) return null
        throw error
    }
}

/**
 * Compares every coin's nullifier with the nullifier entries from entry `from` on, with no request: a match makes the
 * coin spent at once (an update's new entries; a coin settled by a call is compared with the whole file then).
 * Returns the note.
 */
internal fun spendsSince(ctx: SyncContext, wallet: ShieldedWallet, from: Long): String {
    if (wallet.nullifiersHeld <= from) return "no new entries"
    val spent = wallet.markSpent(from = from)
    val note = "${wallet.nullifiersHeld - from} new entries; $spent coin${if (spent == 1) "" else "s"} newly spent"
    ctx.log("shielded spends: ${wallet.nullifiersHeld - from} new nullifier entries, $spent coin${if (spent == 1) "" else "s"} newly spent")
    return note
}

/**
 * The scan of the commitment entries not scanned yet, on the device: every match is a candidate, found at `foundAt`
 * (the height its bytes are of). Returns how many.
 */
internal suspend fun scanNew(ctx: SyncContext, wallet: ShieldedWallet, foundAt: Long?): Long {
    val keys = ctx.keys
    return ctx.meter.phase("shielded · scan") { note ->
        val from = ((wallet.state.scanned - wallet.state.start.commitments) * commitmentEntryBytes).toInt()
        val entries = wallet.commitments.copyOfRange(from, wallet.commitments.size)
        val hits = ctx.scanner.scan(entries, keys = keys) { done, total -> note("${grouped(done)} of ${grouped(total)} entries") }
        val candidates = ArrayList<ShieldedCandidate>()
        for (hit in hits) {
            val at = (hit * commitmentEntryBytes).toInt()
            val entry = entries.copyOfRange(at, at + commitmentEntryBytes)
            // Whatever scanned (the CPU's threads, a GPU), one thread confirms each match; and a match counts only for
            // a point the ledger accepts: in the prime-order subgroup, not the identity.
            if (RustLibrary.scan(entry, keys).size != 1) continue
            if (RustLibrary.pads(entry.copyOfRange(0, commitmentPointBytes), keys) == null) continue
            candidates.add(ShieldedCandidate(position = wallet.state.scanned + hit, entry = entry, tries = 0, foundHeight = foundAt))
        }
        val count = (entries.size / commitmentEntryBytes).toLong()
        wallet.state = wallet.state.copy(scanned = wallet.state.scanned + count)
        val known = (wallet.state.candidates.map { it.position } + wallet.state.coins.map { it.position }).toSet()
        val added = candidates.filter { !known.contains(it.position) }
        wallet.state = wallet.state.copy(candidates = wallet.state.candidates + added)
        note("$count entries by ${ctx.scanner.name}: ${candidates.size} candidate${if (candidates.size == 1) "" else "s"}")
        added.size.toLong()
    }
}

/**
 * Applies a checked tail read to a copy and its running hash: the tail appended, or the file read whole in its place.
 * Returns the copy and the hash (Swift's two `inout`s).
 */
internal fun apply(read: TailRead, to: ByteArray): Pair<ByteArray, RunningHash> {
    val bytes = when (read.kind) {
        TailRead.Kind.append -> if (read.bytes.isEmpty()) to else to + read.bytes
        TailRead.Kind.replace -> read.bytes
        TailRead.Kind.behind -> to
    }
    return Pair(bytes, read.hash.copy())
}

/** What the checks of a sync's tail reads found, for its note; `more` adds other reads' (checked, word). */
internal fun checkWords(reads: List<TailRead>, more: List<Pair<Boolean, String>> = emptyList()): String {
    val all = reads.map { Pair(it.checked, it.word) } + more
    val checked = all.filter { it.first }.map { it.second }
    val other = all.filter { !it.first }.map { it.second }
    return "etag checked: " + (if (checked.isEmpty()) "none" else checked.joinToString(", ")) + (if (other.isEmpty()) "" else "; " + other.joinToString("; "))
}

/** Throws unless a `mod-shielded` manifest serves the two files an update needs. */
private fun servesShielded(m: Manifest) {
    for (name in listOf("commitments", "nullifiers")) {
        if (m.names[name] == null) throw WalletError("the server's mod-shielded serves no $name: nothing to sync")
    }
}

/**
 * Throws `SyncRestart` when the `mod-shielded` manifest of the target height is of another chain than the wallet's:
 * what a file that does not hash to its `ETag`, or is shorter than held, is first asked. Nothing before the wallet knows
 * its chain.
 */
internal suspend fun shieldedIdentity(client: ModuleClient, wallet: ShieldedWallet, height: Long) {
    if (wallet.state.genesis.isEmpty()) return
    val m = client.manifestAt(height)
    if (m.genesis != wallet.state.genesis) throw SyncRestart(why = SyncRestart.Why.genesis, message = "the server's genesis is not the copy's")
}

/** The masks a sync downloads: every block served at a first sync; after it, the blocks `changesSince` lists. */
private fun masksToRead(copy: Manifest?, now: Manifest, wallet: ShieldedWallet): List<MaskPart> {
    if (copy == null || wallet.masks.isEmpty()) return now.masksToDownload()
    val changes = changesSince(copy = copy, now = now)
    val restart = changes.restart
    if (restart != null) {
        throw SyncRestart(why = if (restart == Restart.genesis) SyncRestart.Why.genesis else SyncRestart.Why.era, message = "a new ${restart.rawValue}")
    }
    for (name in changes.dropped) wallet.masks = wallet.masks.filterKeys { !it.startsWith("$name/") }
    // The nullifier table's masks are never kept: `changesSince` lists none of them.
    return changes.names.flatMap { it.masks }
}

/** An error's message alone, as the web wallet's `(error as Error).message`. */
internal fun errorMessage(error: Throwable): String = when (error) {
    is WalletError -> error.message
    is RangeError -> error.message ?: error.toString()
    is Failure -> error.message ?: error.toString()
    // Swift's `CustomStringConvertible` case: the ported errors give their description as `toString`.
    else -> error.toString()
}

/** Where each spent coin was spent, read on demand from the nullifier table. */
data class SpendPlacesResult(val height: Long, val coins: Long, val settled: Long, val notSpent: Long, val unread: Long)

/**
 * Reads where the wallet's spent coins were spent: the masks of every block served of the nullifier table at the
 * latest height, then the records at every position a coin's nullifier matched, in one call (its rows alone for one
 * coin, the sync's padding for several). A call to this table shows the server that the wallet holds a coin the file
 * shows spent, so it is made only when asked for.
 */
suspend fun readSpendPlaces(ctx: SyncContext, wallet: ShieldedWallet): SpendPlacesResult {
    val client = ctx.client
    val meter = ctx.meter
    val indexes = wallet.state.coins.indices.filter { wallet.state.coins[it].spentEntries.isNotEmpty() && wallet.state.coins[it].spend == null }
    val m = meter.phase("history · manifest") { client.latestManifest() }
    checkGenesis(m, expected = wallet.state.genesis)
    if (!m.servesTable("nullifiers")) throw WalletError("the server serves no nullifier table at this height")
    var masks: MaskStore = emptyMap()
    meter.phase("history · masks") { note ->
        val parts = m.nullifierReadMasks()
        masks = downloadMasks(client, m, parts, into = masks)
        note("${parts.size} block${if (parts.size == 1) "" else "s"} of the nullifier table, dropped after the read")
    }
    var settled = 0L
    var notSpent = 0L
    var unread = 0L
    val heldMasks: MaskStore = masks
    meter.phase("history · read spends") { note ->
        val positions = ArrayList<Long>()
        val entries = m.names["nullifiers"]!!.entries!!
        for (i in indexes) for (p in wallet.state.coins[i].spentEntries) if (!positions.contains(p) && p < entries) positions.add(p)
        // One coin's record: its rows alone, as the documents recommend for one record; several coins': the sync's padding.
        val padding = if (indexes.size <= 1) Padding.none else ctx.options.padding
        if (positions.isEmpty()) {
            note("nothing to read")
            return@phase
        }
        // The table's cells hold 34 bytes a record, the last one zero: reading 34 lets `settleNullifier` tell cells that are
        // no record.
        val read = readRecords(
            client, m, masks = heldMasks, name = "nullifiers", keys = positions.toList(), recordBytes = NullifierRecordLayout.cellsBytes.toLong(),
            options = ReadOptions(padding = padding, maxCalls = ctx.options.maxCalls),
        )
        for (i in indexes) {
            var coin = wallet.state.coins[i]
            val records = coin.spentEntries.mapNotNull { p -> read.records[p]?.let { NullifierRecordAt(position = p, record = it) } }
            var gaveBack = records.size < coin.spentEntries.size
            try {
                val spend = settleNullifier(Bytes.fromHex(coin.nullifier, length = 32), records = records, unread = { gaveBack = true })
                if (spend != null) {
                    coin = coin.copy(spend = SpendPlace.placed(height = spend.height.toLong(), transactionIndex = spend.transactionIndex.toLong(), entry = spend.position))
                    settled += 1
                } else if (gaveBack) {
                    unread += 1
                } else if (coin.cleanReads.any { it != m.height }) {
                    // The second clean read, at another height than the first: every matching entry is another's.
                    coin = coin.copy(spend = SpendPlace.notSpent)
                    notSpent += 1
                } else {
                    // One clean read: the coin stays as the file shows it, spent, until a clean read at another height.
                    if (!coin.cleanReads.contains(m.height)) coin = coin.copy(cleanReads = coin.cleanReads + m.height)
                    unread += 1
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Two records completing one nullifier: a wrong answer. The coin stays as the file shows it.
                unread += 1
            }
            val coins = wallet.state.coins.toMutableList()
            coins[i] = coin
            wallet.state = wallet.state.copy(coins = coins.toList())
        }
        note(
            "${describeCalls(calls = read.calls, requests = read.requests)} for ${positions.size} position${if (positions.size == 1) "" else "s"}: " +
                "$settled placed, $notSpent not spent after all, $unread left as the file shows them",
        )
    }
    wallet.save()
    return SpendPlacesResult(height = m.height, coins = indexes.size.toLong(), settled = settled, notSpent = notSpent, unread = unread)
}
