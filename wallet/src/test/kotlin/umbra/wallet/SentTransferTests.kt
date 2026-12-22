// The transfers sent (`send/SentTransfer.kt`) and the steps around a submission (`send/Sending.kt`), over the
// synthetic chain of made-up keys of `TransferTests` (`fixtures/transfer-web-wallet.json`), seeded into a wallet whose
// store is then read back as a new launch reads it:
//
// - a record kept and read back with the wallet's data, a record replaced by its hash, Logout's deletion and Full Sync's
//   (`forget`) taking it;
// - the marks on the coins and the Dust chains a transfer spends, kept over a new launch, and taken off after a refusal;
// - a write that fails (spec 00105, D6): the records in memory as they were, the marks held in memory;
// - settling after a sync (the web wallet's `#settleSent`): a coin seen spent unmarked and the record `spent`, a transfer
//   past its `goodUntil` freeing its coins and its chains and the record `expired`, nothing changed before either;
// - a transfer whose fee two chains pay (spec 00105, F1): both marked, freed and settled; a record kept when a fee took
//   one chain (`feeChain`) read as a list of one;
// - a dApp's fee netting the Dust its transaction carries (spec 00105, Decision 6, `fixtures/dapp-carried.json`): the
//   chains pay the rest, or none when that Dust covers the fee, and the transaction is then sealed alone; the approval's
//   words over the shared table of a dApp's fee (`fixtures/dapp-fee-cases.json`);
// - the node's verdicts that mean a root expired, and the check before a submission;
// - the view's JSON carrying the records in `send.sent`.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/SentTransferTests.swift`.

package umbra.wallet

import java.io.FileNotFoundException
import java.math.BigInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.NameEntry
import umbra.client.Profile
import umbra.client.SyncModule
import umbra.client.assertThrowsError
import umbra.client.manifestFormat
import uniffi.ps_client.DappFeeReview
import uniffi.ps_client.FeeShare
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.WalletKeys

