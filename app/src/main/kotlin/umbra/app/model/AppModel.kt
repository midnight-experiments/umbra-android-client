// What the screens show and what their buttons do: the web wallet's page state (`ui` in `src/ui/main.ts`) and its
// actions, over the wallet's model (`WalletModel`), the Keystore (`KeyStore`) and the configuration (`AppConfig`).
//
// The secret passes through here twice and is not kept: from the Restore field (emptied as soon as OK is pressed) or a
// new wallet's words to the model and the Keystore, and from the Keystore to the model at launch. A new wallet's words
// stay in memory to be shown once, until "I saved them". Nothing of a secret is logged.
//
// What following new heights changes (a frame, a sync the follower asked for) reaches the screens through the model's
// `onChange`; of the states that arrive, the latest made is kept. The WebSocket closes when the app leaves the
// foreground and opens again when it returns (`AppLifecycle`).
//
// A sync, which reads the manifests and the masks and makes the PIR calls whatever the scan found, runs on the user's
// request: opening the wallet (at launch, Restore, Create), unlocking it (the device locked while the app was away, then
// unlocked: the return syncs), Incremental Sync and Full Sync in the status's list, Sync now on the incoming banner,
// Resync on the WebSocket card, Config's Save Changes and Sync, and opening Send (a transfer is priced and proved from
// what that sync reads; the review waits for it). Every other update is the wallet's incremental path
// (`Wallet.update`): the files' missing bytes, the scan, and the private read of what it found once Config's delay has
// passed: a return after a minute or more away runs it here; the follower runs it for a missed height and while the
// socket is down, and a topic message in step brings its bytes.
//
// Logout is taken whatever runs: the model cancels what runs and waits (`WalletModel`), and a request under way when
// Logout came is not shown when it ends, nor does a sequence of requests (an opening's sync, then the following) go on:
// each belongs to a session, which Logout ends.
//
// The state is Compose snapshot state, changed on the main thread only; the screens start the actions that wait with
// `launch`. The application owns this model (`UmbraWalletApp`), so a rotation keeps it. The iOS app's scan on the GPU
// (`MetalScan`) and its scene's foreground flag are not ported: the scan is the CPU's.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/AppModel.swift.

package umbra.app

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import umbra.wallet.PhaseCost
import umbra.wallet.SocketState
import umbra.wallet.SyncProgress
import umbra.wallet.SyncReport
import umbra.wallet.WalletView
import umbra.wallet.describeError
import umbra.wallet.newWalletMnemonic
import umbra.wallet.secretOpensWallet
import uniffi.ps_client.PsException

/** The app's three screens. */
enum class Tab(val rawValue: String) {
    wallet("wallet"),
    details("details"),
    config("config"),
    ;

    val id: String get() = rawValue
}

/**
 * An entry of the tab bar: one of the screens, or Receive and Send, which open their sheets over the screen shown and
 * are never selected.
 */
sealed class BarEntry {
    data class screen(val tab: Tab) : BarEntry()

    data object receive : BarEntry()

    data object send : BarEntry()
}

enum class Sheet(val rawValue: String) {
    receive("receive"),
    send("send"),

    /** Every frame the WebSocket's log keeps. */
    frames("frames"),

    /** Every earlier sync of Details. */
    syncs("syncs"),
    ;

    val id: String get() = rawValue
}

/** The two addresses of Config, each with a Test button: the UmbraDB server and the Midnight node. */
enum class UrlKey(val rawValue: String) {
    server("server"),
    node("node"),
    prover("prover"),
}

data class UrlTest(val outcome: Outcome, val text: String) {
    enum class Outcome { running, ok, failed }
}

/** The Send sheet: the form, then the review of its figures. Change it with `copy`. */
data class SendState(
    val reviewing: Boolean = false,
    /** The token chosen (`sendChoices`): a shielded token's type, or `u:` and an unshielded token's. */
    val type: String = "",
    val address: String = "",
    val amount: String = "",
    val problem: String = "",
    val review: SendReview? = null,
)

