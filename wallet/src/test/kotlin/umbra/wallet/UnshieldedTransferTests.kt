// Unshielded transfers (`send/UnshieldedTransfer.kt`) and the marks and settling of the outputs they spend
// (`send/SentTransfer.kt`), over the synthetic chain of `SentTransferTests` (`fixtures/transfer-web-wallet.json`) with
// made-up NIGHT outputs in the wallet's unshielded rows: that chain has none, and neither the Rust library's draft nor
// its `checkWellFormed` reads a ledger state that would hold them.
//
// - What a draft takes: the rows given are the unspent, unmarked ones of the token, in the order held, with the height
//   they are synced to; the refusals before the library is asked, in the web wallet's order.
// - A draft of the Rust library: the outputs its review spends, the change, the limits; the bytes cleared.
// - `chooseOutputs`, the Send form's choice, is the library's for every amount tried, ties included.
// - Marks: kept over a new launch, the outputs not offered again, taken off after a refusal; two transfers in a row do
//   not spend one output.
// - Settling (the web wallet's `#settleSent`): an output seen spent unmarked and the record `spent`; a transfer past its
//   limit freeing its outputs and the record `expired`; the unshielded scope leaving the coins and the Dust chains, a
//   sync's leaving an unshielded transfer's outputs and record to the read that follows it.
// - The record: `kind` and `outputs` kept and read back, the web wallet's key order, a record of before read as shielded.
//
// `UnshieldedTransferLiveTests`, with the proving material's stand-in (`MaterialStandIn` over the folder the system
// property `umbra.material` names, set from UMBRA_MATERIAL; skipped without it, as `ProverLiveTests` is): one output
// with change, drafted, proved by the Rust library's prover, and checked as the app checks it before the node
// (`checkWellFormed`); three outputs with change cost more to dismiss than the chain's parameters allow, and the draft
// refuses them before any proof (spec 00099, decision 3). Nothing is submitted anywhere.
//
// `UnshieldedTransferProofServerTests`, Android's own (the iOS wallet has no proof server): a draft's one proof, its
// Dust spend's, made at a proof server as the app's prover sends it there when Config chooses the server, against the
// stand-in proof server of `ProofServerTests` (empty proofs, which binding does not verify).
// Ported from the iOS wallet's `Tests/UmbraWalletTests/UnshieldedTransferTests.swift`.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSONValue
import umbra.client.assertThrowsError
import umbra.client.unwrap
import uniffi.ps_client.PsException
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.checkWellFormed
import uniffi.ps_client.prove
import java.util.concurrent.atomic.AtomicInteger

private val night = "0".repeat(64)
private val otherToken = "7c".repeat(32)

/** An error's own words: a wallet's message, or the library's reason. */
private fun words(error: Throwable): String = when (error) {
    is WalletError -> error.message
    is PsException.Failed -> error.reason
    else -> error.toString()
}

/** A made-up intent hash. */
private fun intent(name: String): String = Bytes.sha256Hex("unshielded transfer test $name".toByteArray(Charsets.UTF_8))

private fun row(name: String, value: String, at: Long, outputNo: Long = 0, type: String = night, spentAt: Long? = null): UnshieldedRow =
    UnshieldedRow(
        intentHash = intent(name), outputNo = outputNo, tokenType = type, value = value, height = at, txIndex = 0,
        blockTime = "2026-12-02T00:00:00Z", spentHeight = spentAt, spentTxIndex = spentAt?.let { 0L },
    )

/**
 * The rows: four NIGHT outputs that can be spent (two of one intent), one spent, one in a transfer already sent, one
 * of another token.
 */
private val a = row("a", "5000000", at = 990)
private val b = row("b", "2000000", at = 991)
private val c = row("c", "1500000", at = 992)
private val d = row("c", "500000", at = 992, outputNo = 1)
private val spentRow = row("e", "9000000", at = 980, spentAt = 995)
private val markedRow = row("f", "7000000", at = 985)
private val otherRow = row("g", "42", at = 994, type = otherToken)

/** The row at `i` changed by `change`: the Swift sets the field of the row it holds in place. */
private fun UnshieldedWallet.changeRow(i: Int, change: (UnshieldedRow) -> UnshieldedRow) {
    state = state.copy(outputs = state.outputs.mapIndexed { j, o -> if (j == i) o.copy(row = change(o.row)) else o })
}

/** The index of the row named `key` in `half` (`XCTUnwrap` of `firstIndex`). */
private fun indexOf(half: UnshieldedWallet, key: String): Int = unwrap(half.state.outputs.indexOfFirst { it.row.key == key }.takeIf { it >= 0 })

