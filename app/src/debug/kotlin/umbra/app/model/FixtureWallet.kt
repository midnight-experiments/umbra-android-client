// The fixture wallet of the UI tests, in debug builds only: a wallet whose coins, Dust chains and sync report are made
// up here, so the tests can open a token's rows, a coin's details and the Send form's checks without a secret. The UI
// tests start the app with `-UmbraUITestFixture` (an intent extra, `LaunchArguments`); a release build has no such
// code.
//
// Its keys are those of the BIP-39 test phrase of 32 zero bytes of entropy ("abandon … art", published in the BIP-39
// test vectors, not a secret), so its addresses are real addresses of that phrase; everything else (positions,
// commitments, values, heights, requests) is invented, and no request is sent. It does not follow new heights: no
// socket is opened for it. Launched with `-UmbraUITestFixtureFollowing` too, it shows a made-up following instead (a
// socket's record connected, a delay of 5 blocks before a private read, and one coin found 2 heights ago and waiting
// for it), for the incoming banner's "in N blocks" and the status while following.
//
// With the Wallet screen's switch turned on (`WalletOptions.unshielded`) it shows made-up unshielded outputs too: three
// of NIGHT (one unspent, one in a transfer sent and not seen yet, one spent) and one of another token type, as one read
// of the routes would give them. `-UmbraUITestFixtureUnshielded <case>` shows another state instead: `notServed` (the
// server answers `404` for `mod-unshielded`), `problem` (the last read failed, an earlier read's outputs kept) or
// `alone` (the server serves `mod-unshielded` and neither sync module).
//
// Its coins are made up, so it cannot build a transfer: the Send sheet's review works, and Send now says why it goes no
// further. The UI tests of sending use the transfer fixture (`TransferFixture.kt`), whose chain is made up too but
// whole. Its sync takes 0.3 s, or the seconds `-UmbraUITestFixtureSyncSeconds <s>` gives, so a test can see the sync
// that opening Send starts and the review waiting for it. `-UmbraUITestFixtureEth <base units>` makes its twETH coin
// read and spendable, holding that many base units, for the review of an amount with 18 decimals.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/FixtureWallet.swift.

package umbra.app

import kotlinx.coroutines.delay
import umbra.client.Bytes
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.wallet.ChainView
import umbra.wallet.CoinView
import umbra.wallet.ConnectorError
import umbra.wallet.ConnectorErrorCode
import umbra.wallet.NightRowsRead
import umbra.wallet.UnshieldedRow
import umbra.wallet.CostTotals
import umbra.wallet.DraftedDappBalance
import umbra.wallet.DraftedTransfer
import umbra.wallet.DraftedUnshieldedTransfer
import umbra.wallet.DustView
import umbra.wallet.FollowingStatus
import umbra.wallet.HeldBytes
import umbra.wallet.PhaseCost
import umbra.wallet.RequestLog
import umbra.wallet.ScanMeasurement
import umbra.wallet.SentTransfer
import umbra.wallet.Served
import umbra.wallet.Scanner
import umbra.wallet.SocketFrameView
import umbra.wallet.SocketMessageView
import umbra.wallet.SocketOutcome
import umbra.wallet.SocketState
import umbra.wallet.SocketView
import umbra.wallet.Storage
import umbra.wallet.SyncReport
import umbra.wallet.TableView
import umbra.wallet.TokenBalance
import umbra.wallet.UnshieldedBalance
import umbra.wallet.UnshieldedOutputView
import umbra.wallet.UnshieldedRead
import umbra.wallet.UnshieldedReadView
import umbra.wallet.UnshieldedTopicState
import umbra.wallet.UnshieldedView
import umbra.wallet.Unsynced
import umbra.wallet.WalletAddressesView
import umbra.wallet.WalletError
import umbra.wallet.WalletOptions
import umbra.wallet.WalletView
import umbra.wallet.addressesView
import umbra.wallet.currentMilliseconds
import umbra.wallet.isoString
import umbra.wallet.keysFromSecret
import umbra.wallet.multiplyDecimal
import umbra.wallet.nightTokenType
import umbra.wallet.preprodGenesis
import uniffi.ps_client.TransferRequest

