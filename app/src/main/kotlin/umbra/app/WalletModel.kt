// The wallet's model: one object that owns the open wallet and takes the requests of the web wallet's `src/worker.ts`
// (open, configure, sync, history, measure the scan, view, follow, unfollow, close, forget) and an incremental update
// (`update`), one at a time in the order they came, and answers each with the state the screens draw; and Logout's,
// ahead of the line. Its state is reached on one thread at a time (a dispatcher of its own, off the main thread), as
// the iOS actor's: a request that suspends (a sync's requests) lets the next call in, and waits for its turn again.
//
// Logout does not wait for what runs. In this order: the stores of the wallets opened since the last Logout are closed
// (`ClosableStorage`: from then on nothing of the wallet is read or written, whatever is still ending, and the close
// waits only for a write already under way); the following stops (its socket closes); every request that runs or waits
// in the line, and the follower's work, is cancelled (a sync's or an update's HTTP requests end at once, a wait on a
// `409` ends, the CPU scan stops after its piece); the wallet goes; then everything the app's folder holds for the
// wallet is deleted. A request that was waiting does nothing when its turn comes. Its caller gets an error ("the
// request was cancelled") where the iOS app's gets `CancellationError`: a `CancellationException` reaching a caller
// that was not cancelled would end the caller's own coroutine without a word. The next request (a Restore of the same
// words, say) waits in the line for the cancelled ones to end, so it never runs beside them.
//
// The secret reaches it once, at open, and is not kept here: the keys stay in the Rust library behind the wallet's
// `WalletKeys`, and the Keystore holds the secret (`KeyStore`). A move to another server or other options
// (`configure`) reuses the keys the wallet holds. What a sync stores goes to the app's no-backup folder (`FileStorage`,
// `AppFolders`), or to memory when the configuration keeps nothing.
//
// The scan: the CPU's cores, one scanner for every wallet the model opens (the iOS app's Metal scan is not ported).
//
// Sending (plan 00068, phase 5; unshielded transfers, spec 00099 Part 3): a transfer's steps that touch the wallet (its
// draft, the marks on the coins or unshielded outputs it spends, its record) run in the same line of requests
// (`inLine`), and so do the syncs for the paths of what a draft uses (`syncFor`, `draftSynced`, Decision 8 of spec
// 00105), of which the follower is told as of a sync; the rest (the proofs, the check, the node) is the Send sheet's
// (`TransferModel`).
//
// Following new heights: `follow` starts the wallet's `Follow` and its socket's loop on the model's thread, so the frames
// and the requests take the wallet in turn. A sync runs on its user's request. The follower's own work, an incremental
// update (the files' tails, the scan, a manifest to get back in step, the private read of what was found once the
// wallet's delay has passed), joins the line of requests. The follower is told of every sync, and holds the frames that
// arrive during it, during its own work, a return's update, the read of where coins were spent or the scan's
// measurement. After each frame the screens are told (`onChange`): the whole state when the wallet is idle, the socket's
// record alone while an operation runs on it (its view is not read then). `unfollow` stops at once, ahead of the line,
// as the web wallet's Stop WebSocket does.
//
// Every address the wallet is opened or moved to is checked first: plain HTTP goes only to a local address
// (`plainTextRefusal`).
//
// Ported from the iOS wallet's App/UmbraWalletApp/WalletModel.swift.

package umbra.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import umbra.wallet.ClosableStorage
import umbra.wallet.DraftedDappBalance
import umbra.wallet.DraftedTransfer
import umbra.wallet.DraftedUnshieldedTransfer
import umbra.wallet.SentTransfer
import umbra.wallet.CoreScanner
import umbra.wallet.Follow
import umbra.wallet.NightRowsRead
import umbra.wallet.UnshieldedRow
import umbra.wallet.FollowingStatus
import umbra.wallet.MemoryStorage
import umbra.wallet.NotSynced
import umbra.wallet.PhaseCost
import umbra.wallet.ScanMeasurement
import umbra.wallet.Scanner
import umbra.wallet.SocketView
import umbra.wallet.Storage
import umbra.wallet.SyncReport
import umbra.wallet.UnshieldedView
import umbra.wallet.Unsynced
import umbra.wallet.Wallet
import umbra.wallet.WalletOptions
import umbra.wallet.WalletView
import umbra.wallet.currentMilliseconds
import umbra.wallet.draft
import umbra.wallet.draftDappBalance
import umbra.wallet.draftDappBalanceBeforeSync
import umbra.wallet.draftUnshielded
import umbra.wallet.markSent
import umbra.wallet.record
import umbra.wallet.secretOpensWallet
import uniffi.ps_client.TransferRequest