class UnshieldedTransferTests {
    companion object {
        private val now: ULong by lazy { SentTransferTests.fixture["now"]!!.int!!.toULong() }
        private val parameters: JSONValue by lazy { SentTransferTests.fixture["sync"]!!["parameters"]!! }

        /** Another wallet's unshielded address on the chain's network: the public test phrase's (`abandon … about`). */
        private val recipient: String by lazy {
            val phrase = List(11) { "abandon" }.joinToString(" ") + " about"
            keysFromSecret(phrase).use { it.addresses(network = SentTransferTests.fixture["network"]!!.string!!).unshielded!! }
        }

        /**
         * The synthetic chain's wallet, reading its unshielded tokens, with the made-up rows read up to height 1000. With
         * `feeCase`, its Dust is that fee case's of the fixture.
         */
        private fun seeded(storage: Storage, rows: List<UnshieldedRow>? = null, feeCase: String? = null): Wallet {
            val wallet = SentTransferTests.seeded(storage, unshielded = true, feeCase = feeCase)
            val half = unwrap(wallet.unshielded)
            half.state = half.state.copy(outputs = (rows ?: listOf(a, b, c, d, spentRow, markedRow, otherRow)).map { UnshieldedOutput(row = it) })
            if (rows == null) {
                val i = half.state.outputs.indexOfFirst { it.row == markedRow }
                if (i >= 0) {
                    half.state = half.state.copy(outputs = half.state.outputs.mapIndexed { j, o -> if (j == i) o.copy(sentIn = "f".repeat(64)) else o })
                }
            }
            half.state = half.state.copy(height = 1000, hash = "0".repeat(64))
            wallet.saveHalves()
            return wallet
        }

        private fun request(amount: String, type: String = night): TransferRequest =
            TransferRequest(tokenType = Bytes.fromHex(type, length = 32), amount = amount, to = recipient)

        private fun inputs(wallet: Wallet, amount: String, type: String = night): UnshieldedTransferInputs =
            unshieldedTransferInputs(
                keys = wallet.keys, unshielded = wallet.unshielded, dust = wallet.dust, network = wallet.network, parameters = parameters,
                request = request(amount, type = type), now = now,
            )

        private fun draft(wallet: Wallet, amount: String, type: String = night): DraftedUnshieldedTransfer =
            draftUnshieldedTransfer(keys = wallet.keys, inputs = inputs(wallet, amount, type = type))

        private fun record(hash: String, outputs: List<String>, goodUntil: String = "2026-12-02T00:31:20.000Z"): SentTransfer = SentTransfer(
            hash = hash, at = "2026-12-02T00:01:21.000Z", kind = "unshielded", type = night, amount = "1000000", to = recipient,
            fee = "1603812893287250", feeChains = listOf(1L), goodUntil = goodUntil, status = SentStatus.submitted, positions = emptyList(), outputs = outputs,
            change = "500000",
        )

        private fun reopened(storage: Storage, like: Wallet): Wallet = SentTransferTests.reopened(storage, like = like)

        /**
         * The outputs `chooseOutputs` picks for `amount` are those the library's draft spends. A transfer of more than two
         * outputs costs more to dismiss than the ledger allows: the draft refuses it before any proof (spec 00099,
         * decision 3), naming as many outputs as were chosen.
         */
        private fun assertTheLibraryChooses(rows: List<UnshieldedRow>, wallet: Wallet, amount: String) {
            val chosen = chooseOutputs(rows, amount = amount)
            val drafted = try {
                draft(wallet, amount)
            } catch (error: Exception) {
                assertTrue("$amount: ${words(error)}", chosen.size > 2)
                assertTrue(words(error), words(error).startsWith("spending ${chosen.size} outputs, this transfer would take "))
                return
            }
            try {
                assertEquals(amount, chosen.map { it.key }, drafted.outputKeys)
            } finally {
                drafted.clear()
            }
        }
    }

    /** The words of what `body` throws; the test fails when it throws nothing. */
    private fun refusal(body: () -> Any?): String {
        try {
            body()
        } catch (error: Exception) {
            return words(error)
        }
        fail("no refusal")
        return ""
    }

    // what a draft takes

