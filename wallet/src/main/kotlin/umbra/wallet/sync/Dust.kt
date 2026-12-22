// The Dust half's part of an update against `mod-dust` at one target height T, as the client documents give it (UmbraDB
// `07fe2633`, `docs/private-sync/common/public-files.md`, "Every file at one height"). Ported from the web wallet's
// `src/sync/dust.ts`:
//
// 1. the public files, each's missing bytes as of T (`GET /dust/<T>/file/<name>`), at the same time: the first-coins
//    map, its change log (a returning wallet), the spend file from the chunk holding its next entry with the index
//    `spends-chunks`, the commitment tree's group roots; each copy held from byte 0 checked against T's `ETag` of the
//    answer that reached its end (`FileCheck.kt`); at a first sync with a start date, the date map first;
// 2. the map scanned with the wallet's Dust public key (every match a candidate, found at T), and the change log's
//    entries of the wallet's own Night records applied;
// 3. for a private read (a sync, or what was found due after the wallet's delay), or a wallet that knows no chain yet:
//    the manifest of T, its genesis and ledger era checked (a new era drops everything held), each file's count its
//    count and each file held from byte 0 checked against its etag;
// 4. for a private read: `generation-paths` as of T, with its etag in If-Match; the masks that changed at T; one padded
//    call to `first-coins` for the candidates' records; the walk, with no call: from each chain's coin through the spend
//    entries, every entry whose 4 bytes are the coin's nullifier's opening a branch, every coin reached kept; one padded
//    call to `paths` for the groups of every coin kept (a coin passes when its slot holds the commitment the wallet
//    computed; each chain ends at the last coin that passed, whose path is checked against T's root); one padded call
//    to `generation-paths` for the groups of the chains' generation records, each slot checked against the leaf the
//    wallet hashes from its own record and key, each path against T's root.
//
// In the sync a spend runs for the Dust that pays its fee (`UpdateHow.allPaths`, Decision 8 of spec 00105), each of the
// three is as many padded calls as what it reads takes.
//
// The three calls are sent at every private read, whatever the wallet found, so their number and time say nothing of
// it. A module whose files a topic message brought to T skips 1 and 2, and reads as of T, for a private read, the group
// roots and the spend file's bytes, which a message does not carry (its spend entries are held in memory only). No
// update reads the latest manifest.
//
// The walk runs on an explicit stack rather than by recursion (a chain of fees can be thousands of coins long, deeper
// than a thread's stack), in the same order: a coin's branches in the order of their spend entries, each walked to its
// end before the next.
// Ported from the iOS wallet's Sources/UmbraWallet/Sync/Dust.swift.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import uniffi.ps_client.WalletKeys
import umbra.client.Bytes
import umbra.client.ChangeReason
import umbra.client.FileEtagContext
import umbra.client.FileRead
import umbra.client.GroupRoots
import umbra.client.Manifest
import umbra.client.MaskPart
import umbra.client.PathOptions
import umbra.client.Restart
import umbra.client.SpendChunk
import umbra.client.SyncModule
import umbra.client.TreeId
import umbra.client.Unsigned128
import umbra.client.UpperMemo
import umbra.client.changesSince
import umbra.client.decodeDateMap
import umbra.client.decodeSpendChunks
import umbra.client.fileEtag
import umbra.client.firstCoinChangeBytes
import umbra.client.firstCoinChangesOf
import umbra.client.firstCoinMapEntryBytes
import umbra.client.firstCoinMatches
import umbra.client.firstCoinRecordBytes
import umbra.client.firstCoinRecordParts
import umbra.client.groupSize
import umbra.client.groupsOf
import umbra.client.lowerBound
import umbra.client.masksToDownload
import umbra.client.merklePath
import umbra.client.nodeBytes
import umbra.client.parseManifest
import umbra.client.pathOf
import umbra.client.requestsPerTable
import umbra.client.spendChunkEnd
import umbra.client.spendChunkEntries
import umbra.client.spendIndexEntryBytes
import umbra.client.spendIndexStarts
import umbra.client.spendPrefixBytes
import umbra.client.upperBound
import umbra.client.withSpentTime
import umbra.client.writeManifest

/** A Dust coin of the wallet, as the ledger's `QualifiedDustOutput` without its owner (the wallet's key). */
@Serializable
data class DustCoin(
    /** Its value when it was made, in specks, decimal. */
    val initialValue: String,
    /** Its nonce, a field element, 32 bytes little-endian. */
    val nonce: ByteArray,
    /** Its place in its chain: 0 for a first coin. */
    val seq: UInt,
    /** When it was made, in seconds since 1970 (the web wallet keeps milliseconds, always whole seconds). */
    val ctime: ULong,
    /** The Night output's initial nonce, hex. */
    val backingNight: String,
    /** Its position in the Dust commitment tree. */
    val mtIndex: Long,
) {
    override fun equals(other: Any?): Boolean = other is DustCoin && initialValue == other.initialValue &&
        nonce.contentEquals(other.nonce) && seq == other.seq && ctime == other.ctime && backingNight == other.backingNight &&
        mtIndex == other.mtIndex

    override fun hashCode(): Int = listOf(initialValue, nonce.contentHashCode(), seq, ctime, backingNight, mtIndex).hashCode()
}

/** Where a chain stands after a sync's check. */
@Serializable
enum class DustChainStatus(val rawValue: String) {
    /** Every coin after its last was read and failed, or there was none. */
    @SerialName("checked")
    checked("checked"),

    /** A coin after its last did not fit the sync's call. */
    @SerialName("waiting")
    waiting("waiting"),

    /** A coin after its last lies past the tree's size at the height. */
    @SerialName("not-checkable")
    notCheckable("not-checkable"),
}

/** A chain of the wallet: a first coin and the coins its spends made. Swift's `var`s: change one with `copy(…)`. */
@Serializable
data class DustChain(
    /** The first coin's map index, which is its generation index. */
    val index: Long,
    /** The first-coin record, 64 bytes, its spent time kept current from the change log. */
    val record: ByteArray,
    val first: DustCoin,
    /** The coin the chain ends at: the last one that passed the check. */
    val last: DustCoin,
    /** Spends walked from the first coin to `last`. */
    val steps: Int,
    val status: DustChainStatus,
    /** The height whose `paths` root the last coin's commitment path led to. */
    val commitmentPathHeight: Long? = null,
    /** The height whose `generation-paths` root the generation record's path led to. */
    val generationPathHeight: Long? = null,
    /** The last coin's 32 siblings at `commitmentPathHeight`: what a fee paid with it takes. */
    val commitmentPath: List<ByteArray>? = null,
    /** The Night record's 32 siblings at `generationPathHeight`. */
    val generationPath: List<ByteArray>? = null,
    /** The hash of a transaction this wallet sent whose fee `last` paid, until a sync walks past it. */
    val sentIn: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is DustChain && index == other.index &&
        record.contentEquals(other.record) && first == other.first && last == other.last && steps == other.steps &&
        status == other.status && commitmentPathHeight == other.commitmentPathHeight &&
        generationPathHeight == other.generationPathHeight && sameByteLists(commitmentPath, other.commitmentPath) &&
        sameByteLists(generationPath, other.generationPath) && sentIn == other.sentIn

    override fun hashCode(): Int = listOf(
        index, record.contentHashCode(), first, last, steps, status, commitmentPathHeight, generationPathHeight,
        byteListsHash(commitmentPath), byteListsHash(generationPath), sentIn,
    ).hashCode()
}

/**
 * A change-log entry of one of the wallet's Night records: the record takes the Night's spent time, and the chain's
 * generation path is dropped. The path was read for the record before; its leaf is another now, so the path no longer
 * leads to the generation tree's root, and the chain counts as not synced until a sync reads its path again (Decision 8
 * of spec 00105). Both the sync's scan and the topic's messages apply the change log through this.
 */
internal fun changeRecord(chain: DustChain, spentTime: ULong?): DustChain = changeRecord(chain, to = withSpentTime(chain.record, spentTime = spentTime))

/** `changeRecord` with the changed record already made (`withSpentTime`). */
internal fun changeRecord(chain: DustChain, to: ByteArray): DustChain = chain.copy(record = to, generationPath = null, generationPathHeight = null)

/**
 * Why a chain the wallet would pay a fee with is not synced at the height of its last Dust sync, or null when it is: its
 * last coin checked (no later coin waiting for its path), the last coin's commitment path and the Night record's
 * generation path both read at that height. A spend syncs such a chain before its draft (Decision 8 of spec 00105).
 */
fun chainNotSynced(chain: DustChain, height: Long): String? {
    if (chain.status == DustChainStatus.waiting) return "a later coin of the chain waits for its path"
    if (chain.status == DustChainStatus.notCheckable) return "a later coin of the chain lies past the tree the sync read"
    if (chain.commitmentPath == null || chain.commitmentPathHeight != height) return "its last coin has no path at the sync's height"
    if (chain.generationPath == null || chain.generationPathHeight != height) return "its Night record has no generation path at the sync's height"
    return null
}

/** The calls a group table (`paths`, `generation-paths`) takes at a sync: one, or in a spend's sync as many as its groups take. */
private fun callsOf(how: UpdateHow): Long = if (how.allPaths) Long.MAX_VALUE else 1

/** A map index that matched the wallet's key and is not settled yet. */
@Serializable
data class DustCandidate(
    val index: Long,
    /** Syncs whose read did not settle it. */
    val tries: Int,
    /** The height it was found at, as `ShieldedCandidate.foundHeight`. */
    val foundHeight: Long? = null,
)

/** The first entry held of `spends` (a multiple of 4,096) and of `first-coins` (Swift's named tuple). */
data class DustStart(val spends: Long, val firstCoins: Long)

