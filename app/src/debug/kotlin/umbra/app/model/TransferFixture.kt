// The transfer fixture of the UI tests, in debug builds only (`-UmbraUITestTransferFixture`): a live `Wallet` that holds
// the last sync of a made-up chain, so the Send sheet can build, prove and submit a real transaction with no server and
// no secret. The chain is the one `scripts/transfer-web-wallet.mts` makes with the web wallet's own code
// (`transfer-web-wallet.json`, among the debug build's Java resources only): a mnemonic from fixed entropy, the network
// `local-test`, four shielded coins of two tokens, one Dust chain, the ledger parameters, the time of its last block.
// Everything in it is public. A transaction it builds and proves is accepted by the native ledger verifier against that
// chain's state (`transfer-state.bin`), which is how the UI tests check what the stand-in node received.
//
// - **Its store**: the wallet's own, as a live wallet's (`FileStorage` when Config keeps synced data): at its first
//   opening it is seeded with the chain's last sync; after that it reads what it stored, the coins' marks and the
//   transfers sent among it, so a relaunch shows them again and Logout deletes them.
// - **Its time** is the chain's (`now` of the fixture, a second after its last block): a transfer is dated then, so its
//   Dust spend is within the time the chain takes it, whatever today's date.
// - **Its unshielded outputs**, while the wallet reads its unshielded tokens (the Wallet screen's switch): the chain the
//   web wallet's code made has none, so four NIGHT outputs are made up (5, 2, 1.5 and 0.5 NIGHT, intent hashes from
//   fixed text), synced to the chain's last height. The ledger's checks of an unshielded transfer (`checkWellFormed`)
//   read no ledger state, so a transfer of them passes those checks, the stand-in node takes it, and the native ledger
//   verifier would refuse it against the chain's state: those outputs are not in it.
// - **NIGHT a dApp's allowance counts** (`-UmbraUITestNightRow <row>`, a row as the routes give it, as JSON, with its
//   `registeredForDustGeneration`): held with those outputs as a topic's frame brings one, with no block time and no
//   flag (spec 00105, Decisions 10 and 11). The read of what such a row lacks (`readNightRows`) is the live wallet's
//   (`readNightFields`), against routes of the fixture's own that give the row whole (it reads no server);
//   `-UmbraUITestNightRowsFail` makes them answer `500`, as a server that fails.
// - **Its sync** reads no server: it is where "the height that holds a transfer arrives". For each transfer the node put
//   in a block whose coins or unshielded outputs are not seen spent yet, it marks them spent at that height, adds the
//   change as a new coin or output of the wallet's, and moves the Dust chain past the spend; then the wallet settles its
//   transfers as after any sync and its read of the unshielded routes (`settleSent`). A refused transfer, or one never
//   put in a block, changes nothing.
// - **A write refused** (`-UmbraUITestRefuseWrite <which>`): its store refuses one of a transfer's writes, as a full disk
//   would: `record`, the record written before the submission; `marks`, the marks at the node's first status;
//   `status`, the record's "submitted" after them. Once only; every other write goes through.
// - **Paths that wait** (`-UmbraUITestPathsWait`): the coins and the Dust chain a draft uses are not synced, as a live
//   wallet's whose groups did not fit the last sync's calls (Decision 8 of spec 00105), until a sync for their paths
//   (`syncFor`, the transfer's step Paths, the connector's draft): before it, `notSynced` names them and a draft
//   refuses "sync again". Once per launch. With `-UmbraUITestPathsSyncFails` too, that sync never passes: `syncFor`
//   throws `NotSynced` after the bound's 3 syncs, the last failed, as a live wallet's behind a server that keeps
//   failing; with `-UmbraUITestPathsHeldMessage` as well, the paths are read by the time it throws, as what a message
//   held during those syncs changes once applied (the chosen coin spent, others synced). `-UmbraUITestPathsSyncs <n>`:
//   the n-th sync passes (1 by default). `-UmbraUITestPathsWaitAgain`: once passed, the paths wait again at the second
//   check after it, which is step Build's (the first is step Paths' own), as a Night record a message applied between
//   the two steps rewrites.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/TransferFixture.swift.

package umbra.app