    /**
     * The rows given to the library: the NIGHT rows unspent and not marked, in the order held, and the height they are
     * synced to; each as the library takes it.
     */
    @Test
    fun testTheRowsGivenAreTheUnspentUnmarkedOnesInTheOrderHeld() {
        val wallet = seeded(MemoryStorage())
        val inputs = inputs(wallet, "1000000")
        assertEquals(listOf(a, b, c, d).map { it.key }, inputs.outputs.map { it.key })
        assertEquals(1000uL, inputs.unshielded.height)
        assertEquals(listOf(a, b, c, d).map { it.intentHash }, inputs.unshielded.outputs.map { Bytes.hex(it.intentHash) })
        assertEquals(listOf(0u, 0u, 0u, 1u), inputs.unshielded.outputs.map { it.outputNo })
        assertEquals(listOf("5000000", "2000000", "1500000", "500000"), inputs.unshielded.outputs.map { it.value })
        assertEquals(listOf(990uL, 991uL, 992uL, 992uL), inputs.unshielded.outputs.map { it.height })
        assertTrue(inputs.unshielded.outputs.all { Bytes.hex(it.tokenType) == night })
        assertEquals(listOf(1L), inputs.feeChains.map { it.chain.index })
        assertEquals(listOf(1uL), inputs.dust.map { it.generationIndex })
        assertEquals("local-test", inputs.network)
        // The chain the node is checked against: the Dust state's.
        assertEquals(unwrap(wallet.dust?.state?.manifest?.genesis), inputs.genesis)
        // The other token's one row, for a transfer of it.
        val other = unshieldedTransferInputs(
            keys = wallet.keys, unshielded = wallet.unshielded, dust = wallet.dust, network = wallet.network, parameters = parameters,
            request = request("42", type = otherToken), now = now,
        )
        assertEquals(listOf(otherRow.key), other.outputs.map { it.key })
    }