/** What the Dust half holds besides its files. Swift's `var`s: change one with `copy(…)`. */
data class DustState(
    val genesis: String = "",
    val eraFirstHeight: Long = -1,
    /** The manifest of the last private read, whose masks the wallet holds: the wallet's copy. */
    val manifest: Manifest? = null,
    /** The height every file is at: the target height of the last update, or of the last topic message applied. */
    val filesHeight: Long? = null,
    /**
     * The height the files were last read as of, every one of them, the group roots and the spend file's bytes included
     * (a topic message does not carry them). In memory only.
     */
    val readAt: Long? = null,
    /**
     * The date map a first sync read before it knew its chain, kept to be checked against its answer's `ETag` once the
     * manifest of T gave the genesis and era. In memory only.
     */
    val uncheckedDateMap: FileTail? = null,
    /** The first entry held of `spends` (a multiple of 4,096) and of `first-coins`. */
    val start: DustStart = DustStart(0, 0),
    /** Entries of the map scanned, from the file's start. */
    val scanned: Long = 0,
    /** Entries of the change log applied; null until the first read of the wallet's records. */
    val changesHeld: Long? = null,
    val candidates: List<DustCandidate> = emptyList(),
    val chains: List<DustChain> = emptyList(),
)

/** The Dust half's state in the wallet's state file. */
@Serializable
data class DustStored(
    val format: Int? = null,
    val genesis: String,
    val eraFirstHeight: Long,
    /** The manifest copy's canonical text. */
    val manifest: String? = null,
    val start: List<Long>,
    val scanned: Long,
    val changesHeld: Long? = null,
    val candidates: List<DustCandidate>,
    val chains: List<DustChain>,
    /** The byte of `file/spends` its stored bytes begin at: the start of the chunk holding entry `start[0]`. */
    val spendsFileStart: Long? = null,
    /** The height the files are at. */
    val filesHeight: Long? = null,
) {
    companion object {
        /**
         * The layout of what the Dust half stores: 2 keeps `file/spends` as its bytes. A store without it (an earlier
         * build's, which kept the spend entries decoded) is dropped when the wallet is opened, and the Dust half read again.
         */
        const val currentFormat = 2
    }
}

/**
 * The spend file's entries held, one column a value, from entry `first`: decoded from the file's bytes the wallet
 * keeps (`DustWallet.spendsFile`), at each start and after each read of the file, then the entries the topic's
 * messages bring, in memory only. Never stored.
 *
 * The Swift's is a struct, copied on assignment; this one is changed in place by its `append`s and `keep`, and `copy()`
 * gives an independent one. The columns are primitive arrays, read through `prefixes`, `declaredTimes`, `positions` and
 * `fees` (copies) or one entry at a time.
 */
class SpendColumns(first: Long = 0) {
    var first: Long = first

    /** Each entry's 4-byte prefix as a little-endian word (`UInt` bits). */
    private var words = IntArray(0)

    /** Seconds since 1970. */
    private var times = LongArray(0)
    private var places = LongArray(0)

    /** Specks. */
    private var feeColumn = ArrayList<Unsigned128>()

    var count: Int = 0
        private set

    val prefixes: List<UInt> get() = List(count) { words[it].toUInt() }
    val declaredTimes: List<Long> get() = List(count) { times[it] }
    val positions: List<Long> get() = List(count) { places[it] }
    val fees: List<Unsigned128> get() = feeColumn.toList()

    fun declaredTime(at: Int): Long = times[at]
    fun position(at: Int): Long = places[at]
    fun fee(at: Int): Unsigned128 = feeColumn[at]

    /** The bytes the web wallet counts as held: 4 for a prefix, 8 for a time, 8 for a position and 16 for a fee. */
    val heldBytes: Long get() = count.toLong() * (4 + 8 + 8 + 16)

    /** An independent copy (the Swift struct's assignment). */
    fun copy(): SpendColumns {
        val out = SpendColumns(first)
        out.words = words.copyOf(count)
        out.times = times.copyOf(count)
        out.places = places.copyOf(count)
        out.feeColumn = ArrayList(feeColumn)
        out.count = count
        return out
    }

    private fun reserve(n: Int) {
        if (n <= words.size) return
        val size = maxOf(n, words.size * 2, 16)
        words = words.copyOf(size)
        times = times.copyOf(size)
        places = places.copyOf(size)
    }

    /** The entries of decoded chunks appended at the end, the first chunk's first entry being the next one. */
    fun append(chunks: List<SpendChunk>) {
        for (chunk in chunks) {
            if (chunk.first != first + count) throw WalletError("a spend chunk begins at entry ${chunk.first}, not ${first + count}")
            val n = chunk.count.toInt()
            val p = chunk.prefixes
            val prefixWords = List(n) { i ->
                val at = i * spendPrefixBytes
                ((p[at].toInt() and 0xff) or ((p[at + 1].toInt() and 0xff) shl 8) or ((p[at + 2].toInt() and 0xff) shl 16) or
                    ((p[at + 3].toInt() and 0xff) shl 24)).toUInt()
            }
            append(prefixes = prefixWords, declaredTimes = chunk.declaredTimes, positions = chunk.positions, fees = chunk.fees)
        }
    }

    /** Keeps the first `n` entries. */
    fun keep(n: Long) {
        if (n >= count) return
        val k = n.toInt()
        count = k
        feeColumn = ArrayList(feeColumn.subList(0, k))
    }

    /** Entries appended at the end. */
    fun append(prefixes: List<UInt>, declaredTimes: List<Long>, positions: List<Long>, fees: List<Unsigned128>) {
        val n = prefixes.size
        require(declaredTimes.size == n && positions.size == n && fees.size == n) { "columns of one length" }
        reserve(count + n)
        for (i in 0 until n) {
            words[count + i] = prefixes[i].toInt()
            times[count + i] = declaredTimes[i]
            places[count + i] = positions[i]
        }
        feeColumn.addAll(fees)
        count += n
    }

    /** The first entry held whose position is above `position`: positions rise from entry to entry. */
    fun firstAbove(position: Long): Int {
        var low = 0
        var high = count
        while (low < high) {
            val mid = (low + high) / 2
            if (places[mid] > position) high = mid else low = mid + 1
        }
        return low
    }

    /** The first entry at or after `from` whose prefix is `word`, or null. */
    fun index(of: UInt, from: Int): Int? {
        val end = count
        if (from >= end) return null
        val w = of.toInt()
        var i = maxOf(0, from)
        while (i < end) {
            if (words[i] == w) return i
            i += 1
        }
        return null
    }

    override fun equals(other: Any?): Boolean = other is SpendColumns && first == other.first && count == other.count &&
        (0 until count).all { words[it] == other.words[it] && times[it] == other.times[it] && places[it] == other.places[it] } &&
        feeColumn == other.feeColumn

    override fun hashCode(): Int = listOf(first, prefixes, declaredTimes, positions, fees).hashCode()

    override fun toString(): String = "SpendColumns(first=$first, count=$count)"
}

/** What a sync did, for the report. */
@Serializable
data class DustSummary(
    val height: Long,
    val blockTime: String,
    val eraFirstHeight: Long,
    val firstCoins: Long,
    val spends: Long,
    val leaves: Long,
    val newCandidates: Long,
    val newChains: Long,
    val moved: Long,
    val pending: Long,
    val first: Boolean,
) {
    /**
     * The same summary with the candidates found over a whole sync or update, its passes added, and the chains an
     * `earlier` private read of the run added and moved (spec 00105, B3).
     */
    internal fun over(candidates: Long, earlier: DustSummary? = null): DustSummary = copy(
        newCandidates = candidates, newChains = newChains + (earlier?.newChains ?: 0L), moved = moved + (earlier?.moved ?: 0L),
        first = earlier?.first ?: first,
    )
}