class SentTransferTests {
    companion object {
        private fun fixtureText(name: String): String =
            (SentTransferTests::class.java.getResourceAsStream("/fixtures/$name") ?: throw FileNotFoundException("fixtures/$name"))
                .use { String(it.readBytes(), Charsets.UTF_8) }

        internal val fixture: JSONValue by lazy { JSON.value(fixtureText("transfer-web-wallet.json")) }

        /**
         * The example counter's deploy carrying Dust toward its fee (spec 00105, Decision 6): the whole value of one chain
         * of the fee case `twoChains`, and the web wallet's draft of each fee (the iOS wallet's
         * `scripts/dapp-carried-web-wallet.mts`).
         */
        internal val carried: JSONValue by lazy { JSON.value(fixtureText("dapp-carried.json")) }

        /** The fee case of the fixture whose fee two chains pay: the smaller, worth less than the fee, taken whole first. */
        private const val twoChains = "coins worth less than the fee taken first, completed by the next"

        internal fun hex(value: JSONValue?): ByteArray {
            val text = value?.string ?: throw WalletError("not hex: $value")
            return Bytes.fromHex(text)
        }

        private fun dustCoin(j: JSONValue): DustCoin = DustCoin(
            initialValue = j["initialValue"]!!.string!!, nonce = hex(j["nonce"]), seq = j["seq"]!!.int!!.toUInt(), ctime = j["ctime"]!!.int!!.toULong(),
            backingNight = j["backingNight"]!!.string!!, mtIndex = j["mtIndex"]!!.int!!,
        )

        /**
         * A wallet of the synthetic chain's made-up mnemonic, over `storage`, holding that chain's last sync as a sync would
         * leave it, written to `storage`. With `unshielded`, it reads its unshielded tokens (none read yet). With
         * `feeCase`, its Dust is that fee case's of the fixture (its chains and their roots) in place of the sync's.
         */
        internal fun seeded(storage: Storage, unshielded: Boolean = false, feeCase: String? = null): Wallet {
            val f = fixture
            val wallet = Wallet.open(
                server = "http://127.0.0.1:1", secret = f["secret"]!!.string!!,
                options = WalletOptions(network = f["network"]!!.string!!, unshielded = unshielded), storage = storage,
            )
            val s = f["sync"]!!["shielded"]!!
            val m = s["manifest"]!!
            // What a manifest's writer asks of each name beside what the chain gives: its file's entry size and an etag.
            val etag = "0".repeat(64)
            wallet.shielded.state = wallet.shielded.state.copy(
                genesis = m["genesis"]!!.string!!,
                manifest = Manifest(
                    module = SyncModule.shielded, format = manifestFormat, genesis = m["genesis"]!!.string!!, height = m["height"]!!.int!!,
                    blockHash = "0".repeat(64), blockTime = m["blockTime"]!!.string!!, oldestHeight = m["height"]!!.int!!, globalTtl = 0,
                    eraFirstHeight = null, parameters = null, profile = Profile.ipirSp1,
                    names = mapOf(
                        "commitments" to NameEntry(fileBytes = 36, entries = m["names"]!!["commitments"]!!["entries"]!!.int!!, etag = etag),
                        "paths" to NameEntry(
                            fileBytes = 32, root = m["names"]!!["paths"]!!["root"]!!.string!!, openRoot = m["names"]!!["paths"]!!["openRoot"]!!.string!!,
                            etag = etag,
                        ),
                    ),
                ),
            )
            for (g in s["groups"]!!.array!!) {
                wallet.shielded.groups = wallet.shielded.groups +
                    (g["group"]!!.int!! to GroupRecord(record = hex(g["record"]), full = g["full"]!!.bool!!, height = g["height"]!!.int!!))
            }
            wallet.shielded.roots = hex(s["roots"])
            wallet.shielded.state = wallet.shielded.state.copy(
                coins = s["coins"]!!.array!!.map { c ->
                    WalletCoin(
                        position = c["position"]!!.int!!, commitment = c["commitment"]!!.string!!, nonce = c["nonce"]!!.string!!, type = c["type"]!!.string!!,
                        value = c["value"]!!.string!!, nullifier = c["nullifier"]!!.string!!, foundAt = c["foundAt"]!!.int!!, spentEntries = emptyList(),
                        spend = null, cleanReads = emptyList(), pathHeight = c["pathHeight"]!!.int!!, sentIn = null,
                    )
                },
            )
            val d = feeCase?.let { name -> f["feeCases"]!!.array!!.first { it["name"]?.string == name } } ?: f["sync"]!!["dust"]!!
            val dm = d["manifest"]!!
            val p = dm["parameters"]!!
            val dust = wallet.dust!!
            dust.state = dust.state.copy(
                genesis = dm["genesis"]!!.string!!,
                eraFirstHeight = dm["eraFirstHeight"]!!.int!!,
                manifest = Manifest(
                    module = SyncModule.dust, format = manifestFormat, genesis = dm["genesis"]!!.string!!, height = dm["height"]!!.int!!,
                    blockHash = "0".repeat(64), blockTime = dm["blockTime"]!!.string!!, oldestHeight = dm["height"]!!.int!!, globalTtl = 0,
                    eraFirstHeight = dm["eraFirstHeight"]!!.int!!,
                    parameters = umbra.client.DustParameters(
                        nightDustRatio = p["nightDustRatio"]!!.string!!.toULong(), generationDecayRate = p["generationDecayRate"]!!.string!!.toULong(),
                        dustGracePeriodSeconds = p["dustGracePeriodSeconds"]!!.string!!.toULong(),
                    ),
                    profile = Profile.ipirSp1,
                    // The fields the writer asks for and a transfer does not read (the tree's size, the open group's root) are
                    // made up: the chain's one Dust coin is at index 1.
                    names = mapOf(
                        "paths" to NameEntry(
                            fileBytes = 32, leaves = 2, root = dm["names"]!!["paths"]!!["root"]!!.string!!,
                            openRoot = dm["names"]!!["paths"]!!["root"]!!.string!!, etag = etag,
                        ),
                        "generation-paths" to NameEntry(
                            fileBytes = 32, root = dm["names"]!!["generation-paths"]!!["root"]!!.string!!,
                            openRoot = dm["names"]!!["generation-paths"]!!["root"]!!.string!!, etag = etag,
                        ),
                    ),
                ),
                chains = d["chains"]!!.array!!.map { j ->
                    DustChain(
                        index = j["index"]!!.int!!, record = hex(j["record"]), first = dustCoin(j["first"]!!), last = dustCoin(j["last"]!!),
                        steps = j["steps"]!!.int!!.toInt(), status = enumValues<DustChainStatus>().first { it.rawValue == j["status"]!!.string!! },
                        commitmentPathHeight = j["commitmentPathHeight"]?.int, generationPathHeight = j["generationPathHeight"]?.int,
                        commitmentPath = j["commitmentPath"]?.array?.map { hex(it) }, generationPath = j["generationPath"]?.array?.map { hex(it) },
                        sentIn = null,
                    )
                },
            )
            wallet.saveHalves()
            return wallet
        }

        /** The same store opened again, as at a new launch. */
        internal fun reopened(storage: Storage, like: Wallet): Wallet =
            Wallet.withKeys(
                server = like.server, keys = like.keys, options = WalletOptions(network = like.network, unshielded = like.unshielded != null),
                storage = storage,
            )

        private fun record(
            hash: String,
            positions: List<Long>,
            chains: List<Long> = listOf(1L),
            goodUntil: String = "2026-12-02T03:00:20.000Z",
        ): SentTransfer = SentTransfer(
            hash = hash, at = "2026-12-02T00:01:21.000Z", type = "0".repeat(64), amount = "1500000", to = fixture["recipient"]!!.string!!,
            fee = "1603812893287250", feeChains = chains, goodUntil = goodUntil, status = SentStatus.submitted, positions = positions, change = "200000",
        )

        /** The fee drafted for `name`'s transaction of `dapp-carried.json` from `wallet`'s last sync, at the fixture's time. */
        private fun draftCarried(name: String, wallet: Wallet, keys: WalletKeys? = null): DraftedDappBalance = draftDappBalance(
            keys = keys ?: wallet.keys, dust = if (keys == null) wallet.dust else null, network = wallet.network,
            parameters = fixture["sync"]!!["parameters"]!!, transaction = hex(carried[name]?.get("transaction")), night = emptyList(),
            now = fixture["now"]!!.int!!.toULong(),
        )

        /** Two fees in specks within 0.1% of each other: the bindings drawn when pricing move a fee by a few bytes' price. */
        private fun near(a: String, b: String?): Boolean {
            val x = a.toBigIntegerOrNull() ?: return false
            val y = b?.toBigIntegerOrNull() ?: return false
            if (y.signum() <= 0) return false
            return (x - y).abs() * BigInteger.valueOf(1000) <= y
        }

        private fun sum(shares: List<FeeShare>): BigInteger = shares.fold(BigInteger.ZERO) { t, c -> t + BigInteger(c.pays) }
    }