/**
 * A request to the model: the web wallet's worker's, without the scan's ports (the scan's threads are the wallet's
 * own); a transfer's steps go through `inLine`. The iOS app's scan choice is not one of their fields: the scan is the
 * CPU's.
 */
sealed class WalletRequest {
    /** Opens the wallet of `secret`; the secret is not written by `toString`. */
    class open(val server: String, val secret: String, val options: WalletOptions, val persist: Boolean) : WalletRequest() {
        override fun toString(): String = "open(server=$server)"
    }

    /**
     * Moves the open wallet to another server or other options, with the keys it holds: no secret is given again.
     * `sameStore`: over the store the open wallet uses (the Wallet screen's unshielded switch), so what it holds stays
     * even when nothing is kept on the device; otherwise over a store of `persist`'s kind, as at an open.
     */
    class configure(val server: String, val options: WalletOptions, val persist: Boolean, val sameStore: Boolean = false) : WalletRequest() {
        override fun toString(): String = "configure(server=$server)"
    }

    data object sync : WalletRequest()

    /**
     * An incremental update (the return to the app after a minute away): the files' tails, the scan, and the private
     * read of what it found once the wallet's delay has passed.
     */
    data object update : WalletRequest()

    data object history : WalletRequest()

    data object measureScan : WalletRequest()

    data object view : WalletRequest()

    data object follow : WalletRequest()

    data object unfollow : WalletRequest()

    data object close : WalletRequest()

    /**
     * Drops everything synced for the open wallet, the wallet `walletId`: what it holds, and every store the app's
     * folder holds for it, from every server. The keys stay.
     */
    data class forget(val walletId: String) : WalletRequest()

    /**
     * Ahead of the line: cancels what runs and waits, closes the wallet and deletes everything the app's folder holds
     * for the wallet `walletId`, from every server, with nothing of the cancelled work written after it.
     */
    data class logout(val walletId: String) : WalletRequest()
}

/** What the screens draw: the wallet's view, its reports, and what the model knows of it. */
data class WalletState(
    val view: WalletView,
    val reports: List<SyncReport>,
    /**
     * The last full sync's report and the last incremental sync's, kept apart from the 60 `reports` (they can be older
     * than all of them) and saved with the wallet's data, so they show at a launch before any sync ends.
     */
    val lastFull: SyncReport?,
    val lastIncremental: SyncReport?,
    /** The last incremental update, in memory only. */
    val lastUpdate: SyncReport?,
    val synced: Boolean,
    val scanner: String,
    /** How the scan was prepared at this launch, or why it is not used; null for the CPU's, which needs nothing. */
    val scanSetup: String?,
    val scanMeasurements: List<ScanMeasurement>,
    /** Rises with every state the model makes: the screens keep the latest, whatever order they arrive in. */
    val version: Int,
) {
    /** The same state with the following's status and the socket's record of a later moment. */
    fun with(following: FollowingStatus?, socket: SocketView?, version: Int): WalletState =
        copy(view = view.with(following = following, socket = socket), version = version)
}

/** An open wallet as the model drives it: the live `Wallet`, or the fixtures of the UI tests (which do not follow). */
interface OpenWallet {
    fun currentState(version: Int, scanSetup: String?): WalletState

    /** A sync; cancelled, it throws `CancellationException` and keeps no report. */
    suspend fun syncNow(progress: ((List<PhaseCost>) -> Unit)?): SyncReport