/** The wallet's Dust half: what it holds, kept in storage between sessions. */
class DustWallet internal constructor(
    val storage: Storage,
    /** `<wallet prefix>/dust`. */
    val prefix: String,
    internal val stateFile: WalletStateFile,
) {
    var state = DustState()

    /** `file/first-coins` from entry `start.firstCoins`. Never changed in place: a new array takes its place. */
    var map: ByteArray = ByteArray(0)

    /** `file/spends` as read from the server, from the start of the chunk holding entry `start.spends`: what is stored. */
    var spendsFile: ByteArray = ByteArray(0)
        internal set

    /** The byte of `file/spends` that `spendsFile` begins at (0 for a wallet that reads the file from its first entry). */
    var spendsFileStart: Long = 0
        internal set

    /** The entries `spendsFile` holds. */
    var spendsFileEntries: Long = 0
        internal set

    /** Changed at each change of `spendsFile`, so a save writes it only then. */
    private var spendsFileVersion = 0L

    /**
     * The entries held, decoded from `spendsFile` at each start and after each read of the file, then the entries the
     * topic's messages brought (in memory only). Changed in place; a snapshot holds its own copy.
     */
    var spends = SpendColumns()

    /** `file/paths`: the Dust commitment tree's full groups' roots. */
    var roots: ByteArray = ByteArray(0)

    /** `file/generation-paths`: the generation tree's full groups' roots, as at the copy's height. */
    var generationRoots: ByteArray = ByteArray(0)
    var masks: MaskStore = emptyMap()

    /**
     * The running content hashes of the files held from byte 0: the first-coins map (when not held from a date's
     * pointer), the group roots of the commitment tree, and the spend file's full chunks (its bytes up to the chunk a
     * read begins at, which never change after).
     */
    internal var mapHash = RunningHash()
    internal var rootsHash = RunningHash()
    internal var spendsHash = RunningHash()

    /**
     * The height since which a chain waits for a sync's check (it moved in spend entries the last sync did not walk, or
     * its last check left a coin unread): something to read privately, as a candidate. In memory only; a sync that
     * passed clears it, and the next update finds a chain still to check again.
     */
    var toCheckSince: Long? = null
        internal set
    private var memoHeld: UpperMemo? = null

    /** What each file held when last written, so a save writes only what changed. */
    private var written: Map<String, String> = emptyMap()

    val mapHeld: Long get() = state.start.firstCoins + map.size / firstCoinMapEntryBytes

    /** Full groups' roots held of the commitment tree. */
    val rootsHeld: Long get() = (roots.size / nodeBytes).toLong()

    /** Entries held in memory: of the file read, and of the topic's messages since. */
    val spendsHeld: Long get() = spends.first + spends.count

    /** Entries of the file's bytes held: where the next read of the file goes on from. */
    val spendsFileHeld: Long get() = state.start.spends + spendsFileEntries

    /** The height every file is at (`DustState.filesHeight`). */
    val filesHeight: Long? get() = state.filesHeight

    /**
     * Puts the bytes of `file/spends` read from the start of chunk `k` (`from`, a byte of the file) in place of what the
     * copy holds from there, and the entries they hold in place of those in memory from chunk `k`'s first entry. The
     * chunks are decoded first: bytes that are not whole chunks from `k` change nothing.
     */
    internal fun replaceSpends(fromChunk: Long, at: Long, bytes: ByteArray) {
        val k = fromChunk
        val chunks = decodeSpendChunks(bytes, chunk = k)
        val firstEntry = k * spendChunkEntries
        val local = at - spendsFileStart
        if (!(firstEntry >= state.start.spends && local >= 0 && local <= spendsFile.size)) {
            throw WalletError("file/spends from chunk $k at byte $at is not within the wallet's copy")
        }
        val entries = firstEntry - state.start.spends + chunks.sumOf { it.count }
        if (entries < spendsFileEntries) {
            throw WalletError("file/spends holds ${state.start.spends + entries} entries, fewer than the $spendsFileHeld of the wallet's copy")
        }
        val columns = spends.copy()
        columns.keep(firstEntry - columns.first)
        columns.append(chunks = chunks)
        spendsFile = spendsFile.copyOfRange(0, local.toInt()) + bytes
        spendsFileEntries = entries
        spendsFileVersion += 1
        spends = columns
    }

    val tree: TreeId get() = TreeId.dustCommitments(genesis = state.genesis, eraFirstHeight = state.eraFirstHeight)

    /** The `etag` context of one of `mod-dust`'s files: the wallet's genesis and ledger era. */
    internal fun context(name: String): FileEtagContext =
        FileEtagContext(genesis = state.genesis, era = state.eraFirstHeight, module = SyncModule.dust.rawValue, name = name)

    val generationTree: TreeId get() = TreeId.dustGenerations(genesis = state.genesis, eraFirstHeight = state.eraFirstHeight)

    internal fun memo(): UpperMemo {
        val held = memoHeld
        if (held != null && held.tree == tree.name) return held
        val m = UpperMemo(tree = tree)
        memoHeld = m
        return m
    }

    /** What it held, to go back to after a sync that failed. */
    internal class Snapshot(
        val state: DustState,
        val map: ByteArray,
        val roots: ByteArray,
        val generationRoots: ByteArray,
        val spendsFile: ByteArray,
        val spendsFileStart: Long,
        val spendsFileEntries: Long,
        val spendsFileVersion: Long,
        val spends: SpendColumns,
        val masks: MaskStore,
        val hashes: List<RunningHash>,
        val memo: UpperMemo?,
        val written: Map<String, String>,
        /** Kept with the rest: a pass that fails goes back to the height a chain waits from (spec 00105, B6). */
        val toCheckSince: Long?,
    )

    internal fun snapshot(): Snapshot = Snapshot(
        state = state, map = map, roots = roots, generationRoots = generationRoots, spendsFile = spendsFile, spendsFileStart = spendsFileStart,
        spendsFileEntries = spendsFileEntries, spendsFileVersion = spendsFileVersion, spends = spends.copy(), masks = masks,
        hashes = listOf(mapHash.copy(), rootsHash.copy(), spendsHash.copy()), memo = memoHeld, written = written, toCheckSince = toCheckSince,
    )

    internal fun restore(s: Snapshot) {
        state = s.state
        map = s.map
        roots = s.roots
        generationRoots = s.generationRoots
        spendsFile = s.spendsFile
        spendsFileStart = s.spendsFileStart
        spendsFileEntries = s.spendsFileEntries
        spendsFileVersion = s.spendsFileVersion
        spends = s.spends.copy()
        masks = s.masks
        mapHash = s.hashes[0].copy()
        rootsHash = s.hashes[1].copy()
        spendsHash = s.hashes[2].copy()
        memoHeld = s.memo
        written = s.written
        toCheckSince = s.toCheckSince
    }

    /**
     * Reads what an earlier session stored, and decodes the spend file's chunks into memory. A store of an earlier
     * layout is dropped: the next sync reads the Dust half again.
     */
    internal fun load() {
        val stored = stateFile.record.dust ?: return
        if (stored.format != DustStored.currentFormat) {
            forget()
            return
        }
        state = state.copy(
            genesis = stored.genesis,
            eraFirstHeight = stored.eraFirstHeight,
            manifest = stored.manifest?.let { parseManifest(SyncModule.dust, it) },
            filesHeight = stored.filesHeight,
            start = DustStart(stored.start[0], stored.start[1]),
            scanned = stored.scanned,
            changesHeld = stored.changesHeld,
            candidates = stored.candidates,
            chains = stored.chains,
        )
        map = storage.read("$prefix/map") ?: ByteArray(0)
        spendsFile = storage.read("$prefix/spends-file") ?: ByteArray(0)
        spendsFileStart = stored.spendsFileStart ?: 0
        spends = spendColumns(file = spendsFile, first = state.start.spends)
        spendsFileEntries = spends.count.toLong()
        roots = storage.read("$prefix/roots") ?: ByteArray(0)
        generationRoots = storage.read("$prefix/generation-roots") ?: ByteArray(0)
        written = mapOf(
            "map" to signature(map), "spends-file" to spendsSignature, "roots" to signature(roots),
            "generation-roots" to Bytes.sha256Hex(generationRoots),
        )
        val loaded = HashMap<String, ByteArray>()
        for (key in storage.keys("$prefix/masks/")) {
            val name = key.substring("$prefix/masks/".length)
            val bytes = storage.read(key)
            if (bytes != null) loaded[name] = bytes
        }
        masks = loaded
    }

    private fun signature(bytes: ByteArray): String = bytes.size.toString()
    private val spendsSignature: String get() = "$spendsFileVersion"

    /**
     * Writes the files that changed, every block of masks, then the state. The appended files are compared by length;
     * the generation roots, which change in place, by their digest.
     */
    internal fun save() {
        writeFiles(withGenerationRoots = true)
        val held = masks.keys.map { "$prefix/masks/$it" }.toSet()
        for (key in storage.keys("$prefix/masks/")) if (!held.contains(key)) storage.delete(key)
        for ((name, bytes) in masks) storage.write("$prefix/masks/$name", bytes)
        writeState()
    }

    /**
     * Between private reads: writes the files the topic's messages or the tail reads grew (the spend file changes only by
     * a read of it: the entries a message brings stay in memory), then the state (the height the files are at, the
     * entries scanned, the candidates, the change log's count and the Night records it changed go with them). Nothing
     * before the wallet knows its chain.
     */
    internal fun saveFiles() {
        if (state.genesis.isEmpty()) return
        writeFiles(withGenerationRoots = false)
        writeState()
    }

    /**
     * A file read whole again in place of the copy: the next save writes it, though its length may be the copy's (spec
     * 00105, B7).
     */
    internal fun replaced(name: String) {
        written = written - name
    }

    private fun writeFiles(withGenerationRoots: Boolean) {
        val files = ArrayList<Triple<String, String, () -> ByteArray>>()
        files.add(Triple("map", signature(map)) { map })
        files.add(Triple("spends-file", spendsSignature) { spendsFile })
        files.add(Triple("roots", signature(roots)) { roots })
        if (withGenerationRoots) files.add(Triple("generation-roots", Bytes.sha256Hex(generationRoots)) { generationRoots })
        for ((name, sign, bytes) in files) {
            if (written[name] == sign) continue
            storage.write("$prefix/$name", bytes())
            written = written + (name to sign)
        }
    }

    private fun writeState() {
        val stored = DustStored(
            format = DustStored.currentFormat, genesis = state.genesis, eraFirstHeight = state.eraFirstHeight,
            manifest = state.manifest?.let { writeManifest(it) }, start = listOf(state.start.spends, state.start.firstCoins),
            scanned = state.scanned, changesHeld = state.changesHeld, candidates = state.candidates, chains = state.chains,
            spendsFileStart = spendsFileStart, filesHeight = state.filesHeight,
        )
        stateFile.update { it.copy(dust = stored) }
    }

    /**
     * Whether a chain waits for a sync's check: its last check left a coin unread (`waiting`, `not-checkable`), or the
     * nullifier of its last coin is the 4 bytes of a spend entry the last sync's walk did not take (it moved, or a chance
     * match: either way a sync's walk and call settle it). No request.
     */
    internal fun chainsToCheck(keys: WalletKeys): Boolean {
        if (state.chains.any { it.status != DustChainStatus.checked }) return true
        val m = state.manifest ?: return false
        val walked = m.names["spends"]?.entries ?: return false
        val owner = keys.dustPublicKey() ?: return false
        if (state.chains.isEmpty()) return false
        val parameters = dustParameters(m)
        val from = walked - spends.first
        for (chain in state.chains) {
            val derive = LedgerDerivation(owner = owner, keys = keys, generation = generationInfo(owner = owner, record = chain.record), parameters = parameters)
            val word = derive.nullifierWord(chain.last)
            val at = maxOf(from, spends.firstAbove(chain.last.mtIndex).toLong())
            if (at < Int.MAX_VALUE && spends.index(of = word, from = at.toInt()) != null) return true
        }
        return false
    }

    /** Drops everything held in memory: a new chain, or a new ledger era. The next save writes over what is stored. */
    internal fun reset() {
        toCheckSince = null
        state = DustState()
        map = ByteArray(0)
        spendsFile = ByteArray(0)
        spendsFileStart = 0
        spendsFileEntries = 0
        spendsFileVersion += 1
        spends = SpendColumns()
        roots = ByteArray(0)
        generationRoots = ByteArray(0)
        masks = emptyMap()
        mapHash = RunningHash()
        rootsHash = RunningHash()
        spendsHash = RunningHash()
        memoHeld = null
        written = emptyMap()
    }

    /** Drops everything held, in memory and in storage. */
    internal fun forget() {
        reset()
        for (key in storage.keys("$prefix/")) storage.delete(key)
        stateFile.update { it.copy(dust = null) }
    }

    /** Applies a read of the spend file: its bytes take the copy's place from the chunk it begins at. */
    internal fun apply(read: SpendsRead) {
        if (spendsFile.isEmpty() && spendsFileHeld == state.start.spends) spendsFileStart = read.at
        replaceSpends(fromChunk = read.chunk, at = read.at, bytes = read.bytes)
        spendsHash = read.hash.copy()
    }
}