class FixtureWallet(private val server: String, private val options: WalletOptions) : OpenWallet {
    companion object {
        /** The BIP-39 test phrase of 32 zero bytes of entropy. */
        val mnemonic: String = List(23) { "abandon" }.joinToString(" ") + " art"

        const val height: Long = 3_652_800

        /** A made-up 32-byte value in hex, the same for the same name. */
        private fun hex(name: String): String = Bytes.sha256Hex("fixture $name".toByteArray(Charsets.UTF_8))

        private const val usdc = "a5c902be8fff1a0c3f10a926b24c3eaa8a93215535915b5af47d2c6a59febab5"
        private const val pss = "ccfdc19774aea0e419bc53a6e65e0d13792e858dde64c7383ca4586aebb96975"
        private const val eth = "087d1d5d35316e7e25a1b069ac302742547d784f46410deb4d20266fd3ea9f1f"

        /** A made-up unshielded token type that is not NIGHT. */
        val otherUnshieldedType: String = hex("unshielded token")
    }

    private val addresses: WalletAddressesView
    private val walletId: String
    private var reports: List<SyncReport> = emptyList()

    /** The last report of kind `first`, and the last incremental sync's, as the live wallet keeps them (the fixture saves nothing). */
    private val lastFull: SyncReport? get() = reports.lastOrNull { it.kind == "first" }
    private val lastIncremental: SyncReport? get() = reports.lastOrNull { isIncrementalSync(it) }
    private var forgotten = false
    private var measurements: List<ScanMeasurement> = emptyList()

    /** Whether it shows the made-up following (`-UmbraUITestFixtureFollowing`). */
    private val following = LaunchArguments.contains("-UmbraUITestFixtureFollowing")

    /** Whether the made-up following's coin is due for its private read (`-UmbraUITestFixtureReadDue`): a delay of 0. */
    private val readDue = LaunchArguments.contains("-UmbraUITestFixtureReadDue")

    /**
     * The state of the unshielded outputs shown, when the wallet reads them (`-UmbraUITestFixtureUnshielded <case>`):
     * `notServed`, `problem` or `alone`; anything else, a read that passed.
     */
    private val unshieldedCase: String = LaunchArguments.value("-UmbraUITestFixtureUnshielded") ?: ""

    /** The twETH coin's base units when it is read and spendable (`-UmbraUITestFixtureEth <base units>`). */
    private val ethUnits: String? = LaunchArguments.value("-UmbraUITestFixtureEth")

    init {
        val keys = keysFromSecret(mnemonic)
        try {
            addresses = keys.addressesView(network = options.network)
            walletId = keys.walletId()
        } finally {
            keys.destroy()
        }
    }

    private fun coin(position: Long, type: String, value: String, spentAt: Long? = null, pathHeight: Long? = height): CoinView =
        CoinView(
            position = position, commitment = hex("commitment $position"), nullifier = hex("nullifier $position"), type = type,
            nonce = hex("nonce $position"), value = value, spent = spentAt != null, spentHeight = spentAt, spentTransaction = spentAt?.let { 0L },
            foundAt = height, pathHeight = if (spentAt == null) pathHeight else null, sentIn = null, groupReadFull = true,
        )

    private val coins: List<CoinView>
        get() {
            if (forgotten) return emptyList()
            return listOf(
                coin(69_990, usdc, "5000000", spentAt = 3_652_700),
                coin(70_001, usdc, "12500000"),
                coin(70_010, usdc, "750000"),
                coin(70_020, pss, "100000000"),
                // Its group is not read yet: a transfer syncs it before its draft, step Paths (unless a test reads it).
                ethUnits?.let { coin(70_030, eth, it) } ?: coin(70_030, eth, "10000000000000000", pathHeight = null),
            )
        }