    /** The refusals before the library is asked, in the web wallet's order. */
    @Test
    fun testTheRefusalsBeforeTheDraft() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        val half = unwrap(wallet.unshielded)
        fun asked(keys: WalletKeys? = null, half: UnshieldedWallet?, dust: DustWallet?, parameters: JSONValue? = UnshieldedTransferTests.parameters): String =
            refusal {
                unshieldedTransferInputs(
                    keys = keys ?: wallet.keys, unshielded = half, dust = dust, network = wallet.network, parameters = parameters,
                    request = request("1000000"), now = now,
                )
            }
        assertEquals("the server gave no ledger parameters: the fee cannot be priced", asked(half = half, dust = wallet.dust, parameters = null))
        assertEquals("the wallet has no Dust key: it cannot pay a fee", asked(half = half, dust = null))
        assertEquals(
            "this wallet does not read its unshielded tokens: their reading must be turned on before one is sent",
            asked(half = null, dust = wallet.dust),
        )
        keysFromSecret("01".repeat(32)).use { zswapKeys ->
            assertNull(zswapKeys.addresses(network = wallet.network).unshielded)
            assertEquals("the wallet has no unshielded key: it was opened from a Zswap seed", asked(keys = zswapKeys, half = null, dust = wallet.dust))
        }
        half.served = false
        assertEquals(
            "the server does not serve unshielded tokens (mod-unshielded): the wallet cannot tell which outputs are unspent",
            asked(half = half, dust = wallet.dust),
        )
        half.served = true
        half.problem = "unshielded/changes: a failure of the test"
        assertEquals("the unshielded outputs could not be read: unshielded/changes: a failure of the test", asked(half = half, dust = wallet.dust))
        half.problem = null
        half.state = half.state.copy(height = null)
        assertEquals("the wallet's unshielded outputs are not synced yet", asked(half = half, dust = wallet.dust))
        half.state = half.state.copy(height = 1000)
        // The library's own: an amount not positive, more than the outputs hold.
        assertTrue(refusal { draft(wallet, "0") }.contains("the amount must be positive"))
        assertTrue(refusal { draft(wallet, "9000001") }.contains("the outputs that can be spent now hold 9000000, less than 9000001"))
        // An output number of the routes that the ledger's 32 bits do not hold.
        val i = indexOf(half, d.key)
        half.changeRow(i) { it.copy(outputNo = UInt.MAX_VALUE.toLong() + 1) }
        assertEquals(
            "the server gave the output ${half.state.outputs[i].row.key} a number the ledger does not hold",
            asked(half = half, dust = wallet.dust),
        )
        half.changeRow(i) { it.copy(outputNo = 1) }
        // A Dust chain that pays a transfer already sent cannot pay this one.
        wallet.markSent("aa", positions = emptyList(), chains = listOf(1L))
        assertEquals(
            "no Dust coin of this wallet can pay a fee now: it holds none, or each pays a transfer already sent",
            asked(half = half, dust = wallet.dust),
        )
    }

    // the draft

    /**
     * The fee from every Dust chain that can pay (spec 00105, F1): the library is given the pool, in ascending index,
     * and takes the smaller chain whole, then the larger; given the larger alone, it would pay it all.
     */
    @Test
    fun testTheFeeIsPaidByTheChainsTheLibraryChooses() {
        val wallet = seeded(MemoryStorage(), feeCase = "coins worth less than the fee taken first, completed by the next")
        val inputs = inputs(wallet, "1000000")
        assertEquals(listOf(0L, 1L), inputs.feeChains.map { it.chain.index })
        assertEquals(listOf(0uL, 1uL), inputs.dust.map { it.generationIndex })
        val drafted = draftUnshieldedTransfer(keys = wallet.keys, inputs = inputs)
        drafted.clear()
        val r = drafted.review
        assertEquals(listOf(0uL, 1uL), r.feeChains.map { it.chain })
        assertEquals("the smaller chain pays its whole value", inputs.feeChains[0].value, r.feeChains.firstOrNull()?.pays)
        assertEquals(java.math.BigInteger(r.fee), r.feeChains.fold(java.math.BigInteger.ZERO) { t, c -> t + java.math.BigInteger(c.pays) })
    }

    /**
     * The library's draft: the output its review spends, the change, the height, the limits; the bytes held until
     * cleared.
     */
    @Test
    fun testADraftSpendsWhatItsReviewSays() {
        val wallet = seeded(MemoryStorage())
        val drafted = draft(wallet, "1000000")
        try {
            val r = drafted.review
            assertEquals("the smallest output that holds the amount", listOf(c.key), drafted.outputKeys)
            assertEquals(listOf("1500000"), r.outputs.map { it.value })
            assertEquals("500000", r.change)
            assertEquals("1000000", r.amount)
            assertEquals(recipient, r.to)
            assertEquals(night, Bytes.hex(r.tokenType))
            assertEquals(1000uL, r.syncedHeight)
            assertEquals(listOf(1uL), r.feeChains.map { it.chain })
            assertEquals(listOf(r.fee), r.feeChains.map { it.pays })
            assertTrue(compareDecimal(r.fee, "0") > 0)
            assertEquals(now + 30uL * 60uL, r.ttl)
            assertEquals(minOf(drafted.inputs.dustGoodUntil, r.ttl), r.goodUntil)
            assertTrue(drafted.held)
            assertTrue(drafted.size > 0)
            assertEquals(drafted.size, drafted.withTransaction { it.size.toLong() })
            drafted.clear()
            assertFalse(drafted.held)
            assertThrowsError<Exception> { drafted.withTransaction { } }
        } finally {
            drafted.clear()
        }
        // The amount held exactly: no change.
        val exact = draft(wallet, "2000000")
        try {
            assertEquals(listOf(b.key), exact.outputKeys)
            assertNull(exact.review.change)
        } finally {
            exact.clear()
        }
        // Another unshielded token: its own row, its own type, change in its base units.
        val other = draft(wallet, "40", type = otherToken)
        try {
            assertEquals(listOf(otherRow.key), other.outputKeys)
            assertEquals(otherToken, Bytes.hex(other.review.tokenType))
            assertEquals("2", other.review.change)
        } finally {
            other.clear()
        }
    }

    /**
     * The Send form's choice (`chooseOutputs`) is the library's, for every amount tried: the smallest output that holds
     * it, else the largest first; outputs of one value by height, then number, then as held.
     */
    @Test
    fun testChooseOutputsIsTheLibrarysChoice() {
        val wallet = seeded(MemoryStorage())
        val rows = inputs(wallet, "1").outputs
        val amounts = listOf("1", "500000", "500001", "1000000", "2000000", "2000001", "5000000", "5000001", "7000001", "8200000", "9000000")
        for (amount in amounts) assertTheLibraryChooses(rows, wallet, amount)
        assertEquals(listOf(a, b, c).map { it.key }, chooseOutputs(rows, amount = "8200000").map { it.key })
        val error = assertThrowsError<Exception> { chooseOutputs(rows, amount = "9000001") }
        assertEquals("the outputs that can be spent now hold 9000000, less than 9000001", words(error))
        assertThrowsError<Exception> { chooseOutputs(rows, amount = "0") }
        // Ties: three outputs of one value, held out of order.
        val tied = listOf(
            row("t1", "1000000", at = 5, outputNo = 1), row("t2", "1000000", at = 5, outputNo = 0), row("t3", "1000000", at = 4, outputNo = 3),
            row("t4", "1000000", at = 5, outputNo = 0),
        )
        val tiedWallet = seeded(MemoryStorage(), rows = tied)
        for (amount in listOf("1000000", "2500000", "4000000")) assertTheLibraryChooses(tied, tiedWallet, amount)
        assertEquals(listOf(tied[2].key), chooseOutputs(tied, amount = "1000000").map { it.key })
    }

    // marks

    /**
     * The marks a transfer puts on its outputs and chain are kept over a new launch, keep the outputs from the next
     * transfer, and come off after a refusal.
     */
    @Test
    fun testMarksKeepTheOutputsFromTheNextTransferUntilTakenOff() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.markSent("aa", positions = emptyList(), outputs = listOf(c.key), chains = listOf(1L))
        val again = reopened(storage, like = wallet)
        val half = unwrap(again.unshielded)
        assertEquals("aa", half.state.outputs.firstOrNull { it.row.key == c.key }?.sentIn)
        assertEquals(listOf(a, b, d).map { it.key }, half.spendable(type = night).map { it.row.key })
        assertEquals("aa", again.view().unshielded?.outputs?.firstOrNull { it.intentHash == c.intentHash && it.outputNo == 0L }?.sentIn)
        assertEquals("aa", again.dust?.state?.chains?.firstOrNull()?.sentIn)
        assertEquals("an unshielded transfer marks no coin", 0, again.shielded.state.coins.filter { it.sentIn != null }.size)
        // A refusal: the marks off.
        again.markSent(null, positions = emptyList(), outputs = listOf(c.key), chains = listOf(1L))
        val third = reopened(storage, like = wallet)
        assertEquals(listOf(a, b, c, d).map { it.key }, third.unshielded?.spendable(type = night)?.map { it.row.key })
        assertNull(third.dust?.state?.chains?.firstOrNull()?.sentIn)
        assertEquals(
            "another transfer's mark is left", "f".repeat(64), third.unshielded?.state?.outputs?.firstOrNull { it.row == markedRow }?.sentIn,
        )
    }

    /**
     * Two transfers in a row: the second does not spend the output the first spends. (The Dust chain is left unmarked
     * here, so that the second can pay its fee: the wallet's one chain pays the first.)
     */
    @Test
    fun testTwoTransfersDoNotSpendOneOutput() {
        val wallet = seeded(MemoryStorage())
        val first = draft(wallet, "1000000")
        try {
            assertEquals(listOf(c.key), first.outputKeys)
            wallet.markSent("aa", positions = emptyList(), outputs = first.outputKeys, chains = emptyList())
            val second = draft(wallet, "1000000")
            try {
                assertEquals(listOf(b.key), second.outputKeys)
                assertTrue(first.outputKeys.toSet().intersect(second.outputKeys.toSet()).isEmpty())
                wallet.markSent("bb", positions = emptyList(), outputs = second.outputKeys, chains = emptyList())
                assertTrue(refusal { draft(wallet, "5500001") }.contains("the outputs that can be spent now hold 5500000, less than 5500001"))
            } finally {
                second.clear()
            }
        } finally {
            first.clear()
        }
    }

    // settling

    /**
     * An output seen spent is unmarked and the record says `spent`; the chain stays marked until a sync's settling or
     * the limit; before either, nothing changes.
     */
    @Test
    fun testAnOutputSeenSpentIsSettled() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", outputs = listOf(c.key)))
        wallet.markSent("aa", positions = emptyList(), outputs = listOf(c.key), chains = listOf(1L))
        val before = millisecondsOf(iso = "2026-12-02T00:05:00Z")
        assertFalse(wallet.settleSent(now = before, scope = SettleScope.unshielded))
        assertFalse(wallet.settleSent(now = before))
        val half = unwrap(wallet.unshielded)
        val i = indexOf(half, c.key)
        // A read of the unshielded routes sees it spent.
        half.changeRow(i) { it.copy(spentHeight = 1001, spentTxIndex = 0) }
        assertTrue(wallet.settleSent(now = before, scope = SettleScope.unshielded))
        assertNull(half.state.outputs[i].sentIn)
        assertEquals("spent", wallet.transfers[0].settled)
        assertEquals("the unshielded scope leaves the chain", "aa", wallet.dust?.state?.chains?.firstOrNull()?.sentIn)
        val again = reopened(storage, like = wallet)
        assertEquals("spent", again.transfers[0].settled)
        assertNull(again.unshielded?.state?.outputs?.firstOrNull { it.row.key == c.key }?.sentIn)
        // Past its limit, a sync's settling frees the chain; the record keeps what was found first.
        assertTrue(again.settleSent(now = millisecondsOf(iso = "2026-12-02T00:31:21Z")))
        assertNull(again.dust?.state?.chains?.firstOrNull()?.sentIn)
        assertEquals("spent", again.transfers[0].settled)
    }

    /**
     * Android's port keeps Swift's order: the records are changed in memory before anything is written, so a write of
     * the outputs that fails leaves the record with what the settling found, and the next write keeps it.
     */
    @Test
    fun testAFailedWriteKeepsWhatTheSettlingFound() {
        val storage = FailingStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", outputs = listOf(c.key)))
        wallet.markSent("aa", positions = emptyList(), outputs = listOf(c.key), chains = listOf(1L))
        val half = unwrap(wallet.unshielded)
        half.changeRow(indexOf(half, c.key)) { it.copy(spentHeight = 1001, spentTxIndex = 0) }
        storage.failingSuffix = "/wallet.json"
        assertThrowsError<WalletError> { wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T00:05:00Z"), scope = SettleScope.unshielded) }
        assertEquals("spent", wallet.transfers[0].settled)
        storage.failingSuffix = null
        wallet.saveTransfers()
        assertEquals("spent", reopened(storage, like = wallet).transfers[0].settled)
    }

    /**
     * A sync settles before it reads the unshielded routes: past an unshielded transfer's limit it frees the transfer's
     * chain and leaves its outputs and its record, which the rows it holds, older than the limit, cannot settle. The
     * read that follows sees the outputs spent, and the record says `spent`.
     */
    @Test
    fun testASyncLeavesAnUnshieldedTransferToTheRead() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", outputs = listOf(c.key)))
        wallet.markSent("aa", positions = emptyList(), outputs = listOf(c.key), chains = listOf(1L))
        val after = millisecondsOf(iso = "2026-12-02T00:31:21Z")
        assertTrue(wallet.settleSent(now = after))
        assertNull("the chain is the sync's", wallet.dust?.state?.chains?.firstOrNull()?.sentIn)
        val half = unwrap(wallet.unshielded)
        val i = indexOf(half, c.key)
        assertEquals("aa", half.state.outputs[i].sentIn)
        assertNull(wallet.transfers[0].settled)
        assertFalse("a second sync changes nothing", wallet.settleSent(now = after))
        // The read: the transfer landed before its limit.
        half.changeRow(i) { it.copy(spentHeight = 1001, spentTxIndex = 0) }
        assertTrue(wallet.settleSent(now = after, scope = SettleScope.unshielded))
        assertNull(half.state.outputs[i].sentIn)
        assertEquals("spent", wallet.transfers[0].settled)
        assertEquals(listOf("spent"), reopened(storage, like = wallet).transfers.map { it.settled })
    }

    /**
     * A transfer that never reached a block: past its limit, its outputs are free again, unspent, and the record says
     * `expired`; the unshielded scope leaves the chain and a shielded transfer's coins to a sync's settling.
     */
    @Test
    fun testAnUnshieldedTransferThatNeverArrivedFreesItsOutputs() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        wallet.record(record("aa", outputs = listOf(c.key)))
        wallet.markSent("aa", positions = emptyList(), outputs = listOf(c.key), chains = listOf(1L))
        var shielded = SentTransfer(
            hash = "bb", at = "2026-12-02T00:01:22.000Z", type = night, amount = "1", to = "x", fee = "1", feeChains = null,
            goodUntil = "2026-12-02T00:31:20.000Z", status = SentStatus.submitted, positions = listOf(3L), change = null,
        )
        wallet.record(shielded)
        wallet.markSent("bb", positions = listOf(3L), chains = emptyList())
        assertFalse("not past its limit yet", wallet.settleSent(now = millisecondsOf(iso = "2026-12-02T00:31:20Z"), scope = SettleScope.unshielded))
        val after = millisecondsOf(iso = "2026-12-02T00:31:21Z")
        assertTrue(wallet.settleSent(now = after, scope = SettleScope.unshielded))
        assertEquals(listOf(a, b, c, d).map { it.key }, wallet.unshielded?.spendable(type = night)?.map { it.row.key })
        assertEquals("expired", wallet.transfers[0].settled)
        assertEquals("aa", wallet.dust?.state?.chains?.firstOrNull()?.sentIn)
        assertEquals("bb", wallet.shielded.state.coins.firstOrNull { it.position == 3L }?.sentIn)
        assertNull(wallet.transfers[1].settled)
        // A sync's settling: the chain and the coin.
        assertTrue(wallet.settleSent(now = after))
        assertNull(wallet.dust?.state?.chains?.firstOrNull()?.sentIn)
        assertNull(wallet.shielded.state.coins.firstOrNull { it.position == 3L }?.sentIn)
        shielded = shielded.copy(settled = "expired")
        assertEquals(shielded, wallet.transfers[1])
        assertEquals(listOf("expired", "expired"), reopened(storage, like = wallet).transfers.map { it.settled })
    }

    // the record

    /**
     * An unshielded transfer's record is kept and read back with its kind and outputs, written in the web wallet's key
     * order; a record kept before unshielded transfers existed reads as shielded.
     */
    @Test
    fun testTheRecordOfAnUnshieldedTransfer() {
        val storage = MemoryStorage()
        val wallet = seeded(storage)
        val r = record("aa", outputs = listOf(c.key))
        wallet.record(r)
        val again = reopened(storage, like = wallet)
        assertEquals(listOf(r), again.transfers)
        assertTrue(again.transfers[0].isUnshielded)
        val fields = unwrap(r.json.members, "not an object")
        assertEquals(
            listOf("hash", "at", "kind", "type", "amount", "to", "fee", "feeChains", "goodUntil", "status", "positions", "outputs", "change"),
            fields.map { it.first },
        )
        assertEquals("unshielded", r.json["kind"]?.string)
        assertEquals(listOf(JSONValue.string(c.key)), r.json["outputs"]?.array)
        assertEquals("unshielded", again.view().json["send"]?.get("sent")?.array?.firstOrNull()?.get("kind")?.string)
        val shielded = SentTransfer(
            hash = "bb", at = "2026-12-02T00:01:22.000Z", type = night, amount = "1", to = "x", fee = "1", feeChains = listOf(1L),
            goodUntil = "2026-12-02T03:00:20.000Z", status = SentStatus.submitted, positions = listOf(3L), change = null,
        )
        val plain = unwrap(shielded.json.members, "not an object")
        assertEquals(listOf("hash", "at", "type", "amount", "to", "fee", "feeChains", "goodUntil", "status", "positions", "change"), plain.map { it.first })
        val before = "{\"hash\":\"cc\",\"at\":\"2026-12-02T00:01:23.000Z\",\"type\":\"$night\",\"amount\":\"1\",\"to\":\"x\",\"fee\":\"1\",\"feeChain\":1," +
            "\"goodUntil\":\"2026-12-02T03:00:20.000Z\",\"status\":\"submitted\",\"positions\":[3],\"change\":null}"
        // Read as the wallet reads its records (Swift's `JSONDecoder`).
        val old = transfersJson.decodeFromString(SentTransfer.serializer(), before)
        assertNull(old.kind)
        assertNull(old.outputs)
        assertFalse(old.isUnshielded)
        assertEquals(listOf(1L), old.feeChains)
    }
}