    /** An incremental update: the files' tails, the scan, the private read once due. */
    suspend fun updateFiles()

    suspend fun readSpends(): SyncReport

    suspend fun timeScan()

    fun forgetData()

    /** The same keys against another server, with other options or another scan. */
    fun moved(server: String, options: WalletOptions, storage: Storage, scanner: Scanner): OpenWallet

    // Sending.

    /** When the last sync that passed ended, milliseconds since 1970; null before one. */
    val syncedAt: Long?

    /** Whether the last sync read the ledger parameters a transfer's fee is priced with. */
    val hasParameters: Boolean

    /** The time a transfer is dated at, milliseconds since 1970: now (the transfer fixture's own time in the UI tests). */
    fun transferNow(): Long

    /**
     * What a draft would use that is not synced (Decision 8 of spec 00105): the coins of a shielded transfer of
     * `request`, and the Dust; null `request` for the Dust alone (a NIGHT transfer, a dApp's fee).
     */
    fun notSynced(request: TransferRequest?): List<Unsynced>

    /**
     * The syncs for the paths of what `notSynced` lists, at most `Wallet.pathSyncs` with the `after` already run for the
     * same draft: how many ran in all; throws `NotSynced` when something is still not synced after them.
     */
    suspend fun syncFor(request: TransferRequest?, after: Int): Int

    /** The unproved transaction of a transfer of `request` from the last sync, at `now` (seconds since 1970). */
    fun draft(request: TransferRequest, now: ULong): DraftedTransfer

    /**
     * The unproved transaction of an unshielded transfer of `request` from the unshielded outputs last read, at `now`
     * (seconds since 1970).
     */
    fun draftUnshielded(request: TransferRequest, now: ULong): DraftedUnshieldedTransfer

    /**
     * Marks the coins (by position), the unshielded outputs (by "intent hash/output number") and the Dust chains (by
     * generation index) a transfer spends with its hash, or takes the marks off (`hash` null).
     */
    fun markSent(hash: String?, positions: List<Long>, outputs: List<String>, chains: List<Long>)

    /** Keeps a transfer's record (a new one, or one with the same hash replaced). */
    fun record(transfer: SentTransfer)

    // A dApp's transaction (spec 00104, Part 4).

    /**
     * The Dust fee of a dApp's proven, unbound `transaction`, drafted from the last sync at `now` (seconds since 1970);
     * throws a `ConnectorError`.
     */
    fun draftDappBalance(transaction: ByteArray, now: ULong): DraftedDappBalance

    /**
     * The same before any sync for the paths (spec 00105, Decisions 6 and 8; `Wallet.draftDappBalanceBeforeSync`): null
     * when the fee takes a Dust chain while something is not synced; a fee the Dust the transaction carries pays whole
     * takes none, and is drafted then.
     */
    fun draftDappBalanceBeforeSync(transaction: ByteArray, now: ULong): DraftedDappBalance?

    /**
     * The NIGHT rows the draft of a dApp's `transaction` counts toward a fee allowance, read where they lack their block
     * time or flag, after a catch-up of the routes when given `since`, the rows a first read left (spec 00105, Decisions
     * 10 and 11; `Wallet.readNightRows`): whether they changed, the refusal, `InternalError`, of a read that failed, and
     * the rows after it; without `catchUp` the rows are only compared with `since`. `hold` runs each read with the
     * follower's frames held, applies them once it ends, and says whether the read covers what the socket brought
     * meanwhile.
     */
    suspend fun readNightRows(transaction: ByteArray, now: ULong, since: List<UnshieldedRow>?, catchUp: Boolean, hold: suspend (read: suspend () -> Unit) -> Boolean): NightRowsRead
}

/** The live `Wallet` as an `OpenWallet` (the Swift's `extension Wallet: OpenWallet`). */
class LiveWallet(val wallet: Wallet) : OpenWallet {
    override fun currentState(version: Int, scanSetup: String?): WalletState =
        WalletState(
            view = wallet.view(), reports = wallet.reports, lastFull = wallet.lastFullSync, lastIncremental = wallet.lastIncrementalSync,
            lastUpdate = wallet.lastUpdate, synced = wallet.synced, scanner = wallet.scanner.name, scanSetup = scanSetup,
            scanMeasurements = wallet.scanMeasurements, version = version,
        )