/**
 * The entries of `file/spends`'s bytes as a wallet keeps them, from the start of the chunk holding entry `first` (a
 * multiple of 4,096), decoded into columns.
 */
fun spendColumns(file: ByteArray, first: Long): SpendColumns {
    val columns = SpendColumns(first = first)
    if (file.isEmpty()) return columns
    columns.append(chunks = decodeSpendChunks(file, chunk = first / spendChunkEntries))
    return columns
}

// The ledger's values of a chain.

/** The Dust parameters of a manifest, as the ledger takes them. */
fun dustParameters(manifest: Manifest): LedgerDustParameters {
    val p = manifest.parameters ?: throw WalletError("the mod-dust manifest has no Dust parameters")
    if (p.generationDecayRate > UInt.MAX_VALUE.toULong()) throw WalletError("the Dust generation decay rate ${p.generationDecayRate} is not a u32")
    return LedgerDustParameters(nightDustRatio = p.nightDustRatio, generationDecayRate = p.generationDecayRate.toUInt(), dustGracePeriodSeconds = p.dustGracePeriodSeconds)
}

/** A chain's generation record as the ledger takes it. */
fun generationInfo(owner: ByteArray, record: ByteArray): LedgerGenerationInfo {
    val parts = firstCoinRecordParts(record)
    return LedgerGenerationInfo(value = parts.nightValue.toString(), owner = owner.copyOf(), nonce = parts.initialNonce, dtime = parts.spentTime)
}

/** The ledger's output of a coin of the wallet. */
internal fun qualified(coin: DustCoin, owner: ByteArray): LedgerDustOutput =
    LedgerDustOutput(
        initialValue = coin.initialValue, owner = owner.copyOf(), nonce = coin.nonce.copyOf(), seq = coin.seq, ctime = coin.ctime,
        backingNight = Bytes.fromHex(coin.backingNight, length = 32), mtIndex = coin.mtIndex.toULong(),
    )

internal fun coinOf(q: LedgerDustOutput): DustCoin =
    DustCoin(initialValue = q.initialValue, nonce = q.nonce.copyOf(), seq = q.seq, ctime = q.ctime, backingNight = Bytes.hex(q.backingNight), mtIndex = q.mtIndex.toLong())

/** The first coin of a first-coin record for the wallet's key (`dust/first-coins.md`, "Settling a candidate"). */
fun firstCoinOf(owner: ByteArray, record: ByteArray): DustCoin {
    val parts = firstCoinRecordParts(record)
    return DustCoin(
        initialValue = parts.initialValue.description, nonce = RustDust.firstNonce(backingNight = parts.initialNonce, owner = owner),
        seq = 0u, ctime = parts.creationTime, backingNight = Bytes.hex(parts.initialNonce), mtIndex = parts.position.toLong(),
    )
}

/** What a chain's last coin is worth at `now` (seconds), in specks: the ledger's `updatedValue`. */
fun chainValue(owner: ByteArray, chain: DustChain, now: ULong, parameters: LedgerDustParameters): String =
    RustDust.updatedValue(
        ctime = chain.last.ctime, initialValue = chain.last.initialValue,
        generation = generationInfo(owner = owner, record = chain.record), now = now, parameters = parameters,
    )

// The walk.

/**
 * What the walk takes from the ledger for one chain: a coin's nullifier's first 4 bytes as a little-endian word, the
 * coin a spend of it makes, and its commitment. The sync's is the Rust library's; a test may give its own.
 */
internal interface DustDerivation {
    fun nullifierWord(coin: DustCoin): UInt
    fun successor(coin: DustCoin, declaredTime: Long, fee: Unsigned128, position: Long): DustCoin
    fun commitment(coin: DustCoin): ByteArray
}

/** The ledger's derivation for a chain of the wallet's: its key, the chain's generation record, the parameters. */
internal class LedgerDerivation(
    val owner: ByteArray,
    val keys: WalletKeys,
    val generation: LedgerGenerationInfo,
    val parameters: LedgerDustParameters,
) : DustDerivation {
    override fun nullifierWord(coin: DustCoin): UInt {
        val n = RustDust.nullifier(qualified(coin, owner = owner), keys)
        return ((n[0].toInt() and 0xff) or ((n[1].toInt() and 0xff) shl 8) or ((n[2].toInt() and 0xff) shl 16) or ((n[3].toInt() and 0xff) shl 24)).toUInt()
    }

    override fun successor(coin: DustCoin, declaredTime: Long, fee: Unsigned128, position: Long): DustCoin =
        coinOf(
            RustDust.successor(
                qualified(coin, owner = owner), now = declaredTime.toULong(), fee = fee.description, position = position.toULong(),
                generation = generation, keys = keys, parameters = parameters,
            ),
        )

    override fun commitment(coin: DustCoin): ByteArray = RustDust.commitment(qualified(coin, owner = owner))
}

/** A coin the walk reached: the commitment the wallet computes for it, and the coins derived from it. */
internal class Reached(
    val coin: DustCoin,
    val commitment: ByteArray,
    val next: List<Reached>,
    /** Spends from the walk's start coin. */
    val depth: Int,
) {
    /** Its group's record, when the sync's call read it. */
    var record: ByteArray? = null

    /** The coins from this one, breadth first: the order they are put in the sync's call. */
    val inOrder: List<Reached>
        get() {
            val queue = ArrayList<Reached>()
            queue.add(this)
            var at = 0
            while (at < queue.size) {
                val coin = queue[at]
                at += 1
                queue.addAll(coin.next)
            }
            return queue.toList()
        }
}

/** A walk deeper than any real chain of fees is a loop of chance matches: it stops there. */
internal const val walkDepthLimit = 100_000

/**
 * The walk of one chain from `start` through the spend entries held: every entry after a coin's position whose 4 bytes
 * are the coin's nullifier's opens a branch. No request is made. `searched` is told of each search: the coin, its word,
 * and the first entry looked at.
 */
internal fun walk(spends: SpendColumns, from: DustCoin, derive: DustDerivation, searched: ((DustCoin, UInt, Int) -> Unit)? = null): Reached {
    class Frame(val coin: DustCoin, val depth: Int, val word: UInt, var from: Int) {
        val next = ArrayList<Reached>()
    }
    fun frame(coin: DustCoin, depth: Int): Frame {
        val word = derive.nullifierWord(coin)
        val first = spends.firstAbove(coin.mtIndex)
        searched?.invoke(coin, word, first)
        return Frame(coin = coin, depth = depth, word = word, from = if (depth < walkDepthLimit) first else spends.count)
    }
    val stack = ArrayList<Frame>()
    stack.add(frame(from, 0))
    while (true) {
        val top = stack[stack.size - 1]
        val i = spends.index(of = top.word, from = top.from)
        if (i != null) {
            top.from = i + 1
            val successor = derive.successor(top.coin, declaredTime = spends.declaredTime(i), fee = spends.fee(i), position = spends.position(i))
            stack.add(frame(successor, top.depth + 1))
            continue
        }
        val done = stack.removeAt(stack.size - 1)
        val node = Reached(coin = done.coin, commitment = derive.commitment(done.coin), next = done.next.toList(), depth = done.depth)
        if (stack.isEmpty()) return node
        stack[stack.size - 1].next.add(node)
    }
}

/** Whether a coin passed the check: its group was read and its slot holds the commitment the wallet computed. */
internal fun passed(coin: Reached): Boolean {
    val record = coin.record ?: return false
    val slot = (coin.coin.mtIndex % groupSize).toInt()
    return record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes).contentEquals(coin.commitment)
}

/** Where a position's group lies in a group table: the group, and its record's table and row. */
internal data class GroupPlace(val group: Long, val table: Long, val row: Long)

/**
 * The coins of the walks the sync's one call to `paths` reads, in order (each walk breadth first), and their groups in
 * the order first met: every coin below the tree's size whose row fits the call (`room` rows a table).
 */