    /** The synthetic chain's state written and read back whole: what the app's transfer fixture relies on over a launch. */
    @Test
    fun testTheSeededChainIsReadBackAsWritten() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        val again = reopened(storage, like = wallet)
        assertTrue(again.synced)
        assertEquals(wallet.shielded.state.coins, again.shielded.state.coins)
        assertEquals(wallet.shielded.groups, again.shielded.groups)
        assertArrayEquals(wallet.shielded.roots, again.shielded.roots)
        assertEquals(wallet.dust?.state?.chains, again.dust?.state?.chains)
        assertEquals(1000L, again.shielded.state.manifest?.height)
        // A transfer drafts from what was read back as from the chain itself.
        val t = fixture["transfers"]!![0]!!["inputs"]!!["request"]!!
        val request = TransferRequest(tokenType = hex(t["type"]), amount = t["amount"]!!.string!!, to = t["to"]!!.string!!)
        val inputs = transferInputs(
            keys = again.keys, shielded = again.shielded, dust = again.dust, network = again.network,
            parameters = fixture["sync"]!!["parameters"]!!, request = request, now = fixture["now"]!!.int!!.toULong(),
        )
        val drafted = draftTransfer(keys = again.keys, inputs = inputs)
        try {
            assertEquals(listOf(3uL, 6uL), drafted.review.inputs.map { it.position })
            assertEquals("200000", drafted.review.change)
        } finally {
            drafted.clear()
        }
    }

    /**
     * A record is kept with the wallet's data and read back at a new launch; one with the same hash replaces it; the
     * store's deletion of the wallet (Logout) takes it with the rest.
     */
    @Test
    fun testRecordsAreKeptWithTheWalletsData() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        assertEquals(emptyList<SentTransfer>(), wallet.transfers)
        var r = record("aa", positions = listOf(3, 6))
        wallet.record(r)
        r = r.copy(status = SentStatus.finalized, inBlock = SentBlock(hash = "0xb1", height = 1001), finalized = SentBlock(hash = "0xb1", height = 1001))
        wallet.record(r)
        wallet.record(record("bb", positions = listOf(1)))
        val again = reopened(storage, like = wallet)
        assertEquals(listOf("aa", "bb"), again.transfers.map { it.hash })
        assertEquals(r, again.transfers[0])
        assertEquals(1001L, again.transfers[0].height)
        assertNotNull(storage.read("${wallet.storagePrefix}/transfers.json"))
        // The view carries them, and its JSON in `send.sent`.
        val sent = again.view().json["send"]?.get("sent")?.array
        assertEquals(2, sent?.size)
        assertEquals("finalized", sent?.get(0)?.get("status")?.string)
        assertEquals(1001L, sent?.get(0)?.get("finalized")?.get("height")?.int)
        Wallet.deleteStored(walletId = wallet.keys.walletId(), storage = storage)
        assertNull(storage.read("${wallet.storagePrefix}/transfers.json"))
        assertEquals(emptyList<String>(), storage.keys(prefix = "wallet/"))
    }

    /**
     * The marks a transfer puts on its coins and chain are kept over a new launch, keep them from the next transfer,
     * and come off after a refusal.
     */
    @Test
    fun testMarksKeepTheCoinsFromTheNextTransferUntilTakenOff() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        val type = "0".repeat(64)
        assertEquals(listOf(1L, 3L, 6L), spendable(wallet.shielded, type = type).map { it.position })
        assertEquals(listOf(1L), feeChains(keys = wallet.keys, wallet = wallet.dust!!).map { it.chain.index })
        wallet.markSent("aa", positions = listOf(3, 6), chains = listOf(1L))
        val again = reopened(storage, like = wallet)
        assertEquals(listOf(1L), spendable(again.shielded, type = type).map { it.position })
        assertEquals(listOf(3L, 6L), again.shielded.state.coins.filter { it.sentIn == "aa" }.map { it.position })
        assertEquals("the chain pays the transfer sent", 0, feeChains(keys = again.keys, wallet = again.dust!!).size)
        assertEquals(2, again.view().coins.filter { it.sentIn == "aa" }.size)
        // A refusal: the marks off, the coins and the chain free again.
        again.markSent(null, positions = listOf(3, 6), chains = listOf(1L))
        val third = reopened(storage, like = wallet)
        assertEquals(listOf(1L, 3L, 6L), spendable(third.shielded, type = type).map { it.position })
        assertEquals(listOf(1L), feeChains(keys = third.keys, wallet = third.dust!!).map { it.chain.index })
    }

    /**
     * A record whose write fails leaves the records in memory as they were, a new one and one replacing another alike
     * (spec 00105, D6); marks whose save fails stay in memory, so the running wallet does not offer their coins again.
     */
    @Test
    fun testAFailedWriteLeavesTheRecordsAsTheyWere() {
        val storage = RefusingStorage()
        val wallet = seeded(storage)
        val type = "0".repeat(64)
        val kept = record("aa", positions = listOf(3, 6))
        wallet.record(kept)
        storage.refusing = true
        assertThrows(WalletError::class.java) { wallet.record(record("bb", positions = listOf(1))) }
        assertThrows(WalletError::class.java) { wallet.record(kept.copy(status = SentStatus.finalized)) }
        assertEquals(listOf(kept), wallet.transfers)
        assertThrows(WalletError::class.java) { wallet.markSent("aa", positions = listOf(3, 6), chains = listOf(1L)) }
        assertEquals(listOf(1L), spendable(wallet.shielded, type = type).map { it.position })
        assertEquals(0, feeChains(keys = wallet.keys, wallet = wallet.dust!!).size)
        storage.refusing = false
        val again = reopened(storage, like = wallet)
        assertEquals(listOf(kept), again.transfers)
        assertEquals("the marks were not saved", listOf(1L, 3L, 6L), spendable(again.shielded, type = type).map { it.position })
    }

    /**
     * Settling: nothing changes while the coins are not seen spent and the time is good; a coin seen spent is unmarked
     * and the record says `spent`; the chain stays marked until its own sync walks past it or the time runs out, and the
     * record keeps `spent`.
     */
    @Test
    fun testACoinSeenSpentIsSettled() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", positions = listOf(3, 6)))
        wallet.markSent("aa", positions = listOf(3, 6), chains = listOf(1L))
        val before = millisecondsOf(iso = "2026-12-02T00:05:00Z")
        assertFalse(wallet.settleSent(now = before))
        assertEquals(2, wallet.shielded.state.coins.filter { it.sentIn == "aa" }.size)
        assertNull(wallet.transfers[0].settled)
        // A sync sees both coins' nullifiers in the nullifier file: they are spent.
        wallet.shielded.state = wallet.shielded.state.copy(
            coins = wallet.shielded.state.coins.map { if (listOf(3L, 6L).contains(it.position)) it.copy(spentEntries = listOf(7L)) else it },
        )
        assertTrue(wallet.settleSent(now = before))
        assertEquals(0, wallet.shielded.state.coins.filter { it.sentIn != null }.size)
        assertEquals("spent", wallet.transfers[0].settled)
        assertEquals("aa", wallet.dust?.state?.chains?.get(0)?.sentIn)
        val again = reopened(storage, like = wallet)
        assertEquals("spent", again.transfers[0].settled)
        assertEquals(0, again.shielded.state.coins.filter { it.sentIn != null }.size)
        // Past its time, the chain is freed; the record keeps what was found first.
        assertTrue(again.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:21Z")))
        assertNull(again.dust?.state?.chains?.get(0)?.sentIn)
        assertEquals("spent", again.transfers[0].settled)
    }

    /**
     * Android's own: the record is kept from before the submission, so a sync can settle it while the submission still
     * waits for its finality. The submission's later copy, with its status and no `settled`, keeps what was found.
     */
    @Test
    fun testTheSubmissionsLaterCopyKeepsWhatWasSettled() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", positions = listOf(3, 6)))
        wallet.markSent("aa", positions = listOf(3, 6), chains = listOf(1L))
        wallet.shielded.state = wallet.shielded.state.copy(
            coins = wallet.shielded.state.coins.map { if (listOf(3L, 6L).contains(it.position)) it.copy(spentEntries = listOf(7L)) else it },
        )
        assertTrue(wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T00:05:00Z")))
        assertEquals("spent", wallet.transfers[0].settled)
        // The submission's copy, made before the settling, now with its finality.
        wallet.record(record("aa", positions = listOf(3, 6)).copy(status = SentStatus.finalized))
        assertEquals(SentStatus.finalized, wallet.transfers[0].status)
        assertEquals("spent", wallet.transfers[0].settled)
        assertEquals("spent", reopened(storage, like = wallet).transfers[0].settled)
    }

    /**
     * A transfer that never reached a block: once the chain can no longer take it, its coins and chain are free again,
     * unspent, and the record says `expired`.
     */
    @Test
    fun testATransferThatNeverArrivedFreesItsCoins() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", positions = listOf(3, 6)))
        wallet.markSent("aa", positions = listOf(3, 6), chains = listOf(1L))
        assertFalse("not past goodUntil yet", wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:20Z")))
        assertTrue(wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:21Z")))
        assertEquals(0, wallet.shielded.state.coins.filter { it.sentIn != null }.size)
        assertEquals(0, wallet.shielded.state.coins.filter { it.isSpent }.size)
        assertNull(wallet.dust?.state?.chains?.get(0)?.sentIn)
        assertEquals("expired", wallet.transfers[0].settled)
        assertEquals(listOf(1L, 3L, 6L), spendable(wallet.shielded, type = "0".repeat(64)).map { it.position })
        assertEquals("expired", reopened(storage, like = wallet).transfers[0].settled)
    }

    /**
     * A transfer whose fee two chains pay: the draft names both; the record keeps both, in the order taken, over a new
     * launch; both are marked, so no chain can pay the next transfer; a refusal frees both; a sync's settling past the
     * transfer's time frees both; a coin seen spent first leaves both held until then.
     */
    @Test
    fun testATransferPaidByTwoChainsMarksAndSettlesBoth() {
        val storage = MemoryStorage()
        val wallet = seeded(storage, feeCase = twoChains)
        val type = "0".repeat(64)
        assertEquals(listOf(0L, 1L), feeChains(keys = wallet.keys, wallet = wallet.dust!!).map { it.chain.index })
        val request = TransferRequest(tokenType = Bytes.fromHex(type), amount = "400000", to = fixture["recipient"]!!.string!!)
        val parameters = fixture["sync"]!!["parameters"]!!
        val now = fixture["now"]!!.int!!.toULong()
        val inputs = transferInputs(
            keys = wallet.keys, shielded = wallet.shielded, dust = wallet.dust, network = wallet.network, parameters = parameters, request = request, now = now,
        )
        val drafted = draftTransfer(keys = wallet.keys, inputs = inputs)
        drafted.clear()
        val chains = drafted.review.feeChains.map { it.chain.toLong() }
        assertEquals(listOf(0L, 1L), chains)
        val positions = drafted.review.inputs.map { it.position.toLong() }
        wallet.record(record("aa", positions = positions, chains = chains))
        wallet.markSent("aa", positions = positions, chains = chains)
        val again = reopened(storage, like = wallet)
        assertEquals(listOf(0L, 1L), again.transfers[0].feeChains)
        assertEquals(listOf("aa", "aa"), again.dust?.state?.chains?.map { it.sentIn })
        assertEquals("both chains pay the transfer sent", 0, feeChains(keys = again.keys, wallet = again.dust!!).size)
        assertEquals(
            listOf(JSONValue.number(JSONNumber(0)), JSONValue.number(JSONNumber(1))),
            again.view().json["send"]?.get("sent")?.array?.firstOrNull()?.get("feeChains")?.array,
        )
        assertThrowsError<WalletError> {
            transferInputs(
                keys = again.keys, shielded = again.shielded, dust = again.dust, network = again.network, parameters = parameters, request = request, now = now,
            )
        }
        // A refusal: both free again.
        again.markSent(null, positions = positions, chains = chains)
        assertEquals(listOf(0L, 1L), feeChains(keys = again.keys, wallet = again.dust!!).map { it.chain.index })
        assertEquals(listOf<String?>(null, null), reopened(storage, like = wallet).dust?.state?.chains?.map { it.sentIn })
        // Marked again; its coins seen spent: the coins settle, both chains stay held until the time runs out.
        again.markSent("aa", positions = positions, chains = chains)
        again.shielded.state = again.shielded.state.copy(
            coins = again.shielded.state.coins.map { if (it.position in positions) it.copy(spentEntries = listOf(7)) else it },
        )
        assertTrue(again.settleSent(now = millisecondsOf(iso = "2026-12-02T00:05:00Z")))
        assertEquals("spent", again.transfers[0].settled)
        assertEquals(listOf("aa", "aa"), again.dust?.state?.chains?.map { it.sentIn })
        assertTrue(again.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:21Z")))
        assertEquals(listOf<String?>(null, null), again.dust?.state?.chains?.map { it.sentIn })
        assertEquals(listOf(0L, 1L), feeChains(keys = again.keys, wallet = again.dust!!).map { it.chain.index })
        // One that never arrived: past its time, both chains free again and the record `expired`.
        val third = seeded(MemoryStorage(), feeCase = twoChains)
        third.record(record("bb", positions = positions, chains = chains))
        third.markSent("bb", positions = positions, chains = chains)
        assertFalse("not past goodUntil yet", third.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:20Z")))
        assertTrue(third.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:21Z")))
        assertEquals(listOf<String?>(null, null), third.dust?.state?.chains?.map { it.sentIn })
        assertEquals("expired", third.transfers[0].settled)
    }

    /**
     * The fee of a dApp's transaction (the example counter's deploy on this chain, `fixtures/dapp-counter.json`) from
     * two chains that can pay: the library is given both and takes them smallest first, the smaller whole; with one
     * chain that cannot pay, it refuses in its own words, as `InsufficientFunds`.
     */
    @Test
    fun testADappFeeIsPaidByTheChainsTheLibraryChooses() {
        val deploy = hex(JSON.value(fixtureText("dapp-counter.json"))["deploy"])
        val now = fixture["now"]!!.int!!.toULong()
        val wallet = seeded(MemoryStorage(), feeCase = twoChains)
        val pool = feeChains(keys = wallet.keys, wallet = wallet.dust!!)
        assertEquals(listOf(0L, 1L), pool.map { it.chain.index })
        val parameters = fixture["sync"]!!["parameters"]!!
        fun draft(): DraftedDappBalance =
            draftDappBalance(
                keys = wallet.keys, dust = wallet.dust, network = wallet.network, parameters = parameters, transaction = deploy, night = emptyList(), now = now,
            )
        val drafted = draft()
        drafted.clear()
        val r = drafted.review
        assertEquals(listOf(0uL, 1uL), r.feeChains.map { it.chain })
        assertEquals("the smaller chain pays its whole value", pool[0].value, r.feeChains.firstOrNull()?.pays)
        assertEquals(BigInteger(r.fee), sum(r.feeChains))
        println("DAPP-FEE the deploy's fee ${r.fee} in ${r.feeRounds} passes: ${r.feeChains.joinToString(", ") { "chain ${it.chain} pays ${it.pays}" }}")
        // The smaller chain alone (the larger marked by a transfer sent): not enough, refused.
        wallet.markSent("aa", positions = emptyList(), chains = listOf(1L))
        val e = assertThrowsError<ConnectorError> { draft() }
        assertEquals(ConnectorErrorCode.insufficientFunds, e.code)
        assertTrue(e.reason, e.reason.startsWith("no Dust coin of this wallet holds the fee: the Dust chains that can pay now do not cover the fee"))
    }

    /**
     * The use case of Decision 6: the deploy carries chain 0's whole value (0.500046 DUST), less than its fee. The wallet
     * hands the library its whole pool, chain 0 included; the library leaves out the chain the deploy spends, nets what
     * it carries and takes chain 1 for the rest, so the shares add up to the fee less the carried Dust, as the web
     * wallet's draft (the same carried Dust, chains and passes; the fee within 0.1%). There is an intent to prove, and
     * the approval says both parts. With chain 1 held, the one chain left is the deploy's own: refused, `InsufficientFunds`.
     */
    @Test
    fun testADappFeeNetsTheDustItsTransactionCarries() {
        val wallet = seeded(MemoryStorage(), feeCase = twoChains)
        val pool = feeChains(keys = wallet.keys, wallet = wallet.dust!!)
        assertEquals(listOf(0L, 1L), pool.map { it.chain.index })
        val part = carried["part"]!!
        assertEquals(0L, part["chain"]?.int)
        assertEquals(pool[0].value, part["carries"]?.string)
        val drafted = draftCarried("part", wallet = wallet)
        val r = drafted.review
        assertEquals("what the deploy carries counts toward its fee", pool[0].value, r.carried)
        assertEquals("the chain the deploy spends is not taken again", listOf(1uL), r.feeChains.map { it.chain })
        assertEquals("the shares add up to the fee less the carried Dust", BigInteger(r.fee) - BigInteger(r.carried), sum(r.feeChains))
        assertTrue(r.feeRounds >= 1u)
        val web = part["web"]!!
        assertEquals(r.carried, web["carried"]?.string)
        assertEquals(r.feeChains.map { it.chain.toLong() }, web["feeChains"]?.array?.mapNotNull { it["chain"]?.int })
        assertEquals(r.feeRounds.toLong(), web["passes"]?.int)
        assertTrue("the fee ${r.fee} against the web wallet's ${web["fee"]?.string}", near(r.fee, web["fee"]?.string))
        println("DAPP-FEE-CARRIED part: fee ${r.fee}, carried ${r.carried}, ${r.feeChains.joinToString(", ") { "chain ${it.chain} pays ${it.pays}" }}")
        // An intent of this wallet's to prove before the seal.
        assertTrue(drafted.proves)
        assertTrue(drafted.withTransaction { it }.isNotEmpty())
        for (none in listOf(null, ByteArray(0))) {
            val e = assertThrowsError<WalletError> { drafted.seal(provedFee = none) }
            assertEquals("${none?.size}", "the fee's intent was not proved: ask again", e.message)
        }
        drafted.clear()
        // The approval: what the carried Dust pays, and what this wallet pays.
        assertEquals(
            "http://127.0.0.1:10001 asks this wallet to pay the fee of a transaction it built, and to hand it back unsubmitted.",
            dappBalanceRequestText(origin = "http://127.0.0.1:10001", review = r),
        )
        assertEquals("0.500046029", dappDustText(r.carried))
        assertEquals(
            "The fee is ${dappDustText(r.fee)} DUST: 0.500046029 DUST paid by the Dust the transaction carries, " +
                "${dappDustText(r.feeChains[0].pays)} DUST from this wallet.",
            dappFeeText(r),
        )
        // Chain 1 held by a transfer sent: the one chain left is the one the deploy spends, so none can pay the rest.
        wallet.markSent("aa", positions = emptyList(), chains = listOf(1L))
        val e = assertThrowsError<ConnectorError> { draftCarried("part", wallet = wallet) }
        assertEquals(ConnectorErrorCode.insufficientFunds, e.code)
        assertEquals(
            "no Dust coin of this wallet can pay a fee now: each is waiting for a sync to read its paths, or pays a transaction already handed out",
            e.reason,
        )
    }

    /**
     * A deploy whose own Dust covers its fee (it carries chain 1's whole value, 5.0 DUST, against a fee of about 2.13):
     * with the pool handed over [0, 1], [1] (chain 0 held) or empty (both held), no chain is taken (chain 1 is the
     * deploy's own, left out by the library) and there is nothing to prove; the review's fee is the deploy's own, all of
     * it carried, as the web wallet's draft. The deploy is sealed alone (no proved intent), its time to live and the
     * carried spend's window kept, and passes the wallet's check; the approval says the transaction's Dust pays the fee.
     * Its record keeps no chain and holds nothing. A wallet opened from a Zswap seed is still refused, as the library
     * refuses it.
     */
    @Test
    fun testADappFeeTheTransactionsOwnDustCoversTakesNoChain() {
        val wallet = seeded(MemoryStorage(), feeCase = twoChains)
        val whole = carried["whole"]!!
        assertEquals(1L, whole["chain"]?.int)
        val now = fixture["now"]!!.int!!.toULong()
        // The carried spend is dated at the fee case's Dust sync (its block time), and the chain takes it for the grace period.
        val feeCase = fixture["feeCases"]!!.array!!.first { it["name"]?.string == twoChains }
        val window = (millisecondsOf(iso = feeCase["manifest"]!!["blockTime"]!!.string!!) / 1000).toULong() +
            feeCase["manifest"]!!["parameters"]!!["dustGracePeriodSeconds"]!!.string!!.toULong()
        for (pool in listOf(listOf(0L, 1L), listOf(1L), emptyList())) {
            if (pool == listOf(1L)) wallet.markSent("bb", positions = emptyList(), chains = listOf(0L))
            if (pool.isEmpty()) wallet.markSent("cc", positions = emptyList(), chains = listOf(1L))
            assertEquals(pool, feeChains(keys = wallet.keys, wallet = wallet.dust!!).map { it.chain.index })
            val drafted = draftCarried("whole", wallet = wallet)
            try {
                val r = drafted.review
                assertFalse("$pool: nothing to prove", drafted.proves)
                assertEquals(0, r.feeChains.size)
                assertEquals(0u, r.feeRounds)
                assertEquals("the carried Dust pays the whole fee", r.fee, r.carried)
                assertTrue(BigInteger(r.fee) < BigInteger(whole["carries"]!!.string!!))
                assertEquals(0.toUShort(), r.segment)
                assertEquals(listOf(0uL, 0uL), listOf(r.dustHeight, r.dustTime))
                assertEquals(minOf(r.ttl, window), r.goodUntil)
                val web = whole["web"]!!
                assertEquals(0, web["feeChains"]?.array?.size)
                assertEquals(0L, web["passes"]?.int)
                assertEquals(web["fee"]?.string, web["carried"]?.string)
                assertTrue("the fee ${r.fee} against the web wallet's ${web["fee"]?.string}", near(r.fee, web["fee"]?.string))
                val prove = assertThrowsError<WalletError> { drafted.withTransaction { it } }
                assertEquals("the Dust the dApp's transaction carries pays its fee: there is nothing to prove", prove.message)
                val add = assertThrowsError<WalletError> { drafted.seal(provedFee = byteArrayOf(1, 2, 3)) }
                assertEquals("the Dust the dApp's transaction carries pays its fee: there is no proved intent to add", add.message)
                // Sealed alone and checked as the app does before handing it back.
                val sealed = drafted.seal(provedFee = null)
                assertEquals(r.ttl, sealed.earliestTtl)
                assertTrue(sealed.transaction.size > drafted.transaction.size)
                drafted.check(sealed, now = now)
                assertEquals(
                    "http://127.0.0.1:10001 asks this wallet to complete a transaction it built, and to hand it back unsubmitted.",
                    dappBalanceRequestText(origin = "http://127.0.0.1:10001", review = r),
                )
                assertEquals("The fee is ${dappDustText(r.fee)} DUST, paid by the Dust the transaction carries: none from this wallet.", dappFeeText(r))
                if (pool == listOf(0L, 1L)) {
                    println("DAPP-FEE-CARRIED whole: fee ${r.fee}, carried ${r.carried}, sealed ${sealed.transaction.size} bytes")
                    // Its record, as the app keeps it: no chain, so nothing is marked and chain 0 stays free.
                    val record = SentTransfer(
                        hash = sealed.hash, at = "2026-12-02T00:01:21.000Z", kind = "fee", type = "", amount = "0", to = "http://127.0.0.1:10001",
                        fee = r.fee, feeChains = r.feeChains.map { it.chain.toLong() }, goodUntil = isoString(milliseconds = r.goodUntil.toLong() * 1000),
                        status = SentStatus.returned, positions = emptyList(), change = null,
                    )
                    wallet.record(record)
                    wallet.markSent(record.hash, positions = emptyList(), chains = record.feeChains ?: emptyList())
                    assertEquals(emptyList<Long>(), wallet.transfers.firstOrNull()?.feeChains)
                    assertEquals(listOf(0L, 1L), feeChains(keys = wallet.keys, wallet = wallet.dust!!).map { it.chain.index })
                    assertFalse("nothing to free or settle", wallet.settleSent(now = r.goodUntil.toLong() * 1000 + 1))
                }
            } finally {
                drafted.clear()
            }
        }
        // A wallet opened from a Zswap seed has no Dust key: refused, whatever the transaction carries.
        val zswap = WalletKeys.fromZswapSeed(seed = ByteArray(32) { 7 })
        val e = assertThrowsError<ConnectorError> { draftCarried("whole", wallet = wallet, keys = zswap) }
        assertEquals(ConnectorErrorCode.internalError, e.code)
        assertEquals("the wallet was opened from a Zswap seed: it has no Dust key to pay a fee", e.reason)
    }

    /**
     * The approval's words over the shared table of a dApp's fee (`fixtures/dapp-fee-cases.json`, spec 00105, Decision
     * 6): for each case the library drafts, a review of the table's fee, carried Dust (at most the fee) and shares reads
     * as the web wallet's approval: the carried Dust paying all of it ("complete", none from this wallet), or part of it
     * (both parts), the shares adding up to the fee less the carried Dust. The table's refusals have no review.
     */
    @Test
    fun testTheApprovalWordsOverTheSharedDappFeeCases() {
        val table = JSON.value(fixtureText("dapp-fee-cases.json"))["cases"]!!.array!!
        assertEquals(7, table.size)
        var drafted = 0
        for (c in table) {
            val name = c["name"]!!.string!!
            val expected = c["expected"]!!
            if (expected["ok"]?.bool != true) continue
            drafted += 1
            val fee = BigInteger(expected["fee"]!!.string!!)
            val carriedDust = BigInteger(c["price"]!!["existing"]!!.string!!).min(fee)
            val shares = expected["taken"]!!.array!!.mapIndexed { i, t -> FeeShare(chain = i.toULong(), pays = t["pays"]!!.string!!) }
            assertEquals("$name: the shares add up to the fee less the carried Dust", fee - carriedDust, sum(shares))
            val r = DappFeeReview(
                fee = fee.toString(), carried = carriedDust.toString(), feeRounds = expected["passes"]!!.int!!.toUInt(), segment = 1.toUShort(),
                feeChains = shares, dustHeight = 0uL, dustTime = 0uL, goodUntil = 0uL, ttl = 0uL, deploys = emptyList(), calls = emptyList(),
            )
            val origin = "http://127.0.0.1:10001"
            if (shares.isEmpty()) {
                assertEquals(name, "$origin asks this wallet to complete a transaction it built, and to hand it back unsubmitted.", dappBalanceRequestText(origin, r))
                assertEquals(name, "The fee is ${dappDustText(r.fee)} DUST, paid by the Dust the transaction carries: none from this wallet.", dappFeeText(r))
            } else {
                assertEquals(name, "$origin asks this wallet to pay the fee of a transaction it built, and to hand it back unsubmitted.", dappBalanceRequestText(origin, r))
                assertEquals(
                    name,
                    "The fee is ${dappDustText(r.fee)} DUST: ${dappDustText(r.carried)} DUST paid by the Dust the transaction carries, " +
                        "${dappDustText(sum(shares).toString())} DUST from this wallet.",
                    dappFeeText(r),
                )
            }
        }
        assertEquals(4, drafted)
        // A fee no transaction's Dust pays: all of it from this wallet.
        val plain = DappFeeReview(
            fee = "2000000000000000", carried = "0", feeRounds = 1u, segment = 1.toUShort(),
            feeChains = listOf(FeeShare(chain = 1uL, pays = "2000000000000000")), dustHeight = 0uL, dustTime = 0uL, goodUntil = 0uL, ttl = 0uL,
            deploys = emptyList(), calls = emptyList(),
        )
        assertEquals("The fee is 2 DUST, paid from this wallet.", dappFeeText(plain))
    }

    /**
     * A record kept when a fee took one chain (`feeChain`, before spec 00105) reads as a list of one, from the store at
     * a new launch, and marks and settles that chain; it is written back with `feeChains`. A record that names no chain
     * reads as none.
     */
    @Test
    fun testARecordKeptWithOneChainLoads() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        val type = "0".repeat(64)
        val old = "[{\"hash\":\"aa\",\"at\":\"2026-12-02T00:01:21.000Z\",\"type\":\"$type\",\"amount\":\"1500000\",\"to\":\"x\",\"fee\":\"1603812893287250\",\"feeChain\":1," +
            "\"goodUntil\":\"2026-12-02T03:00:20.000Z\",\"status\":\"submitted\",\"positions\":[3,6],\"change\":\"200000\"}," +
            "{\"hash\":\"bb\",\"at\":\"2026-12-02T00:01:22.000Z\",\"type\":\"$type\",\"amount\":\"1\",\"to\":\"x\",\"fee\":\"1\",\"goodUntil\":\"2026-12-02T03:00:20.000Z\"," +
            "\"status\":\"refused\",\"positions\":[1],\"change\":null}]"
        storage.write("${wallet.storagePrefix}/transfers.json", old.encodeToByteArray())
        val again = reopened(storage, like = wallet)
        assertEquals(listOf(listOf(1L), null), again.transfers.map { it.feeChains })
        val record = again.transfers[0]
        again.markSent(record.hash, positions = record.positions, chains = record.feeChains ?: emptyList())
        assertEquals(listOf("aa"), again.dust?.state?.chains?.map { it.sentIn })
        assertTrue(again.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:21Z")))
        assertEquals(listOf<String?>(null), again.dust?.state?.chains?.map { it.sentIn })
        assertEquals("expired", again.transfers[0].settled)
        assertEquals(listOf(JSONValue.number(JSONNumber(1))), again.transfers[0].json["feeChains"]?.array)
        assertNull(again.transfers[0].json["feeChain"])
        val stored = JSON.value(String(storage.read("${wallet.storagePrefix}/transfers.json")!!, Charsets.UTF_8))
        assertEquals(listOf(JSONValue.number(JSONNumber(1))), stored.array?.get(0)?.get("feeChains")?.array)
        assertNull(stored.array?.get(0)?.get("feeChain"))
    }

    /** Full Sync (`forget`, then a first sync): the records go with what was synced, in memory and in the store. */
    @Test
    fun testForgetDropsTheRecords() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", positions = listOf(3, 6)))
        wallet.forget()
        assertEquals(emptyList<SentTransfer>(), wallet.transfers)
        assertNull(storage.read("${wallet.storagePrefix}/transfers.json"))
        assertEquals(emptyList<SentTransfer>(), reopened(storage, like = wallet).transfers)
    }

    /** The node's verdicts that mean the transfer must be built again, by the ledger's codes; any other refusal is not. */
    @Test
    fun testExpiredVerdicts() {
        assertNotNull(expiredReason(verdict = "invalid: Custom 241"))
        assertNotNull(expiredReason(verdict = "invalid: Custom 171"))
        assertNotNull(expiredReason(verdict = "invalid: Custom 242"))
        assertNotNull(expiredReason(verdict = "invalid: Custom 228"))
        assertNull(expiredReason(verdict = "invalid: Custom 42"))
        assertNull(expiredReason(verdict = "invalid: Custom 24"))
        assertNull(expiredReason(verdict = "invalid: Payment"))
        assertNull(expiredReason(verdict = "unknown: NoUnsignedValidator"))
        assertEquals("invalid: Custom 241", verdictOf(answer = byteArrayOf(1, 0, 7, 241.toByte())))
    }

    /** The check before a submission: the Dust spend's time not passed. */
    @Test
    fun testCheckBeforeSubmission() {
        checkStillGood(goodUntil = 1_000uL, now = 1_000_000L)
        val error = assertThrowsError<WalletError> { checkStillGood(goodUntil = 1_000uL, now = 1_000_001L) }
        assertEquals("the transfer's Dust spend is too old for the chain to take: prepare it again", error.message)
        // Past what a Long holds in milliseconds: still good, never wrapped round (2^61 s times 1000 wraps to 0).
        checkStillGood(goodUntil = 1uL shl 61, now = Long.MAX_VALUE)
        checkStillGood(goodUntil = ULong.MAX_VALUE, now = Long.MAX_VALUE)
        // The last second a Long holds in milliseconds is still compared.
        val last = (Long.MAX_VALUE / 1000).toULong()
        checkStillGood(goodUntil = last, now = last.toLong() * 1000)
        assertThrowsError<WalletError> { checkStillGood(goodUntil = last, now = Long.MAX_VALUE) }
    }

    /**
     * A fee's text: specks as DUST with 6 decimals, cut, a fee under 1 DUST included (the fee of the transfer made on
     * Preprod on 2026-12-02 was 385,524,859,401,903 specks).
     */
    @Test
    fun testDustText() {
        assertEquals("0.385524", dustText(specks = "385524859401903"))
        assertEquals("1.980000", dustText(specks = "1980000000000000"))
        assertEquals("0.999999", dustText(specks = "999999999999999"))
        assertEquals("1.000000", dustText(specks = "1000000000000000"))
        assertEquals("0.000001", dustText(specks = "1000000000"))
        assertEquals("0.000000", dustText(specks = "999999999"))
        assertEquals("0.000000", dustText(specks = "0"))
        assertEquals("50000.000000", dustText(specks = "50000000000000000000"))
        assertEquals("123456789012345.678901", dustText(specks = "123456789012345678901234567890"))
        assertEquals("0.000000", dustText(specks = ""))
        assertEquals("0.000000", dustText(specks = "-5"))
    }
}

/** A store whose writes and deletions fail while `refusing` is set, as a full disk's would. */
class RefusingStorage : Storage {
    private val base = MemoryStorage()

    @Volatile
    var refusing = false

    override fun read(key: String): ByteArray? = base.read(key)

    override fun write(key: String, value: ByteArray) {
        if (refusing) throw WalletError("the store refused the write")
        base.write(key, value)
    }

    override fun delete(key: String) {
        if (refusing) throw WalletError("the store refused the deletion")
        base.delete(key)
    }

    override fun keys(prefix: String): List<String> = base.keys(prefix)
}