    override suspend fun syncNow(progress: ((List<PhaseCost>) -> Unit)?): SyncReport = wallet.sync(progress)

    override suspend fun updateFiles() {
        wallet.update(readFiles = true)
    }

    override suspend fun readSpends(): SyncReport = wallet.readSpendPlaces()

    override suspend fun timeScan() {
        wallet.measureScan()
    }

    override fun forgetData() = wallet.forget()

    override fun moved(server: String, options: WalletOptions, storage: Storage, scanner: Scanner): OpenWallet =
        LiveWallet(Wallet.withKeys(server = server, keys = wallet.keys, options = options, storage = storage, scanner = scanner))

    override val syncedAt: Long? get() = wallet.syncedAt

    override val hasParameters: Boolean get() = wallet.parameters?.get("parameters")?.string != null

    override fun transferNow(): Long = currentMilliseconds()

    override fun notSynced(request: TransferRequest?): List<Unsynced> = wallet.notSynced(request)

    override suspend fun syncFor(request: TransferRequest?, after: Int): Int = wallet.syncFor(request, after = after)

    override fun draft(request: TransferRequest, now: ULong): DraftedTransfer = wallet.draft(request, now)

    override fun draftUnshielded(request: TransferRequest, now: ULong): DraftedUnshieldedTransfer = wallet.draftUnshielded(request, now)

    override fun markSent(hash: String?, positions: List<Long>, outputs: List<String>, chains: List<Long>) =
        wallet.markSent(hash, positions = positions, outputs = outputs, chains = chains)

    override fun record(transfer: SentTransfer) = wallet.record(transfer)

    override fun draftDappBalance(transaction: ByteArray, now: ULong): DraftedDappBalance = wallet.draftDappBalance(transaction, now)

    override fun draftDappBalanceBeforeSync(transaction: ByteArray, now: ULong): DraftedDappBalance? =
        wallet.draftDappBalanceBeforeSync(transaction, now)

    override suspend fun readNightRows(
        transaction: ByteArray,
        now: ULong,
        since: List<UnshieldedRow>?,
        catchUp: Boolean,
        hold: suspend (read: suspend () -> Unit) -> Boolean,
    ): NightRowsRead = wallet.readNightRows(transaction = transaction, now = now, since = since, catchUp = catchUp, hold = hold)
}

/**
 * The same view with the following's status and the socket's record replaced, and the unshielded topic's state with
 * them; every other field kept (the delay and the blocks left before a private read, the transfers sent, the modules
 * served among them).
 */
fun WalletView.with(following: FollowingStatus?, socket: SocketView?): WalletView =
    copy(following = following, socket = socket, unshielded = unshielded?.with(socket = socket))

/**
 * The same view with the topic's state of a later moment of the socket; nothing else changes while the wallet's view is
 * not read.
 */
fun UnshieldedView.with(socket: SocketView?): UnshieldedView = if (socket == null) this else copy(topic = socket.unshieldedTopic)

class ModelError(val description: String) : Exception(description) {
    override fun toString(): String = description
}

/** What an invalid secret is told, before anything is derived. */
const val invalidSecretMessage = "The words are not a valid BIP-39 mnemonic: a word is mistyped or missing. Nothing was derived."