internal fun coinsForCall(roots: List<Reached>, leaves: Long, room: Long, place: (Long) -> GroupPlace): Pair<List<Reached>, List<Long>> {
    val taken = HashMap<Long, Set<Long>>()
    val coins = ArrayList<Reached>()
    val groups = ArrayList<Long>()
    val seen = HashSet<Long>()
    for (root in roots) {
        for (coin in root.inOrder) {
            if (coin.coin.mtIndex >= leaves) continue
            val p = place(coin.coin.mtIndex)
            val rows = taken[p.table] ?: emptySet()
            if (!rows.contains(p.row) && rows.size >= room) continue
            taken[p.table] = rows + p.row
            if (!seen.contains(p.group)) {
                seen.add(p.group)
                groups.add(p.group)
            }
            coins.add(coin)
        }
    }
    return Pair(coins.toList(), groups.toList())
}

/**
 * Where a chain whose start coin passed ends: the last coin reached through coins that passed, from which no single
 * coin passed (two coins derived from one coin both passing would be two spends of one coin: the chain stays where it
 * is); and its status.
 */
internal fun chainEnd(root: Reached, leaves: Long): Pair<Reached, DustChainStatus> {
    var at = root
    while (true) {
        val next = at.next.filter { passed(it) }
        if (next.map { it.coin.mtIndex }.toSet().size > 1) break
        val first = next.firstOrNull() ?: break
        at = first
    }
    val unread = at.next.filter { it.record == null }
    val status = if (unread.isEmpty()) DustChainStatus.checked else if (unread.any { it.coin.mtIndex >= leaves }) DustChainStatus.notCheckable else DustChainStatus.waiting
    return Pair(at, status)
}

/**
 * A chain's step to where its check ends (`at`, `status`, from `chainEnd`), given the path of `at`'s commitment at
 * `height`, null when it failed its check. The chain moves on only when that path leads to the root; else it stays where
 * it was and waits for the next sync (spec 00105, B2). The chain after the step, and whether it moved.
 */
internal fun stepChain(chain: DustChain, at: Reached, status: DustChainStatus, path: List<ByteArray>?, height: Long): Pair<DustChain, Boolean> {
    if (at.depth > 0 && path == null) return Pair(chain.copy(status = DustChainStatus.waiting), false)
    var next = chain
    if (at.depth > 0) {
        // The path held is the coin's before: a fee waits for this coin's own.
        next = next.copy(sentIn = null, commitmentPath = null, commitmentPathHeight = null)
    }
    next = next.copy(last = at.coin, steps = next.steps + at.depth, status = status)
    if (path != null) next = next.copy(commitmentPathHeight = height, commitmentPath = path)
    return Pair(next, at.depth > 0)
}

// The sync.

/**
 * The Dust half's part of an update at the target height T (`UpdateHow`), again from nothing after a new chain or
 * ledger era.
 */
suspend fun updateDust(ctx: SyncContext, wallet: DustWallet, how: UpdateHow): ModuleUpdate<DustSummary> {
    if (!ctx.keys.hasDust() || ctx.keys.dustPublicKey() == null) {
        throw WalletError("this wallet has no Dust key (it was opened from a Zswap seed)")
    }
    return withRestarts(target = how.target, reset = { wallet.reset() }, once = { dustOnce(ctx, wallet, how) }, log = ctx.log)
}

private fun plural(n: Long, word: String): String = "$n $word${if (n == 1L) "" else "s"}"

private fun plural(n: Int, word: String): String = plural(n.toLong(), word)

private suspend fun dustOnce(ctx: SyncContext, wallet: DustWallet, how: UpdateHow): ModuleUpdate<DustSummary> {
    val client = ctx.client
    val meter = ctx.meter
    val keys = ctx.keys
    val options = ctx.options
    val owner = keys.dustPublicKey()!!
    val target = how.target
    val copy = wallet.state.manifest
    val first = copy == null
    val before = Triple(wallet.mapHeld, wallet.spendsHeld, wallet.state.changesHeld ?: 0)
    var newCandidates = 0L
    val scannedBefore = wallet.state.scanned

    // (1) Every file's missing bytes as of T, at the same time (`spends` after its entry of `spends-chunks`), and (2) the
    // scan of the map's new entries and the change log's entries of the wallet's own Night records, on the device. A
    // module whose files are at T already (a topic message in step brought them) skips both.
    val readsFiles = how.tails || wallet.state.filesHeight != target
    if (readsFiles) {
        // A wallet with a start date, at its first sync: the date map, read whole as of T, gives where each file starts;
        // it is checked once the manifest of T gave the genesis and era. A server with no date map: from entry 0.
        val date = options.startDate
        if (first && wallet.state.genesis.isEmpty() && date != null && wallet.map.isEmpty() && wallet.spends.count == 0) {
            val dateMap = meter.phase("dust · date map") { note ->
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
                val (spends, firstCoins) = startPointer(map, date = date, stepBackDays = options.stepBackDays)
                // The spend file is read from the start of the chunk holding the pointer's entry.
                val chunkStart = spends / spendChunkEntries * spendChunkEntries
                wallet.state = wallet.state.copy(start = DustStart(chunkStart, firstCoins), scanned = firstCoins)
                wallet.spends.first = chunkStart
                note(
                    "as of height $target: ${map.pointers.size} days; start at spends $spends (chunk from $chunkStart), first coins $firstCoins; " +
                        "checked against the manifest of $target",
                )
                read
            }
            wallet.state = wallet.state.copy(uncheckedDateMap = dateMap)
        }
        val changes = dustFiles(ctx, wallet, target = target)
        wallet.state = wallet.state.copy(readAt = target)
        newCandidates = scanMap(ctx, wallet, owner = owner, foundAt = target)
        applyChanges(ctx, wallet, changes)
    }
    wallet.state = wallet.state.copy(filesHeight = target)
    val gained = wallet.mapHeld - before.first + maxOf(0L, wallet.spendsHeld - before.second) + (wallet.state.changesHeld ?: 0) - before.third
    val scanned = wallet.state.scanned - scannedBefore

    // No private read: no manifest, no masks, no call. A wallet with no genesis yet reads the manifest of T all the
    // same, unless a private read follows: its files' etags need the genesis and era.
    if (!how.privateRead && (wallet.state.genesis.isNotEmpty() || !how.readsChain)) {
        wallet.saveFiles()
        return ModuleUpdate(summary = null, gained = gained, scanned = scanned, found = newCandidates)
    }

    // A private read that fails goes back to the files at T, for the update to go on from there.
    val atT = wallet.snapshot()
    try {
        return dustPrivate(ctx, wallet, how, copy = copy, gained = gained, scanned = scanned, newCandidates = newCandidates)
    } catch (error: Throwable) {
        wallet.restore(atT)
        throw error
    }
}

/** A chain's or a candidate's walk (`dustPrivate`). */
private class Walked(
    /** Index in `state.chains`, or null for a candidate. */
    val chain: Int?,
    /** Index in `state.candidates`, or null for a chain. */
    val candidate: Int?,
    val record: ByteArray,
    val root: Reached,
)

/**
 * (3) The manifest of T, its genesis and ledger era checked (a new era drops everything held), each file's count its
 * count and each file held from byte 0 checked against its etag; (4) for a private read: `generation-paths` as of T,
 * the masks that changed, one padded call to `first-coins`, the walk (no request), one padded call to `paths` and one
 * to `generation-paths`, all at T. A module whose files a topic message brought to T reads first, as of T, the group
 * roots and the spend file's bytes, which a message does not carry (its spend entries are held in memory only).
 */