class AppModel(context: Context) {
    private val context: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        // Debug builds: the UI tests' clean start, before the configuration is read.
        Fixtures.resetIfAsked(this.context)
    }

    var tab by mutableStateOf(Tab.wallet)
    var state by mutableStateOf<WalletState?>(null)
        private set

    /** What runs now, in words; empty when nothing does. */
    var busy by mutableStateOf("")
        private set

    /** The phases of the sync running. */
    var phases by mutableStateOf<List<PhaseCost>>(emptyList())
        private set

    /**
     * How far the request running has come through a first sync's phases: what the Wallet screen shows while a wallet
     * with nothing synced yet syncs. It only moves forward.
     */
    var progress by mutableStateOf<SyncProgress?>(null)
        private set

    /**
     * Why the last sync failed, or null when it passed (or since a wallet was opened, moved or forgotten): with nothing
     * synced, the Wallet screen shows it. Kept apart from `error`, which the next request clears (the following that
     * starts after a wallet's first sync, say).
     */
    var syncFailure by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf("")
    var notice by mutableStateOf("")

    /** The configuration in effect. */
    var config by mutableStateOf(AppConfig.load())
        private set

    /** What the Config screen holds, typed and not saved yet: applied by Save. */
    var draft by mutableStateOf(config)

    /**
     * The rows and sections of the Wallet and Details screens that are open: `dust`, a token type, `coin:<commitment>`,
     * `section:<key>`, … None at launch, and none again when a wallet is opened.
     */
    var open by mutableStateOf<Set<String>>(emptySet())

    /** A new wallet's words, shown until dismissed. */
    var newWords by mutableStateOf("")
        private set

    /** With no wallet open: false shows the choice between a new wallet and a restored one, true the mnemonic's field. */
    var restoring by mutableStateOf(false)
    var tests by mutableStateOf<Map<UrlKey, UrlTest>>(emptyMap())
        private set
    var sheet by mutableStateOf<Sheet?>(null)
    var send by mutableStateOf(SendState())

    /** Whether the sync that opening Send started still runs (specification 00072, FR-013): the review waits for it. */
    var sendSyncing by mutableStateOf(false)
        private set

    /** Why the sync that opening Send started failed, said on the sheet; null when it passed or none ran. */
    var sendSyncFailure by mutableStateOf<String?>(null)
        private set

    /** Review was pressed while a request ran: it is made once that request ends. */
    var reviewWaiting by mutableStateOf(false)
        private set

    /** Counts the openings of Send: a review that waited is made only on the sheet it was pressed on. */
    private var sendOpenings = 0

    /** Whether the launch has read the Keystore yet. */
    var launched by mutableStateOf(false)
        private set

    /** Rises at each Logout: a request of an earlier session is not shown when it ends, and its sequence stops. */
    private var session = 0

    /**
     * Held while the secret is saved to the Keystore or deleted from it. The save runs off the main thread, where the
     * iOS app saves before it yields: under this lock a Logout during the save deletes after it, and a save whose
     * session a Logout ended is not made, so no secret outlives its Logout.
     */
    private val keyStoreLock = Mutex()

    /** The wallet's model; the Send sheet's transfer (`TransferModel`) runs its steps on the wallet through it too. */
    val model: WalletModel
    private var refresher: Job? = null

    /** Whether the app followed new heights when it left the foreground: on return, the socket again. */
    private var resumeFollowing = false

    /** When the app last left the foreground (`SystemClock.elapsedRealtime`); null while it is in it. */
    private var backgroundedAt: Long? = null

    /**
     * Whether the device was unlocked (`ACTION_USER_PRESENT`) while the app was away: the return is then the wallet
     * unlocked, and syncs as an opening does.
     */
    private var lockedSinceActive = false

    companion object {
        /** How long the app must have been away for its return to run an incremental update. */
        const val returnAfterSeconds: Double = 60.0
    }

    init {
        // A fixture wallet instead of a live one (debug builds; the transfer fixture's is chosen by the model).
        val fixture = Fixtures.wanted
        model = WalletModel(fixture = fixture)
        val model = this.model
        scope.launch {
            // What following changes reaches the screens: a state is taken when it is later than the one shown.
            model.onChange { next -> scope.launch { takeFollowing(next) } }
            launchWallet(fixture)
        }
    }

    /** Runs `action` on the main thread, for the screens' buttons: `model.launch { sync() }`. */
    fun launch(action: suspend AppModel.() -> Unit): Job = scope.launch { action() }

    /** A state the following made: shown only while a wallet is open (one made just before Logout can arrive after it). */
    private fun takeFollowing(next: WalletState) {
        if (state == null) return
        take(next)
    }

    /** Shows `next` unless a later state is shown already, and only while a wallet is open. */
    fun take(next: WalletState?) {
        if (next == null) {
            state = null
            return
        }
        val shown = state
        if (shown != null && shown.version > next.version) return
        state = next
    }

    // Opening.

    /** At launch: the secret the Keystore keeps opens the wallet, with no words typed. */
    private suspend fun launchWallet(fixture: Boolean) {
        try {
            if (fixture) {
                Fixtures.mnemonic?.let { openWallet(it, keep = false) }
                return
            }
            val secret = try {
                withContext(Dispatchers.IO) { KeyStore.load(context) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = message(e)
                return
            }
            if (secret == null) {
                // No wallet to open: a choice to stop reading unshielded tokens was that wallet's, and ends with it.
                turnUnshieldedBackOn()
                return
            }
            openWallet(secret, keep = false)
        } finally {
            launched = true
        }
    }

    /**
     * Runs one request, with `what` shown while it runs; returns whether it passed. `inSession` is the session the
     * request belongs to (the one now by default): a request of a session Logout ended is not sent, and one under way
     * when Logout came changes nothing on the screens when it ends, and returns false.
     */
    private suspend fun run(what: String, request: WalletRequest, inSession: Int? = null): Boolean {
        val mine = inSession ?: session
        if (mine != session) return false
        busy = what
        error = ""
        phases = emptyList()
        progress = SyncProgress.starting(dust = hasDust)
        when (request) {
            WalletRequest.sync, is WalletRequest.open, is WalletRequest.configure, is WalletRequest.forget -> syncFailure = null
            else -> {}
        }
        try {
            val report: (List<PhaseCost>) -> Unit = { phases ->
                scope.launch {
                    if (session == mine && busy.isNotEmpty()) {
                        this@AppModel.phases = phases
                        progress = SyncProgress(phases = phases, dust = hasDust).notBehind(progress)
                    }
                }
            }
            val next = model.handle(request, phases = report)
            if (mine != session) return false
            take(next)
            when (request) {
                // The sync's own report: the topic's tail reads may have added theirs since.
                WalletRequest.sync -> next?.reports?.lastOrNull { isSyncProper(it) }?.error?.let { error = it }
                WalletRequest.history -> next?.reports?.lastOrNull()?.error?.let { error = it }
                else -> {}
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (mine != session) return false
            error = message(e)
        } finally {
            if (mine == session) {
                busy = ""
                if (request == WalletRequest.sync) syncFailure = error.ifEmpty { null }
            }
        }
        return error.isEmpty()
    }

    /**
     * Opens the wallet of `secret`, keeps the secret in the Keystore when `keep` is set, syncs, and follows when the
     * configuration says so.
     */
    private suspend fun openWallet(secret: String, keep: Boolean) {
        val c = config
        val mine = session
        open = emptySet()
        if (!run("Deriving the keys…", WalletRequest.open(server = c.serverTrimmed, secret = secret, options = c.walletOptions, persist = c.persist), mine) ||
            state == null
        ) {
            return
        }
        if (keep) {
            try {
                val saved = keyStoreLock.withLock {
                    if (session != mine) return@withLock false
                    withContext(Dispatchers.IO) { KeyStore.save(context, secret) }
                    true
                }
                if (!saved) return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (session != mine) return
                try {
                    model.handle(WalletRequest.close)
                } catch (e2: CancellationException) {
                    throw e2
                } catch (e2: Exception) {
                    // The wallet goes from the screens either way.
                }
                state = null
                error = message(e)
                return
            }
        }
        run("Syncing…", WalletRequest.sync, mine)
        if (c.follow) {
            // In the background now: following starts on return, as when it stops on leaving. The iOS app is suspended in
            // the background and cannot get here; an Android process runs on, and its socket would stay open.
            if (backgroundedAt != null) {
                if (session == mine && state != null) resumeFollowing = true
            } else {
                run("", WalletRequest.follow, mine)
            }
        }
    }

    /**
     * OK on the Restore screen: the words typed open the wallet; an invalid phrase is refused before anything is
     * derived.
     */
    suspend fun restore(secret: String) {
        notice = ""
        if (trimmingSpacesAndNewlines(secret).isEmpty()) {
            error = "Type your wallet's words."
            return
        }
        if (!secretOpensWallet(secret)) {
            error = invalidSecretMessage
            return
        }
        openWallet(secret, keep = true)
        if (state != null) restoring = false
    }

    /** Create new wallet: 24 new words, shown once, open a wallet. */
    suspend fun createWallet() {
        notice = ""
        try {
            val words = newWalletMnemonic()
            newWords = words
            openWallet(words, keep = true)
            if (state == null) newWords = ""
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = message(e)
        }
    }

    fun hideWords() {
        newWords = ""
    }

    /**
     * Copies text to the clipboard: a wallet's words marked sensitive, and cleared after two minutes (`Clipboard`).
     */
    fun copy(text: String, secret: Boolean = false) {
        Clipboard.copy(context, text, secret = secret)
    }

    /**
     * The Restore field's Paste: the clipboard's text, taken off the clipboard so that words pasted are not left there.
     * Null when it holds no text.
     */
    fun pasteWords(): String? = Clipboard.take(context)

    fun choose(restoring: Boolean) {
        this.restoring = restoring
        error = ""
    }

    // The wallet's requests.

    suspend fun sync() {
        notice = ""
        run("Syncing…", WalletRequest.sync)
    }

    suspend fun readSpendPlaces() {
        notice = ""
        run("Reading where coins were spent…", WalletRequest.history)
    }

    suspend fun measureScan() {
        run("Measuring the scan…", WalletRequest.measureScan)
    }

    /**
     * Full Sync: everything synced for this wallet on this device is dropped (what every server gave), the key stays,
     * and a sync reads everything again from the start; the wallet follows new heights again if it followed, whatever
     * the sync's outcome (as at an open).
     */
    suspend fun fullSync() {
        val s = state ?: return
        notice = ""
        val follows = s.view.following != null
        val mine = session
        if (!run("Deleting what was synced…", WalletRequest.forget(walletId = s.view.walletId), mine)) return
        run("Syncing…", WalletRequest.sync, mine)
        if (follows) run("", WalletRequest.follow, mine)
    }

    /**
     * Logout, whatever runs: what runs and waits is cancelled (a sync, an update, the following, the follower's work)
     * with no server waited for, the wallet closes, everything stored for it on this device is deleted (what each server
     * it synced from gave), then its key in the Keystore, and the first screen returns. Nothing of the cancelled work is
     * shown or written after it. Config's settings stay. Opening the wallet again takes its words, and its first sync
     * reads everything again.
     */
    suspend fun logout() {
        val walletId = state?.view?.walletId ?: return
        session += 1
        notice = ""
        val problems = ArrayList<String>()
        try {
            model.handle(WalletRequest.logout(walletId = walletId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problems.add(message(e))
        }
        try {
            keyStoreLock.withLock { withContext(Dispatchers.IO) { KeyStore.delete(context) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problems.add(message(e))
        }
        error = problems.joinToString(" ")
        state = null
        // A choice to stop reading unshielded tokens was this wallet's: the next one opened reads them from its first
        // sync, until its own switch turns that off. Set once this wallet is closed, so nothing of it reads them.
        turnUnshieldedBackOn()
        busy = ""
        phases = emptyList()
        progress = null
        syncFailure = null
        sendSyncing = false
        sendSyncFailure = null
        reviewWaiting = false
        sendOpenings += 1
        newWords = ""
        restoring = false
        open = emptySet()
        sheet = null
        send = SendState()
        tab = Tab.wallet
    }

    /** The Dust balance grows with time: the view is asked again while the Wallet screen shows and nothing runs. */
    suspend fun refreshView() {
        if (state == null || busy.isNotEmpty() || tab != Tab.wallet) return
        val mine = session
        val next = try {
            model.handle(WalletRequest.view)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (next != null && busy.isEmpty() && mine == session) take(next)
    }

    /**
     * Coming back to the app. The device was unlocked meanwhile: the wallet was unlocked, and syncs as at an opening.
     * Else, after a minute or more away, an incremental update (the files' tails, the scan, the private read of what it
     * found once the delay has passed); not after Stop WebSocket, which asks for nothing on its own until Resync, nor
     * while a request runs. Under a minute: nothing read. Then the socket again when the wallet followed as it left.
     */
    suspend fun becameActive() {
        val away = backgroundedAt?.let { (SystemClock.elapsedRealtime() - it) / 1000.0 }
        val unlocked = lockedSinceActive
        backgroundedAt = null
        lockedSinceActive = false
        val s = state ?: return
        val follows = resumeFollowing
        resumeFollowing = false
        val mine = session
        if (unlocked) {
            run("Syncing…", WalletRequest.sync, mine)
        } else if (away != null && away >= returnAfterSeconds && busy.isEmpty() && (s.view.socket?.state != SocketState.stopped || follows)) {
            run("Updating…", WalletRequest.update, mine)
        }
        if (follows) run("", WalletRequest.follow, mine)
    }

    /** Leaving the foreground: a socket does not live in the background, so following stops, to start again on return. */
    suspend fun enteredBackground() {
        backgroundedAt = SystemClock.elapsedRealtime()
        val s = state ?: return
        if (s.view.following == null) return
        resumeFollowing = true
        val mine = session
        val next = try {
            model.handle(WalletRequest.unfollow)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (next != null && mine == session) take(next)
    }

    /**
     * The device was unlocked (`ACTION_USER_PRESENT`; the iOS app's protected data becoming available again). Away, the
     * return is the wallet unlocked and syncs (`becameActive`); back already (the return came first), it syncs now.
     */
    fun deviceUnlocked(inForeground: Boolean) {
        if (!inForeground) {
            lockedSinceActive = true
            return
        }
        if (state == null) return
        val mine = session
        scope.launch { run("Syncing…", WalletRequest.sync, mine) }
    }

    /** Stop WebSocket: the socket closes, and no sync runs on its own until Resync. */
    suspend fun stopSocket() {
        run("", WalletRequest.unfollow)
    }

    /**
     * Resync: what is missing first, by byte ranges from the counts held; the socket opens again after a sync that
     * passed.
     */
    suspend fun resync() {
        val mine = session
        if (run("Syncing…", WalletRequest.sync, mine)) run("", WalletRequest.follow, mine)
    }

    fun startRefreshing() {
        refresher?.cancel()
        refresher = scope.launch {
            while (true) {
                delay(5_000)
                refreshView()
            }
        }
    }

    fun stopRefreshing() {
        refresher?.cancel()
        refresher = null
    }

    // Config.

    /**
     * Save Changes (and Sync, with a wallet open): the configuration typed becomes the one in effect; an open wallet
     * moves to it with the keys it holds.
     */
    suspend fun applyConfig() {
        draft = draft.copy(delay = maxOf(0, draft.delay))
        if (draft.proving == AppConfig.provingAtServer && draft.proofServerInUse == null) {
            notice = ""
            error = "An external proof server needs its address (base URL); nothing was saved."
            return
        }
        error = ""
        // The Wallet screen's switch is the user's: a move to another server keeps it as it is.
        config = draft
        config.save()
        notice = ""
        if (state == null) {
            notice = "Saved."
            return
        }
        val c = config
        val mine = session
        if (!run("Applying the configuration…", WalletRequest.configure(server = c.serverTrimmed, options = c.walletOptions, persist = c.persist), mine)) {
            return
        }
        if (!run("Syncing…", WalletRequest.sync, mine)) return
        run("", if (c.follow) WalletRequest.follow else WalletRequest.unfollow, mine)
        if (mine != session) return
        notice = "Saved and synced."
    }

    /**
     * The switch of the Wallet screen's Unshielded tokens section: whether the wallet reads its unshielded outputs, which
     * names its unshielded address to the server. It is saved at once, whatever Config's fields hold unsaved; the open
     * wallet is opened again over the same store with the keys it holds (what it synced, its transfers and their marks
     * kept, on the device or in memory), and syncs: turned on, that sync is its first read. When the wallet cannot be
     * opened again, the switch goes back, so it never shows off while the wallet still reads.
     */
    suspend fun setUnshielded(on: Boolean) {
        if (config.unshielded == on || running) return
        config = config.copy(unshielded = on)
        draft = draft.copy(unshielded = on)
        config.save()
        notice = ""
        val s = state ?: return
        val c = config
        val mine = session
        val moved = run(
            if (on) "Reading the unshielded tokens…" else "Applying the configuration…",
            WalletRequest.configure(server = s.view.server, options = c.walletOptions, persist = c.persist, sameStore = true),
            mine,
        )
        if (!moved) {
            if (mine == session) {
                config = config.copy(unshielded = !on)
                draft = draft.copy(unshielded = !on)
                config.save()
            }
            return
        }
        if (!run("Syncing…", WalletRequest.sync, mine)) return
        if (c.follow && backgroundedAt != null) {
            // In the background now: following starts on return, as at an opening. The wallet opened again had no socket
            // to stop on leaving, and an Android process runs on in the background, where its socket would stay open.
            if (session == mine && state != null) resumeFollowing = true
        } else {
            run("", if (c.follow) WalletRequest.follow else WalletRequest.unfollow, mine)
        }
    }

    /**
     * The switch back on, saved, as it is for a new wallet: the next wallet opened reads its unshielded tokens from its
     * first sync.
     */
    private fun turnUnshieldedBackOn() {
        if (config.unshielded && draft.unshielded) return
        config = config.copy(unshielded = true)
        draft = draft.copy(unshielded = true)
        config.save()
    }

    /**
     * Config's defaults. The Wallet screen's switch to read unshielded tokens is not one of Config's settings: it stays as
     * it is, here and at a move to another server at Save Changes, so it always says what the open wallet does.
     */
    fun restoreDefaults() {
        config = AppConfig.defaults.copy(unshielded = config.unshielded)
        draft = config
        config.save()
        notice = "Default settings restored; an open wallet takes them at Save Changes and Sync."
    }

    /** A network picked brings its genesis with it. */
    fun pickNetwork(key: String) {
        draft = draft.copy(network = key, genesis = networks.firstOrNull { it.key == key }?.genesis ?: "")
    }

    /** Tests the address as typed, saved or not. */
    suspend fun test(which: UrlKey) {
        tests = tests + (which to UrlTest(UrlTest.Outcome.running, "Testing…"))
        val d = draft
        val genesis = trimmingSpaces(d.genesis)
        val started = System.nanoTime()
        try {
            val found = when (which) {
                UrlKey.server -> AddressTests.server(d.server, genesis = genesis)
                UrlKey.node -> AddressTests.node(d.node, genesis = genesis)
                UrlKey.prover -> AddressTests.prover(d.proofServer)
            }
            tests = tests + (which to UrlTest(UrlTest.Outcome.ok, "Works (${ms((System.nanoTime() - started) / 1e6)}): $found."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = message(e).trimEnd('.')
            tests = tests + (which to UrlTest(UrlTest.Outcome.failed, "Failed: $reason."))
        }
    }

    // Receive and Send.

    fun openReceive() {
        sheet = Sheet.receive
    }

    /**
     * Opens Send, and asks for a sync as opening the wallet does (specification 00072, FR-013; the web wallet's
     * `act("sheet")`): a transfer is priced and proved from what that sync reads. Not while another request runs (a
     * sync already under way, a Full Sync, an update): the review then waits for that one.
     */
    fun openSend() {
        send = SendState()
        sendSyncFailure = null
        reviewWaiting = false
        sendOpenings += 1
        sheet = Sheet.send
        if (busy.isNotEmpty() || state == null || sendSyncing) return
        sendSyncing = true
        val mine = session
        scope.launch {
            val passed = run("Syncing…", WalletRequest.sync, mine)
            if (mine != session) return@launch
            sendSyncFailure = if (passed) null else error
            sendSyncing = false
        }
    }

    /**
     * Review: checks the form, and shows the coins or outputs the transfer would spend and the change. While a request
     * runs (the sync opening Send started, or another) it waits for it, so the coins it shows are that request's.
     */
    fun reviewSend() {
        if (!sendSyncing && busy.isEmpty()) {
            reviewNow()
            return
        }
        if (reviewWaiting) return
        reviewWaiting = true
        val opening = sendOpenings
        scope.launch {
            while (sendSyncing || busy.isNotEmpty()) delay(100)
            if (opening != sendOpenings) return@launch
            reviewWaiting = false
            if (sheet == Sheet.send) reviewNow()
        }
    }

    private fun reviewNow() {
        val view = state?.view ?: return
        reviewSendForm(view, type = send.type, address = send.address, amountText = send.amount).fold(
            onSuccess = { review -> send = send.copy(problem = "", review = review, reviewing = true) },
            onFailure = { problem -> send = send.copy(problem = (problem as? SendProblem)?.text ?: (problem.message ?: "")) },
        )
    }

    fun cancelReview() {
        send = send.copy(reviewing = false, review = null)
    }

    /** Max: every unit of the token the wallet can send now. */
    fun sendMax() {
        val view = state?.view ?: return
        send = send.copy(amount = exactUnits(availableOf(view, choice = send.type), choiceToken(send.type).decimals))
    }

    // What the screens read.

    val view: WalletView? get() = state?.view

    /**
     * The last sync proper that passed: a read of where coins were spent, the tail reads and a step are reports too,
     * and not syncs.
     */
    val lastSyncReport: SyncReport? get() = state?.reports?.lastOrNull { isSyncProper(it) && it.error == null }

    val running: Boolean get() = busy.isNotEmpty()

    /**
     * Whether the open wallet has a Dust half, whose phases a sync runs: not one opened from a Zswap seed, nor with Dust
     * off.
     */
    val hasDust: Boolean get() = state?.view?.dust != null

    /**
     * Whether the open wallet has nothing synced yet: after it is opened, after Full Sync's drop, or after a move to
     * a server or a configuration whose storage holds nothing. The Wallet screen shows the first sync then, not
     * balances of nothing. The unshielded rows count as something synced: a first sync whose shielded half failed still
     * shows them.
     */
    val nothingSynced: Boolean
        get() = state?.let { it.view.shieldedHeight == null && it.view.served.shielded != false && it.view.unshielded?.height == null } ?: false
}

/**
 * An error in words: the app's own as they are, the Rust library's reason, and the wallet's as the web wallet writes
 * them (`Error: …`, `NetworkError: …`, `Refusal: …`).
 */
fun message(error: Throwable): String = when (error) {
    is ModelError -> error.description
    is KeyStore.Failure -> error.description
    is AddressTests.Failure -> error.description
    is PsException.Failed -> "Error: ${error.reason}"
    else -> describeError(error)
}