    /**
     * The made-up unshielded outputs, as the wallet's view gives them; null while the wallet does not read them (the
     * switch off) or has nothing synced.
     */
    private fun unshielded(synced: Boolean): UnshieldedView? {
        val address = addresses.unshielded
        if (!options.unshielded || address == null) return null
        fun output(name: String, type: String, value: String, at: Long, spentAt: Long? = null, sentIn: String? = null) = UnshieldedOutputView(
            intentHash = hex("intent $name"), outputNo = 0, type = type, value = value, height = at, txIndex = 1,
            blockTime = "2026-11-30T12:00:00.000Z", spent = spentAt != null, spentHeight = spentAt, spentTransaction = spentAt?.let { 2L },
            sentIn = sentIn,
        )
        val outputs = listOf(
            output("a", nightTokenType, "4000000000", at = height - 900),
            output("b", nightTokenType, "1000000000", at = height - 500, sentIn = hex("transfer")),
            output("c", nightTokenType, "250000000", at = height - 2000, spentAt = height - 100),
            output("d", otherUnshieldedType, "42", at = height - 50),
        )
        val balances = listOf(
            UnshieldedBalance(type = nightTokenType, value = "5000000000", spendable = "4000000000"),
            UnshieldedBalance(type = otherUnshieldedType, value = "42", spendable = "42"),
        )
        val at = isoString(milliseconds = currentMilliseconds())
        return when (unshieldedCase) {
            "notServed" ->
                UnshieldedView(address = address, served = if (synced) false else null, problem = null, height = null, outputs = emptyList(), balances = emptyList())
            "problem" -> UnshieldedView(
                address = address, served = true, problem = if (synced) "HTTP 500 internal: made up by the fixture" else null,
                height = if (synced) height - 10 else null, outputs = if (synced) outputs else emptyList(), balances = if (synced) balances else emptyList(),
            )
            else -> {
                if (!synced) {
                    return UnshieldedView(address = address, served = null, problem = null, height = null, outputs = emptyList(), balances = emptyList())
                }
                // With `alone`, a height of its own: the status shows the unshielded rows' height when no sync module is served.
                val h = if (unshieldedCase == "alone") height - 3 else height
                UnshieldedView(
                    address = address, served = true, problem = null, height = h, outputs = outputs, balances = balances, inStep = following,
                    lastRead = UnshieldedReadView(read = UnshieldedRead(kind = "outputs", pages = 2, rows = 4, changed = 4, height = h), at = at),
                )
            }
        }
    }

    private fun chain(index: Long, steps: Long): ChainView = ChainView(
        index = index, firstPosition = 20_000 + index, position = 20_000 + index + steps * 1000, steps = steps, status = "checked",
        nightValue = "1000000000", nightSpentTime = null, initialValue = "25000000000000000000", ctime = "2026-11-30T12:00:00.000Z", seq = steps,
        nonce = "1234567890", commitment = "9876543210", backingNight = hex("night $index"), value = "25000000000000000000",
        perSecond = "9645061728395", commitmentPathHeight = height, generationPathHeight = height, sentIn = null,
    )