private suspend fun dustPrivate(
    ctx: SyncContext,
    wallet: DustWallet,
    how: UpdateHow,
    copy: Manifest?,
    gained: Long,
    scanned: Long,
    newCandidates: Long,
): ModuleUpdate<DustSummary> {
    val client = ctx.client
    val meter = ctx.meter
    val keys = ctx.keys
    val options = ctx.options
    val owner = keys.dustPublicKey()!!
    val target = how.target
    val first = copy == null
    val identity: suspend () -> Unit = { dustIdentity(client, wallet, height = target) }
    if (wallet.state.readAt != target) {
        meter.phase("dust · files") { note ->
            val before = Pair(wallet.spendsFileHeld, wallet.rootsHeld)
            val heldRoots = wallet.roots
            val heldRootsHash = wallet.rootsHash.copy()
            val rootsContext = wallet.context("paths")
            val (roots, spends) = coroutineScope {
                val rootsRead = async {
                    readTail(client, "paths", held = heldRoots, align = nodeBytes, context = rootsContext, hash = heldRootsHash, height = target, identity = identity)
                }
                val spendsRead = async { readSpends(client, wallet, height = target, identity = identity) }
                Pair(rootsRead.await(), spendsRead.await())
            }
            apply(roots, to = wallet.roots).let { (bytes, hash) -> wallet.roots = bytes; wallet.rootsHash = hash }
            if (roots.kind == TailRead.Kind.replace) wallet.replaced("roots")
            if (spends != null) wallet.apply(spends)
            wallet.state = wallet.state.copy(readAt = target)
            val spendsCheck = if (spends != null) Pair(spends.checked, spends.word) else Pair(false, "spends: nothing new")
            note(
                "as of height $target, what a topic message does not carry: spends ${before.first} → ${wallet.spendsFileHeld} (the file's bytes), " +
                    "group roots ${before.second} → ${wallet.rootsHeld}; ${checkWords(listOf(roots), more = listOf(spendsCheck))}",
            )
        }
    }
    val manifest = meter.phase("dust · manifest") { note ->
        val m = client.manifestAt(target, genesis = if (wallet.state.genesis.isEmpty()) null else wallet.state.genesis)
        checkGenesis(m, expected = options.expectedGenesis)
        val era = m.eraFirstHeight ?: throw WalletError("the mod-dust manifest names no ledger era")
        if (wallet.state.genesis.isNotEmpty()) {
            if (m.genesis != wallet.state.genesis) throw SyncRestart(why = SyncRestart.Why.genesis, message = "the server's genesis is not the copy's")
            if (era != wallet.state.eraFirstHeight) throw SyncRestart(why = SyncRestart.Why.era, message = "a new ledger era starts at $era")
        }
        servesDust(m)
        if (m.height != target) throw WalletError("the manifest of height $target is of height ${m.height}")
        wallet.state = wallet.state.copy(genesis = m.genesis, eraFirstHeight = era)
        note("height ${m.height}, era from $era; the files against its etags: ${checkDustFiles(wallet, m)}")
        m
    }
    if (!how.privateRead) {
        wallet.saveFiles()
        return ModuleUpdate(summary = null, gained = gained, scanned = scanned, found = newCandidates)
    }

    // The generation tree's roots as of T, read with the manifest's etag in If-Match: they change in place, and once T's
    // are gone the server refuses them (`410 file-changed`): the update takes a newer T.
    meter.phase("dust · generation roots") { note ->
        readGenerationRoots(client, wallet, copy, manifest, target = target)
        val generation = RunningHash()
        val checked = checkAgainstManifest("generation-paths", wallet.generationRoots, wallet.context("generation-paths"), generation, manifest)
        note("as of height $target: ${wallet.generationRoots.size / nodeBytes} roots; etag checked: $checked")
    }
    val parameters = dustParameters(manifest)

    meter.phase("dust · masks") { note ->
        val parts = masksToRead(copy, manifest, wallet)
        wallet.masks = downloadMasks(client, manifest, parts, into = wallet.masks)
        note("${plural(parts.size, "block")} at height ${manifest.height}")
    }

    // The candidates' first-coin records, in the call to `first-coins` at T (in a spend's sync, as many calls as they
    // take: a candidate is a chain that may pay).
    val candidateRecords = meter.phase("dust · read first coins") { note ->
        val read = readRecords(
            client, manifest, masks = wallet.masks, name = "first-coins", keys = wallet.state.candidates.map { it.index },
            recordBytes = firstCoinRecordBytes.toLong(),
            options = ReadOptions(padding = options.padding, maxCalls = if (how.allPaths) Long.MAX_VALUE else options.maxCalls),
        )
        // Records read by PIR at this height are current: the change log counts from this manifest on.
        if (wallet.state.changesHeld == null) wallet.state = wallet.state.copy(changesHeld = manifest.names["first-coins-changes"]!!.entries!!)
        note("${describeCalls(calls = read.calls, requests = read.requests)}, ${read.rows} of its rows the wallet's")
        read.records
    }

    // The walk: every chain from the coin its last sync ended at; every candidate from its first coin; through every
    // spend entry held, all of T's.
    val leaves = manifest.names["paths"]!!.leaves!!
    val walked = ArrayList<Walked>()
    meter.phase("dust · walk") { note ->
        for ((i, chain) in wallet.state.chains.withIndex()) {
            val derive = LedgerDerivation(owner = owner, keys = keys, generation = generationInfo(owner = owner, record = chain.record), parameters = parameters)
            walked.add(Walked(chain = i, candidate = null, record = chain.record, root = walk(wallet.spends, from = chain.last, derive = derive)))
        }
        val candidates = wallet.state.candidates.toMutableList()
        for ((i, candidate) in wallet.state.candidates.withIndex()) {
            val record = candidateRecords[candidate.index] ?: continue
            val start: DustCoin
            val derive: LedgerDerivation
            try {
                start = firstCoinOf(owner = owner, record = record)
                derive = LedgerDerivation(owner = owner, keys = keys, generation = generationInfo(owner = owner, record = record), parameters = parameters)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                // Cells that are no record: read again inside the next syncs' calls.
                candidates[i] = candidates[i].copy(tries = candidates[i].tries + 1)
                continue
            }
            walked.add(Walked(chain = null, candidate = i, record = record, root = walk(wallet.spends, from = start, derive = derive)))
        }
        wallet.state = wallet.state.copy(candidates = candidates.toList())
        val reached = walked.sumOf { it.root.inOrder.size }
        note("${plural(walked.size, "chain")} through ${wallet.spends.count} spend entries: ${plural(reached, "coin")} reached, no request")
    }
    // One padded call to `paths` settles every coin the walk reached.
    val hash = RustTreeHash()
    var moved = 0L
    var newChains = 0L
    meter.phase("dust · check chains") { note ->
        val pathsEntry = manifest.names["paths"]!!
        // In a spend's sync (`allPaths`), every coin reached, in as many calls as their groups take.
        val room = if (how.allPaths) Long.MAX_VALUE else manifest.profile.requestsPerTable(tables = pathsEntry.tables!!)
        // Chains that waited at the last sync are taken first.
        fun waited(w: Walked): Boolean = w.chain?.let { wallet.state.chains[it].status == DustChainStatus.waiting } ?: false
        val waiting = walked.filter { waited(it) }
        val others = walked.filter { !waited(it) }
        val (inCall, groups) = coinsForCall((waiting + others).map { it.root }, leaves = leaves, room = room) { position ->
            val p = manifest.pathOf("paths", position = position)
            GroupPlace(group = p.group, table = p.place.table, row = p.place.row)
        }
        // One call a sync, whatever the chains did: what does not fit waits for the next sync (but in a spend's sync).
        val read = readRecords(
            client, manifest, masks = wallet.masks, name = "paths", keys = groups, recordBytes = (groupSize * nodeBytes).toLong(),
            options = ReadOptions(padding = options.padding, maxCalls = callsOf(how)),
        )
        for (coin in inCall) {
            val record = read.records[coin.coin.mtIndex / groupSize]
            if (record != null) coin.record = record
        }
        val roots = GroupRoots(size = leaves, closedRoots = wallet.roots, openRoot = Bytes.fromHex(pathsEntry.openRoot!!, length = 32))
        val expectedRoot = Bytes.fromHex(pathsEntry.root!!, length = 32)
        val memo = wallet.memo()
        var failedPaths = 0
        val chains = wallet.state.chains.toMutableList()
        val candidates = wallet.state.candidates.toMutableList()
        for (w in walked) {
            val root = w.root
            if (!passed(root)) {
                if (w.candidate != null && root.record != null) candidates[w.candidate] = candidates[w.candidate].copy(tries = candidates[w.candidate].tries + 1)
                // A chain whose own last coin was not read, or failed, stays where it was until the next sync.
                if (w.chain != null && root.record == null) chains[w.chain] = chains[w.chain].copy(status = DustChainStatus.waiting)
                continue
            }
            val (at, status) = chainEnd(root, leaves = leaves)
            // The path of the chain's last coin, which a fee takes: it must lead to the manifest's root.
            var pathHeight: Long? = null
            var siblings: List<ByteArray>? = null
            try {
                siblings = merklePath(
                    hash, roots = roots, position = at.coin.mtIndex, record = at.record!!,
                    options = PathOptions(expectedRoot = expectedRoot, memo = memo, tree = wallet.tree),
                ).siblings.map { it.copyOf() }
                pathHeight = manifest.height
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failedPaths += 1
                ctx.log("dust commitment path of position ${at.coin.mtIndex}: ${errorMessage(error)}")
            }
            if (w.chain != null) {
                val (chain, didMove) = stepChain(chains[w.chain], at = at, status = status, path = siblings, height = manifest.height)
                chains[w.chain] = chain
                if (didMove) moved += 1
            } else if (pathHeight != null && w.candidate != null) {
                // A candidate is the wallet's once its first coin's commitment is the tree's, on a path to the manifest's root.
                chains.add(
                    DustChain(
                        index = candidates[w.candidate].index, record = w.record, first = root.coin, last = at.coin,
                        steps = at.depth, status = status, commitmentPathHeight = pathHeight, generationPathHeight = null,
                        commitmentPath = siblings, generationPath = null, sentIn = null,
                    ),
                )
                newChains += 1
            } else if (w.candidate != null) {
                candidates[w.candidate] = candidates[w.candidate].copy(tries = candidates[w.candidate].tries + 1)
            }
        }
        val settled = chains.map { it.index }.toSet()
        wallet.state = wallet.state.copy(
            candidates = candidates.filter { !settled.contains(it.index) && it.tries < 3 },
            chains = chains.sortedBy { it.index },
        )
        note(
            "${describeCalls(calls = read.calls, requests = read.requests)} reading ${plural(groups.size, "group")} for ${plural(inCall.size, "coin")}: " +
                "$newChains new chain${if (newChains == 1L) "" else "s"}, $moved moved" + (if (failedPaths > 0) "; ${plural(failedPaths, "path")} failed their check" else ""),
        )
    }

    // One padded call to `generation-paths`: the groups of the chains' generation records (in a spend's sync, as many
    // calls as they take).
    meter.phase("dust · generation paths") { note ->
        val entry = manifest.names["generation-paths"]!!
        val size = manifest.names["first-coins"]!!.entries!!
        val room = if (how.allPaths) Long.MAX_VALUE else manifest.profile.requestsPerTable(tables = entry.tables!!)
        val taken = HashMap<Long, Set<Long>>()
        val groups = ArrayList<Long>()
        for (chain in wallet.state.chains) {
            if (chain.index >= size) continue
            val place = manifest.pathOf("generation-paths", position = chain.index)
            val rows = taken[place.place.table] ?: emptySet()
            if (!rows.contains(place.place.row) && rows.size >= room) continue
            taken[place.place.table] = rows + place.place.row
            if (!groups.contains(place.group)) groups.add(place.group)
        }
        val read = readRecords(
            client, manifest, masks = wallet.masks, name = "generation-paths", keys = groups.toList(), recordBytes = (groupSize * nodeBytes).toLong(),
            options = ReadOptions(padding = options.padding, maxCalls = callsOf(how)),
        )
        val roots = GroupRoots(size = size, closedRoots = wallet.generationRoots, openRoot = Bytes.fromHex(entry.openRoot!!, length = 32))
        val expectedRoot = Bytes.fromHex(entry.root!!, length = 32)
        var checked = 0
        var failed = 0
        val chains = wallet.state.chains.toMutableList()
        for (i in chains.indices) {
            val chain = chains[i]
            val record = read.records[chain.index / groupSize] ?: continue
            try {
                val leaf = RustDust.generationValue(generationInfo(owner = owner, record = chain.record))
                val slot = (chain.index % groupSize).toInt()
                if (!record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes).contentEquals(leaf)) {
                    throw WalletError("the group's slot does not hold the leaf of the wallet's Night record")
                }
                val path = merklePath(hash, roots = roots, position = chain.index, record = record, options = PathOptions(expectedRoot = expectedRoot, tree = wallet.generationTree))
                chains[i] = chain.copy(generationPath = path.siblings.map { it.copyOf() }, generationPathHeight = manifest.height)
                checked += 1
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                failed += 1
                ctx.log("dust generation path of index ${chain.index}: ${errorMessage(error)}")
            }
        }
        wallet.state = wallet.state.copy(chains = chains.toList())
        note(
            "${describeCalls(calls = read.calls, requests = read.requests)} reading ${plural(groups.size, "group")}: ${plural(checked, "path")} lead to the root of height " +
                "${manifest.height}" + (if (failed > 0) "; $failed failed their check" else ""),
        )
    }

    wallet.state = wallet.state.copy(manifest = manifest)
    wallet.toCheckSince = null
    meter.phase("dust · save") { wallet.save() }
    return ModuleUpdate(
        summary = DustSummary(
            height = manifest.height, blockTime = manifest.blockTime, eraFirstHeight = wallet.state.eraFirstHeight,
            firstCoins = manifest.names["first-coins"]!!.entries!!, spends = manifest.names["spends"]!!.entries!!, leaves = leaves,
            newCandidates = newCandidates, newChains = newChains, moved = moved, pending = wallet.state.candidates.size.toLong(), first = first,
        ),
        gained = gained, scanned = scanned, found = newCandidates,
    )
}

