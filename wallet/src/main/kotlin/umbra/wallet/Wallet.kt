// The wallet: its keys, its shielded and Dust halves, a sync of both against one server, what each sync cost, the
// following of new heights (`Follow.kt`), the transfers it sent (`send/SentTransfer.kt`), and the view the screens
// draw. Ported from the web wallet's `src/wallet.ts`; a transfer's steps are in `send/`.
//
// A wallet opened to read unshielded tokens (`WalletOptions.unshielded`, off by default: the read names the wallet's
// unshielded address to the server) also holds the outputs of that address (`sync/Unshielded.kt`), read from
// `mod-unshielded` at each sync, after the two halves, and kept current by the topic `unshielded.changes`. That read
// passes or fails alone: its failure is in the report's `unshielded`, never in the sync's error, and leaves its rows as
// they were. A server that does not serve a module leaves the others working: the wallet notes it (`served`) and reads
// what is served. A module is not served when its file route answers `404` to the read of the server's height; any
// other `404` (a name, a table or a block a served module does not have) is an error, where the web wallet takes every
// `404` of a pass as a module not served.
//
// The last full sync's report and the last incremental sync's are saved beside the wallet's state
// (`<prefix>/reports.json`, `SavedReports`) when a sync of that kind ends, and read when the wallet is opened, so the
// screens show them at the next launch; a file of another format, or one that cannot be read, is taken as none.
//
// A sync and an incremental update run one path (`run`): every file of both halves read as of one target height T (the
// height of a topic message, else the server's, asked first), the scans, then the private read at T (the manifest of T,
// the masks, the calls) for a sync, or for an update once what was found is due; T is stored with the files. No update
// reads the latest manifest. The shielded and the Dust halves run at the same time (each reads its files' tails at the
// same time too). A half whose pass fails is left as it was before that pass: what it holds in memory goes back, and its
// storage goes back byte for byte (`SyncJournal`), so the reason is in the report and its next update starts from the
// same counts; the other half's result stands, its summary in the report. (The web wallet keeps in memory, unsaved, what
// a failed sync had read.)
//
// A sync or an update whose coroutine is cancelled (the app's Logout) stops at its next request (the transport ends a
// request under way when its coroutine is cancelled), its next wait (the wait before a read refused `409 height-ahead`
// is asked again, the wait of a server not ready), or the end of the scan's piece under way; each half it interrupted
// goes back to what it held before that pass, as for a failure, and no report is kept or saved. A sync then throws
// `CancellationException`; an update returns what it did.
// Ported from the iOS wallet's Sources/UmbraWallet/Wallet.swift.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.WalletKeys
import umbra.client.Bytes
import umbra.client.JSONValue
import umbra.client.RouteAnswerError
import umbra.client.SyncModule
import umbra.client.commitmentEntryBytes
import umbra.client.firstCoinRecordParts
import umbra.client.groupSize
import java.math.BigInteger
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How a wallet is opened. Swift's `var`s: change one with `copy(…)`. */
data class WalletOptions(
    /** The network of the wallet's addresses: `preprod` by default. */
    val network: String = "preprod",
    /**
     * Whether to sync Dust: a wallet opened from a mnemonic does by default; one opened from a Zswap seed has no Dust
     * key and never does.
     */
    val dust: Boolean = true,
    val sync: SyncOptions = SyncOptions(),
    /** The step back for a first sync with a start date; null: drawn afresh, from 0 to 30 days. */
    val stepBackDays: Long? = null,
    /** The proof server and the node a transfer would use (not used before sending is built). */
    val prover: String? = null,
    val node: String? = null,
    /**
     * The delay, in blocks, between finding something of the wallet's in the files (by a topic message or by range
     * reads) and reading it privately in an update; 0 (the default) reads it at once.
     */
    val readDelay: Long = 0,
    /**
     * Whether the wallet reads the unshielded outputs of its address from `mod-unshielded`. Off by default: unlike the
     * private reads, that read names the wallet's unshielded address in its requests and in its topic's filter, so the
     * server learns it. A wallet opened from a Zswap seed has no unshielded address and never reads them.
     */
    val unshielded: Boolean = false,
)

/** What one sync did and cost. */
@Serializable
data class SyncReport(
    val startedAt: String,
    /**
     * The sync's own time, from its start to its end, in milliseconds: its phases' times add up to more when the two
     * halves run at once. Null in a report of a build before it.
     */
    val wallMs: Double? = null,
    val kind: String,
    val scanner: String,
    val phases: List<PhaseCost>,
    val totals: CostTotals,
    /** Every request sent, in order: what the server received. */
    val requests: List<RequestLog>,
    val shielded: ShieldedSummary? = null,
    val dust: DustSummary? = null,
    /**
     * What it read of the unshielded outputs, when it read them. A failure of that read is here and not in `error`: the
     * shielded and Dust halves pass or fail without it. Null in a report of a build before it, and when none was read.
     */
    val unshielded: UnshieldedSummary? = null,
    val log: List<String>,
    val error: String? = null,
)

/** One timing of the scan on this device. */
data class ScanMeasurement(val scanner: String, val entries: Long, val ms: Double, val microsecondsPerEntry: Double, val matches: Long)

/** How many sync reports a wallet keeps, the last ones. */
internal const val syncReportsKept = 60

/**
 * What a wallet saves of its reports, beside its state: the last full sync's and the last incremental sync's. Nothing
 * secret: what each phase and request cost, the summaries' counts and heights, the log's lines.
 */
@Serializable
internal data class SavedReports(
    val format: Int = currentFormat,
    val full: SyncReport? = null,
    val incremental: SyncReport? = null,
) {
    companion object {
        /** The layout of this file; a file of another is not read. */
        const val currentFormat = 1
    }
}

/** The JSON of the saved reports: a null value left out, every other value written, an unknown key ignored. */
private val reportsJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/** A sync's log lines, gathered from its tasks. */
internal class LogLines {
    private val lock = ReentrantLock()
    private val lines = ArrayList<String>()

    fun add(line: String) {
        lock.withLock { lines.add(line) }
    }

    val all: List<String> get() = lock.withLock { lines.toList() }
}

/** The height the topic's files are at, per half (Swift's named tuple). */
data class FilesAt(val shielded: Long? = null, val dust: Long? = null)

/**
 * Whether the server serves `mod-shielded` and `mod-dust`, per module: null until asked, false when it answered `404`
 * (Swift's named tuple).
 */
data class Served(val shielded: Boolean? = null, val dust: Boolean? = null)

/** What an update did: the entries each half's files gained, and whether the private read ran (Swift's named tuple). */
data class UpdateOutcome(val shielded: Long, val dust: Long, val privateRead: Boolean)

/** One token's unspent balance, in base units (Swift's named tuple). */
data class TokenBalance(val type: String, val value: String)

/** What the wallet holds of one kind, in bytes (Swift's named tuple). */
data class HeldBytes(val what: String, val bytes: Long)

