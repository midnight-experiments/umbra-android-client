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
// - **Its sync** reads no server: it is where "the height that holds a transfer arrives". For each transfer the node put
//   in a block whose coins are not seen spent yet, it marks those coins spent at that height, adds the change as a new
//   coin of the wallet's, and moves the Dust chain past the spend; then the wallet settles its transfers as after any
//   sync (`settleSent`). A refused transfer, or one never put in a block, changes nothing.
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
import umbra.wallet.DraftedTransfer
import umbra.wallet.DustChain
import umbra.wallet.DustChainStatus
import umbra.wallet.DustCoin
import umbra.wallet.GroupRecord
import umbra.wallet.PhaseCost
import umbra.wallet.Scanner
import umbra.wallet.SentTransfer
import umbra.wallet.SpendPlace
import umbra.wallet.Storage
import umbra.wallet.SyncReport
import umbra.wallet.Wallet
import umbra.wallet.WalletCoin
import umbra.wallet.WalletError
import umbra.wallet.WalletOptions
import umbra.wallet.currentMilliseconds
import umbra.wallet.describeError
import umbra.wallet.draftTransfer
import umbra.wallet.isoString
import umbra.wallet.keysFromSecret
import umbra.wallet.markSent
import umbra.wallet.record
import umbra.wallet.saveHalves
import umbra.wallet.settleSent
import umbra.wallet.transferInputs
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

    init {
        val o = options.copy(network = fixture["network"]?.string ?: "local-test")
        val secret = fixture["secret"]?.string
        val seconds = fixture["now"]?.int
        val parameters = fixture["sync"]?.get("parameters")
        if (secret == null || seconds == null || parameters == null) throw WalletError("the transfer fixture lacks its secret, time or parameters")
        now = seconds * 1000
        this.parameters = parameters
        wallet = Wallet.withKeys(server = server, keys = keysFromSecret(secret), options = o, storage = storage)
        if (!wallet.synced) seed()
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

    // OpenWallet.

    override fun currentState(version: Int, scanSetup: String?): WalletState = WalletState(
        view = wallet.view(at = now), reports = reports, lastFull = reports.lastOrNull { it.kind == "first" },
        lastIncremental = reports.lastOrNull { it.kind == "incremental" }, lastUpdate = null, synced = wallet.synced,
        scanner = "cpu (transfer fixture)", scanSetup = null, scanMeasurements = emptyList(), version = version,
    )

    /**
     * The height that holds each transfer arrives: its coins spent at that height, its change a new coin, its Dust chain
     * past the spend; then the wallet settles its transfers. Reads no server.
     */
    override suspend fun syncNow(progress: ((List<PhaseCost>) -> Unit)?): SyncReport {
        val log = arrayListOf("Transfer fixture of the UI tests: no server is read; the heights that hold the transfers sent arrive.")
        var error: String? = null
        try {
            val shielded = wallet.shielded
            for (t in wallet.transfers) {
                val height = t.height ?: continue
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
            wallet.settleSent(now = now)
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

    /** Nothing is read: the fixture sends no request, and has no update between its syncs. */
    override suspend fun updateFiles() {}

    override suspend fun readSpends(): SyncReport = syncNow(progress = null)

    override suspend fun timeScan() {
        throw WalletError("the transfer fixture holds no commitments file to scan")
    }

    override fun forgetData() {
        wallet.forget()
        seed()
    }

    override fun moved(server: String, options: WalletOptions, storage: Storage, scanner: Scanner): OpenWallet {
        val moved = TransferFixtureWallet(server = server, options = options, storage = storage)
        moved.reports = reports
        return moved
    }

    override val syncedAt: Long? get() = if (reports.isEmpty()) null else currentMilliseconds()

    override val hasParameters: Boolean get() = true

    override fun transferNow(): Long = now

    override fun draft(request: TransferRequest, now: ULong): DraftedTransfer = draftTransfer(
        keys = wallet.keys,
        inputs = transferInputs(
            keys = wallet.keys, shielded = wallet.shielded, dust = wallet.dust, network = wallet.network, parameters = parameters, request = request,
            now = now,
        ),
    )

    override fun markSent(hash: String?, positions: List<Long>, chain: Long?) = wallet.markSent(hash, positions, chain)

    override fun record(transfer: SentTransfer) = wallet.record(transfer)
}