    private val report: SyncReport
        get() {
            val phases = ArrayList<PhaseCost>()
            fun phase(name: String, requests: Int, calls: Int, up: Long, down: Long, ms: Double, note: String) {
                phases.add(PhaseCost(phase = name, requests = requests, calls = calls, bytesUp = up, bytesDown = down, ms = ms, networkMs = ms / 2, note = note))
            }
            phase("height", requests = 1, calls = 0, up = 0, down = 0, ms = 1.0, note = "the server at $height: every file is read as of height $height")
            phase("shielded · files", requests = 2, calls = 0, up = 0, down = 3_170_000, ms = 20.0, note = "76,098 entries")
            phase("shielded · scan", requests = 0, calls = 0, up = 0, down = 0, ms = 1_238.0, note = "5 candidates")
            phase("shielded · manifest", requests = 1, calls = 0, up = 0, down = 2_400, ms = 6.0, note = "height $height")
            phase("shielded · read coins", requests = 1, calls = 1, up = 482_736, down = 45_600, ms = 97.0, note = "5 coins settled")
            phase("dust · walk", requests = 0, calls = 0, up = 0, down = 0, ms = 8.0, note = "2 chains")
            phase("parameters", requests = 1, calls = 0, up = 0, down = 700, ms = 1.0, note = "shieldedRootTtl 1209600 s")
            val requests = listOf(
                RequestLog(phase = "height", method = "GET", path = "shielded/file/commitments", status = 416, bytesUp = 0, bytesDown = 0, ms = 1.0),
                RequestLog(phase = "shielded · files", method = "GET", path = "shielded/$height/file/commitments", status = 206, bytesUp = 0,
                    bytesDown = 2_740_000, ms = 9.0),
                RequestLog(phase = "shielded · files", method = "GET", path = "shielded/$height/file/nullifiers", status = 206, bytesUp = 0,
                    bytesDown = 430_000, ms = 4.0),
                RequestLog(phase = "shielded · manifest", method = "GET", path = "shielded/$height/manifest", status = 200, bytesUp = 0, bytesDown = 2_400,
                    ms = 3.0),
                RequestLog(phase = "shielded · read coins", method = "POST", path = "shielded/$height/query/commitments?counts=8", status = 200,
                    bytesUp = 482_736, bytesDown = 45_600, ms = 40.0),
                RequestLog(phase = "parameters", method = "GET", path = "chain/parameters", status = 200, bytesUp = 0, bytesDown = 700, ms = 1.0),
            )
            val totals = phases.fold(CostTotals()) { t, p ->
                t.copy(
                    requests = t.requests + p.requests, calls = t.calls + p.calls, bytesUp = t.bytesUp + p.bytesUp, bytesDown = t.bytesDown + p.bytesDown,
                    ms = t.ms + p.ms, networkMs = t.networkMs + p.networkMs,
                )
            }
            return SyncReport(
                startedAt = isoString(milliseconds = currentMilliseconds()), kind = if (reports.isEmpty() || forgotten) "first" else "incremental",
                scanner = "cpu (fixture)", phases = phases.toList(), totals = totals, requests = requests, shielded = null, dust = null,
                log = listOf("Fixture wallet of the UI tests: these figures are made up, and no request was sent."), error = null,
            )
        }