class Wallet private constructor(
    val server: String,
    val keys: WalletKeys,
    options: WalletOptions,
    storage: Storage,
    private val transport: HTTPTransport,
    val scanner: Scanner,
    private val prefix: String,
) {
    val network: String = options.network
    val options: SyncOptions
    var reports: List<SyncReport> = emptyList()
        private set

    /**
     * The last full sync's report (kind `first`: the wallet's first sync, or the first after its data was dropped),
     * kept apart from the 60 in `reports`, which a wallet that syncs at every height fills with incremental syncs
     * within minutes. Saved with the last incremental sync's when a sync ends, and read when the wallet is opened (the
     * 60 are kept in memory only).
     */
    var lastFullSync: SyncReport? = null
        private set

    /** The last incremental sync's report (not a read of where coins were spent), saved with the last full sync's. */
    var lastIncrementalSync: SyncReport? = null
        private set

    /** The core's ledger parameters, read at each sync (not stored: a transfer after a relaunch syncs first). */
    var parameters: JSONValue? = null
        private set

    /** When the last sync that passed ended, milliseconds since 1970 (the web wallet's `#syncedAt`); null before one. */
    var syncedAt: Long? = null
        internal set

    /** The transfers this wallet sent, oldest first, kept with its data (`SentTransfer`). */
    var transfers: List<SentTransfer> = emptyList()
        internal set
    val prover: String? = options.prover
    val node: String? = options.node

    /** The delay, in blocks, before an update reads privately what it found (`WalletOptions.readDelay`). */
    val readDelay: Long = maxOf(0L, options.readDelay)
    private val journal: SyncJournal = SyncJournal(base = storage)
    private val stateFile: WalletStateFile
    val shielded: ShieldedWallet

    /** Null for a wallet with no Dust key, or opened with `dust` off. */
    val dust: DustWallet?

    /**
     * The unshielded outputs of the wallet's address; null for a wallet with no unshielded key (opened from a Zswap
     * seed), or not opened to read them (`WalletOptions.unshielded`).
     */
    val unshielded: UnshieldedWallet?

    /**
     * Whether the server serves `mod-shielded` and `mod-dust`: null until a height was asked of the module, false when
     * it answered `404`. A sync asks again; an update leaves a module not served out.
     */
    var served: Served = Served()
        internal set

    /** Reads of the unshielded routes that ended, passed or not: the follower tells from it whether an update read them. */
    var unshieldedReads: Long = 0
        private set

    /**
     * Whether the topic keeps the unshielded rows current, as the follower found when the wallet's work began: an update
     * does not read the routes then. Set by the follower on its owner's thread, before the work; false while no follower
     * runs.
     */
    internal var unshieldedFollowed = false
    private val syncLock = ReentrantLock()
    private var syncing: CompletableDeferred<SyncReport>? = null

    /** The following of new heights, while it runs; its owner drives it (`Follow`). */
    var following: Follow? = null
        private set

    /**
     * The height the topic's files are at, per half, when the wallet is in step: after a sync or an update (the target
     * height every file was read as of), and after each message applied; null after a gap, an unreadable frame, a
     * reconnect. A topic's message applies only when its height is the next one. Kept here, not in the follower, so a
     * new following (after the background, Stop and Resync) goes on from it.
     */
    var filesAt: FilesAt = FilesAt()
        internal set

    /** The last socket's record, kept after a stop. */
    private var stoppedSocket: SocketView? = null

    /** The PIR clients of the tables a sync's calls read: the Rust library's; a test's stand-in. */
    internal var pirTables: PirTables = rustPirTables

    init {
        // One step back for every file of both modules, drawn afresh for a first sync and never stored.
        this.options = options.sync.copy(stepBackDays = options.stepBackDays ?: (if (options.sync.startDate == null) 0 else drawStepBack()))
        stateFile = WalletStateFile(storage = journal, key = "$prefix/wallet.json")
        shielded = ShieldedWallet(storage = journal, prefix = "$prefix/shielded", stateFile = stateFile)
        dust = if (keys.hasDust() && options.dust) DustWallet(storage = journal, prefix = "$prefix/dust", stateFile = stateFile) else null
        val address = if (options.unshielded) keys.addresses(network = options.network).unshielded else null
        unshielded = if (address != null) UnshieldedWallet(address = address, stateFile = stateFile) else null
    }

    companion object {
        /** Opens the wallet of a mnemonic (or a Zswap seed in hex) against a server, with what an earlier session stored. */
        fun open(
            server: String,
            secret: String,
            options: WalletOptions = WalletOptions(),
            storage: Storage = MemoryStorage(),
            transport: HTTPTransport = OkHttpTransport(),
            scanner: Scanner = CoreScanner(),
        ): Wallet {
            val keys = keysFromSecret(secret)
            try {
                return withKeys(server = server, keys = keys, options = options, storage = storage, transport = transport, scanner = scanner)
            } catch (e: Throwable) {
                // The keys are this call's own: released now, not when the collector runs (Swift's ARC releases them at once).
                keys.close()
                throw e
            }
        }

        /**
         * The wallet of keys already derived, against a server: how an open wallet moves to another server or other options
         * without its mnemonic being typed again.
         */
        fun withKeys(
            server: String,
            keys: WalletKeys,
            options: WalletOptions = WalletOptions(),
            storage: Storage = MemoryStorage(),
            transport: HTTPTransport = OkHttpTransport(),
            scanner: Scanner = CoreScanner(),
        ): Wallet {
            val base = server.trimEnd('/')
            val prefix = "wallet/${keys.walletId()}/${Bytes.sha256Hex(base.toByteArray(Charsets.UTF_8)).take(12)}"
            val wallet = Wallet(server = base, keys = keys, options = options, storage = storage, transport = transport, scanner = scanner, prefix = prefix)
            wallet.shielded.load()
            wallet.dust?.load()
            wallet.unshielded?.load()
            wallet.loadReports()
            wallet.transfers = loadTransfers(wallet.shielded.storage, prefix = prefix)
            return wallet
        }

        /**
         * Deletes everything `storage` holds for the wallet `walletId`, whatever server it was synced from: every key under
         * `wallet/<wallet identifier>/`, and in a store of files the folder that held them. For a wallet no one has open
         * (the app's Logout closes it first).
         */
        fun deleteStored(walletId: String, storage: Storage) {
            val folder = "wallet/$walletId"
            checkStorageKey(folder)
            for (key in storage.keys("$folder/")) storage.delete(key)
            if (storage is FileStorage) storage.deleteFolder(folder)
        }

        /**
         * The most times one sync or update moves to a newer target height, when the one it reads at is no longer served,
         * before it ends with that refusal as its error (the next update or sync takes a target of its own). The
         * specification sets no bound; the web wallet keeps the same one.
         */
        const val targetMoves = 5

        /**
         * The most syncs a draft runs for the paths of the coins it uses (Decision 8 of spec 00105). In each, the module
         * of anything not synced reads every group the wallet lacks, in as many padded calls as they take, and the target
         * height moves at most 5 times, as in every sync.
         */
        const val pathSyncs = 3
    }

    /** Where this wallet's data is stored: `wallet/<wallet identifier>/<first 12 hex digits of the server's SHA-256>`. */
    val storagePrefix: String get() = prefix

    /** Whether an earlier session left a synced state. */
    val synced: Boolean get() = shielded.state.manifest != null

    private fun context(module: SyncModule, meter: Meter, log: LogLines, waitsBeyondCommitted: Boolean = true): SyncContext =
        SyncContext(
            client = ModuleClient(
                base = server, module = module, transport = transport, meter = meter, heightAheadWait = options.heightAheadSeconds,
                waitsBeyondCommitted = waitsBeyondCommitted, onWait = { log.add(it) }, pirTables = pirTables,
            ),
            meter = meter, keys = keys, options = options, scanner = scanner, now = ::monotonicMilliseconds, log = { log.add(it) },
        )

    /**
     * One sync of both modules. A sync already running is joined, not doubled. `progress`, when given, is handed the
     * phases so far every quarter of a second while the sync runs, and once at its end (the screens show the phase
     * in progress); a caller that joins a running sync is not. A wallet that follows new heights is synced by the owner
     * of its `following`, which tells the follower of it: `syncStarted()` before, `synced()` or `syncFailed()` after.
     * The caller's coroutine cancelled, the sync stops (see the file's description) and throws `CancellationException`,
     * with no report kept; a sync's failure is in its report, never thrown.
     */
    suspend fun sync(progress: ((List<PhaseCost>) -> Unit)? = null): SyncReport {
        val mine = CompletableDeferred<SyncReport>()
        val running = syncLock.withLock { syncing ?: mine.also { syncing = it } }
        if (running !== mine) return running.await()
        try {
            val report = withContext(Dispatchers.IO) { runSync(progress, allPaths = emptySet()) }
            mine.complete(report)
            return report
        } catch (error: Throwable) {
            mine.completeExceptionally(error)
            throw error
        } finally {
            syncLock.withLock { if (syncing === mine) syncing = null }
        }
    }

    // Every coin a spend uses synced before its draft (Decision 8 of spec 00105).

    /**
     * The sync a draft runs for the paths of the coins it uses (Decision 8 of spec 00105): a sync in which the group
     * tables of `modules` read every group the wallet lacks, in as many padded calls as they take (`UpdateHow.allPaths`);
     * the other module syncs as any sync does. It starts after the sync under way; a sync asked for while it runs joins
     * it. Kept as a sync's report.
     */
    internal suspend fun syncPaths(modules: Set<SyncModule>): SyncReport {
        val mine = CompletableDeferred<SyncReport>()
        while (true) {
            val running = syncLock.withLock { syncing ?: mine.also { syncing = it } }
            if (running === mine) break
            try {
                running.await()
            } catch (error: Throwable) {
                // The sync under way failed or was cancelled by its own caller: this one runs; cancelled itself, it stops.
                currentCoroutineContext().ensureActive()
            }
            // Its caller has not taken it off yet.
            syncLock.withLock { if (syncing === running) syncing = null }
        }
        try {
            val report = withContext(Dispatchers.IO) { runSync(progress = null, allPaths = modules) }
            mine.complete(report)
            return report
        } catch (error: Throwable) {
            mine.completeExceptionally(error)
            throw error
        } finally {
            syncLock.withLock { if (syncing === mine) syncing = null }
        }
    }

    /**
     * What a draft would use that is not synced (Decision 8 of spec 00105), each with its module and why; empty when
     * everything is. `request`: a shielded transfer's, whose coins are chosen as its draft chooses them, among those that
     * can be spent once synced (`spendable`); null for a NIGHT transfer or a dApp's fee, which use the Dust alone. The
     * Dust is every chain that can pay a fee (not in a transfer sent) and every chain found and not checked yet (a
     * candidate), for every draft: each pays its fee in Dust, and the draft chooses among all of them; a Dust half no
     * private read of which passed yet (a first sync whose Dust read failed) is one entry, whatever its scan found. A
     * module the server stopped serving (`404`) cannot be synced: it is one entry.
     */
    fun notSynced(request: TransferRequest?): List<Unsynced> {
        val out = ArrayList<Unsynced>()
        if (request != null) {
            // The coins do not hold the amount: the draft says so.
            val coins = try {
                chooseCoins(spendable(shielded, type = Bytes.hex(request.tokenType)), amount = request.amount)
            } catch (e: WalletError) {
                emptyList()
            }
            if (coins.isNotEmpty() && served.shielded == false) {
                out.add(Unsynced(module = SyncModule.shielded, why = notServedWhy(SyncModule.shielded)))
            } else {
                for (coin in coins) {
                    val why = coinNotSynced(shielded, coin) ?: continue
                    out.add(Unsynced(module = SyncModule.shielded, why = "the coin at position ${coin.position}: $why"))
                }
            }
        }
        val d = dust
        if (d != null) {
            val height = d.state.manifest?.height
            if (served.dust == false) {
                if (d.state.chains.isNotEmpty() || d.state.candidates.isNotEmpty()) out.add(Unsynced(module = SyncModule.dust, why = notServedWhy(SyncModule.dust)))
            } else if (height != null) {
                for (chain in d.state.chains) {
                    if (chain.sentIn != null) continue
                    val why = chainNotSynced(chain, height = height) ?: continue
                    out.add(Unsynced(module = SyncModule.dust, why = "Dust chain ${chain.index}: $why"))
                }
                for (candidate in d.state.candidates) {
                    out.add(Unsynced(module = SyncModule.dust, why = "Dust chain ${candidate.index}: found, its first coin not checked yet"))
                }
            } else {
                // Which chains can pay is known only after a private read of the Dust half passed: the chains its scan
                // found are checked there.
                out.add(Unsynced(module = SyncModule.dust, why = dustNotSyncedYet))
            }
        }
        return out.toList()
    }

    /**
     * Syncs what a draft would use until all of it is synced (`notSynced`), whatever the age of the last sync: a sync for
     * the paths of the modules concerned (`syncPaths`), then the check again, the shielded coins chosen again. At most
     * `pathSyncs` syncs, whether they failed (a server error, a target that moved more than 5 times) or passed and left
     * something unsynced (a group whose answer failed its check); none for a module the server does not serve. Returns
     * the syncs run; throws `NotSynced`, naming each coin or chain still not synced and why, only then. Waiting for a
     * sync is never a reason to refuse. `after`: the syncs for the same draft already run, which count against the bound
     * (the owner of a following checks again once the messages held during them are applied). Cancelled, it throws
     * `CancellationException`.
     */
    suspend fun syncFor(request: TransferRequest?, after: Int = 0): Int {
        var missing = notSynced(request)
        var syncs = after
        var failed: String? = null
        while (missing.isNotEmpty() && syncs < pathSyncs &&
            missing.all { (if (it.module == SyncModule.shielded) served.shielded else served.dust) != false }
        ) {
            val report = syncPaths(missing.map { it.module }.toSet())
            syncs += 1
            failed = report.error
            missing = notSynced(request)
        }
        if (missing.isNotEmpty()) throw NotSynced(missing = missing, syncs = syncs, failed = failed)
        return syncs
    }

    /**
     * Runs `body` so that, if it throws, both halves and the state file are as they were before it, in memory and in
     * storage. Returns the error's description, or null. Cancelled, it puts everything back and throws the cancellation.
     */
    private suspend fun keepingStateOnFailure(body: suspend () -> Unit): String? {
        val shieldedBefore = shielded.snapshot()
        val dustBefore = dust?.snapshot()
        val recordBefore = stateFile.record
        journal.begin()
        try {
            body()
            journal.commit()
            return null
        } catch (error: Throwable) {
            var description = describeError(error)
            shielded.restore(shieldedBefore)
            if (dustBefore != null) dust?.restore(dustBefore)
            try {
                journal.rollback()
            } catch (undo: Exception) {
                description += "; and storage could not be put back: ${describeError(undo)}"
            }
            stateFile.restore(recordBefore)
            if (error is CancellationException) throw error
            return description
        }
    }

    private suspend fun runSync(progress: ((List<PhaseCost>) -> Unit)?, allPaths: Set<SyncModule>): SyncReport {
        val meter = Meter()
        val log = LogLines()
        val startedAt = isoNow()
        val started = monotonicMilliseconds()
        val kind = if (synced) "incremental" else "first"
        val done = coroutineScope {
            val ticker = progress?.let { tell ->
                launch {
                    while (isActive) {
                        tell(meter.phases)
                        delay(250)
                    }
                }
            }
            try {
                run(meter, log, sync = true, readFiles = true, given = null, allPaths = allPaths)
            } finally {
                ticker?.cancel()
                progress?.invoke(meter.phases)
            }
        }
        // Cancelled: each half it interrupted went back; no report.
        currentCoroutineContext().ensureActive()
        val report = SyncReport(
            startedAt = startedAt, wallMs = monotonicMilliseconds() - started, kind = kind, scanner = scanner.name, phases = meter.phases,
            totals = meter.totals(), requests = meter.requests, shielded = done.shielded, dust = done.dust, unshielded = done.unshielded,
            log = log.all, error = if (done.errors.isEmpty()) null else done.errors.joinToString("; "),
        )
        keep(report)
        return report
    }

    /** The halves, as a run names them. */
    private enum class Half { shielded, dust }

    /** What one half did in a pass: passed, its target height gone, or failed. */
    private sealed class HalfResult<out T> {
        class passed<T>(val value: T) : HalfResult<T>()

        class gone(val refusal: TargetGone) : HalfResult<Nothing>()

        class failed(val error: Throwable) : HalfResult<Nothing>()
    }

    /**
     * What a run did: each half's summary of its private read, the entries the files gained, whether a private read
     * ran, and the errors.
     */
    private class RunOutcome {
        var shielded: ShieldedSummary? = null
        var dust: DustSummary? = null
        var unshielded: UnshieldedSummary? = null
        var gainedShielded = 0L
        var gainedDust = 0L
        var privateRead = false
        val errors = ArrayList<String>()
    }

    /**
     * The target height T of a sync or an update that no topic message gave one: the server's height now (the
     * `X-Umbra-Height` of a first answer, `ModuleClient.serverHeight`), never below a height the wallet holds its files
     * at (a server behind that is answered `409 height-ahead` and waited for). Not the heights the topic's frames named
     * (`heightSeen`): a frame may name a height no server reached. The height is `mod-shielded`'s, or `mod-dust`'s on a
     * server without it; a module that answers `404` is not served (`served`), and null when neither is. An update asks
     * a module noted as not served only when `recheck` is set (a sync does).
     */
    private suspend fun targetHeight(meter: Meter, recheck: Boolean = false): Long? = meter.phase("height") { note ->
        suspend fun ask(module: SyncModule, file: String): Long? {
            if (!recheck && (if (module == SyncModule.shielded) served.shielded else served.dust) == false) return null
            try {
                val height = ModuleClient(base = server, module = module, transport = transport, meter = meter).serverHeight(file)
                served = if (module == SyncModule.shielded) served.copy(shielded = true) else served.copy(dust = true)
                return height
            } catch (error: Exception) {
                if (error is CancellationException || !notServed(error)) throw error
                served = if (module == SyncModule.shielded) served.copy(shielded = false) else served.copy(dust = false)
                return null
            }
        }
        var asked = ask(SyncModule.shielded, "commitments")
        if (asked == null && dust != null) asked = ask(SyncModule.dust, "spends")
        if (asked == null) {
            note("the server serves ${if (dust == null) "no mod-shielded" else "neither mod-shielded nor mod-dust"}: no file is read")
            return@phase null
        }
        val target = maxOf(asked, shielded.filesHeight ?: 0, dust?.filesHeight ?: 0)
        note("the server at $asked: every file is read as of height $target")
        target
    }

    /**
     * The one path of a sync and an update (specification FR-012, FR-013, FR-018, FR-020), for both halves at the same
     * time: every file of both read as of one target height T (`given`, a topic message's, else the server's), then,
     * for a sync or once what was found is due after the wallet's delay, the private read at T: the manifest of T, the
     * masks that changed and the calls, padded as always. When T is no longer served (it left the window, or a file's
     * bytes of T are gone), both halves read every file again as of a newer T, at most `targetMoves` times; a half's
     * private read is made once a target, so a half that read privately reads again at the new T (with no second
     * shielded `paths` call: one a sync, but in the sync a spend runs for its paths), and a private read made goes on at
     * the new T. A half that fails goes back to
     * what it held before the pass that failed, in memory and in storage; the other's result stands. `readFiles` false:
     * a topic message in step brought the files to `given` (a half at another height reads its own). Throws nothing: a
     * cancellation ends it as an error, and `runSync` and `update` look at the coroutine's cancellation after it.
     *
     * Then the unshielded outputs, for a wallet that reads them: at every sync, and at an update while the topic does
     * not keep them current. After the halves, never beside them: its rows are saved in the wallet's record, which a
     * half's failed pass puts back. Its failure is its own (`readUnshielded` never throws).
     *
     * `allPaths`: the modules whose private reads are those of the sync a spend runs for its paths (`syncPaths`).
     */
    private suspend fun run(
        meter: Meter,
        log: LogLines,
        sync: Boolean,
        readFiles: Boolean,
        given: Long?,
        allPaths: Set<SyncModule> = emptySet(),
    ): RunOutcome {
        val due = privateReadDue()
        val out = runHalves(meter, log, sync = sync, readFiles = readFiles, given = given, allPaths = allPaths)
        // A run whose private read was due or made: when it failed, before or in that read, the read waits for a new
        // height (spec 00105, B6).
        if ((out.privateRead || due) && currentCoroutineContext().isActive) privateReadFailedAt = if (out.errors.isEmpty()) null else (heightSeen ?: 0)
        val half = unshielded
        if (half != null && currentCoroutineContext().isActive && (sync || (half.served != false && !unshieldedFollowed))) {
            out.unshielded = readUnshielded(meter)
        }
        return out
    }

    private suspend fun runHalves(meter: Meter, log: LogLines, sync: Boolean, readFiles: Boolean, given: Long?, allPaths: Set<SyncModule>): RunOutcome {
        val out = RunOutcome()
        fun label(half: Half): String =
            if (sync) (if (half == Half.shielded) "shielded sync" else "Dust sync") else (if (half == Half.shielded) "shielded" else "Dust")
        var target: Long
        try {
            if (given != null) {
                target = given
            } else {
                val asked = targetHeight(meter, recheck = sync)
                // Neither module served: no file is read, and the unshielded outputs are the run.
                    ?: return out
                target = asked
            }
        } catch (error: Exception) {
            // A cancellation too: the caller looks at it.
            out.errors.add("the server's height: ${describeError(error)}")
            return out
        }
        // A module the server does not serve is left out; one that answers `404` now is not served from here on. A sync
        // asks again: the height's read asked `mod-shielded`, and `mod-dust` is tried by its pass.
        if (sync && served.dust == false) served = served.copy(dust = null)
        val alive = mutableSetOf<Half>()
        if (served.shielded != false) alive.add(Half.shielded)
        if (dust != null && served.dust != false) alive.add(Half.dust)
        val privateDone = mutableSetOf<Half>()
        // The halves whose private read is at the current target: a move empties it, so both halves end at one height
        // (spec 00105, B3, Decision 2).
        val readAtTarget = mutableSetOf<Half>()
        val mismatched = mutableSetOf<Half>()
        var tails = readFiles
        var moves = 0
        // A missed message's height is not waited for beyond the server's committed height: a frame may name a height no
        // server reached, or one of another server behind the same address. The server's own height is then taken.
        var waits = !(readFiles && given != null)
        // The entries each half scanned and the candidates it found in the run, its passes added up: its summary's.
        var scannedShielded = 0L
        var foundShielded = 0L
        var foundDust = 0L
        fun fail(half: Half, error: Throwable) {
            alive.remove(half)
            out.errors.add("${label(half)}: ${describeError(error)}")
            if (error is ManifestMismatch) mismatched.add(half)
        }

        /**
         * Whether a half's pass failed because the server does not serve its module: a `404` from a module not known to
         * be served (at a sync, from any module), whose file route answers `404` to the read of the server's height too (a
         * served module answers that one whatever it holds). The half is then left out with no error, and noted as not
         * served. A `404` of a served module (a name, a table or a block it does not have) stays the pass's error.
         */
        suspend fun leftOut(half: Half, error: Throwable): Boolean {
            // A sync asks again for a module an earlier sync found served: a server may have dropped it since.
            if (!notServed(error) || !(sync || (if (half == Half.shielded) served.shielded else served.dust) != true)) return false
            val module = if (half == Half.shielded) SyncModule.shielded else SyncModule.dust
            try {
                ModuleClient(base = server, module = module, transport = transport, meter = meter)
                    .serverHeight(if (half == Half.shielded) "commitments" else "spends")
                return false
            } catch (probe: Exception) {
                // A cancellation too: the half fails with its error, and the caller looks at the cancellation.
                if (!notServed(probe)) return false
            }
            alive.remove(half)
            served = if (half == Half.shielded) served.copy(shielded = false) else served.copy(dust = false)
            log.add("${if (half == Half.shielded) "shielded" else "dust"}: the server does not serve ${module.rawValue} (404)")
            return true
        }

        /**
         * A newer T after a refusal: the latest height a refusal named, else the server's now; returns false when the
         * run moved as often as it may (each half whose target was gone then fails with it).
         */
        suspend fun move(gone: Map<Half, TargetGone>): Boolean {
            if (moves >= targetMoves) {
                for ((half, refusal) in gone) fail(half, WalletError("${refusal.message}; the target height moved $moves times"))
                return false
            }
            moves += 1
            val latest = gone.values.mapNotNull { it.latest }.maxOrNull() ?: 0
            try {
                val ahead = gone.values.firstOrNull { it.ahead }
                val served = ahead?.latest
                if (ahead != null && served != null) {
                    // T was a message's, above the server's committed height: the server's own, the files never moved
                    // back below their height.
                    target = maxOf(served, shielded.filesHeight ?: 0, dust?.filesHeight ?: 0)
                    waits = true
                } else if (latest > 0) {
                    target = maxOf(target + 1, latest)
                } else {
                    target = maxOf(target + 1, targetHeight(meter) ?: (target + 1))
                }
            } catch (error: Exception) {
                // A cancellation too: the caller looks at it.
                for (half in gone.keys) fail(half, error)
                return false
            }
            tails = true
            readAtTarget.clear()
            log.add("${gone.values.joinToString("; ") { it.message }}: every file read again as of height $target")
            return true
        }
        while (alive.isNotEmpty() && currentCoroutineContext().isActive) {
            // (1) and (2): every file's missing bytes as of T, the scans, the spends and changes they show.
            val how = UpdateHow(target = target, tails = tails, privateRead = false, readsChain = !sync)
            val (s, d) = pass(meter, log, runShielded = alive.contains(Half.shielded), runDust = alive.contains(Half.dust), how = how, waitsBeyondCommitted = waits)
            val gone = LinkedHashMap<Half, TargetGone>()
            when (s) {
                is HalfResult.passed -> {
                    served = served.copy(shielded = true)
                    out.gainedShielded += s.value.gained
                    scannedShielded += s.value.scanned
                    foundShielded += s.value.found
                }
                is HalfResult.gone -> gone[Half.shielded] = s.refusal
                is HalfResult.failed -> if (!leftOut(Half.shielded, s.error)) fail(Half.shielded, s.error)
                null -> {}
            }
            when (d) {
                is HalfResult.passed -> {
                    served = served.copy(dust = true)
                    out.gainedDust += d.value.gained
                    foundDust += d.value.found
                }
                is HalfResult.gone -> gone[Half.dust] = d.refusal
                is HalfResult.failed -> if (!leftOut(Half.dust, d.error)) fail(Half.dust, d.error)
                null -> {}
            }
            // The target counts as seen only for a half that passed: a refused one may name a height no server reached
            // (spec 00105, B1).
            if (s is HalfResult.passed || d is HalfResult.passed) see(target)
            if (gone.isNotEmpty()) {
                if (move(gone)) continue
                break
            }
            noteChainsToCheck()
            // (3) and (4): the private read at T, for a sync, or once what was found is due; each half's once a target.
            // A private read made before the target moved goes on at the new one (spec 00105, B3).
            val due = sync || out.privateRead || privateReadDue()
            val wants = if (due) alive - readAtTarget else emptySet()
            if (wants.isEmpty() || !currentCoroutineContext().isActive) break
            if (!sync && !out.privateRead) {
                log.add(
                    "found at height ${pendingSince?.toString() ?: "-"}, the delay of $readDelay block${if (readDelay == 1L) "" else "s"} passed: " +
                        "read privately, as a sync",
                )
            }
            out.privateRead = true
            val read = UpdateHow(target = target, tails = false, privateRead = true)
            val (ps, pd) = pass(
                meter, log, runShielded = wants.contains(Half.shielded), runDust = wants.contains(Half.dust), how = read,
                pathsCalled = privateDone.contains(Half.shielded), allPaths = allPaths,
            )
            when (ps) {
                is HalfResult.passed -> {
                    privateDone.add(Half.shielded)
                    readAtTarget.add(Half.shielded)
                    scannedShielded += ps.value.scanned
                    foundShielded += ps.value.found
                    out.shielded = ps.value.summary?.over(entries = scannedShielded, candidates = foundShielded, earlier = out.shielded)
                }
                is HalfResult.gone -> gone[Half.shielded] = ps.refusal
                is HalfResult.failed -> if (!leftOut(Half.shielded, ps.error)) fail(Half.shielded, ps.error)
                null -> {}
            }
            when (pd) {
                is HalfResult.passed -> {
                    privateDone.add(Half.dust)
                    readAtTarget.add(Half.dust)
                    foundDust += pd.value.found
                    out.dust = pd.value.summary?.over(candidates = foundDust, earlier = out.dust)
                }
                is HalfResult.gone -> gone[Half.dust] = pd.refusal
                is HalfResult.failed -> if (!leftOut(Half.dust, pd.error)) fail(Half.dust, pd.error)
                null -> {}
            }
            if (gone.isNotEmpty() && move(gone)) continue
            break
        }
        // Each half's files are at the height its last pass that passed left them at (T for a half that read them as of
        // T; the one before for a half that failed and went back): the topic's next message is the one after it. A half
        // whose topic bytes did not hash to the manifest of T is at no known height: the next update reads its tails.
        if (mismatched.contains(Half.shielded)) shielded.state = shielded.state.copy(filesHeight = null)
        val d = dust
        if (mismatched.contains(Half.dust) && d != null) d.state = d.state.copy(filesHeight = null)
        filesAt = filesAt.copy(shielded = shielded.state.filesHeight)
        if (d != null) filesAt = filesAt.copy(dust = d.state.filesHeight)
        // The ledger parameters, read with every private read that passed in part: how long a path stays valid, and the
        // fee prices. Not once the run is cancelled; cancelled during the read, the run ends as it would have. A failed
        // read leaves none, so a draft refuses and a transfer syncs first (spec 00105, B4).
        if (privateDone.isNotEmpty() && currentCoroutineContext().isActive) {
            try {
                meter.phase("parameters") { note ->
                    try {
                        val read = ModuleClient(base = server, module = SyncModule.shielded, transport = transport, meter = meter).parameters()
                        parameters = read
                        note("shieldedRootTtl ${read["shieldedRootTtl"]?.let { jsString(it) } ?: "undefined"} s")
                    } catch (error: Exception) {
                        parameters = null
                        // A cancellation is not a note: the run ends with it (spec 00105, B5).
                        if (error is CancellationException) throw error
                        note("not read: ${errorMessage(error)}")
                    }
                }
            } catch (cancelled: CancellationException) {
                // The caller looks at the cancellation.
            }
        }
        // The transfers sent (plan 00068), as the web wallet's `#run` does: after a run that passed and read privately, a
        // coin seen spent, or a transfer the chain can no longer take, frees its marks. A sync dates what the wallet holds
        // (`syncedAt`): a transfer's review syncs first when that is older than 3 minutes. A run cancelled by now is
        // neither dated nor settles (spec 00105, B5).
        if (out.errors.isEmpty() && privateDone.isNotEmpty() && currentCoroutineContext().isActive) {
            if (sync) syncedAt = currentMilliseconds()
            try {
                settleSent()
            } catch (error: Exception) {
                log.add("The transfers sent could not be settled: ${errorMessage(error)}")
            }
        }
        see(meter.serverHeight)
        return out
    }

    /**
     * One pass of both halves at once on `meter` (`UpdateHow`): what each did. A half that failed, or whose target
     * height is gone, goes back to what it held before the pass, in memory and in storage (`SyncJournal`); the other's
     * result stands. Both failing: storage goes back whole. A cancellation stops both halves, which go back as for a
     * failure; it is not thrown here (the run looks at it). `pathsCalled`: the shielded half sent its `paths` call
     * earlier in the run, and sends none in this pass (but in the sync a spend runs for its paths). `allPaths`: the
     * modules whose private read reads every group the wallet lacks (`UpdateHow.allPaths`).
     */
    private suspend fun pass(
        meter: Meter,
        log: LogLines,
        runShielded: Boolean,
        runDust: Boolean,
        how: UpdateHow,
        pathsCalled: Boolean = false,
        allPaths: Set<SyncModule> = emptySet(),
        waitsBeyondCommitted: Boolean = true,
    ): Pair<HalfResult<ModuleUpdate<ShieldedSummary>>?, HalfResult<ModuleUpdate<DustSummary>>?> {
        val shieldedBefore = shielded.snapshot()
        val dust = this.dust
        val dustBefore = dust?.snapshot()
        val recordBefore = stateFile.record
        val shieldedContext = context(SyncModule.shielded, meter, log, waitsBeyondCommitted = waitsBeyondCommitted)
        val dustContext = context(SyncModule.dust, meter, log, waitsBeyondCommitted = waitsBeyondCommitted)
        val dustHalf = if (runDust) dust else null
        val shieldedHow = how.copy(callsPaths = !pathsCalled, allPaths = allPaths.contains(SyncModule.shielded))
        val dustHow = how.copy(allPaths = allPaths.contains(SyncModule.dust))
        journal.begin()
        var s: Result<ModuleUpdate<ShieldedSummary>>? = null
        var d: Result<ModuleUpdate<DustSummary>>? = null
        try {
            coroutineScope {
                val jobs = listOfNotNull(
                    if (runShielded) launch { s = outcome { updateShielded(shieldedContext, shielded, shieldedHow) } } else null,
                    if (dustHalf != null) launch { d = outcome { updateDust(dustContext, dustHalf, dustHow) } } else null,
                )
                // Each half ends, cancelled or not, before what it did is looked at.
                withContext(NonCancellable) { for (job in jobs) job.join() }
            }
        } catch (error: CancellationException) {
            // The run was cancelled: each half that ran ended with the cancellation as its failure.
        }
        val undo = ArrayList<() -> Unit>()
        var passed = false
        var shieldedResult: HalfResult<ModuleUpdate<ShieldedSummary>>? = null
        val sr = s
        if (sr != null) {
            val error = sr.exceptionOrNull()
            if (error == null) {
                shieldedResult = HalfResult.passed(sr.getOrThrow())
                passed = true
            } else {
                shieldedResult = if (error is TargetGone) HalfResult.gone(error) else HalfResult.failed(error)
                shielded.restore(shieldedBefore)
                undo.add { journal.rollback(prefix = shielded.prefix + "/") }
                undo.add { stateFile.update { it.copy(shielded = recordBefore.shielded) } }
            }
        }
        var dustResult: HalfResult<ModuleUpdate<DustSummary>>? = null
        val dr = d
        if (dust != null && dustBefore != null && dr != null) {
            val error = dr.exceptionOrNull()
            if (error == null) {
                dustResult = HalfResult.passed(dr.getOrThrow())
                passed = true
            } else {
                dustResult = if (error is TargetGone) HalfResult.gone(error) else HalfResult.failed(error)
                dust.restore(dustBefore)
                undo.add { journal.rollback(prefix = dust.prefix + "/") }
                undo.add { stateFile.update { it.copy(dust = recordBefore.dust) } }
            }
        }
        if (!passed) {
            // Nothing passed: storage goes back whole.
            try {
                journal.rollback()
            } catch (error: Exception) {
                log.add("storage could not be put back: ${describeError(error)}")
            }
            stateFile.restore(recordBefore)
        } else {
            for (step in undo) {
                try {
                    step()
                } catch (error: Exception) {
                    log.add("storage could not be put back: ${describeError(error)}")
                }
            }
            journal.commit()
        }
        return Pair(shieldedResult, dustResult)
    }

    /**
     * Keeps a report, and only the last 60: a wallet that syncs at every height makes one every few seconds. A sync's
     * (`sync`; not a read of where coins were spent) is kept apart too, as the last full or incremental sync, until the
     * next of its kind, and saved.
     */
    internal fun keep(report: SyncReport, sync: Boolean = true) {
        reports = (reports + report).takeLast(syncReportsKept)
        if (!sync) return
        if (report.kind == "first") lastFullSync = report else lastIncrementalSync = report
        saveReports()
    }

    /** Where the last full and incremental syncs' reports are saved. */
    internal val reportsKey: String get() = "$prefix/reports.json"

    /**
     * Saves the last full and incremental syncs' reports, on the caller's thread (a sync's, never the screens'). A write
     * that fails is not the sync's failure: the reports are shown from memory until the next launch.
     */
    private fun saveReports() {
        val data = runCatching {
            reportsJson.encodeToString(SavedReports.serializer(), SavedReports(full = lastFullSync, incremental = lastIncrementalSync)).toByteArray(Charsets.UTF_8)
        }.getOrNull() ?: return
        runCatching { journal.write(reportsKey, data) }
    }

    /**
     * Reads the reports an earlier session saved: none when there is no file (a build before this one saved none), or
     * one this build cannot read or whose format it does not know.
     */
    private fun loadReports() {
        val data = runCatching { journal.read(reportsKey) }.getOrNull() ?: return
        val saved = runCatching { reportsJson.decodeFromString(SavedReports.serializer(), data.toString(Charsets.UTF_8)) }.getOrNull() ?: return
        if (saved.format != SavedReports.currentFormat) return
        lastFullSync = saved.full
        lastIncrementalSync = saved.incremental
    }

    /** The last incremental update (`update`), in memory only: Details shows its requests beside the last syncs'. */
    var lastUpdate: SyncReport? = null
        private set

    /**
     * The latest height the wallet knows of: an answer's `X-Umbra-Height`, a sync's manifest, a topic message applied.
     * The delay before a private read is counted against it.
     */
    var heightSeen: Long? = null
        internal set

    /** Raises `heightSeen` to `height`. */
    internal fun see(height: Long?) {
        if (height == null) return
        heightSeen = maxOf(heightSeen ?: height, height)
    }

    /**
     * The height since which something found waits to be read privately: the oldest candidate of either half (one of
     * unknown height counts as found at 0), or a Dust chain to check; null when nothing waits.
     */
    val pendingSince: Long?
        get() {
            val heights = ArrayList<Long>()
            heights.addAll(shielded.state.candidates.map { it.foundHeight ?: 0 })
            val d = dust
            if (d != null) {
                heights.addAll(d.state.candidates.map { it.foundHeight ?: 0 })
                d.toCheckSince?.let { heights.add(it) }
            }
            return heights.minOrNull()
        }

    /** The height seen when a run's private read last failed; null once one passes. */
    internal var privateReadFailedAt: Long? = null

    /**
     * Whether the private read of what was found is due: something waits, and the wallet's delay (`readDelay` blocks)
     * has passed since the oldest of it was found. A private read that failed is not due again before a new height
     * arrives: the follower runs a due read at once, so a save that keeps failing would send reads back to back (spec
     * 00105, B6).
     */
    fun privateReadDue(): Boolean {
        val since = pendingSince ?: return false
        val failed = privateReadFailedAt
        if (failed != null && (heightSeen ?: 0) <= failed) return false
        val now = heightSeen ?: return true
        return now - since >= readDelay
    }

    /** Blocks left before the private read of what was found: 0 when it is due, null when nothing waits. */
    val readIn: Long?
        get() {
            val since = pendingSince ?: return null
            var left = heightSeen?.let { maxOf(0L, since + readDelay - it) } ?: 0L
            // A private read that failed waits for a new height (spec 00105, B6).
            val failed = privateReadFailedAt
            if (failed != null) left = maxOf(left, failed + 1 - (heightSeen ?: 0))
            return left
        }

    /**
     * One incremental update (specification FR-012, FR-013): the one path of a sync (`run`), its private read made only
     * once what was found is due after the wallet's delay (`privateReadDue`), at the target height `height` (a topic
     * message's: the next one in step, or the one that showed a missed height) or, with none, the server's height.
     * `readFiles` false: a topic message in step brought the files to `height` (the files it does not carry are read as
     * of it for the private read). Its report is of kind `update`, kept with the reports and as `lastUpdate`, never as a
     * sync's. Returns the entries each half's files gained, and whether the private read ran. Cancelled, it stops as a
     * sync does, keeps no report, and returns what it did.
     */
    suspend fun update(readFiles: Boolean, height: Long? = null): UpdateOutcome {
        var outcome = UpdateOutcome(shielded = 0, dust = 0, privateRead = false)
        try {
            withContext(Dispatchers.IO) {
                val meter = Meter()
                val log = LogLines()
                val startedAt = isoNow()
                val started = monotonicMilliseconds()
                val done = run(meter, log, sync = false, readFiles = readFiles, given = height)
                outcome = UpdateOutcome(shielded = done.gainedShielded, dust = done.gainedDust, privateRead = done.privateRead)
                // Cancelled: each half it interrupted went back; no report.
                if (!isActive) return@withContext
                val report = SyncReport(
                    startedAt = startedAt, wallMs = monotonicMilliseconds() - started, kind = "update", scanner = scanner.name,
                    phases = meter.phases, totals = meter.totals(), requests = meter.requests, shielded = null, dust = null,
                    unshielded = done.unshielded, log = log.all, error = if (done.errors.isEmpty()) null else done.errors.joinToString("; "),
                )
                keep(report, sync = false)
                lastUpdate = report
            }
        } catch (cancelled: CancellationException) {
            // The caller's coroutine cancelled: what the update did is returned all the same, as the Swift's update does.
        }
        return outcome
    }

    /** Notes the height since which a Dust chain waits for a check, when one does and none was noted (no request). */
    internal fun noteChainsToCheck() {
        val d = dust ?: return
        if (d.toCheckSince == null && runCatching { d.chainsToCheck(keys = keys) }.getOrNull() == true) d.toCheckSince = heightSeen ?: 0
    }

    /**
     * Saves the files the topic's messages grew and the state, between syncs; and the height the frames moved the
     * unshielded rows to.
     */
    fun saveFiles() {
        shielded.saveFiles()
        dust?.saveFiles()
        unshielded?.saveIfChanged()
    }

    /**
     * One read of the unshielded outputs: every page of `outputs` and the changes since for a wallet that holds none,
     * the changes since the synced height otherwise. It never throws: a server without the module leaves `served`
     * false, any other failure is the part's `problem`, and the shielded and Dust halves are not touched. Returns what
     * the read did, for a sync's report; null for a wallet that does not read them, and for a read that was cancelled
     * (the app's Logout), which changes nothing. Called from the wallet's owner, one call at a time, as a sync is; the
     * follower takes its end when the work it was part of ends (`Follow.synced`, `Follow.work`, `Follow.releaseFrames`).
     */
    suspend fun readUnshielded(meter: Meter = Meter()): UnshieldedSummary? {
        val half = unshielded ?: return null
        try {
            return withContext(Dispatchers.IO) {
                try {
                    val read = meter.phase("unshielded") { note ->
                        val done = umbra.wallet.readUnshielded(UnshieldedClient(base = server, transport = transport, meter = meter), half)
                        note(
                            "${if (done.kind == "outputs") "every output, then the changes since" else "the changes since the synced height"}: " +
                                "${done.rows} row${if (done.rows == 1L) "" else "s"} in ${done.pages} page${if (done.pages == 1L) "" else "s"}, " +
                                "at height ${done.height}",
                        )
                        done
                    }
                    half.served = true
                    half.problem = null
                    see(read.height)
                    // A transfer sent whose outputs now show spent, or that the chain can no longer take, frees its marks
                    // (the web wallet's `#settleSent("unshielded")` after a read).
                    settleSent(scope = SettleScope.unshielded)
                    UnshieldedSummary(served = true, read = read)
                } catch (error: UnshieldedNotServed) {
                    half.served = false
                    half.problem = null
                    UnshieldedSummary(served = false)
                } catch (error: Exception) {
                    if (error is CancellationException || !isActive) return@withContext null
                    // Whatever the failure's text holds, the report and the screens never show the address.
                    half.problem = describeError(error).replace(half.address, "…")
                    UnshieldedSummary(served = half.served, error = half.problem)
                }
            }
        } catch (cancelled: CancellationException) {
            // Cancelled (the app's Logout): nothing is returned, as the Swift's read returns nil.
            return null
        } finally {
            unshieldedReads += 1
        }
    }

    /**
     * The NIGHT rows a dApp's fee allowance counts, read where the wallet lacks what the draft of `transaction` needs
     * (spec 00105, Decisions 10 and 11; `withNightRows`, as the web wallet's `draftBalance` reads them): the block time
     * and the flag `registeredForDustGeneration` of the unspent NIGHT rows the draft counts (`readNightFields`, with the
     * library's draft at `now`, seconds since 1970, under `parameters` as the probe, `countsNightOf`). With `since` (the
     * NIGHT rows a first read left, `NightRowsRead.rows`), first one read of the routes as a catch-up for NIGHT a frame
     * missed (`readUnshielded`, which never throws: its failure stays the half's `problem`, as a sync's does), and nothing
     * more when the rows are still `since`, whatever changed them since the first read (a frame the follower applied
     * counts). Called from the wallet's owner, one call at a time, as a sync is; a wallet that does not read its rows reads
     * nothing.
     *
     * `hold` runs the read with the follower's frames held and applies them once it ends (the app model's; by default the
     * read alone). Once those frames are applied, the NIGHT rows are compared with those the read left: NIGHT a frame
     * held during the read brought differs (during the read before the draft, a catch-up the routes brought nothing to,
     * or one that changed other rows), and its fields are read then on the rows as they now are (the probe, then the
     * fill), once, with the frames held again; a catch-up whose rows then differ from `since` drafts again. A frame that
     * arrives during that read waits for the next request; a frame's row has no block time and no flag, so it is read
     * before the draft, which would refuse it for the flag. That read is not a sync: the bound of the syncs is unchanged.
     *
     * `hold` returns whether the read covers what the socket brought during it (`Follow.releaseFrames`). When it does not
     * (a frame that waited was lost with the socket, or still waits for the follower's own read), a catch-up reads the
     * routes once more, with the frames held again, before that comparison.
     *
     * Without `catchUp`, `since` is compared with the rows as they are, with no read of the routes: for a draft refused for
     * a row without its flag, which a frame applied after the first read brings.
     */
    suspend fun readNightRows(
        transaction: ByteArray,
        now: ULong,
        since: List<UnshieldedRow>?,
        catchUp: Boolean = true,
        parameters: JSONValue? = this.parameters,
        hold: suspend (read: suspend () -> Unit) -> Boolean = { it(); true },
    ): NightRowsRead {
        var read = NightRowsRead(changed = false, refusal = null, rows = since ?: emptyList())
        val covered = hold { read = readNightRowsHeld(transaction, now, since, catchUp, parameters) }
        val half = unshielded
        if (half == null || read.refusal != null) return read
        val again = since != null && catchUp && !covered
        if (!again && half.nightRows() == read.rows) return read
        val left = read
        hold {
            if (again) readUnshielded()
            if (half.nightRows() != left.rows) {
                // The rows as they are before this hold's own frames are applied: a later read compares with these.
                val fields = readNightRowsHeld(transaction, now, since = null, catchUp = false, parameters = parameters)
                read = NightRowsRead(
                    changed = if (since != null) fields.rows != since else left.changed || fields.changed, refusal = fields.refusal, rows = fields.rows,
                )
            }
        }
        return read
    }

    /** `readNightRows`'s read, with the follower's frames held. */
    private suspend fun readNightRowsHeld(
        transaction: ByteArray,
        now: ULong,
        since: List<UnshieldedRow>?,
        catchUp: Boolean,
        parameters: JSONValue?,
    ): NightRowsRead {
        val half = unshielded ?: return NightRowsRead(changed = false, refusal = null, rows = emptyList())
        if (since != null) {
            if (catchUp) readUnshielded()
            if (half.nightRows() == since) return NightRowsRead(changed = false, refusal = null, rows = since)
        }
        val read = withContext(Dispatchers.IO) {
            readNightFields(UnshieldedClient(base = server, transport = transport), half) { probed ->
                countsNightOf(keys = keys, network = network, parameters = parameters, transaction = transaction, unshielded = half, probed = probed, now = now)
            }
        }
        val after = half.nightRows()
        return NightRowsRead(changed = if (since != null) after != since else read.changed, refusal = read.refusal, rows = after)
    }

    /**
     * The unshielded rows and their marks are saved now: after a frame of the topic changed rows, and after a transfer
     * marked its outputs or took its marks off (`markSent`, `settleSent`).
     */
    internal fun unshieldedChanged() {
        unshielded?.save()
    }

    /** Reads, on demand, where the spent coins were spent (the nullifier table). Cancelled, it puts everything back and throws. */
    suspend fun readSpendPlaces(): SyncReport = withContext(Dispatchers.IO) {
        val meter = Meter()
        val log = LogLines()
        val startedAt = isoNow()
        val error = keepingStateOnFailure {
            umbra.wallet.readSpendPlaces(context(SyncModule.shielded, meter, log), shielded)
        }
        val report = SyncReport(
            startedAt = startedAt, kind = "incremental", scanner = scanner.name, phases = meter.phases, totals = meter.totals(),
            requests = meter.requests, shielded = null, dust = null, log = log.all, error = error,
        )
        keep(report, sync = false)
        report
    }

    /** The timings of the scan on this device, from the last `measureScan`. */
    var scanMeasurements: List<ScanMeasurement> = emptyList()
        private set

    /**
     * Times the scan on this device: the commitments file held, repeated to each size, with the wallet's own key.
     * Nothing is sent. Each scanner the wallet's scanner names is timed; the CPU's threads up to 100,000 entries, as the
     * web wallet's, which times WebGPU beyond them. Ported from `measureScan` of the web wallet's `src/wallet.ts`.
     */
    suspend fun measureScan(sizes: List<Long> = listOf(75_000, 250_000, 1_000_000)): List<ScanMeasurement> {
        val file = shielded.commitments
        if (file.isEmpty()) throw WalletError("no commitments file is held yet: sync first")
        val out = ArrayList<ScanMeasurement>()
        val scanners = scanner.measured()
        for (size in sizes) {
            val timed = scanners.filter { !(it.name.startsWith("cpu") && size > 100_000) }
            if (timed.isEmpty()) continue
            val entries = ByteArray(Math.multiplyExact(size, commitmentEntryBytes.toLong()).toInt())
            var at = 0
            while (at < entries.size) {
                val count = minOf(file.size, entries.size - at)
                file.copyInto(entries, destinationOffset = at, startIndex = 0, endIndex = count)
                at += count
            }
            for (each in timed) {
                val started = monotonicMilliseconds()
                val hits = each.scan(entries, keys = keys, progress = null)
                val ms = monotonicMilliseconds() - started
                out.add(ScanMeasurement(scanner = each.name, entries = size, ms = ms, microsecondsPerEntry = ms * 1000 / size.toDouble(), matches = hits.size.toLong()))
            }
        }
        scanMeasurements = out.toList()
        return out.toList()
    }

    /**
     * Follows new heights through the topics `shielded.generations` and `dust.generations`: each message's
     * bytes are appended to the files held and compared with the wallet's keys on the device, and what is found is read
     * privately once the wallet's delay has passed (`update`). A following that runs is stopped first. The owner opens
     * its socket (`Follow.run`) and runs its work.
     */
    fun follow(): Follow {
        stopFollowing()
        val follow = Follow(wallet = this)
        following = follow
        unshieldedFollowed = false
        return follow
    }

    /** Stops following: the socket closes, and its record is kept, as stopped, for the view. */
    fun stopFollowing() {
        val follow = following ?: return
        follow.stop()
        stoppedSocket = follow.socketView
        following = null
        unshieldedFollowed = false
    }

    /**
     * Drops everything this wallet stored for this server, the saved reports and the transfers sent with it, and stops
     * following. The reports held in memory stay, and are saved again with the next sync's; the transfers sent go (the
     * app's Full Sync drops what every server gave, so their records would mark coins of a state no longer held).
     */
    fun forget() {
        stopFollowing()
        filesAt = FilesAt()
        served = Served()
        shielded.forget()
        dust?.forget()
        unshielded?.reset()
        stateFile.delete()
        journal.delete(reportsKey)
        transfers = emptyList()
        journal.delete(transfersKey(prefix))
    }

    /** The wallet as the screens show it; the Dust is valued at `at`, milliseconds since 1970 (now by default). */
    fun view(at: Long = currentMilliseconds()): WalletView {
        val s = shielded
        val coins = s.state.coins.map { c ->
            val spend = c.spend
            val placed = spend as? SpendPlace.placed
            CoinView(
                position = c.position, commitment = c.commitment, nullifier = c.nullifier, type = c.type, nonce = c.nonce, value = c.value,
                spent = c.isSpent, spentHeight = placed?.height, spentTransaction = placed?.transactionIndex, foundAt = c.foundAt,
                pathHeight = c.pathHeight, sentIn = c.sentIn, groupReadFull = s.groups[c.position / groupSize]?.full == true,
            )
        }
        val d = dust
        return WalletView(
            walletId = keys.walletId(), server = server, network = network, addresses = keys.addressesView(network = network),
            genesis = s.state.manifest?.genesis, shieldedHeight = s.state.manifest?.height, shieldedBlockTime = s.state.manifest?.blockTime,
            entries = s.state.scanned, coins = coins, balances = s.balances(), pending = s.state.candidates.size.toLong(), dust = dustView(at = at),
            parameters = parameters, prover = prover, node = node, feeReady = if (d != null) feeChains(keys = keys, wallet = d).isNotEmpty() else false,
            tables = tables(), held = held(), padding = options.padding.rawValue, following = following?.status,
            socket = following?.socketView ?: stoppedSocket, readDelay = readDelay, readIn = readIn, sent = transfers,
            served = served, unshielded = unshieldedView(),
        )
    }

    /** The unshielded outputs as the screens show them; null for a wallet that does not read them. */
    private fun unshieldedView(): UnshieldedView? {
        val u = unshielded ?: return null
        val outputs = u.state.outputs.map { o ->
            UnshieldedOutputView(
                intentHash = o.row.intentHash, outputNo = o.row.outputNo, type = o.row.tokenType, value = o.row.value, height = o.row.height,
                txIndex = o.row.txIndex, blockTime = o.row.blockTime, spent = o.row.spentHeight != null, spentHeight = o.row.spentHeight,
                spentTransaction = o.row.spentTxIndex, sentIn = o.sentIn,
            )
        }
        val balances = u.balances().map { balance ->
            UnshieldedBalance(
                type = balance.type, value = balance.value,
                spendable = u.spendable(type = balance.type).fold("0") { sum, o -> addDecimal(sum, o.row.value) },
            )
        }
        val following = following
        return UnshieldedView(
            address = u.address, served = u.served, problem = u.problem, height = u.state.height, outputs = outputs, balances = balances,
            topic = following?.unshieldedSubscription ?: UnshieldedTopicState.none, inStep = following?.unshieldedInStep ?: false,
            lastRead = u.lastRead?.let { UnshieldedReadView(read = it.read, at = it.at) },
        )
    }

    /**
     * The Dust half as the screens show it, valued at `at` (milliseconds): each chain's last coin, what it is worth and
     * what an empty coin of it gains in a second.
     */
    private fun dustView(at: Long): DustView? {
        val d = dust ?: return null
        val owner = keys.dustPublicKey() ?: return null
        val parameters = d.state.manifest?.let { dustParameters(it) }
        val now = (at / 1000).toULong()
        var balance = "0"
        var cap = "0"
        val chains = ArrayList<ChainView>()
        for (chain in d.state.chains) {
            val parts = firstCoinRecordParts(chain.record)
            var value = "0"
            var perSecond = "0"
            if (parameters != null && parts.spentTime == null) {
                cap = addDecimal(cap, multiplyDecimal(parts.nightValue.toString(), parameters.nightDustRatio))
            }
            if (parameters != null) {
                value = chainValue(owner = owner, chain = chain, now = now, parameters = parameters)
                // An empty coin made now, valued a second later.
                perSecond = RustDust.updatedValue(
                    ctime = now, initialValue = "0", generation = generationInfo(owner = owner, record = chain.record),
                    now = now + 1u, parameters = parameters,
                )
            }
            balance = addDecimal(balance, value)
            val last = chain.last
            chains.add(
                ChainView(
                    index = chain.index, firstPosition = chain.first.mtIndex, position = last.mtIndex, steps = chain.steps.toLong(), status = chain.status.rawValue,
                    nightValue = parts.nightValue.toString(), nightSpentTime = parts.spentTime?.toString(), initialValue = last.initialValue,
                    ctime = isoString(milliseconds = last.ctime.toLong() * 1000), seq = last.seq.toLong(), nonce = decimalOfLittleEndian(last.nonce),
                    commitment = decimalOfLittleEndian(RustDust.commitment(qualified(last, owner = owner))), backingNight = last.backingNight,
                    value = value, perSecond = perSecond, commitmentPathHeight = chain.commitmentPathHeight, generationPathHeight = chain.generationPathHeight,
                    sentIn = chain.sentIn,
                ),
            )
        }
        return DustView(
            height = d.state.manifest?.height, blockTime = d.state.manifest?.blockTime, eraFirstHeight = d.state.manifest?.eraFirstHeight,
            chains = chains.toList(), balance = balance, cap = cap, at = isoString(milliseconds = at), pending = d.state.candidates.size.toLong(),
        )
    }

    private fun tables(): List<TableView> {
        val out = ArrayList<TableView>()
        for (manifest in listOfNotNull(shielded.state.manifest, dust?.state?.manifest)) {
            for (name in manifest.presentNames) {
                if (!manifest.servesTable(name)) continue
                val entry = manifest.names[name]!!
                val records = entry.entries ?: entry.leaves
                    ?: (if (name == "paths") manifest.names["commitments"]?.entries else if (name == "generation-paths") manifest.names["first-coins"]?.entries else null)
                out.add(
                    TableView(
                        module = manifest.module.rawValue, name = name, records = records, tables = entry.tables!!, rows = entry.rows!!,
                        cols = entry.cols!!, requestBytes = manifest.profile.requestBytes(rows = entry.rows!!),
                        answerBytes = manifest.profile.answerBytes(cols = entry.cols!!),
                    ),
                )
            }
        }
        return out.toList()
    }

    private fun held(): List<HeldBytes> {
        val s = shielded
        val out = arrayListOf(
            HeldBytes("shielded: commitments file", s.commitments.size.toLong()),
            HeldBytes("shielded: nullifier file", s.nullifiers.size.toLong()),
            HeldBytes("shielded: group roots", s.roots.size.toLong()),
            HeldBytes("shielded: masks", s.masks.heldBytes),
            HeldBytes("shielded: group records read", s.groups.values.sumOf { it.record.size.toLong() }),
        )
        val d = dust
        if (d != null) {
            out.add(HeldBytes("dust: first-coins map", d.map.size.toLong()))
            out.add(HeldBytes("dust: spend file", d.spendsFile.size.toLong()))
            out.add(HeldBytes("dust: group roots of both trees", (d.roots.size + d.generationRoots.size).toLong()))
            out.add(HeldBytes("dust: masks", d.masks.heldBytes))
        }
        // As the web wallet counts them: about 120 bytes a row.
        val u = unshielded
        if (u != null) out.add(HeldBytes("unshielded: output rows", u.state.outputs.size.toLong() * 120))
        return out.toList()
    }
}