import kotlinx.coroutines.delay
import umbra.client.Bytes
import umbra.client.DustParameters
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.NameEntry
import umbra.client.Profile
import umbra.client.SyncModule
import umbra.client.manifestFormat
import umbra.wallet.CostTotals
import umbra.wallet.countsNightOf
import umbra.wallet.DraftedDappBalance
import umbra.wallet.DraftedTransfer
import umbra.wallet.DraftedUnshieldedTransfer
import umbra.wallet.DustChain
import umbra.wallet.DustChainStatus
import umbra.wallet.DustCoin
import umbra.wallet.HTTPRequest
import umbra.wallet.HTTPResponse
import umbra.wallet.HTTPTransport
import umbra.wallet.NotSynced
import umbra.wallet.GroupRecord
import umbra.wallet.PhaseCost
import umbra.wallet.Scanner
import umbra.wallet.SentStatus
import umbra.wallet.SentTransfer
import umbra.wallet.SettleScope
import umbra.wallet.SpendPlace
import umbra.wallet.Storage
import umbra.wallet.SyncReport
import umbra.wallet.NightRowsRead
import umbra.wallet.UnshieldedClient
import umbra.wallet.UnshieldedOutput
import umbra.wallet.UnshieldedRow
import umbra.wallet.Unsynced
import umbra.wallet.Wallet
import umbra.wallet.WalletCoin
import umbra.wallet.WalletError
import umbra.wallet.WalletOptions
import umbra.wallet.currentMilliseconds
import umbra.wallet.describeError
import umbra.wallet.draftCarriedDappBalance
import umbra.wallet.draftTransfer
import umbra.wallet.draftUnshieldedTransfer
import umbra.wallet.isoString
import umbra.wallet.keysFromSecret
import umbra.wallet.markSent
import umbra.wallet.nightOutputs
import umbra.wallet.nightTokenType
import umbra.wallet.readNightFields
import umbra.wallet.readUnshieldedRow
import umbra.wallet.record
import umbra.wallet.saveHalves
import umbra.wallet.settleSent
import umbra.wallet.transferInputs
import umbra.wallet.unshieldedTransferInputs
import uniffi.ps_client.TransferRequest

class TransferFixtureWallet(server: String, options: WalletOptions, storage: Storage) : OpenWallet {
    companion object {
        const val argument = "-UmbraUITestTransferFixture"

        /** The fixture's text, from the debug build's Java resources. */
        private fun text(): String =
            TransferFixtureWallet::class.java.getResourceAsStream("/umbra/app/transfer-web-wallet.json")?.use { it.readBytes().decodeToString() }
                ?: throw WalletError("the transfer fixture is not in this build")
    }

    val wallet: Wallet
    private val fixture: JSONValue = JSON.value(text())

    /** The chain's time, milliseconds since 1970. */
    private val now: Long
    private val parameters: JSONValue
    private var reports: List<SyncReport> = emptyList()

    /** The store, which refuses writes while told to; the write to refuse (`-UmbraUITestRefuseWrite`), until refused. */
    private val store: RefusingStore = RefusingStore(storage)
    private var refuse: String? = LaunchArguments.value("-UmbraUITestRefuseWrite")

    /** The row `-UmbraUITestNightRow` gives, whole, as the fixture's routes give it; null without one. */
    private val nightRow: UnshieldedRow? =
        LaunchArguments.value("-UmbraUITestNightRow")?.let { text -> runCatching { readUnshieldedRow(JSON.value(text)) }.getOrNull() }

    init {
        val o = options.copy(network = fixture["network"]?.string ?: "local-test")
        val secret = fixture["secret"]?.string
        val seconds = fixture["now"]?.int
        val parameters = fixture["sync"]?.get("parameters")
        if (secret == null || seconds == null || parameters == null) throw WalletError("the transfer fixture lacks its secret, time or parameters")
        now = seconds * 1000
        this.parameters = parameters
        wallet = Wallet.withKeys(server = server, keys = keysFromSecret(secret), options = o, storage = store)
        if (!wallet.synced) seed()
        seedUnshielded()
    }

    // The chain's last sync.

    private fun hex(value: JSONValue?): ByteArray {
        val text = value?.string ?: throw WalletError("the transfer fixture holds no hex where one is expected")
        return Bytes.fromHex(text)
    }

    private fun string(value: JSONValue?): String = value?.string ?: throw WalletError("the transfer fixture lacks a field")

    private fun long(value: JSONValue?): Long = value?.int ?: throw WalletError("the transfer fixture lacks a number")