    override fun currentState(version: Int, scanSetup: String?): WalletState {
        // A server with `mod-unshielded` alone: neither sync module is served, and nothing of them is held.
        val alone = options.unshielded && unshieldedCase == "alone"
        val coins = if (alone) emptyList() else this.coins
        val balances = ArrayList<TokenBalance>()
        for (c in coins.filter { !it.spent }) {
            val i = balances.indexOfFirst { it.type == c.type }
            if (i >= 0) balances[i] = TokenBalance(type = c.type, value = addDecimal(balances[i].value, c.value)) else balances.add(TokenBalance(c.type, c.value))
        }
        val synced = reports.isNotEmpty() && !forgotten
        val chains = if (synced && !alone) listOf(chain(1051, steps = 0), chain(1052, steps = 42)) else emptyList()
        // The cap as the library's view gives it: the NIGHT behind each chain not spent, times the ratio below.
        val cap = chains.filter { it.nightSpentTime == null }.fold("0") { total, c -> addDecimal(total, multiplyDecimal(c.nightValue, 5_000_000_000uL)) }
        val dust = DustView(
            height = if (synced && !alone) height else null, blockTime = "2026-12-01T00:00:00Z", eraFirstHeight = 3_400_000,
            chains = chains, balance = if (synced && !alone) "50000000000000000000" else "0", cap = cap,
            at = isoString(milliseconds = currentMilliseconds()), pending = 0,
        )
        val parameters = JSONValue.`object`(
            listOf(
                "height" to JSONValue.string(height.toString()), "globalTtl" to JSONValue.string("1209600"),
                "shieldedRootTtl" to JSONValue.string("1209600"),
                "dust" to JSONValue.`object`(
                    listOf(
                        "nightDustRatio" to JSONValue.string("5000000000"), "generationDecayRate" to JSONValue.string("8267"),
                        "dustGracePeriodSeconds" to JSONValue.string("10800"),
                    ),
                ),
                "feePrices" to JSONValue.`object`(
                    listOf("overallPrice" to JSONValue.number(JSONNumber(10)), "readFactor" to JSONValue.number(JSONNumber(0.5))),
                ),
            ),
        )
        val view = WalletView(
            walletId = walletId, server = server, network = options.network, addresses = addresses, genesis = preprodGenesis,
            shieldedHeight = if (synced && !alone) height else null, shieldedBlockTime = "2026-12-01T00:00:00Z",
            entries = if (synced && !alone) 76_098 else 0,
            coins = if (synced) coins else emptyList(), balances = if (synced) balances.toList() else emptyList(), pending = 0, dust = dust,
            parameters = if (synced) parameters else null, prover = options.prover, node = options.node, feeReady = synced,
            tables = if (synced) {
                listOf(
                    TableView(module = "mod-shielded", name = "commitments", records = 76_098, tables = 1, rows = 8192, cols = 2048, requestBytes = 77_860,
                        answerBytes = 5_700),
                    TableView(module = "mod-dust", name = "paths", records = 199_977, tables = 2, rows = 10_240, cols = 2048, requestBytes = 92_196,
                        answerBytes = 5_700),
                )
            } else {
                emptyList()
            },
            held = listOf(
                HeldBytes("shielded: commitments file", if (synced) 2_739_528 else 0),
                HeldBytes("dust: spend file", if (synced) 1_974_647 else 0),
            ),
            padding = options.sync.padding.rawValue,
            served = if (alone && synced) Served(shielded = false, dust = false) else Served(),
            unshielded = unshielded(synced = synced),
        )
        if (!following || !synced) {
            return WalletState(
                view = view, reports = reports, lastFull = lastFull, lastIncremental = lastIncremental, lastUpdate = null, synced = synced,
                scanner = "cpu (fixture)", scanSetup = null, scanMeasurements = measurements, version = version,
            )
        }
        return WalletState(
            view = followingView(view), reports = reports, lastFull = lastFull, lastIncremental = lastIncremental, lastUpdate = null,
            synced = synced, scanner = "cpu (fixture)", scanSetup = null, scanMeasurements = measurements, version = version,
        )
    }

    /**
     * The view with a made-up following: connected, a delay of 5 blocks, and one coin found in a height's entries 2
     * heights ago, read privately in 3 blocks.
     */
    private fun followingView(v: WalletView): WalletView {
        val at = isoString(milliseconds = currentMilliseconds())
        fun message(topic: String, height: Long, entries: List<Pair<String, Long>>, outcome: SocketOutcome) =
            SocketMessageView(topic = topic, height = height, entries = entries, outcome = outcome)
        val h = height
        val log = listOf(
            SocketFrameView(at = at, type = "subscribed", bytes = 101, height = null, messages = emptyList()),
            SocketFrameView(
                at = at, type = "height", bytes = 446, height = h + 1,
                messages = listOf(
                    message("shielded.generations", h + 1, listOf("commitments" to 72L, "nullifiers" to 0L), SocketOutcome.applied),
                    message("dust.generations", h + 1, listOf("first-coins" to 0L, "first-coins-changes" to 0L, "spends" to 0L), SocketOutcome.applied),
                ),
            ),
            SocketFrameView(
                at = at, type = "height", bytes = 360, height = h + 2,
                messages = listOf(
                    message("shielded.generations", h + 2, listOf("commitments" to 36L, "nullifiers" to 7L), SocketOutcome.applied),
                    message("dust.generations", h + 2, listOf("first-coins" to 0L, "first-coins-changes" to 0L, "spends" to 0L), SocketOutcome.applied),
                ),
            ),
        )
        val socket = SocketView(
            url = "ws://127.0.0.1:10540", state = SocketState.connected, since = at, topics = listOf("shielded.generations", "dust.generations"),
            frames = 2, bytes = 907, gaps = 0, shieldedHeight = h + 2, dustHeight = h + 2, inStep = true, tailReads = 0, steps = 0, log = log,
            lastFrame = "{\"type\":\"height\",\"height\":\"${h + 3}\",\"messages\":[…]} (made up)",
            unshieldedTopic = if (v.unshielded?.served == true) UnshieldedTopicState.subscribed else UnshieldedTopicState.none,
            unshieldedHeight = v.unshielded?.height,
        )
        return v.copy(
            entries = v.entries + 3, pending = 1,
            following = FollowingStatus(connected = true, inStep = true, shieldedHeight = h + 2, dustHeight = h + 2, frames = 2, gaps = 0),
            socket = socket, readDelay = if (readDue) 0 else 5, readIn = if (readDue) 0 else 3, unshielded = v.unshielded?.with(socket = socket),
        )
    }