/** A chain whose last coin can pay a fee now, with what it is worth at the declared time. */
data class FeeChain(
    val chain: DustChain,
    /** Specks at `ctime`. */
    val value: String,
    /** The declared time a fee paid with it takes: the last Dust sync's block time, seconds since 1970. */
    val ctime: ULong,
    val height: Long,
)

/**
 * The chains whose last coin can pay a fee now, as midnight-wallet's pool holds them: in ascending generation index,
 * those worth 0 included. Each is checked at the last sync, not spent by a transfer sent or held by a dApp's transaction
 * (both mark it, `sentIn`), both its paths read at the last sync's height, its coin made before that height's block
 * time; all are valued at that one time. The Rust library's drafts take them all and choose which pay (spec 00105, F1).
 * Ported from `feeChains` of the web wallet's `src/send/dust.ts` (the rest of that file is sending, phase 8 of the plan).
 */
fun feeChains(keys: WalletKeys, wallet: DustWallet): List<FeeChain> {
    val m = wallet.state.manifest ?: return emptyList()
    val owner = keys.dustPublicKey() ?: return emptyList()
    val ctime = millisecondsOf(iso = m.blockTime)
    val parameters = dustParameters(m)
    val out = ArrayList<FeeChain>()
    for (chain in wallet.state.chains) {
        if (chain.status != DustChainStatus.checked || chain.sentIn != null) continue
        if (chain.commitmentPath == null || chain.generationPath == null) continue
        if (chain.commitmentPathHeight != m.height || chain.generationPathHeight != m.height) continue
        if (chain.last.ctime.toLong() * 1000 > ctime) continue
        val value = chainValue(owner = owner, chain = chain, now = (ctime / 1000).toULong(), parameters = parameters)
        out.add(FeeChain(chain = chain, value = value, ctime = (ctime / 1000).toULong(), height = m.height))
    }
    return out.sortedBy { it.chain.index }
}