    private fun dustCoin(j: JSONValue): DustCoin = DustCoin(
        initialValue = string(j["initialValue"]), nonce = hex(j["nonce"]), seq = long(j["seq"]).toUInt(), ctime = long(j["ctime"]).toULong(),
        backingNight = string(j["backingNight"]), mtIndex = long(j["mtIndex"]),
    )

    /**
     * Writes the chain's last sync into the wallet's store, as a sync would leave it. The manifests' fields a transfer
     * does not read and the store's writer asks for (each file's entry size, an etag, the Dust tree's size and open
     * root) are made up.
     */
    private fun seed() {
        val etag = "0".repeat(64)
        val sync = fixture["sync"] ?: throw WalletError("the transfer fixture lacks its sync")
        val s = sync["shielded"] ?: throw WalletError("the transfer fixture lacks its shielded half")
        val m = s["manifest"] ?: throw WalletError("the transfer fixture lacks its shielded manifest")
        val shielded = wallet.shielded
        shielded.state = shielded.state.copy(
            genesis = string(m["genesis"]),
            manifest = Manifest(
                module = SyncModule.shielded, format = manifestFormat, genesis = string(m["genesis"]), height = long(m["height"]), blockHash = etag,
                blockTime = string(m["blockTime"]), oldestHeight = long(m["height"]), globalTtl = 0, eraFirstHeight = null, parameters = null,
                profile = Profile.ipirSp1,
                names = mapOf(
                    "commitments" to NameEntry(fileBytes = 36, entries = long(m["names"]?.get("commitments")?.get("entries")), etag = etag),
                    "paths" to NameEntry(
                        fileBytes = 32, root = string(m["names"]?.get("paths")?.get("root")), openRoot = string(m["names"]?.get("paths")?.get("openRoot")),
                        etag = etag,
                    ),
                ),
            ),
            coins = (s["coins"]?.array ?: emptyList()).map { c ->
                WalletCoin(
                    position = long(c["position"]), commitment = string(c["commitment"]), nonce = string(c["nonce"]), type = string(c["type"]),
                    value = string(c["value"]), nullifier = string(c["nullifier"]), foundAt = long(c["foundAt"]), spentEntries = emptyList(),
                    cleanReads = emptyList(), pathHeight = long(c["pathHeight"]),
                )
            },
        )
        val groups = shielded.groups.toMutableMap()
        for (g in s["groups"]?.array ?: emptyList()) {
            groups[long(g["group"])] = GroupRecord(record = hex(g["record"]), full = g["full"]?.bool ?: false, height = long(g["height"]))
        }
        shielded.groups = groups.toMap()
        shielded.roots = hex(s["roots"])
        val d = sync["dust"] ?: throw WalletError("the transfer fixture lacks its Dust half")
        val dm = d["manifest"] ?: throw WalletError("the transfer fixture lacks its Dust manifest")
        val p = dm["parameters"]
        val dust = wallet.dust ?: throw WalletError("the transfer fixture's wallet has no Dust half")
        val paths = string(dm["names"]?.get("paths")?.get("root"))
        val generation = string(dm["names"]?.get("generation-paths")?.get("root"))
        dust.state = dust.state.copy(
            genesis = string(dm["genesis"]),
            eraFirstHeight = long(dm["eraFirstHeight"]),
            manifest = Manifest(
                module = SyncModule.dust, format = manifestFormat, genesis = string(dm["genesis"]), height = long(dm["height"]), blockHash = etag,
                blockTime = string(dm["blockTime"]), oldestHeight = long(dm["height"]), globalTtl = 0, eraFirstHeight = long(dm["eraFirstHeight"]),
                parameters = DustParameters(
                    nightDustRatio = string(p?.get("nightDustRatio")).toULong(), generationDecayRate = string(p?.get("generationDecayRate")).toULong(),
                    dustGracePeriodSeconds = string(p?.get("dustGracePeriodSeconds")).toULong(),
                ),
                profile = Profile.ipirSp1,
                names = mapOf(
                    "paths" to NameEntry(fileBytes = 32, leaves = 2, root = paths, openRoot = paths, etag = etag),
                    "generation-paths" to NameEntry(fileBytes = 32, root = generation, openRoot = generation, etag = etag),
                ),
            ),
            chains = (d["chains"]?.array ?: emptyList()).map { j ->
                DustChain(
                    index = long(j["index"]), record = hex(j["record"]),
                    first = dustCoin(j["first"] ?: throw WalletError("the transfer fixture's chain lacks its first coin")),
                    last = dustCoin(j["last"] ?: throw WalletError("the transfer fixture's chain lacks its last coin")),
                    steps = long(j["steps"]).toInt(),
                    status = DustChainStatus.entries.firstOrNull { it.rawValue == string(j["status"]) }
                        ?: throw WalletError("the transfer fixture's chain has a status this build does not know"),
                    commitmentPathHeight = long(j["commitmentPathHeight"]), generationPathHeight = long(j["generationPathHeight"]),
                    commitmentPath = (j["commitmentPath"]?.array ?: emptyList()).map { hex(it) },
                    generationPath = (j["generationPath"]?.array ?: emptyList()).map { hex(it) },
                )
            },
        )
        wallet.saveHalves()
    }