    /** How long a sync takes, in milliseconds: 300, or the seconds `-UmbraUITestFixtureSyncSeconds <s>` gives. */
    private val syncMilliseconds: Long
        get() {
            val s = LaunchArguments.value("-UmbraUITestFixtureSyncSeconds")?.toDoubleOrNull()
            return if (s != null && s >= 0) (s * 1000).toLong() else 300
        }

    override suspend fun syncNow(progress: ((List<PhaseCost>) -> Unit)?): SyncReport {
        delay(syncMilliseconds)
        // A full sync after its data was dropped, as the live wallet's.
        val r = report
        forgotten = false
        reports = reports + r
        progress?.invoke(r.phases)
        return r
    }

    /** Nothing is read: the fixture sends no request. */
    override suspend fun updateFiles() {}

    override suspend fun readSpends(): SyncReport {
        val r = report
        reports = reports + r
        return r
    }

    override suspend fun timeScan() {
        measurements = listOf(ScanMeasurement(scanner = "cpu (fixture)", entries = 75_000, ms = 1_200.0, microsecondsPerEntry = 16.0, matches = 0))
    }

    override fun forgetData() {
        forgotten = true
    }

    override fun moved(server: String, options: WalletOptions, storage: Storage, scanner: Scanner): OpenWallet {
        val moved = FixtureWallet(server = server, options = options)
        moved.reports = reports
        return moved
    }

    override val syncedAt: Long? get() = if (reports.isEmpty()) null else currentMilliseconds()

    override val hasParameters: Boolean get() = true

    /** Nothing is read: the fixture's coins and Dust count as synced. */
    override fun notSynced(request: TransferRequest?): List<Unsynced> = emptyList()

    override suspend fun syncFor(request: TransferRequest?, after: Int): Int = after

    override fun transferNow(): Long = currentMilliseconds()

    override fun draft(request: TransferRequest, now: ULong): DraftedTransfer =
        throw WalletError("this fixture wallet's coins are made up, with no paths to a root: it cannot build a transfer")

    override fun draftUnshielded(request: TransferRequest, now: ULong): DraftedUnshieldedTransfer =
        throw WalletError("this fixture wallet's outputs and Dust are made up: it cannot build a transfer")

    override fun markSent(hash: String?, positions: List<Long>, outputs: List<String>, chains: List<Long>) {}

    override fun record(transfer: SentTransfer) {}

    override fun draftDappBalance(transaction: ByteArray, now: ULong): DraftedDappBalance =
        throw ConnectorError(ConnectorErrorCode.insufficientFunds, "this fixture wallet's Dust is made up: it cannot pay a fee")

    /** Nothing waits for a sync here: the draft. */
    override fun draftDappBalanceBeforeSync(transaction: ByteArray, now: ULong): DraftedDappBalance? = draftDappBalance(transaction, now = now)

    /** Its rows are made up: nothing to read. */
    override suspend fun readNightRows(
        transaction: ByteArray,
        now: ULong,
        since: List<UnshieldedRow>?,
        catchUp: Boolean,
        hold: suspend (read: suspend () -> Unit) -> Boolean,
    ): NightRowsRead =
        NightRowsRead(changed = false, refusal = null, rows = since ?: emptyList())
}