/** Something a draft would use that is not synced (Decision 8 of spec 00105): its module, and what it is and why, in words. */
data class Unsynced(val module: SyncModule, val why: String)

/** The entry of a module the server does not serve (`404`): it cannot be synced. */
internal fun notServedWhy(module: SyncModule): String =
    if (module == SyncModule.shielded) {
        "the server does not serve mod-shielded (404): the coins cannot be synced"
    } else {
        "the server does not serve mod-dust (404): the Dust chains cannot be synced"
    }

/** The entry of a Dust half no private read of which passed yet. */
internal const val dustNotSyncedYet = "the wallet's Dust has not synced yet"

/**
 * What a draft uses that is still not synced after the syncs for its paths (`Wallet.syncFor`): each coin or chain and
 * why, the syncs run, and the last one's failure (null when it passed).
 */
class NotSynced(val missing: List<Unsynced>, val syncs: Int, val failed: String?) : Exception() {
    /** Each coin (by position) or chain (by generation index) and why, the syncs and the last one's failure. */
    override val message: String
        get() = missing.joinToString("; ") { it.why } + after(failed?.let { "; the last failed: $it" } ?: "")

    /**
     * The same for a dApp's page, which is not told the positions of the wallet's coins or the indexes of its Dust
     * chains, nor a sync's failure (it may name them): how many of each are not synced, a module not served, the syncs,
     * and whether the last failed.
     */
    val forPage: String
        get() {
            // The entries that name no coin and no chain.
            val plain = listOf(notServedWhy(SyncModule.shielded), notServedWhy(SyncModule.dust), dustNotSyncedYet)
            val parts = missing.map { it.why }.filter { it in plain }.toMutableList()
            val named = missing.filter { it.why !in plain }
            val coins = named.count { it.module == SyncModule.shielded }
            val chains = named.count { it.module == SyncModule.dust }
            if (coins > 0) parts.add("$coins coin${if (coins == 1) "" else "s"} not synced")
            if (chains > 0) parts.add("$chains Dust chain${if (chains == 1) "" else "s"} not synced")
            return parts.joinToString("; ") + after(if (failed == null) "" else ", the last of which failed")
        }