    /**
     * The made-up NIGHT outputs, when the wallet reads its unshielded tokens and has none stored yet: synced to the
     * chain's last height, as a read of the unshielded routes would leave them.
     */
    private fun seedUnshielded() {
        val half = wallet.unshielded ?: return
        if (half.state.height != null) return
        val m = fixture["sync"]?.get("shielded")?.get("manifest") ?: throw WalletError("the transfer fixture lacks its shielded manifest")
        val height = long(m["height"])
        // NIGHT a dApp's allowance counts, as a topic's frame brought it: no block time, no flag.
        val allowed = nightRow?.let { listOf(UnshieldedOutput(row = it.copy(blockTime = null, registeredForDustGeneration = null))) } ?: emptyList()
        half.state = half.state.copy(
            outputs = allowed + listOf("5000000", "2000000", "1500000", "500000").mapIndexed { i, value ->
                UnshieldedOutput(
                    row = UnshieldedRow(
                        intentHash = Bytes.sha256Hex("transfer fixture unshielded output $i".toByteArray(Charsets.UTF_8)), outputNo = 0,
                        tokenType = nightTokenType, value = value, height = height - 10 + i, txIndex = 0, blockTime = string(m["blockTime"]),
                        spentHeight = null, spentTxIndex = null,
                    ),
                )
            },
            height = height,
            hash = "0".repeat(64),
        )
        wallet.saveHalves()
    }

    // OpenWallet.

    override fun currentState(version: Int, scanSetup: String?): WalletState = WalletState(
        view = wallet.view(at = now), reports = reports, lastFull = reports.lastOrNull { it.kind == "first" },
        lastIncremental = reports.lastOrNull { it.kind == "incremental" }, lastUpdate = null, synced = wallet.synced,
        scanner = "cpu (transfer fixture)", scanSetup = null, scanMeasurements = emptyList(), version = version,
    )

    /**
     * The height that holds each transfer arrives: its coins or unshielded outputs spent at that height, its change a new
     * coin or output, its Dust chain past the spend; then the wallet settles its transfers. Reads no server.
     */
    override suspend fun syncNow(progress: ((List<PhaseCost>) -> Unit)?): SyncReport {
        val log = arrayListOf("Transfer fixture of the UI tests: no server is read; the heights that hold the transfers sent arrive.")
        var error: String? = null
        try {
            val shielded = wallet.shielded
            for (t in wallet.transfers) {
                val height = t.height ?: continue
                if (t.isUnshielded) {
                    unshieldedArrives(t, height = height)?.let { log.add(it) }
                    continue
                }
                val coins = shielded.state.coins.toMutableList()
                val marked = coins.indices.filter { coins[it].sentIn == t.hash }
                if (marked.isEmpty()) continue
                for (i in marked) {
                    coins[i] = coins[i].copy(spentEntries = listOf(height), spend = SpendPlace.placed(height = height, transactionIndex = 0, entry = height), pathHeight = null)
                }
                val change = t.change
                if (change != null) {
                    val position = (coins.maxOfOrNull { it.position } ?: 0) + 1
                    val made = Bytes.sha256Hex("transfer fixture change ${t.hash}".toByteArray(Charsets.UTF_8))
                    coins.add(
                        WalletCoin(
                            position = position, commitment = made, nonce = made, type = t.type, value = change,
                            nullifier = Bytes.sha256Hex("transfer fixture change nullifier ${t.hash}".toByteArray(Charsets.UTF_8)), foundAt = height,
                            spentEntries = emptyList(), cleanReads = emptyList(),
                        ),
                    )
                }
                shielded.state = shielded.state.copy(coins = coins.toList())
                // The chain's coin was spent by the fee: as the Dust sync does when it walks past a spend, the mark goes.
                wallet.dust?.let { dust ->
                    dust.state = dust.state.copy(chains = dust.state.chains.map { if (it.sentIn == t.hash) it.copy(sentIn = null) else it })
                }
                log.add("Height $height arrived: ${marked.size} coin(s) of ${t.hash.take(16)}… spent${change?.let { ", change $it received" } ?: ""}.")
            }
            wallet.saveHalves()
            // As a sync does: its settling, then the read of the unshielded routes and theirs.
            wallet.settleSent(now = now)
            if (wallet.unshielded != null) wallet.settleSent(now = now, scope = SettleScope.unshielded)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            error = describeError(e)
        }
        delay(300)
        val phase = PhaseCost(phase = "transfer fixture · heights", ms = 300.0, note = "no request")
        val report = SyncReport(
            startedAt = isoString(milliseconds = currentMilliseconds()), kind = if (reports.isEmpty()) "first" else "incremental",
            scanner = "cpu (transfer fixture)", phases = listOf(phase), totals = CostTotals(), requests = emptyList(), shielded = null, dust = null,
            log = log.toList(), error = error,
        )
        reports = reports + report
        progress?.invoke(report.phases)
        return report
    }