/**
 * The files as of T against the manifest of T: each count exactly the manifest's (the files are at its height: the
 * map, the spend file's bytes and the entries in memory, the commitment tree's full groups, the change log applied),
 * and each file held from byte 0 hashed to its etag (a first sync's, read before the genesis and era were known, and
 * the map's bytes topic messages appended, checked here first), the date map of a first sync against its own answer's.
 * Returns the names checked; throws `ManifestMismatch` for a file that differs.
 */
internal fun checkDustFiles(wallet: DustWallet, m: Manifest): String {
    val fc = m.names["first-coins"]!!.entries!!
    val spends = m.names["spends"]!!.entries!!
    val full = m.groupsOf("paths").fullGroups
    val changes = m.names["first-coins-changes"]!!.entries!!
    if (wallet.mapHeld != fc || wallet.spendsFileHeld != spends || wallet.spendsHeld != spends || wallet.rootsHeld != full ||
        wallet.state.changesHeld?.let { it != changes } == true
    ) {
        throw ManifestMismatch(
            "the Dust files held as of height ${m.height} (first coins ${wallet.mapHeld}, spends ${wallet.spendsFileHeld} in the file " +
                "and ${wallet.spendsHeld} in memory, group roots ${wallet.rootsHeld}, change log ${wallet.state.changesHeld?.toString() ?: "not read"}) " +
                "are not its manifest's counts ($fc, $spends, $full, $changes)",
        )
    }
    val checked = ArrayList<String>()
    try {
        if (wallet.state.start.firstCoins == 0L) checked.add(checkAgainstManifest("first-coins", wallet.map, wallet.context("first-coins"), wallet.mapHash, m))
        checked.add(checkAgainstManifest("paths", wallet.roots, wallet.context("paths"), wallet.rootsHash, m))
        if (wallet.state.start.spends == 0L) {
            val whole = RunningHash()
            checked.add(checkAgainstManifest("spends", wallet.spendsFile, wallet.context("spends"), whole, m))
        }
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
    return checked.joinToString(", ")
}

/**
 * The phase `dust · files`: the first-coins map, the change log from the count held (not kept, so not checked;
 * returned), `spends` through its entry of `spends-chunks`, and the commitment tree's group roots `file/paths`, each's
 * missing bytes as of T, at the same time (with no manifest to pin them, each file is read on its own); each held from
 * byte 0 checked against T's `ETag` of the answer that reached its end, once the wallet knows its chain and era. Nothing
 * of the wallet changes until all four are in. `generation-paths`, changed in place, is a private read's.
 */
internal suspend fun dustFiles(ctx: SyncContext, wallet: DustWallet, target: Long): ByteArray {
    val client = ctx.client
    val identity: suspend () -> Unit = { dustIdentity(client, wallet, height = target) }
    return ctx.meter.phase("dust · files") { note ->
        val before = Triple(wallet.mapHeld, wallet.spendsFileHeld, wallet.rootsHeld)
        val start = wallet.state.start
        val heldMap = wallet.map
        val heldRoots = wallet.roots
        val mapHash = wallet.mapHash.copy()
        val rootsHash = wallet.rootsHash.copy()
        val changesHeld = wallet.state.changesHeld
        val known = wallet.state.genesis.isNotEmpty()
        val unchecked = if (known) "held from a date" else "checked against the manifest, the chain not known yet"
        val contexts = Pair(
            if (known && start.firstCoins == 0L) wallet.context("first-coins") else null,
            if (known) wallet.context("paths") else null,
        )
        val (map, changes, spends, roots) = coroutineScope {
            val mapRead = async {
                readTail(
                    client, "first-coins", held = heldMap, heldFrom = start.firstCoins * firstCoinMapEntryBytes, align = firstCoinMapEntryBytes,
                    context = contexts.first, hash = mapHash, height = target, unchecked = unchecked, identity = identity,
                )
            }
            val changesRead = async { readChangeLog(client, from = changesHeld, height = target, identity = identity) }
            val spendsRead = async { readSpends(client, wallet, height = target, identity = identity) }
            val rootsRead = async {
                readTail(
                    client, "paths", held = heldRoots, align = nodeBytes, context = contexts.second, hash = rootsHash, height = target,
                    unchecked = unchecked, identity = identity,
                )
            }
            FourReads(mapRead.await(), changesRead.await(), spendsRead.await(), rootsRead.await())
        }
        apply(map, to = wallet.map).let { (bytes, hash) -> wallet.map = bytes; wallet.mapHash = hash }
        if (spends != null) wallet.apply(spends)
        apply(roots, to = wallet.roots).let { (bytes, hash) -> wallet.roots = bytes; wallet.rootsHash = hash }
        for ((name, read) in listOf("map" to map, "roots" to roots)) if (read.kind == TailRead.Kind.replace) wallet.replaced(name)
        // A map read whole again is scanned again from its start.
        if (map.kind == TailRead.Kind.replace) wallet.state = wallet.state.copy(scanned = wallet.state.start.firstCoins)
        val spendsCheck = if (spends != null) Pair(spends.checked, spends.word) else Pair(false, "spends: nothing new")
        note(
            "as of height $target: first coins ${before.first} → ${wallet.mapHeld}, spends ${before.second} → ${wallet.spendsFileHeld}, " +
                "change log +${changes.size / firstCoinChangeBytes}, group roots ${before.third} → ${wallet.rootsHeld}; " +
                checkWords(listOf(map, roots), more = listOf(spendsCheck)),
        )
        changes
    }
}

/** The four reads of `dustFiles`. */
private data class FourReads(val map: TailRead, val changes: ByteArray, val spends: SpendsRead?, val roots: TailRead)

/**
 * Applies change log entries read from the count held on (all of them, to the target height) to the wallet's own Night
 * records, and moves the count on. Nothing for a wallet that holds no count yet.
 */
internal fun applyChanges(ctx: SyncContext, wallet: DustWallet, changes: ByteArray) {
    val held = wallet.state.changesHeld ?: return
    if (changes.isEmpty()) return
    val mine = firstCoinChangesOf(changes, indexes = wallet.state.chains.map { it.index }.toSet())
    val chains = wallet.state.chains.toMutableList()
    for (change in mine) {
        val i = chains.indexOfFirst { it.index == change.index }
        chains[i] = changeRecord(chains[i], spentTime = change.spentTime)
    }
    wallet.state = wallet.state.copy(chains = chains.toList(), changesHeld = held + changes.size / firstCoinChangeBytes)
    ctx.log("dust change log: ${changes.size / firstCoinChangeBytes} entries applied, ${plural(mine.size, "change")} to the wallet's Night records")
}

/**
 * The first-coins map's entries not scanned yet, against the wallet's key: every match not known is a candidate, found
 * at `foundAt` (the height its bytes are of).
 */
internal suspend fun scanMap(ctx: SyncContext, wallet: DustWallet, owner: ByteArray, foundAt: Long?): Long =
    ctx.meter.phase("dust · scan") { note ->
        val from = ((wallet.state.scanned - wallet.state.start.firstCoins) * firstCoinMapEntryBytes).toInt()
        val matches = firstCoinMatches(wallet.map.copyOfRange(from, wallet.map.size), keys = listOf(owner), first = wallet.state.scanned)
        val known = (wallet.state.candidates.map { it.index } + wallet.state.chains.map { it.index }).toSet()
        val added = matches.filter { !known.contains(it.index) }
        val scanned = wallet.mapHeld - wallet.state.scanned
        wallet.state = wallet.state.copy(
            candidates = wallet.state.candidates + added.map { DustCandidate(index = it.index, tries = 0, foundHeight = foundAt) },
            scanned = wallet.mapHeld,
        )
        note("$scanned map entries: ${plural(added.size, "candidate")}")
        added.size.toLong()
    }

/**
 * The change log's tail from entry `from`, as of `height` (a wallet that holds a count of it; none else reads it). Not
 * kept, so not checked; a log shorter than the count asks `identity`, then reads nothing.
 */
private suspend fun readChangeLog(client: ModuleClient, from: Long?, height: Long, identity: suspend () -> Unit): ByteArray {
    if (from == null) return ByteArray(0)
    try {
        return client.fileTail("first-coins-changes", from = from * firstCoinChangeBytes, align = firstCoinChangeBytes.toLong(), height = height).bytes
    } catch (error: FileShorterThanHeld) {
        identity()
        return ByteArray(0)
    }
}

/** Throws unless a `mod-dust` manifest serves the files a Dust update needs. */
private fun servesDust(m: Manifest) {
    for (name in listOf("spends", "paths", "first-coins", "first-coins-changes", "generation-paths")) {
        if (m.names[name] == null) throw WalletError("the server's mod-dust serves no $name: Dust cannot be synced from it")
    }
}

/** A read of `file/spends` (`readSpends`), applied to the wallet by `DustWallet.apply`. */
internal class SpendsRead(
    /** The chunk the bytes begin at, and the file's byte where it starts. */
    val chunk: Long,
    val at: Long,
    val bytes: ByteArray,
    /** The running hash of the copy's full chunks after the read. */
    val hash: RunningHash,
    val checked: Boolean,
    /** For the sync's note. */
    val word: String,
)

/**
 * Throws `SyncRestart` when the `mod-dust` manifest of the target height is of another chain or ledger era than the
 * wallet's: what a file that does not hash to its `ETag`, or is shorter than held, is first asked. Nothing before the
 * wallet knows its chain.
 */
internal suspend fun dustIdentity(client: ModuleClient, wallet: DustWallet, height: Long) {
    if (wallet.state.genesis.isEmpty()) return
    val m = client.manifestAt(height)
    if (m.genesis != wallet.state.genesis) throw SyncRestart(why = SyncRestart.Why.genesis, message = "the server's genesis is not the copy's")
    if (m.eraFirstHeight != wallet.state.eraFirstHeight) {
        throw SyncRestart(why = SyncRestart.Why.era, message = "a new ledger era starts at ${m.eraFirstHeight?.toString() ?: "undefined"}")
    }
}

/**
 * Reads `file/spends` as of `height` (the latest state when null) from the start of the chunk holding the next entry of
 * the copy's bytes (`dust/spend-file.md`): the index `spends-chunks` from that chunk's entry by tail, then the spend
 * file from where the index says the chunk starts to its end, by tail, every range after the first naming the first
 * answer's `ETag`. As of a height the bytes are that height's, or refused `410 file-changed` (a block rewrote the chunk
 * still filling): a `412` there is the same, the update's target height is gone. On the latest route a `412` reads
 * again from the same chunk. A copy held from the file's first entry, of a chain the wallet knows, is checked: its full
 * chunks' running hash and the bytes read give the file's `etag`, compared with the answer's; on a difference
 * `identity` is asked, then the file is read whole again. Nothing of the wallet changes here. Null when the index has no
 * chunk past the copy, or the server's file is shorter than the copy (nothing new).
 */
internal suspend fun readSpends(client: ModuleClient, wallet: DustWallet, height: Long? = null, identity: suspend () -> Unit): SpendsRead? {
    val held = wallet.spendsFileHeld
    val chunk = held / spendChunkEntries
    val known = wallet.state.genesis.isNotEmpty()
    val context = if (known && wallet.state.start.spends == 0L) wallet.context("spends") else null
    val unchecked = if (known) "held from a date" else "checked against the manifest, the chain not known yet"
    val spendsFile = wallet.spendsFile
    val spendsFileStart = wallet.spendsFileStart
    val index: FileTail
    try {
        index = client.fileTail("spends-chunks", from = chunk * spendIndexEntryBytes, align = spendIndexEntryBytes.toLong(), height = height)
    } catch (error: FileShorterThanHeld) {
        identity()
        return null
    }
    if (index.bytes.isEmpty()) {
        // A 416 at the index's entry of the chunk: no chunk past the copy's full ones is opened.
        if (held % spendChunkEntries != 0L) throw WalletError("file/spends-chunks has no entry for chunk $chunk, which the wallet holds part of")
        return null
    }
    val start = spendIndexStarts(index.bytes, firstChunk = chunk)[0]
    // Where the copy holds the chunk: its end when the copy holds no entry of it, else a chunk that begins there.
    val first = spendsFile.isEmpty() && held == wallet.state.start.spends
    val local = start - (if (first) start else spendsFileStart)
    val holdsChunk = held % spendChunkEntries != 0L
    val fits = if (holdsChunk) {
        local >= 0 && local < spendsFile.size && runCatching { spendChunkEnd(spendsFile, at = local).first }.getOrNull() == chunk * spendChunkEntries
    } else {
        local == spendsFile.size.toLong()
    }
    if (!fits) throw WalletError("file/spends-chunks gives chunk $chunk the start $start, not where the wallet's copy holds it")
    suspend fun pinnedTail(from: Long): FileTail {
        var attempt = 0
        while (true) {
            try {
                return client.fileTail("spends", from = from, pinned = true, height = height)
            } catch (error: MovedOn) {
                // A block rewrote the chunk between two answers: the read starts again from the chunk.
                if (!(attempt < 8 && height == null)) throw error
                attempt += 1
            }
        }
    }
    val tail: FileTail
    try {
        tail = pinnedTail(from = start)
    } catch (error: FileShorterThanHeld) {
        identity()
        return null
    }
    if (tail.bytes.isEmpty()) {
        if (holdsChunk) throw WalletError("file/spends holds no byte from $start, where the wallet's copy holds chunk $chunk")
        return null
    }
    val hash = wallet.spendsHash.copy()
    if (context == null) return SpendsRead(chunk = chunk, at = start, bytes = tail.bytes, hash = hash, checked = false, word = "spends not checked ($unchecked)")
    val etag = tail.etag ?: return SpendsRead(chunk = chunk, at = start, bytes = tail.bytes, hash = hash, checked = false, word = "spends not checked (no ETag)")
    if (fileEtag(context, contentHash = hash.digest(spendsFile, upTo = local, then = tail.bytes)) == etag) {
        return SpendsRead(chunk = chunk, at = start, bytes = tail.bytes, hash = hash, checked = true, word = "spends")
    }
    // A difference: the copy is kept; another chain or era starts the sync again, else the file is read whole again.
    identity()
    val whole = pinnedTail(from = 0)
    val wholeEtag = whole.etag
    if (wholeEtag == null || fileEtag(context, bytes = whole.bytes) != wholeEtag) {
        throw WalletError("file/spends read whole does not hash to its ETag")
    }
    return SpendsRead(chunk = 0, at = 0, bytes = whole.bytes, hash = RunningHash(), checked = true, word = "spends read whole again (the copy did not hash to the ETag)")
}

/**
 * The generation tree's full groups' roots as of the manifest's height, T. Its entries change in place, so a wallet with
 * no copy reads the file whole; a returning one reads the new entries and those of every changed unit, as
 * `changesSince` lists them.
 */
private suspend fun readGenerationRoots(client: ModuleClient, wallet: DustWallet, copy: Manifest?, m: Manifest, target: Long) {
    val entry = m.names["generation-paths"]!!
    val full = m.groupsOf("generation-paths").fullGroups
    // Every range is read as of T, under the manifest's etag (specification FR-011): T's bytes are fixed, or the server
    // refuses them once they are gone (`410 file-changed`), and the update takes a newer T.
    val roots = ByteArray((full * nodeBytes).toInt())
    val changes = if (copy == null || wallet.masks.isEmpty()) null else changesSince(copy = copy, now = m)
    val listed = if (changes?.restart == null) changes?.names?.firstOrNull { it.name == "generation-paths" } else null
    if (copy == null || changes == null || changes.restart != null || listed?.why == ChangeReason.new || listed?.why == ChangeReason.rebuilt) {
        val bytes = client.fileRange("generation-paths", start = 0, end = roots.size.toLong(), etag = entry.etag, align = nodeBytes.toLong(), height = target)
        bytes.copyInto(roots, destinationOffset = 0)
    } else {
        val keep = minOf(wallet.generationRoots.size, roots.size)
        wallet.generationRoots.copyInto(roots, destinationOffset = 0, startIndex = 0, endIndex = keep)
        val file = listed?.file
        if (file != null) {
            if (file !is FileRead.entries) throw WalletError("a read of kind $file of generation-paths")
            for (range in file.bytes) {
                val read = client.fileRange(
                    "generation-paths", start = range.lowerBound, end = range.upperBound, etag = entry.etag, align = nodeBytes.toLong(), height = target,
                )
                read.copyInto(roots, destinationOffset = range.lowerBound.toInt())
            }
        }
    }
    wallet.generationRoots = roots
}

/** The masks a sync downloads: every block served at a first sync; after it, the blocks `changesSince` lists. */
private fun masksToRead(copy: Manifest?, now: Manifest, wallet: DustWallet): List<MaskPart> {
    if (copy == null || wallet.masks.isEmpty()) return now.masksToDownload()
    val changes = changesSince(copy = copy, now = now)
    val restart = changes.restart
    if (restart != null) {
        throw SyncRestart(why = if (restart == Restart.genesis) SyncRestart.Why.genesis else SyncRestart.Why.era, message = "a new ${restart.rawValue}")
    }
    for (name in changes.dropped) wallet.masks = wallet.masks.filterKeys { !it.startsWith("$name/") }
    return changes.names.flatMap { it.masks }
}