@OptIn(ExperimentalCoroutinesApi::class)
class WalletModel(
    /** Opens the fixture wallets instead of a live one (the UI tests; debug builds only). */
    private val fixture: Boolean = false,
) {
    /** The model's thread: one task at a time, the iOS actor's executor. Its work may block (files, the Rust library). */
    private val confined = Dispatchers.IO.limitedParallelism(1)

    /** Where the requests and the following run: the model's own, so a caller that goes away cancels nothing. */
    private val scope = CoroutineScope(SupervisorJob() + confined + CoroutineExceptionHandler { _, _ -> })

    private var wallet: OpenWallet? = null

    /** The last request's task: the next one waits for it, so requests run one at a time, in order. */
    private var tail: Job? = null
    private var version = 0

    /** The socket's loop while following. */
    private var followLoop: Job? = null

    /** Whether an operation that suspends runs on the wallet: its view is not read meanwhile. */
    private var busy = false
    private var changed: ((WalletState) -> Unit)? = null

    /** The scan on the CPU's cores, given to every wallet the model opens. */
    val cpu: Scanner = CoreScanner()

    /** Rises at each Logout: a request made before it does nothing when its turn comes. */
    private var generation = 0

    /** How to cancel each request that runs or waits in the line, and the follower's work, by number: Logout cancels them. */
    private val running = HashMap<Int, () -> Unit>()
    private var numbered = 0

    /** The stores of the wallets opened since the last Logout, which Logout closes before it deletes what they held. */
    private val stores = ArrayList<ClosableStorage>()

    /** The store the open wallet uses. */
    private var openStore: Storage? = null

    /** The last state made, for the socket's record to be laid over while the wallet's view is not read. */
    private var last: WalletState? = null

    private val live: Wallet? get() = (wallet as? LiveWallet)?.wallet

    /** Where the screens are told of what following changes: a frame, a sync the follower asked for. On the model's thread. */
    suspend fun onChange(handler: (WalletState) -> Unit) {
        withContext(confined) { changed = handler }
    }

    /**
     * Runs `request` after every request made before it. `phases` is given a sync's phases while it runs. `unfollow`
     * and `logout` run at once. A caller cancelled while it waits cancels nothing: the request goes on in the line.
     */
    suspend fun handle(request: WalletRequest, phases: ((List<PhaseCost>) -> Unit)? = null): WalletState? = withContext(confined) {
        if (request is WalletRequest.unfollow) {
            val follow = live?.following
            stopFollowing()
            if (wallet == null) return@withContext null
            // An operation running on the wallet changes it on another thread (the library's `Dispatchers.IO`): its view
            // is not read then, and the last state is given with the stopped socket laid over, as `publish` does.
            val current = last
            if (busy && current != null) {
                version += 1
                val next = current.with(following = null, socket = follow?.socketView ?: current.view.socket, version = version)
                last = next
                return@withContext next
            }
            return@withContext state()
        }
        if (request is WalletRequest.logout) return@withContext logout(request.walletId)
        val previous = tail
        val made = generation
        val number = nextNumber()
        // Started even when cancelled before its turn (Logout), so that it waits for the requests before it to end.
        val task = scope.async(start = CoroutineStart.ATOMIC) {
            try {
                withContext(NonCancellable) { previous?.join() }
                stillAsked(made)
                run(request, phases)
            } finally {
                running.remove(number)
            }
        }
        running[number] = { task.cancel() }
        tail = task
        awaitTurn(task)
    }

    /**
     * The request's outcome. Cancelled by a Logout, it is an error of the request; the caller's own cancellation goes on
     * as it is.
     */
    private suspend fun <T> awaitTurn(task: Deferred<T>): T = try {
        task.await()
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw ModelError("the request was cancelled")
    }

    private fun nextNumber(): Int {
        numbered += 1
        return numbered
    }

    /** Throws `CancellationException` when a Logout came after the request was made, or its task was cancelled. */
    private suspend fun stillAsked(made: Int) {
        if (generation != made || !currentCoroutineContext().isActive) throw CancellationException("the request was cancelled")
    }

    /**
     * The store a wallet is opened over: the app's folder, or memory when nothing is kept; behind a store Logout
     * closes.
     */
    private fun storage(persist: Boolean): Storage {
        val store = ClosableStorage(base = if (persist) AppFolders.walletStorage() else MemoryStorage())
        stores.add(store)
        return store
    }

    private fun state(): WalletState {
        val wallet = wallet ?: throw ModelError("no wallet is open")
        version += 1
        val next = wallet.currentState(version = version, scanSetup = null)
        last = next
        return next
    }

    /** Refuses an address the app does not send to in plain text, before anything is asked of it. */
    private fun checkAddress(server: String) {
        plainTextRefusal(server)?.let { throw ModelError(it) }
    }

    private suspend fun run(request: WalletRequest, phases: ((List<PhaseCost>) -> Unit)?): WalletState? {
        when (request) {
            is WalletRequest.open -> {
                stopFollowing()
                wallet = null
                openStore = null
                // Refused before anything is derived (the Rust library checks it again before it derives).
                if (!secretOpensWallet(request.secret)) throw ModelError(invalidSecretMessage)
                checkAddress(request.server)
                if (fixture) {
                    // The transfer fixture keeps what it holds as a live wallet does.
                    val store = storage(request.persist)
                    val opened = Fixtures.openWallet(server = request.server, options = request.options) { store }
                    if (opened != null) {
                        wallet = opened
                        openStore = store
                        return state()
                    }
                }
                val store = storage(request.persist)
                wallet = LiveWallet(
                    Wallet.open(server = request.server, secret = request.secret, options = request.options, storage = store, scanner = cpu),
                )
                openStore = store
                return state()
            }
            is WalletRequest.configure -> {
                val open = wallet ?: throw ModelError("no wallet is open")
                checkAddress(request.server)
                stopFollowing()
                val store = if (request.sameStore) openStore ?: storage(request.persist) else storage(request.persist)
                wallet = open.moved(server = request.server, options = request.options, storage = store, scanner = cpu)
                openStore = store
                return state()
            }
            WalletRequest.sync -> {
                sync(progress = phases)
                return state()
            }
            WalletRequest.update -> {
                val wallet = wallet ?: throw ModelError("no wallet is open")
                held { wallet.updateFiles() }
                return state()
            }
            WalletRequest.history -> {
                val wallet = wallet ?: throw ModelError("no wallet is open")
                held { wallet.readSpends() }
                return state()
            }
            WalletRequest.measureScan -> {
                val wallet = wallet ?: throw ModelError("no wallet is open")
                held { wallet.timeScan() }
                return state()
            }
            WalletRequest.view -> return state()
            WalletRequest.follow -> {
                startFollowing()
                return state()
            }
            WalletRequest.unfollow -> {
                stopFollowing()
                return state()
            }
            WalletRequest.close -> {
                stopFollowing()
                wallet = null
                openStore = null
                return null
            }
            is WalletRequest.forget -> {
                stopFollowing()
                wallet?.forgetData()
                Wallet.deleteStored(walletId = request.walletId, storage = AppFolders.walletStorage())
                return state()
            }
            is WalletRequest.logout -> return logout(request.walletId)
        }
    }

    /**
     * An operation that suspends on the wallet, with the follower's frames held while it runs. Returns whether its read of
     * the unshielded routes covers what the socket brought meanwhile (`Follow.releaseFrames`).
     */
    private suspend fun held(body: suspend () -> Unit): Boolean {
        val follow = live?.following
        var covered = true
        follow?.holdFrames()
        busy = true
        try {
            body()
        } finally {
            busy = false
            follow?.let { covered = it.releaseFrames() }
        }
        return covered
    }

    /**
     * Logout, ahead of the line (see the file's description): the stores closed first, so neither the follower's stop
     * (which saves the files its messages grew) nor a cancelled sync putting back what it interrupted writes anything;
     * then the following stopped, every request and the follower's work cancelled, the wallet's native keys freed, the
     * wallet gone, and everything the app's folder holds for the wallet deleted.
     */
    private fun logout(walletId: String): WalletState? {
        generation += 1
        for (store in stores) store.close()
        stores.clear()
        openStore = null
        stopFollowing()
        for (cancel in running.values.toList()) cancel()
        running.clear()
        // The native keys freed now, not when the collector runs (the Swift's ARC frees them as the wallet goes): a call
        // still running in cancelled work ends first, and one after fails.
        live?.keys?.close()
        wallet = null
        last = null
        busy = false
        Wallet.deleteStored(walletId = walletId, storage = AppFolders.walletStorage())
        return null
    }

    /**
     * Runs `body` on the open wallet after every request made before it, as `handle` runs a request: a transfer's draft,
     * the marks on its coins, its record. A result nobody takes (the caller cancelled while it waited, or Logout came
     * while `body` ran) goes to `dropped` at once, so that what it holds (a draft's secrets) is cleared then, not when it
     * is collected (the Swift's holder is cleared by its `deinit` as soon as it is let go).
     */
    suspend fun <T> inLine(dropped: (T) -> Unit = {}, body: (OpenWallet) -> T): T = lined(dropped) { wallet, _ -> body(wallet) }

    /**
     * The syncs a transfer or a dApp's fee runs, after every request made before it, for the paths of what its draft
     * uses (Decision 8 of spec 00105; `OpenWallet.syncFor`): how many ran in all, `after` (the syncs already run for the
     * same draft) included, none when everything is synced; throws `NotSynced` when something is still not synced after
     * them. Cancelled (Logout), it throws as `inLine` does.
     */
    suspend fun syncFor(request: TransferRequest?, after: Int = 0): Int = synced(request, after, dropped = {}) { }.first

    /**
     * The NIGHT rows the draft of a dApp's `transaction` counts, read after every request made before it, with the
     * follower's frames held while it reads (`OpenWallet.readNightRows`, at the wallet's time); a catch-up compares the
     * rows again once those frames are applied. Cancelled (Logout), it throws as `inLine` does.
     */
    suspend fun readNightRows(transaction: ByteArray, since: List<UnshieldedRow>?, catchUp: Boolean): NightRowsRead = lined(dropped = {}) { wallet, _ ->
        wallet.readNightRows(transaction, now = (wallet.transferNow() / 1000).toULong(), since = since, catchUp = catchUp, hold = { read -> held(read) })
    }

    /**
     * The draft `body` makes of what `request` uses (null: the Dust alone), in one request of the line with the syncs for
     * its paths that it still needs (`syncFor`), so that nothing the follower applies comes between their last check and
     * the draft: a message that arrives meanwhile waits for the draft's end. `after`: the syncs already run for the same
     * draft (a transfer's step Paths), which count against the one bound. Throws as `syncFor` does; a draft nobody takes
     * goes to `dropped`, as `inLine`'s.
     */
    suspend fun <T> draftSynced(request: TransferRequest?, after: Int = 0, dropped: (T) -> Unit = {}, body: (OpenWallet) -> T): T =
        synced(request, after, dropped) { body(it) }.second

    /**
     * `draftSynced`, with how many syncs ran in all, `after` included: a dApp's fee drafted again counts them against the
     * one bound (`draftConnectorDappFee`).
     */
    suspend fun <T> draftSyncedCounting(request: TransferRequest?, after: Int, dropped: (T) -> Unit = {}, body: (OpenWallet) -> T): Pair<Int, T> =
        synced(request, after, dropped) { body(it) }

    /**
     * `syncFor`, then `body`, in one request of the line. The follower is told of each sync (`syncStarted`, `synced`),
     * and the messages that waited during it are applied before the check again: one may rewrite a chain's Night record,
     * which then needs its generation path again (`changeRecord`). The syncs of every round, and the `after` before them,
     * count against the one bound (`Wallet.pathSyncs`). A refusal stands only if the check made once those messages are
     * applied still finds something not synced: one may have spent the coin chosen, and the coins chosen again be
     * synced. `body` runs on the model's thread right after the last check, with no suspension between them.
     */
    private suspend fun <T> synced(request: TransferRequest?, after: Int, dropped: (T) -> Unit, body: (OpenWallet) -> T): Pair<Int, T> =
        lined(dropped = { dropped(it.second) }) { wallet, made ->
            var syncs = after
            while (wallet.notSynced(request).isNotEmpty()) {
                val follow = live?.following
                follow?.syncStarted()
                busy = true
                try {
                    syncs = wallet.syncFor(request, after = syncs)
                } catch (e: CancellationException) {
                    busy = false
                    throw e
                } catch (e: NotSynced) {
                    busy = false
                    follow?.synced()
                    stillAsked(made)
                    val missing = wallet.notSynced(request)
                    if (missing.isNotEmpty()) throw NotSynced(missing = missing, syncs = e.syncs, failed = e.failed)
                    syncs = e.syncs
                    continue
                } catch (e: Throwable) {
                    busy = false
                    follow?.synced()
                    throw e
                }
                busy = false
                follow?.synced()
                stillAsked(made)
            }
            Pair(syncs, body(wallet))
        }

    /**
     * `inLine` of a body that may suspend (the syncs before a draft, `synced`), handed the generation its request was
     * made in.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> lined(dropped: (T) -> Unit, body: suspend (wallet: OpenWallet, made: Int) -> T): T = withContext(confined) {
        val previous = tail
        val made = generation
        val number = nextNumber()
        // Handed over on the model's thread, where the caller's side below runs too: one of them takes the result.
        val handoff = CompletableDeferred<T>()
        val task = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                withContext(NonCancellable) { previous?.join() }
                stillAsked(made)
                val wallet = wallet ?: throw ModelError("no wallet is open")
                val result = body(wallet, made)
                if (generation != made || !isActive) {
                    dropped(result)
                    handoff.completeExceptionally(CancellationException("the request was cancelled"))
                } else if (!handoff.complete(result)) {
                    dropped(result)
                }
            } catch (e: Throwable) {
                handoff.completeExceptionally(e)
                throw e
            } finally {
                running.remove(number)
            }
        }
        running[number] = { task.cancel() }
        tail = task
        try {
            handoff.await()
        } catch (e: CancellationException) {
            // Made, and the caller cancelled before it took it; or not made yet: cancelled, so that the result goes to
            // `dropped` when it is.
            if (handoff.isCompleted && !handoff.isCancelled) dropped(handoff.getCompleted()) else handoff.cancel()
            currentCoroutineContext().ensureActive()
            throw ModelError("the request was cancelled")
        }
    }

    /**
     * One sync, with the follower told of it: the frames that arrive meanwhile wait for its end. Cancelled (Logout), it
     * throws `CancellationException`.
     */
    private suspend fun sync(progress: ((List<PhaseCost>) -> Unit)?) {
        val wallet = wallet ?: throw ModelError("no wallet is open")
        val follow = live?.following
        follow?.syncStarted()
        busy = true
        try {
            wallet.syncNow(progress)
        } finally {
            busy = false
        }
        follow?.synced()
    }

    // Following new heights.

    private fun startFollowing() {
        stopFollowing()
        val live = live ?: return
        val follow = live.follow()
        followLoop = scope.launch { runFollow(follow) }
    }

    private suspend fun runFollow(follow: Follow) {
        try {
            follow.run(due = { followWorkDue(follow) }, changed = { publish() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The loop ended on an error of its own: the following stops, as after Stop WebSocket.
        }
    }

    /** The follower's work (an update) joins the line of requests; it runs only while that follower is the wallet's. */
    private fun followWorkDue(follow: Follow) {
        val previous = tail
        val made = generation
        val number = nextNumber()
        val task = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                withContext(NonCancellable) { previous?.join() }
                if (generation != made || !isActive || live?.following !== follow) return@launch
                busy = true
                try {
                    follow.work()
                } finally {
                    busy = false
                }
                publish()
            } finally {
                running.remove(number)
            }
        }
        running[number] = { task.cancel() }
        tail = task
    }

    private fun stopFollowing() {
        live?.stopFollowing()
        followLoop?.cancel()
        followLoop = null
    }

    /** Tells the screens what following changed: the whole state while the wallet is idle, the socket alone otherwise. */
    private fun publish() {
        val changed = changed ?: return
        if (wallet == null) return
        if (busy) {
            val current = last ?: return
            version += 1
            val following = live?.following
            changed(current.with(following = following?.status, socket = following?.socketView ?: current.view.socket, version = version))
        } else {
            val next = try {
                state()
            } catch (e: Exception) {
                return
            }
            changed(next)
        }
    }
}