    /**
     * The height that holds the unshielded transfer `t` arrives: the outputs it marked show spent at `height`, its change
     * is a new output of the wallet's, and its Dust chain is past the spend. Null when it marked no output still unspent.
     */
    private fun unshieldedArrives(t: SentTransfer, height: Long): String? {
        val half = wallet.unshielded ?: return null
        val outputs = half.state.outputs.toMutableList()
        val marked = outputs.indices.filter { outputs[it].sentIn == t.hash && outputs[it].row.spentHeight == null }
        if (marked.isEmpty()) return null
        for (i in marked) outputs[i] = outputs[i].copy(row = outputs[i].row.copy(spentHeight = height, spentTxIndex = 0))
        val change = t.change
        if (change != null) {
            // The change is the intent's second output: the payment is its first.
            outputs.add(
                UnshieldedOutput(
                    row = UnshieldedRow(
                        intentHash = Bytes.sha256Hex("transfer fixture unshielded change ${t.hash}".toByteArray(Charsets.UTF_8)), outputNo = 1,
                        tokenType = t.type, value = change, height = height, txIndex = 0, blockTime = isoString(milliseconds = now),
                        spentHeight = null, spentTxIndex = null,
                    ),
                ),
            )
        }
        half.state = half.state.copy(outputs = outputs.toList(), height = maxOf(half.state.height ?: 0, height))
        wallet.dust?.let { dust ->
            dust.state = dust.state.copy(chains = dust.state.chains.map { if (it.sentIn == t.hash) it.copy(sentIn = null) else it })
        }
        return "Height $height arrived: ${marked.size} unshielded output(s) of ${t.hash.take(16)}… spent${change?.let { ", change $it received" } ?: ""}."
    }

    /** Nothing is read: the fixture sends no request, and has no update between its syncs. */
    override suspend fun updateFiles() {}

    override suspend fun readSpends(): SyncReport = syncNow(progress = null)

    override suspend fun timeScan() {
        throw WalletError("the transfer fixture holds no commitments file to scan")
    }

    override fun forgetData() {
        wallet.forget()
        seed()
        seedUnshielded()
    }

    override fun moved(server: String, options: WalletOptions, storage: Storage, scanner: Scanner): OpenWallet {
        val moved = TransferFixtureWallet(server = server, options = options, storage = storage)
        moved.reports = reports
        return moved
    }

    override val syncedAt: Long? get() = if (reports.isEmpty()) null else currentMilliseconds()

    override val hasParameters: Boolean get() = true

    override fun transferNow(): Long = now

    /** Whether what a draft uses waits for a sync of its paths (`-UmbraUITestPathsWait`), until `syncFor`. */
    private var pathsWait = LaunchArguments.contains("-UmbraUITestPathsWait")

    /** Whether the sync for the paths fails each time (`-UmbraUITestPathsSyncFails`). */
    private val pathsSyncFails = LaunchArguments.contains("-UmbraUITestPathsSyncFails")

    /** Whether the paths are read by the time the failed syncs' refusal comes (`-UmbraUITestPathsHeldMessage`). */
    private val pathsHeldMessage = LaunchArguments.contains("-UmbraUITestPathsHeldMessage")