    override fun toString(): String = message

    private fun after(last: String): String = if (syncs == 0) "" else " (after $syncs sync${if (syncs == 1) "" else "s"} for the paths$last)"
}

/**
 * A module's answer that the server does not serve it: `404` in the core's envelope (no module route answers the path,
 * or a file route of no module). The web wallet's `notServed`.
 */
internal fun notServed(error: Throwable): Boolean = (error as? RouteAnswerError.server)?.status == 404

/** What a throwing body gave, as a value: its cancellation too, so a half that was stopped goes back. */
internal suspend fun <T> outcome(body: suspend () -> T): Result<T> =
    try {
        Result.success(body())
    } catch (error: Throwable) {
        Result.failure(error)
    }

/** The time now as `toISOString` writes it: `2026-11-30T12:34:56.789Z`. */
internal fun isoNow(): String = isoString(milliseconds = currentMilliseconds())

/** Milliseconds since 1970 now, as JavaScript's `Date.now()`. */
fun currentMilliseconds(): Long = System.currentTimeMillis()

/** A time in milliseconds since 1970 as `toISOString` writes it: `2026-11-30T12:34:56.789Z`. */
fun isoString(milliseconds: Long): String {
    val seconds = Math.floorDiv(milliseconds, 1000L)
    val ms = milliseconds - seconds * 1000
    val t = LocalDateTime.ofEpochSecond(seconds, 0, ZoneOffset.UTC)
    return String.format(
        Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d.%03dZ", t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second, ms,
    )
}

