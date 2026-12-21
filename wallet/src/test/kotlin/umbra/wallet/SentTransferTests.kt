// The transfers sent (`send/SentTransfer.kt`) and the steps around a submission (`send/Sending.kt`), over the
// synthetic chain of made-up keys of `TransferTests` (`fixtures/transfer-web-wallet.json`), seeded into a wallet whose
// store is then read back as a new launch reads it:
//
// - a record kept and read back with the wallet's data, a record replaced by its hash, Logout's deletion and Full Sync's
//   (`forget`) taking it;
// - the marks on the coins and the Dust chain a transfer spends, kept over a new launch, and taken off after a refusal;
// - settling after a sync (the web wallet's `#settleSent`): a coin seen spent unmarked and the record `spent`, a transfer
//   past its `goodUntil` freeing its coins and its chain and the record `expired`, nothing changed before either;
// - the node's verdicts that mean a root expired, and the check before a submission;
// - the view's JSON carrying the records in `send.sent`.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/SentTransferTests.swift`.

package umbra.wallet

import java.io.FileNotFoundException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.NameEntry
import umbra.client.Profile
import umbra.client.SyncModule
import umbra.client.assertThrowsError
import umbra.client.manifestFormat
import uniffi.ps_client.TransferRequest

class SentTransferTests {
    companion object {
        internal val fixture: JSONValue by lazy {
            val text = (SentTransferTests::class.java.getResourceAsStream("/fixtures/transfer-web-wallet.json")
                ?: throw FileNotFoundException("fixtures/transfer-web-wallet.json")).use { String(it.readBytes(), Charsets.UTF_8) }
            JSON.value(text)
        }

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
         * leave it, written to `storage`. With `unshielded`, it reads its unshielded tokens (none read yet).
         */
        internal fun seeded(storage: Storage, unshielded: Boolean = false): Wallet {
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
            val d = f["sync"]!!["dust"]!!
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

        private fun record(hash: String, positions: List<Long>, goodUntil: String = "2026-12-02T03:00:20.000Z"): SentTransfer = SentTransfer(
            hash = hash, at = "2026-12-02T00:01:21.000Z", type = "0".repeat(64), amount = "1500000", to = fixture["recipient"]!!.string!!,
            fee = "1603812893287250", feeChain = 1, goodUntil = goodUntil, status = SentStatus.submitted, positions = positions, change = "200000",
        )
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
        wallet.markSent("aa", positions = listOf(3, 6), chain = 1)
        val again = reopened(storage, like = wallet)
        assertEquals(listOf(1L), spendable(again.shielded, type = type).map { it.position })
        assertEquals(listOf(3L, 6L), again.shielded.state.coins.filter { it.sentIn == "aa" }.map { it.position })
        assertEquals("the chain pays the transfer sent", 0, feeChains(keys = again.keys, wallet = again.dust!!).size)
        assertEquals(2, again.view().coins.filter { it.sentIn == "aa" }.size)
        // A refusal: the marks off, the coins and the chain free again.
        again.markSent(null, positions = listOf(3, 6), chain = 1)
        val third = reopened(storage, like = wallet)
        assertEquals(listOf(1L, 3L, 6L), spendable(third.shielded, type = type).map { it.position })
        assertEquals(listOf(1L), feeChains(keys = third.keys, wallet = third.dust!!).map { it.chain.index })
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
        wallet.markSent("aa", positions = listOf(3, 6), chain = 1)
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
        wallet.markSent("aa", positions = listOf(3, 6), chain = 1)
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
        wallet.markSent("aa", positions = listOf(3, 6), chain = 1)
        assertFalse("not past goodUntil yet", wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:20Z")))
        assertTrue(wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T03:00:21Z")))
        assertEquals(0, wallet.shielded.state.coins.filter { it.sentIn != null }.size)
        assertEquals(0, wallet.shielded.state.coins.filter { it.isSpent }.size)
        assertNull(wallet.dust?.state?.chains?.get(0)?.sentIn)
        assertEquals("expired", wallet.transfers[0].settled)
        assertEquals(listOf(1L, 3L, 6L), spendable(wallet.shielded, type = "0".repeat(64)).map { it.position })
        assertEquals("expired", reopened(storage, like = wallet).transfers[0].settled)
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