    /** The sync for the paths that passes, counted over the launch (`-UmbraUITestPathsSyncs <n>`). */
    private val pathsSyncToPass = LaunchArguments.value("-UmbraUITestPathsSyncs")?.toIntOrNull() ?: 1
    private var pathsSyncsRun = 0

    /** The checks to come before the paths wait again once (`-UmbraUITestPathsWaitAgain`); null when they will not. */
    private var pathsAgainIn: Int? = null
    private var pathsWaitAgain = LaunchArguments.contains("-UmbraUITestPathsWaitAgain")

    /** Nothing is read: the fixture's coins and Dust count as synced, but while their paths wait (`pathsWait`). */
    override fun notSynced(request: TransferRequest?): List<Unsynced> {
        pathsAgainIn?.let { left ->
            pathsAgainIn = if (left <= 1) null else left - 1
            if (left <= 1) pathsWait = true
        }
        if (!pathsWait) return emptyList()
        val dust = Unsynced(module = SyncModule.dust, why = "Dust chain 0: its Night record has no generation path at the sync's height")
        val coin = request?.let { r -> wallet.shielded.state.coins.firstOrNull { it.type == Bytes.hex(r.tokenType) } } ?: return listOf(dust)
        return listOf(Unsynced(module = SyncModule.shielded, why = "the coin at position ${coin.position}: its group was not read yet"), dust)
    }

    /**
     * The syncs for the paths while they wait, as `Wallet.syncFor` runs them (`after` already run, `Wallet.pathSyncs` at
     * most); they read no server. The `pathsSyncToPass`-th passes; failing (`pathsSyncFails`), each fails and the paths
     * still wait, but with `pathsHeldMessage`, read by the time `NotSynced` is thrown.
     */
    override suspend fun syncFor(request: TransferRequest?, after: Int): Int {
        var syncs = after
        var failed: String? = null
        while (pathsWait && syncs < Wallet.pathSyncs) {
            syncs += 1
            pathsSyncsRun += 1
            if (pathsSyncFails) {
                failed = "the fixture's sync for the paths fails"
            } else if (pathsSyncsRun >= pathsSyncToPass) {
                pathsWait = false
                failed = null
            }
        }
        if (pathsWait) {
            val missing = notSynced(request)
            if (pathsHeldMessage) pathsWait = false
            throw NotSynced(missing = missing, syncs = syncs, failed = failed)
        }
        if (pathsWaitAgain && syncs > after) {
            pathsWaitAgain = false
            pathsAgainIn = 2
        }
        return syncs
    }

    /** A draft's refusal while the paths wait, as a live wallet's draft refuses a coin whose group was not read. */
    private fun pathsRead() {
        if (pathsWait) throw WalletError("the wallet has not read the paths this draft uses: sync again")
    }

    override fun draft(request: TransferRequest, now: ULong): DraftedTransfer {
        pathsRead()
        return draftTransfer(
            keys = wallet.keys,
            inputs = transferInputs(
                keys = wallet.keys, shielded = wallet.shielded, dust = wallet.dust, network = wallet.network, parameters = parameters, request = request,
                now = now,
            ),
        )
    }

    override fun draftUnshielded(request: TransferRequest, now: ULong): DraftedUnshieldedTransfer {
        pathsRead()
        return draftUnshieldedTransfer(
            keys = wallet.keys,
            inputs = unshieldedTransferInputs(
                keys = wallet.keys, unshielded = wallet.unshielded, dust = wallet.dust, network = wallet.network, parameters = parameters,
                request = request, now = now,
            ),
        )
    }

    override fun markSent(hash: String?, positions: List<Long>, outputs: List<String>, chains: List<Long>) =
        refusing("marks", hash != null) { wallet.markSent(hash, positions = positions, outputs = outputs, chains = chains) }

    override fun record(transfer: SentTransfer) {
        val first = wallet.transfers.none { it.hash == transfer.hash }
        val which = if (first) "record" else if (transfer.status == SentStatus.submitted) "status" else ""
        refusing(which, true) { wallet.record(transfer) }
    }

    /** Runs `body` with the store refusing every write, when `which` is the write to refuse and it was not refused yet. */
    private fun refusing(which: String, `when`: Boolean, body: () -> Unit) {
        if (!`when` || refuse != which) return body()
        refuse = null
        store.refusing = true
        try {
            body()
        } finally {
            store.refusing = false
        }
    }