/** Milliseconds since 1970 of a time as `Date.parse` reads `2026-12-01T01:42:30Z` or `2026-12-01T01:42:30.123Z`. */
fun millisecondsOf(iso: String): Long {
    val time = runCatching { OffsetDateTime.parse(iso, DateTimeFormatter.ISO_OFFSET_DATE_TIME) }.getOrNull()
        ?: throw WalletError("not a time: $iso")
    val instant = time.toInstant()
    return instant.epochSecond * 1000 + Math.round(instant.nano / 1_000_000.0)
}

/** A non-negative integer of little-endian bytes in decimal, as JavaScript's `bigint.toString()`. */
fun decimalOfLittleEndian(bytes: ByteArray): String = BigInteger(1, bytes.reversedArray()).toString()

/** Compares two non-negative decimal integers: negative, zero or positive. */
internal fun compareDecimal(a: String, b: String): Int {
    val x = a.trimStart('0')
    val y = b.trimStart('0')
    if (x.length != y.length) return if (x.length < y.length) -1 else 1
    return if (x == y) 0 else if (x < y) -1 else 1
}

/** A JSON value as JavaScript's `String(value)` writes it in a template. */
internal fun jsString(value: JSONValue): String = when (value) {
    is JSONValue.String -> value.value
    is JSONValue.Number -> value.value.text
    is JSONValue.Bool -> if (value.value) "true" else "false"
    JSONValue.Null -> "null"
    else -> value.compactText
}