class UnshieldedTransferLiveTests {
    /**
     * One output with change: drafted, proved by the Rust library's prover, and checked as the app checks it before the
     * node. Three outputs with change: refused by the draft for the ledger's limit on the time to dismiss them, with
     * what one transfer can send, and no proof is made (decision 3).
     */
    @Test
    fun testProvedTransfersAreCheckedBeforeTheNode(): Unit = runBlocking {
        val standIn = materialStandIn()
        val folder = temporaryFolder("material-unshielded")
        try {
            val store = MaterialStore(folder)
            store.download(from = "${standIn.address}/good/")
            store.material().use { material ->
                val wallet = SentTransferTests.seeded(MemoryStorage(), unshielded = true)
                val half = unwrap(wallet.unshielded)
                half.state = half.state.copy(outputs = listOf(a, b, c, d).map { UnshieldedOutput(row = it) }, height = 1000)
                val now = SentTransferTests.fixture["now"]!!.int!!.toULong()
                val parameters = SentTransferTests.fixture["sync"]!!["parameters"]!!
                val recipient = keysFromSecret(List(11) { "abandon" }.joinToString(" ") + " about").use {
                    it.addresses(network = wallet.network).unshielded!!
                }
                for ((amount, spends, passes) in listOf(Triple("1000000", 1, true), Triple("8200000", 3, false))) {
                    val request = TransferRequest(tokenType = ByteArray(32), amount = amount, to = recipient)
                    val inputs = unshieldedTransferInputs(
                        keys = wallet.keys, unshielded = half, dust = wallet.dust, network = wallet.network, parameters = parameters,
                        request = request, now = now,
                    )
                    if (!passes) {
                        val error = assertThrowsError<Exception> { draftUnshieldedTransfer(keys = wallet.keys, inputs = inputs) }
                        // The two largest outputs, 5 and 2 NIGHT, with change are within the limit.
                        assertEquals(
                            "spending 3 outputs, this transfer would take 16.023ms to dismiss, more than the 15.000ms the " +
                                "ledger allows for its size: one transfer can send any amount up to 7 NIGHT",
                            words(error),
                        )
                        println("UNSHIELDED $spends in, 2 out: refused by the draft, nothing proved")
                        continue
                    }
                    val drafted = draftUnshieldedTransfer(keys = wallet.keys, inputs = inputs)
                    assertEquals(spends, drafted.review.outputs.size)
                    assertNotNull(drafted.review.change)
                    val started = System.nanoTime()
                    val proved = try {
                        drafted.withTransaction { prove(unproven = it, material = material, threads = 4u) }
                    } finally {
                        drafted.clear()
                    }
                    val ledgerParameters = drafted.inputs.ledgerParameters.copyOf()
                    var verdict = "well formed"
                    try {
                        checkWellFormed(proved = proved, networkId = wallet.network, ledgerParameters = ledgerParameters, now = now)
                    } catch (error: Exception) {
                        verdict = words(error)
                    }
                    println("UNSHIELDED $spends in, 2 out: ${proved.size} bytes proved in ${"%.2f".format((System.nanoTime() - started) / 1e9)} s; $verdict")
                    if (passes) {
                        assertEquals("well formed", verdict)
                    } else {
                        // The ledger's dismissal limit, not any other reason a transaction is not well formed.
                        assertTrue(verdict, verdict.contains("the transaction is not well formed: exceeded the maximum time to dismiss"))
                    }
                }
            }
        } finally {
            folder.deleteRecursively()
            standIn.close()
        }
    }
}