    override fun draftDappBalance(transaction: ByteArray, now: ULong): DraftedDappBalance {
        pathsRead()
        return umbra.wallet.draftDappBalance(
            keys = wallet.keys, dust = wallet.dust, network = wallet.network, parameters = parameters, transaction = transaction,
            night = wallet.nightOutputs(now), now = now,
        )
    }

    /**
     * As `Wallet.draftDappBalanceBeforeSync`: while the paths wait, only a fee the Dust the transaction carries pays whole
     * is drafted, with no chain offered.
     */
    override fun draftDappBalanceBeforeSync(transaction: ByteArray, now: ULong): DraftedDappBalance? {
        if (notSynced(null).isEmpty()) return draftDappBalance(transaction, now = now)
        return draftCarriedDappBalance(
            keys = wallet.keys, network = wallet.network, parameters = parameters, transaction = transaction, night = wallet.nightOutputs(now), now = now,
        )
    }

    /**
     * What the NIGHT rows the draft counts lack, read as the live wallet reads it (`readNightFields`, probed with the
     * fixture's parameters), from the fixture's routes, which give `nightRow` whole at the rows' height, or answer `500`
     * with `-UmbraUITestNightRowsFail`. No catch-up: nothing comes to the fixture between its syncs.
     */
    override suspend fun readNightRows(
        transaction: ByteArray,
        now: ULong,
        since: List<UnshieldedRow>?,
        catchUp: Boolean,
        hold: suspend (read: suspend () -> Unit) -> Boolean,
    ): NightRowsRead {
        val half = wallet.unshielded ?: return NightRowsRead(changed = false, refusal = null, rows = emptyList())
        if (since != null) return NightRowsRead(changed = false, refusal = null, rows = since)
        val routes = NightRoutes(row = nightRow, height = half.state.height ?: 0, failing = LaunchArguments.contains("-UmbraUITestNightRowsFail"))
        var read = NightRowsRead(changed = false, refusal = null, rows = half.nightRows())
        hold {
            read = readNightFields(UnshieldedClient(base = "http://transfer-fixture", transport = routes), half) { probed ->
                countsNightOf(
                    keys = wallet.keys, network = wallet.network, parameters = parameters, transaction = transaction, unshielded = half, probed = probed,
                    now = now,
                )
            }
        }
        return read
    }
}

/** The fixture's `mod-unshielded` for the NIGHT rows' read: `outputs` and `changes` give `row` alone, at `height`. */
private class NightRoutes(private val row: UnshieldedRow?, private val height: Long, private val failing: Boolean) : HTTPTransport {
    override suspend fun send(request: HTTPRequest): HTTPResponse {
        fun json(status: Int, body: String) = HTTPResponse(status = status, headers = mapOf("content-type" to "application/json"), body = body.toByteArray(Charsets.UTF_8))
        if (failing) return json(500, """{"error":{"code":"internal","message":"the transfer fixture's routes fail"}}""")
        val since = Regex("[?&]since=(\\d+)").find(request.url.rawQuery ?: "")?.groupValues?.get(1)?.toLong() ?: -1
        val rows = listOfNotNull(row?.takeIf { it.height > since }).joinToString(",") { r ->
            """{"intentHash":"0x${r.intentHash}","outputNo":${r.outputNo},"tokenType":"0x${r.tokenType}","value":"${r.value}",""" +
                """"height":"${r.height}","txIndex":${r.txIndex},"blockTime":${r.blockTime?.let { "\"$it\"" } ?: "null"},""" +
                """"spentHeight":null,"spentTxIndex":null,"registeredForDustGeneration":${r.registeredForDustGeneration}}"""
        }
        return json(200, """{"height":"$height","hash":"0x${"00".repeat(32)}","outputs":[$rows],"nextCursor":null}""")
    }
}

/** A store that refuses writes and deletions while `refusing` is set, as a full disk's would. */
private class RefusingStore(private val base: Storage) : Storage {
    @Volatile
    var refusing = false

    override fun read(key: String): ByteArray? = base.read(key)

    override fun write(key: String, value: ByteArray) {
        if (refusing) throw WalletError("the store refused the write, as the UI test asked")
        base.write(key, value)
    }

    override fun delete(key: String) {
        if (refusing) throw WalletError("the store refused the deletion, as the UI test asked")
        base.delete(key)
    }

    override fun keys(prefix: String): List<String> = base.keys(prefix)
}