class UnshieldedTransferProofServerTests {
    /**
     * A draft at a proof server through the prover, as the app sends it when Config chooses the server: one request (the
     * Dust spend's proof), answered and bound into a transaction with a hash; the app's prover makes no proof; the draft
     * is cleared when the request ends.
     */
    @Test
    fun testAnUnshieldedTransfersProofIsMadeAtTheProofServer(): Unit = runBlocking {
        val standIn = StandInProofServer()
        try {
            val wallet = SentTransferTests.seeded(MemoryStorage(), unshielded = true)
            val half = unwrap(wallet.unshielded)
            half.state = half.state.copy(outputs = listOf(a, b, c, d).map { UnshieldedOutput(row = it) }, height = 1000)
            val recipient = keysFromSecret(List(11) { "abandon" }.joinToString(" ") + " about").use {
                it.addresses(network = wallet.network).unshielded!!
            }
            val inputs = unshieldedTransferInputs(
                keys = wallet.keys, unshielded = half, dust = wallet.dust, network = wallet.network,
                parameters = SentTransferTests.fixture["sync"]!!["parameters"]!!,
                request = TransferRequest(tokenType = ByteArray(32), amount = "1000000", to = recipient),
                now = SentTransferTests.fixture["now"]!!.int!!.toULong(),
            )
            val drafted = draftUnshieldedTransfer(keys = wallet.keys, inputs = inputs)
            val inApp = AtomicInteger(0)
            val prover = Prover(prove = { _, _ -> inApp.incrementAndGet(); ByteArray(0) }, neededMemory = 798uL shl 20)
            val server = ProofServer(standIn.base("/proofs/"))
            val done = awaited(prover.ended(prover.submit(drafted, label = "at the server", server = server).id))
            assertEquals(done.error ?: "", ProvingState.done, done.state)
            assertEquals(server.base, done.server)
            assertEquals(1, done.serverCalls.size)
            val got = standIn.received.toList()
            assertEquals("one request: the Dust spend's proof", 1, got.size)
            assertEquals("POST", got[0].method)
            assertEquals("/proofs/prove", got[0].path)
            assertEquals("application/octet-stream", got[0].contentType)
            assertEquals(64, awaited(done.hash).length)
            assertEquals("the app's prover made no proof", 0, inApp.get())
            assertFalse(drafted.held)
        } finally {
            standIn.close()
        }
    }
}
