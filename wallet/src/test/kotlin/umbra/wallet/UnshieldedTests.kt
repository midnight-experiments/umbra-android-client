// The wallet's unshielded part: the requests to `mod-unshielded` (`net/UnshieldedClient.kt`), the rows a wallet holds of
// its address (`sync/Unshielded.kt`), and their place in a sync, an update, the view and the following of new heights
// (`Wallet.kt`, `Follow.kt`). Ported from the web wallet's `test/unshielded.test.ts` (all but the building of a
// transfer) and from the unshielded case of its `test/follow.test.ts`, against the stand-ins of `StandInUnshielded.kt`.
//
// The names the server gives (the two routes, the topic, the NIGHT token type, the addresses) are written out here and
// not taken from the wallet's own constants. Where the Swift port differs from the web wallet, the cases assert the
// port: the read is off unless a wallet is opened to it, an address is Bech32m text, a value is decimal text, the state
// is a member of the wallet's record, a sync reads the rows after its two halves, and the follower's reads are asked of
// its owner and run by it (`tick`, `work`). The follower and its owner run on the test's one thread (`runBlocking`), as
// the app's model runs them on the main thread.
//
// The wallets are BIP-39's own test phrases (public); the storage is in memory. Needs no server.
//
// The wallet's record is `wallet.json` here, where the Swift's is `wallet.plist`. The record written before the
// unshielded part (`testARecordWrittenBeforeTheUnshieldedPartOpensAndSyncs`) is not the Swift's fixture, which holds the
// iOS wallet's property list: it is the same record (the shielded half at height 5, its coin spent by entry 7, no
// unshielded member) written in this wallet's JSON.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/UnshieldedTests.swift`.

package umbra.wallet

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.client.RouteAnswerError
import umbra.client.unwrap

/** The NIGHT token type, and another. */
private val night = "0000000000000000000000000000000000000000000000000000000000000000"
private val otherToken = "7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c7c"

/**
 * The unshielded address of `followPhrase` on Preprod, on Preview and on Mainnet, and that of the 12-word test phrase
 * (`abandon … about`) on Preprod.
 */
private val followAddress = "mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"
private val followAddressPreview = "mn_addr_preview19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq8xczf2"
private val followAddressMainnet = "mn_addr19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpqunjqeq"
private val aboutPhrase = List(11) { "abandon" }.joinToString(" ") + " about"
private val aboutAddress = "mn_addr_preprod1dwv2rta0a2skyhrvukaw2q9r2sq6yc4jhj63rf7afxpkrrv6g35q49ekgd"

/** The subscription a wallet with no Dust half sends for its files. */
private val shieldedSubscription = """{"type":"subscribe","topics":["shielded.generations"]}"""

class UnshieldedTests {
    private companion object {
        /** The record the rows alone are kept in (the Swift's `w/wallet.plist`). */
        const val aloneKey = "w/wallet.json"

        val rowFields: List<Pair<String, String>> = listOf(
            Pair("intentHash", "\"0xabababababababababababababababababababababababababababababababab\""), Pair("outputNo", "1"),
            Pair("tokenType", "\"0x$night\""), Pair("value", "\"400000\""), Pair("height", "\"3672993\""), Pair("txIndex", "0"),
            Pair("blockTime", "\"2026-12-02T14:03:12Z\""), Pair("spentHeight", "null"), Pair("spentTxIndex", "null"),
        )
    }

    // The rows alone.

    /** A wallet's rows alone: the routes of a stand-in, read by the client, kept in a record of their own. */
    private class Alone(val mock: StandInUnshielded, val storage: MemoryStorage, val client: UnshieldedClient, val wallet: UnshieldedWallet)

    private fun alone(height: Long): Alone {
        val mock = StandInUnshielded(address = followAddress, height = height)
        val storage = MemoryStorage()
        return Alone(
            mock = mock, storage = storage, client = UnshieldedClient(base = "http://stand-in", transport = mock),
            wallet = UnshieldedWallet(address = followAddress, stateFile = WalletStateFile(storage = storage, key = aloneKey)),
        )
    }

    /** What another session's wallet of `address` loads from the record. */
    private fun stored(storage: Storage, address: String = followAddress): UnshieldedWallet {
        val wallet = UnshieldedWallet(address = address, stateFile = WalletStateFile(storage = storage, key = aloneKey))
        wallet.load()
        return wallet
    }

    /** A wallet's balances as `type=value`, and a view's as `type=value/spendable`. */
    private fun sums(wallet: UnshieldedWallet): List<String> = wallet.balances().map { "${it.type}=${it.value}" }

    private fun sums(view: UnshieldedView): List<String> = view.balances.map { "${it.type}=${it.value}/${it.spendable}" }

    /** The error `body` throws; null, and a failure, when it throws none. */
    private suspend fun failure(body: suspend () -> Any?): Exception? {
        try {
            body()
        } catch (error: Exception) {
            return error
        }
        fail("no error was thrown")
        return null
    }

    /** A frame as the follower reads it; null for one it cannot read. */
    private fun frameOf(raw: String, wallet: Wallet): FrameRead? = (Follow.read(raw, wallet = wallet) as? ReadFrame.frame)?.frame

    /** A wallet to read frames with: the follower's reader takes one, and reads the same for any. */
    private fun anyWallet(): Wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())

    /** Sets the mark of a wallet's `i`th output: the Swift's `wallet.state.outputs[i].sentIn = …`. */
    private fun mark(wallet: UnshieldedWallet, i: Int, sentIn: String?) {
        wallet.state = wallet.state.copy(outputs = wallet.state.outputs.mapIndexed { j, o -> if (j == i) o.copy(sentIn = sentIn) else o })
    }

    @Test
    fun testEveryPageOfOutputsAsOfTheFirstPagesHeightThenTheChangesSinceThatHeight(): Unit = runBlocking {
        val t = alone(20)
        val mock = t.mock
        val wallet = t.wallet
        val a = mock.create(3, 0, "1000000")
        val b = mock.create(5, 1, "400000")
        mock.create(9, 0, "250", otherToken)
        val d = mock.create(12, 2, "70")
        mock.create(15, 0, "9")
        mock.spend(b, 14, 1)
        // The chain moves after the first page is answered: block 21 spends an output of the second page and creates one.
        mock.afterAnswer = { answers ->
            if (answers == 1) {
                mock.height = 21
                mock.spend(d, 21, 0)
                mock.create(21, 0, "5")
            }
        }
        val read = readUnshielded(t.client, wallet)
        assertEquals(listOf("outputs 200", "outputs cursor 200", "outputs cursor 200", "changes since=20 200"), mock.requests)
        assertTrue("every page is asked for at the longest the server gives: ${mock.wire}", mock.wire.all { it.endsWith("&limit=1000") })
        // Five rows as of 20, and block 21's two: the output it spent, the one it created.
        assertEquals(UnshieldedRead(kind = "outputs", pages = 4, rows = 7, changed = 7, height = 21), read)
        assertEquals(21L, wallet.state.height)
        assertEquals(mock.hash(21), wallet.state.hash)
        assertEquals(followAddress, wallet.state.address)
        // In creation order, each by its intent hash and output number; a spent row keeps its spent height.
        assertEquals(mock.rows.map { it.key }, wallet.state.outputs.map { it.row.key })
        assertEquals(listOf(null, 14L, null, 21L, null, null), wallet.state.outputs.map { it.row.spentHeight })
        assertEquals(
            UnshieldedOutput(
                row = UnshieldedRow(
                    intentHash = b.intentHash, outputNo = b.outputNo, tokenType = night, value = "400000", height = 5, txIndex = 1,
                    blockTime = "2026-12-01T00:00:30.000Z", spentHeight = 14, spentTxIndex = 1, registeredForDustGeneration = false,
                ),
            ),
            wallet.state.outputs[1],
        )
        assertEquals("${b.intentHash}/${b.outputNo}", wallet.state.outputs[1].row.key)
        // The balance of a token type: the sum of its rows with no spent height.
        assertEquals(listOf("$night=1000014", "$otherToken=250"), sums(wallet))
        assertEquals(listOf(a.key, mock.rows[4].key, mock.rows[5].key), wallet.spendable(type = night).map { it.row.key })
        assertEquals(read, wallet.lastRead?.read)
        // Kept in the wallet's record: another session's wallet of the address loads them.
        val again = stored(t.storage)
        assertEquals(wallet.state, again.state)
        assertEquals(wallet.state, WalletStateFile(storage = t.storage, key = aloneKey).record.unshielded)
        // Another address's wallet over the same record holds nothing of them.
        val stranger = stored(t.storage, address = aboutAddress)
        assertEquals(emptyList<UnshieldedOutput>(), stranger.state.outputs)
        assertNull(stranger.state.height)
        assertEquals(aboutAddress, stranger.state.address)
    }

    @Test
    fun testChangesSinceTheSyncedHeightReplaceTheWalletsCopyOfTheSameOutput(): Unit = runBlocking {
        val t = alone(20)
        val mock = t.mock
        val wallet = t.wallet
        val a = mock.create(3, 0, "100")
        val b = mock.create(5, 1, "40")
        readUnshielded(t.client, wallet)
        val first = mock.requests.size
        // Three changes above 20, two pages of them: an output spent, two created.
        mock.height = 23
        mock.spend(a, 22, 4)
        mock.create(22, 4, "60")
        mock.create(23, 0, "7")
        val read = readUnshielded(t.client, wallet)
        assertEquals(listOf("changes since=20 200", "changes since=20 cursor 200"), mock.requests.drop(first))
        assertTrue("every page is asked for at the longest the server gives: ${mock.wire}", mock.wire.all { it.endsWith("&limit=1000") })
        assertEquals(UnshieldedRead(kind = "changes", pages = 2, rows = 3, changed = 3, height = 23), read)
        assertEquals(4, wallet.state.outputs.size)
        assertEquals(a.intentHash, wallet.state.outputs[0].row.intentHash)
        assertEquals(22L, wallet.state.outputs[0].row.spentHeight)
        assertEquals(4L, wallet.state.outputs[0].row.spentTxIndex)
        assertEquals(listOf("$night=107"), sums(wallet))
        // Nothing changed since: one request, no row, the height the server is at.
        mock.height = 30
        val quiet = readUnshielded(t.client, wallet)
        assertEquals("changes since=23 200", mock.requests.lastOrNull())
        assertEquals(UnshieldedRead(kind = "changes", pages = 1, rows = 0, changed = 0, height = 30), quiet)
        assertEquals(30L, wallet.state.height)
        assertEquals(mock.hash(30), wallet.state.hash)
        assertEquals(listOf(a.key, b.key, mock.rows[2].key, mock.rows[3].key), wallet.state.outputs.map { it.row.key })
        assertEquals(wallet.state, stored(t.storage).state)
        // A row given twice in one pass (the server gives an output created and spent above `since` in both parts of its
        // answer, the same row both times) is held once.
        val twice = wallet.state.outputs[0].row.copy(intentHash = "cd".repeat(32), height = 31, spentHeight = 32)
        assertEquals(1L, wallet.apply(listOf(twice, twice)))
        assertEquals(1, wallet.state.outputs.count { it.row.intentHash == twice.intentHash })
        assertEquals("in creation order: the last", twice, wallet.state.outputs.lastOrNull()?.row)
        assertEquals(listOf("$night=107"), sums(wallet))
        // The same rows again change nothing.
        assertEquals(0L, wallet.apply(wallet.state.outputs.map { it.row }))
    }

    @Test
    fun testNothingIsKeptOfAReadThatFailsPartWayAndPagesThatDoNotEndAreRefused(): Unit = runBlocking {
        val t = alone(20)
        val mock = t.mock
        val wallet = t.wallet
        for (i in 0 until 5) mock.create(3L + i, 0, "10")
        mock.failAt = 2
        val failed = failure { readUnshielded(t.client, wallet) }
        assertTrue("$failed", failed?.let { describeError(it) }?.contains("unshielded/outputs: a failure of the test") == true)
        assertEquals(listOf("outputs 200", "outputs cursor 500"), mock.requests)
        assertNull(wallet.state.height)
        assertEquals(emptyList<UnshieldedOutput>(), wallet.state.outputs)
        assertNull(wallet.lastRead)
        assertNull("nothing was written", t.storage.read(aloneKey))
        mock.failAt = null
        mock.loop = true
        val endless = failure { readUnshielded(t.client, wallet) }
        assertTrue("$endless", endless is UnshieldedPagesDoNotEnd)
        assertTrue("$endless", endless?.toString()?.contains("the same cursor twice") == true)
        assertNull(wallet.state.height)
        assertEquals(emptyList<UnshieldedOutput>(), wallet.state.outputs)
        assertNull(t.storage.read(aloneKey))

        // A wallet that holds rows, one of them marked: a read of the changes that fails at its second page, and one
        // whose pages do not end, leave the rows, the height and the mark, in memory and in the record.
        mock.loop = false
        readUnshielded(t.client, wallet)
        mark(wallet, 0, "aa")
        wallet.save()
        val before = wallet.state
        val lastRead = wallet.lastRead?.read
        assertEquals(20L, before.height)
        assertEquals(5, before.outputs.size)
        mock.height = 23
        mock.spend(mock.rows[0], 21, 0)
        mock.create(22, 0, "60")
        mock.create(23, 0, "7")
        mock.failAt = mock.requests.size + 2
        val partWay = failure { readUnshielded(t.client, wallet) }
        assertTrue("$partWay", partWay?.let { describeError(it) }?.contains("unshielded/changes: a failure of the test") == true)
        assertEquals(listOf("changes since=20 200", "changes since=20 cursor 500"), mock.requests.takeLast(2))
        assertEquals(before, wallet.state)
        assertEquals(before, stored(t.storage).state)
        mock.failAt = null
        mock.loop = true
        val again = failure { readUnshielded(t.client, wallet) }
        assertTrue("$again", again is UnshieldedPagesDoNotEnd)
        assertEquals(before, wallet.state)
        assertEquals(before, stored(t.storage).state)
        assertEquals("the last read that passed", lastRead, wallet.lastRead?.read)
        // The next read that passes takes the three changes.
        mock.loop = false
        val read = readUnshielded(t.client, wallet)
        assertEquals(UnshieldedRead(kind = "changes", pages = 2, rows = 3, changed = 3, height = 23), read)
        assertEquals("aa", wallet.state.outputs[0].sentIn)
    }

    /**
     * A pass is of one height: a later page that states another, a row created or spent above the pass's height, or
     * changes at a height below the one asked since, leave the rows, the height and the store as they were.
     */
    @Test
    fun testAPassThatIsNotOfOneHeightIsRefusedAndNothingOfItIsKept(): Unit = runBlocking {
        val t = alone(7)
        val mock = t.mock
        val storage = t.storage
        val client = t.client
        val wallet = t.wallet
        mock.create(3, 0, "100")
        mock.create(4, 0, "50")
        mock.create(5, 0, "25")
        // The second page of `outputs` states the height committed meanwhile.
        mock.cursorForgetsHeight = true
        mock.afterAnswer = { n -> if (n == 1) mock.height = 9 }
        var thrown: Exception? = null
        try {
            readUnshielded(client, wallet)
        } catch (error: Exception) {
            thrown = error
        }
        assertEquals("page 2 is of height 9, the first of height 7", (thrown as? UnshieldedPassInvalid)?.reason)
        assertNull(wallet.state.height)
        assertEquals(0, wallet.state.outputs.size)
        assertEquals(0, stored(storage).state.outputs.size)
        // A whole pass, then answers that break the rule against the rows held at height 9.
        mock.cursorForgetsHeight = false
        mock.afterAnswer = null
        readUnshielded(client, wallet)
        assertEquals(9L, wallet.state.height)
        val held = wallet.state
        val row = """{"intentHash":"0x${"ab".repeat(32)}","outputNo":0,"tokenType":"0x$night","value":"1","height":"12",""" +
            """"txIndex":0,"blockTime":null,"spentHeight":null,"spentTxIndex":null,"registeredForDustGeneration":false}"""
        val spentAt11 = row.replace("\"height\":\"12\"", "\"height\":\"10\"")
            .replace("\"spentHeight\":null,\"spentTxIndex\":null", "\"spentHeight\":\"11\",\"spentTxIndex\":0")
        val cases: List<Pair<String, String>> = listOf(
            Pair("""{"height":"8","hash":"0x${mock.hash(8)}","outputs":[],"nextCursor":null}""", "changes since 9 at height 8"),
            Pair(
                """{"height":"10","hash":"0x${mock.hash(10)}","outputs":[$row],"nextCursor":null}""",
                "a row created at height 12 in a pass of height 10",
            ),
            Pair(
                """{"height":"10","hash":"0x${mock.hash(10)}","outputs":[$spentAt11],"nextCursor":null}""",
                "a row created at height 10, spent at 11 in a pass of height 10",
            ),
        )
        for ((body, reason) in cases) {
            mock.body = body
            thrown = null
            try {
                readUnshielded(client, wallet)
            } catch (error: Exception) {
                thrown = error
            }
            assertEquals(reason, (thrown as? UnshieldedPassInvalid)?.reason)
            assertEquals(reason, held, wallet.state)
            assertEquals(reason, held, stored(storage).state)
        }
    }

    // Rows that contradict each other.

    /** A spend a test gives a row: the height and the index of the transaction. */
    private data class Spend(val height: Long, val txIndex: Long)

    /** A row of a route's answer for the output `row`, as the server writes one, with another value or a spend when given. */
    private fun routeRow(row: ChainRow, value: String? = null, spent: Spend? = null): String {
        val spentHeight = spent?.let { "\"${it.height}\"" } ?: "null"
        val spentTxIndex = spent?.let { "${it.txIndex}" } ?: "null"
        return """{"intentHash":"0x${row.intentHash}","outputNo":${row.outputNo},"tokenType":"0x${row.tokenType}","value":"${value ?: row.value}",""" +
            """"height":"${row.height}","txIndex":${row.txIndex},"blockTime":"${StandInUnshielded.blockTime(row.height)}",""" +
            """"spentHeight":$spentHeight,"spentTxIndex":$spentTxIndex,"registeredForDustGeneration":false}"""
    }

    /** A route's answer of one page at `height` with `rows`. */
    private fun onePage(mock: StandInUnshielded, height: Long, rows: List<String>): String =
        """{"height":"$height","hash":"0x${mock.hash(height)}","outputs":[${rows.joinToString(",")}],"nextCursor":null}"""

    /**
     * What made an output never changes, and a spend is never taken back or moved: a pass of `changes` whose row says
     * otherwise of an output the wallet holds, or whose two rows of one output disagree, is refused whole, and the
     * rows, the height, the last read and the record stay as they were. A row that adds a spend to an output held
     * unspent is taken.
     */
    @Test
    fun testARowThatContradictsTheWalletsCopyRefusesTheWholePassAndASpendAddedIsTaken(): Unit = runBlocking {
        val t = alone(7)
        val mock = t.mock
        val storage = t.storage
        val client = t.client
        val wallet = t.wallet
        val a = mock.create(3, 0, "100")
        val b = mock.create(5, 1, "40")
        mock.spend(b, 6, 2)
        readUnshielded(client, wallet)
        val held = wallet.state
        val lastRead = wallet.lastRead?.read
        assertEquals(7L, held.height)
        assertEquals(listOf(null, 6L), held.outputs.map { it.row.spentHeight })
        val fresh = ChainRow(
            intentHash = "cd".repeat(32), outputNo = 0, tokenType = night, value = "5", height = 8, txIndex = 0, spentHeight = null,
            spentTxIndex = null,
        )
        val cases: List<Pair<List<String>, String>> = listOf(
            // The output a, held unspent, given with another value as it is spent.
            Pair(
                listOf(routeRow(a, value = "999", spent = Spend(8, 0))),
                "output ${a.outputNo} of intent ${a.intentHash.take(12)}… is given with another type, value or creation than before",
            ),
            // The output b, held spent at 6: given unspent, then spent elsewhere.
            Pair(listOf(routeRow(b)), "output ${b.outputNo} of intent ${b.intentHash.take(12)}…, spent at 6, is given unspent"),
            Pair(listOf(routeRow(b, spent = Spend(8, 0))), "output ${b.outputNo} of intent ${b.intentHash.take(12)}…, spent at 6, is given spent at 8"),
            // An output not held, given twice in the pass with two values.
            Pair(
                listOf(routeRow(fresh), routeRow(fresh, value = "6")),
                "output 0 of intent cdcdcdcdcdcd… is given with another type, value or creation than before",
            ),
        )
        for ((rows, reason) in cases) {
            mock.body = onePage(mock, 8, rows)
            var thrown: Exception? = null
            try {
                readUnshielded(client, wallet)
            } catch (error: Exception) {
                thrown = error
            }
            assertEquals(reason, (thrown as? UnshieldedPassInvalid)?.reason)
            assertEquals("the pass cannot be applied: $reason", thrown?.toString())
            assertEquals(reason, "changes since=7 200", mock.requests.lastOrNull())
            assertEquals(reason, held, wallet.state)
            assertEquals(reason, held, stored(storage).state)
            assertEquals(reason, lastRead, wallet.lastRead?.read)
        }
        // A spend added to the output a, held unspent: taken, and stored.
        mock.body = onePage(mock, 8, listOf(routeRow(a, spent = Spend(8, 1))))
        val read = readUnshielded(client, wallet)
        assertEquals(UnshieldedRead(kind = "changes", pages = 1, rows = 1, changed = 1, height = 8), read)
        assertEquals(listOf(8L, 6L), wallet.state.outputs.map { it.row.spentHeight })
        assertEquals(listOf(1L, 2L), wallet.state.outputs.map { it.row.spentTxIndex })
        assertEquals(emptyList<String>(), sums(wallet))
        assertEquals(wallet.state, stored(storage).state)
    }

    /**
     * A first read takes its `outputs` rows, then its `changes` rows: a row of the changes that contradicts a row of the
     * outputs (another value) refuses the read, and nothing of it is kept.
     */
    @Test
    fun testAFirstReadWhoseChangesContradictItsOutputsKeepsNothing(): Unit = runBlocking {
        val t = alone(7)
        val mock = t.mock
        val storage = t.storage
        val client = t.client
        val wallet = t.wallet
        val a = mock.create(3, 0, "100")
        // Once the one page of outputs is answered, the changes since 7 give the output a with another value, spent at 8.
        val changes = onePage(mock, 8, listOf(routeRow(a, value = "999", spent = Spend(8, 0))))
        mock.afterAnswer = { answers -> if (answers == 1) mock.body = changes }
        var thrown: Exception? = null
        try {
            readUnshielded(client, wallet)
        } catch (error: Exception) {
            thrown = error
        }
        assertEquals(listOf("outputs 200", "changes since=7 200"), mock.requests)
        assertEquals(
            "output ${a.outputNo} of intent ${a.intentHash.take(12)}… is given with another type, value or creation than before",
            (thrown as? UnshieldedPassInvalid)?.reason,
        )
        assertNull(wallet.state.height)
        assertNull(wallet.state.hash)
        assertEquals(emptyList<UnshieldedOutput>(), wallet.state.outputs)
        assertNull(wallet.lastRead)
        assertNull("nothing was written", storage.read(aloneKey))
    }

    /**
     * `changes` gives an output created and spent above `since` in both of its parts, here on two pages: the wallet
     * holds it once.
     */
    @Test
    fun testAnOutputGivenInBothPartsOfChangesOnTwoPagesIsHeldOnce(): Unit = runBlocking {
        val t = alone(7)
        val mock = t.mock
        val client = t.client
        val wallet = t.wallet
        mock.create(3, 0, "100")
        readUnshielded(client, wallet)
        mock.twoParts = true
        mock.height = 12
        val spent = mock.create(9, 0, "40")
        mock.create(10, 0, "5")
        mock.spend(spent, 11, 0)
        val read = readUnshielded(client, wallet)
        // Three rows in two pages: the two created above 7, then the one spent above it again.
        assertEquals(3L, read.rows)
        assertEquals(2L, read.pages)
        assertEquals(2L, read.changed)
        assertEquals(3, wallet.state.outputs.size)
        assertEquals(1, wallet.state.outputs.count { it.row.key == spent.key })
        assertEquals(11L, wallet.state.outputs.firstOrNull { it.row.key == spent.key }?.row?.spentHeight)
        assertEquals(listOf("$night=105"), sums(wallet))
    }

    /**
     * A number no integer field takes, the smallest a 64-bit integer holds among them, is refused where it is read: in a
     * row, and in a frame's height.
     */
    @Test
    fun testAnIntegerOutOfRangeIsRefusedInARowAndInAFrame(): Unit = runBlocking {
        assertNull(JSONNumber("-9223372036854775808").safeInteger)
        assertNull(JSONNumber("-9007199254740992").safeInteger)
        assertEquals(-9_007_199_254_740_991L, JSONNumber("-9007199254740991").safeInteger)
        val t = alone(7)
        val mock = t.mock
        val wallet = t.wallet
        mock.body = """{"height":"7","hash":"0x${mock.hash(7)}","outputs":[{"intentHash":"0x${"ab".repeat(32)}",""" +
            """"outputNo":-9223372036854775808,"tokenType":"0x$night","value":"1","height":"3","txIndex":0,"blockTime":null,""" +
            """"spentHeight":null,"spentTxIndex":null,"registeredForDustGeneration":false}],"nextCursor":null}"""
        var thrown: Exception? = null
        try {
            readUnshielded(t.client, wallet)
        } catch (error: Exception) {
            thrown = error
        }
        assertNotNull(thrown)
        assertNull(wallet.state.height)
        // The frame: its height is not one, and nothing of it is applied.
        val stand = setup()
        val follow = following(stand).follow
        val before = stand.half.state
        follow.received("""{"type":"height","height":-9223372036854775808,"hash":"0x${stand.mock.hash(8)}","messages":[]}""")
        assertEquals(before, stand.half.state)
    }

    /**
     * A failure whose text names the request, its address and its cursor with it, shows neither in what the wallet
     * keeps: the read's error, the sync's report, the view.
     */
    @Test
    fun testAFailureThatNamesTheRequestShowsNeitherTheAddressNorTheCursor(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        mock.create(3, 0, "100")
        mock.create(4, 0, "50")
        mock.create(5, 0, "25")
        mock.failureNamesTheRequest = true
        // The second page fails: its request carries a cursor.
        mock.failAt = 2
        val report = wallet.sync()
        assertEquals(listOf("outputs 200", "outputs cursor 500"), mock.requests)
        assertTrue(mock.wire[1], mock.wire[1].contains("cursor=7.2"))
        val problem = unwrap(report.unshielded?.error)
        assertTrue(problem, problem.contains("a failure of the test at "))
        // The view names the wallet's own address (Receive shows it); its problem does not.
        val shown = stand.view().problem ?: ""
        val saved = report.json.compactText
        for (text in listOf(problem, shown, saved)) assertFalse(text, text.contains(mock.address))
        assertFalse(problem, problem.contains("7.2"))
        assertFalse(shown, shown.contains("7.2"))
        assertFalse(saved, saved.contains("cursor=7.2"))
    }

    @Test
    fun testAServerWithoutTheModuleIsToldFromAHeightTheServerHasNotReached(): Unit = runBlocking {
        val t = alone(20)
        val mock = t.mock
        val wallet = t.wallet
        mock.create(3, 0, "100")
        mock.served = false
        val notServed = failure { readUnshielded(t.client, wallet) }
        assertTrue("$notServed", notServed is UnshieldedNotServed)
        assertEquals("unshielded/outputs", (notServed as? UnshieldedNotServed)?.path)
        val changes = failure { t.client.changes(address = followAddress, since = 5) }
        assertTrue("$changes", changes is UnshieldedNotServed)
        assertEquals(listOf("outputs 404", "changes since=5 404"), mock.requests)
        mock.served = true
        readUnshielded(t.client, wallet)
        // A server behind the wallet: its rows stay as they are.
        mock.height = 12
        val ahead = failure { readUnshielded(t.client, wallet) }
        assertEquals("$ahead", 20L, (ahead as? SinceAhead)?.since)
        mock.aheadCode = "out-of-range"
        val kind = failure { readUnshielded(t.client, wallet) }
        assertTrue("$kind", kind is SinceAhead)
        assertTrue("$kind", kind?.toString()?.contains("the server has not reached height 20") == true)
        assertEquals(listOf("changes since=20 400", "changes since=20 400"), mock.requests.takeLast(2))
        assertEquals(20L, wallet.state.height)
        assertEquals(1, wallet.state.outputs.size)
        assertEquals(wallet.state, stored(t.storage).state)
        // Another refusal of `400` is not that one.
        val hex = failure { t.client.changes(address = "0x" + "ab".repeat(32), since = 5) }
        assertFalse(hex is SinceAhead)
        assertEquals(
            RouteAnswerError.server(
                status = 400, code = "invalid-request",
                message = "unshielded/changes: input/address: expected an unshielded address of this network",
            ),
            hex as? RouteAnswerError,
        )
    }

    @Test
    fun testTheAddressGoesAsBech32mTextAndTheRequestsAreNamedAsTheServerNamesThem(): Unit = runBlocking {
        val mock = StandInUnshielded(address = followAddress, height = 20)
        val meter = Meter()
        val client = UnshieldedClient(base = "http://stand-in/", transport = mock, meter = meter)
        for (i in 0 until 3) mock.create(3L + i, 0, "100")
        val page = client.outputs(address = followAddress)
        assertEquals(2, page.outputs.size)
        assertEquals(20L, page.height)
        assertEquals(mock.hash(20), page.hash)
        assertEquals("20.2", page.nextCursor)
        // The server refuses the hex form and another network's address.
        val hex = failure { client.outputs(address = "0x" + "ab".repeat(32)) }
        assertEquals(
            RouteAnswerError.server(
                status = 400, code = "invalid-request",
                message = "unshielded/outputs: input/address: expected an unshielded address of this network",
            ),
            hex as? RouteAnswerError,
        )
        val preview = failure { client.outputs(address = followAddressPreview) }
        assertTrue("$preview", preview?.let { describeError(it) }?.contains("expected an unshielded address of this network") == true)
        assertEquals(listOf("outputs 200", "outputs 400", "outputs 400"), mock.requests)
        // Another address of the network has no row.
        val other = client.outputs(address = aboutAddress)
        assertEquals(emptyList<UnshieldedRow>(), other.outputs)
        client.changes(address = followAddress, since = 7)
        client.changes(address = followAddress, since = 7, cursor = "20.2", limit = 1)
        client.outputs(address = followAddress, cursor = "a b/c+d=")
        // What was sent, as written on the wire: the address as its text, a cursor with every other byte escaped.
        assertEquals(
            listOf(
                "GET /unshielded/outputs?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h",
                "GET /unshielded/outputs?address=0xabababababababababababababababababababababababababababababababab",
                "GET /unshielded/outputs?address=mn_addr_preview19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq8xczf2",
                "GET /unshielded/outputs?address=mn_addr_preprod1dwv2rta0a2skyhrvukaw2q9r2sq6yc4jhj63rf7afxpkrrv6g35q49ekgd",
                "GET /unshielded/changes?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h&since=7",
                "GET /unshielded/changes?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h&since=7&cursor=20.2&limit=1",
                "GET /unshielded/outputs?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h&cursor=a%20b%2Fc%2Bd%3D",
            ),
            mock.wire,
        )
        assertEquals("nothing but the module's two routes", emptyList<String>(), mock.others)
        // What the meter keeps, and so what a report and Details show: the route and its parameters' names, never the
        // address or a cursor.
        assertEquals(
            listOf(
                "GET unshielded/outputs?address=… 200",
                "GET unshielded/outputs?address=… 400",
                "GET unshielded/outputs?address=… 400",
                "GET unshielded/outputs?address=… 200",
                "GET unshielded/changes?address=…&since=7 200",
                "GET unshielded/changes?address=…&since=7&cursor=… 200",
                "GET unshielded/outputs?address=…&cursor=… 200",
            ),
            meter.requests.map { "${it.method} ${it.path} ${it.status}" },
        )
        for (request in meter.requests) {
            assertFalse(
                request.path,
                request.path.contains("mn_addr") || request.path.contains("0xab") || request.path.contains("20.2") || request.path.contains("a%20b"),
            )
        }
        // The names the wallet shows and subscribes with.
        assertEquals("mod-unshielded", unshieldedModule)
        assertEquals("unshielded.changes", unshieldedTopic)
        assertEquals(night, nightTokenType)
    }

    // The routes' shape.

    /** A row as the routes give one, as JSON: each field of `changes` as the text given, the fields of `without` left out. */
    private fun rowText(changes: Map<String, String> = emptyMap(), without: List<String> = emptyList()): String {
        val members = rowFields.filter { it.first !in without }.map { Pair(it.first, changes[it.first] ?: it.second) }.toMutableList()
        for ((name, text) in changes.toSortedMap()) {
            if (rowFields.none { it.first == name }) members.add(Pair(name, text))
        }
        return "{" + members.joinToString(",") { "\"${it.first}\":${it.second}" } + "}"
    }

    private fun row(changes: Map<String, String> = emptyMap(), without: List<String> = emptyList()): UnshieldedRow? =
        readUnshieldedRow(JSON.value(rowText(changes, without = without)))

    @Test
    fun testAnAnswerThatIsNotOfTheRoutesShapeIsRefused(): Unit = runBlocking {
        val ab = "ab".repeat(32)
        val whole = UnshieldedRow(
            intentHash = ab, outputNo = 1, tokenType = night, value = "400000", height = 3_672_993, txIndex = 0,
            blockTime = "2026-12-02T14:03:12Z", spentHeight = null, spentTxIndex = null,
        )
        assertEquals(whole, row())
        // Integers as numbers are taken as well as decimal strings; a value up to 2^128 − 1 is kept whole.
        val large = unwrap(
            row(mapOf("value" to "\"340282366920938463463374607431768211455\"", "height" to "7", "spentHeight" to "\"9\"", "spentTxIndex" to "\"2\"")),
        )
        assertEquals("340282366920938463463374607431768211455", large.value)
        assertEquals(7L, large.height)
        assertEquals(9L, large.spentHeight)
        assertEquals(2L, large.spentTxIndex)
        assertEquals(whole, row(mapOf("value" to "400000", "outputNo" to "\"1\"", "txIndex" to "\"0\"")))
        val timeless = unwrap(row(mapOf("blockTime" to "null")))
        assertNull(timeless.blockTime)
        // Hex that is not `0x` and 32 bytes of lower-case digits.
        assertNull(row(mapOf("intentHash" to "\"0x${ab.uppercase()}\"")))
        assertNull(row(mapOf("intentHash" to "\"$ab\"")))
        assertNull(row(mapOf("intentHash" to "\"0x${ab.dropLast(2)}\"")))
        assertNull(row(mapOf("tokenType" to "\"0x${night}00\"")))
        assertNull(row(mapOf("tokenType" to "7")))
        // A value that is not a non-negative integer of at most 2^128 − 1.
        assertNull(row(mapOf("value" to "\"-1\"")))
        assertNull(row(mapOf("value" to "\"1.5\"")))
        assertNull(row(mapOf("value" to "\"340282366920938463463374607431768211456\"")))
        assertNull(row(mapOf("value" to "-1")))
        assertNull(row(mapOf("value" to "1.5")))
        assertNull(row(mapOf("value" to "\"\"")))
        assertNull(row(mapOf("value" to "null")))
        // A height or an index that is not a non-negative integer.
        assertNull(row(mapOf("height" to "\"-1\"")))
        assertNull(row(mapOf("height" to "1.5")))
        assertNull(row(mapOf("outputNo" to "\"x\"")))
        assertNull(row(mapOf("txIndex" to "null")))
        assertNull(row(mapOf("blockTime" to "7")))
        // Spent at a height and an index, or at neither; never below the height that created it.
        assertNull(row(mapOf("spentHeight" to "\"3672999\"")))
        assertNull(row(mapOf("spentTxIndex" to "0")))
        assertNull(row(mapOf("spentHeight" to "\"5\"", "spentTxIndex" to "0")))
        assertNotNull("spent in the block that created it", row(mapOf("spentHeight" to "\"3672993\"", "spentTxIndex" to "0")))
        // A field left out, and a value that is no object.
        for (field in listOf("intentHash", "outputNo", "tokenType", "value", "height", "txIndex")) {
            assertNull(field, row(without = listOf(field)))
        }
        assertNull(readUnshieldedRow(JSON.value("[]")))
        assertNull(readUnshieldedRow(JSON.value("\"row\"")))

        // Through the client: one row of another shape, or an answer that is not `{ height, hash, outputs, nextCursor }`,
        // refuses the whole answer, and the read keeps nothing of it.
        val t = alone(20)
        val hash = "\"0x${t.mock.hash(20)}\""
        fun answer(outputs: String, height: String = "\"20\"", given: String? = null, cursor: String? = "null"): String =
            "{\"height\":$height,\"hash\":${given ?: hash},\"outputs\":$outputs" + (cursor?.let { ",\"nextCursor\":$it" } ?: "") + "}"
        t.mock.body = answer("[${rowText()}]")
        val taken = t.client.outputs(address = followAddress)
        assertEquals(listOf(whole), taken.outputs)
        assertNull(taken.nextCursor)
        val unreadable: List<Pair<String, String>> = listOf(
            Pair(answer("[${rowText()},${rowText(mapOf("value" to "\"-1\""))}]"), "a row is not of the route's shape"),
            Pair(answer("[${rowText(mapOf("spentHeight" to "\"5\"", "spentTxIndex" to "0"))}]"), "a row is not of the route's shape"),
            Pair(answer("[7]"), "a row is not of the route's shape"),
            Pair(answer("{}"), "the answer is not { height, hash, outputs, nextCursor }"),
            Pair(answer("[]", cursor = null), "the answer is not { height, hash, outputs, nextCursor }"),
            Pair(answer("[]", cursor = "7"), "the answer is not { height, hash, outputs, nextCursor }"),
            Pair(answer("[]", height = "\"x\""), "the answer is not { height, hash, outputs, nextCursor }"),
            Pair(answer("[]", given = "\"${t.mock.hash(20)}\""), "the answer is not { height, hash, outputs, nextCursor }"),
            Pair("[]", "the answer is not { height, hash, outputs, nextCursor }"),
            Pair("not JSON", "the answer is not { height, hash, outputs, nextCursor }"),
        )
        for ((body, why) in unreadable) {
            t.mock.body = body
            val refused = failure { t.client.outputs(address = followAddress) }
            assertEquals(body, RouteAnswerError.server(status = 200, code = "unreadable", message = "unshielded/outputs: $why"), refused as? RouteAnswerError)
            val read = failure { readUnshielded(t.client, t.wallet) }
            assertTrue(body, read is RouteAnswerError)
        }
        assertNull(t.wallet.state.height)
        assertEquals(emptyList<UnshieldedOutput>(), t.wallet.state.outputs)
        assertNull(t.storage.read(aloneKey))
    }

    @Test
    fun testARowAndAChangeThatCarryRegisteredForDustGenerationAreTaken() {
        // Kept as given (spec 00105, Decisions 10 and 11): true, false, and null or no field (a server that does not run
        // `core-dust-generations`); any other value refuses the row, as one of another shape.
        val read = unwrap(row())
        assertNull(read.registeredForDustGeneration)
        for ((registered, kept) in listOf(Pair("true", true), Pair("false", false), Pair("null", null))) {
            assertEquals(registered, read.copy(registeredForDustGeneration = kept), row(mapOf("registeredForDustGeneration" to registered)))
        }
        for (other in listOf("\"true\"", "1", "0", "{}", "[]")) {
            assertNull(other, row(mapOf("registeredForDustGeneration" to other)))
        }
        val ab = "ab".repeat(32)
        fun change(registered: String?): String =
            """{"intentHash":"0x$ab","outputNo":1,"tokenType":"0x$night","value":"400000","txIndex":0""" +
                (registered?.let { ",\"registeredForDustGeneration\":$it" } ?: "") + "}"
        val taken = UnshieldedChange(intentHash = ab, outputNo = 1, tokenType = night, value = "400000", txIndex = 0, blockTime = null)
        val changes = readUnshieldedChanges(JSON.value("""{"address":"$followAddress","spent":[],"created":[${change(null)}]}"""))
        assertEquals(UnshieldedChanges(address = followAddress, incompleteResponse = false, spent = emptyList(), created = listOf(taken)), changes)
        for ((registered, kept) in listOf(Pair("true", true), Pair("false", false), Pair("null", null))) {
            val both = readUnshieldedChanges(
                JSON.value("""{"address":"$followAddress","spent":[${change(registered)}],"created":[${change(registered)}]}"""),
            )
            val flagged = taken.copy(registeredForDustGeneration = kept)
            assertEquals(
                registered,
                UnshieldedChanges(address = followAddress, incompleteResponse = false, spent = listOf(flagged), created = listOf(flagged)),
                both,
            )
        }
        for (other in listOf("\"false\"", "1")) {
            assertNull(other, readUnshieldedChanges(JSON.value("""{"address":"$followAddress","spent":[],"created":[${change(other)}]}""")))
        }
    }

    // A frame of the topic.

    @Test
    fun testAFrameIsReadWithItsOwnHeightAndHashAndAMessageOfAnotherShapeBreaksTheFrame() {
        val wallet = anyWallet()
        val mock = StandInUnshielded(address = followAddress, height = 7)
        val a = mock.create(3, 0, "100")
        val frame = unwrap(frameOf(mock.block(created = listOf(Pair("40", night)), spent = listOf(a)), wallet))
        assertEquals("height", frame.type)
        assertEquals(8L, frame.height)
        assertEquals(mock.hash(8), frame.hash)
        assertEquals(0, frame.messages.size)
        assertEquals(
            listOf(
                UnshieldedChanges(
                    address = followAddress, incompleteResponse = false,
                    spent = listOf(
                        UnshieldedChange(
                            intentHash = a.intentHash, outputNo = a.outputNo, tokenType = night, value = "100", txIndex = 0, blockTime = null,
                            registeredForDustGeneration = false,
                        ),
                    ),
                    created = listOf(
                        UnshieldedChange(
                            intentHash = mock.rows[1].intentHash, outputNo = mock.rows[1].outputNo, tokenType = night, value = "40", txIndex = 0,
                            blockTime = null, registeredForDustGeneration = false,
                        ),
                    ),
                ),
            ),
            frame.unshielded,
        )
        assertEquals(mock.rows[1].key, frame.unshielded.firstOrNull()?.created?.firstOrNull()?.key)
        // A height with no change of the address: a frame with no message.
        val quiet = unwrap(frameOf(mock.block(), wallet))
        assertEquals("height", quiet.type)
        assertEquals(9L, quiet.height)
        assertEquals(mock.hash(9), quiet.hash)
        assertEquals(0, quiet.messages.size)
        assertEquals(emptyList<UnshieldedChanges>(), quiet.unshielded)
        // The acknowledgement names the topics the connection holds; a refusal carries its code and message.
        val subscribed = unwrap(frameOf("""{"type":"subscribed","topics":["shielded.generations","unshielded.changes"],"height":"9"}""", wallet))
        assertEquals("subscribed", subscribed.type)
        assertEquals(listOf("shielded.generations", "unshielded.changes"), subscribed.topics)
        assertEquals(9L, subscribed.height)
        val refusal = unwrap(frameOf("""{"type":"error","error":{"code":"not-found","message":"no topic is named unshielded.changes"}}""", wallet))
        assertEquals("error", refusal.type)
        assertEquals("not-found", refusal.error?.code)
        assertEquals("no topic is named unshielded.changes", refusal.error?.message)
        assertNull(refusal.height)
        fun message(value: String): String =
            """{"type":"height","height":"10","hash":"0x${mock.hash(10)}","messages":[{"topic":"unshielded.changes","value":$value}]}"""
        // A block with more changes of the address than a message carries: `incompleteResponse` and no rows.
        val incomplete = unwrap(frameOf(message("""{"address":"$followAddress","incompleteResponse":true,"spent":[],"created":[]}"""), wallet))
        assertEquals(
            listOf(UnshieldedChanges(address = followAddress, incompleteResponse = true, spent = emptyList(), created = emptyList())),
            incomplete.unshielded,
        )
        // The field is in no other message.
        assertEquals(
            UnshieldedChanges(address = followAddress, incompleteResponse = false, spent = emptyList(), created = emptyList()),
            readUnshieldedChanges(JSON.value("""{"address":"$followAddress","spent":[],"created":[]}""")),
        )
        // Mainnet's address has no network in its prefix.
        assertEquals(
            "mn_addr19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpqunjqeq",
            readUnshieldedChanges(JSON.value("""{"address":"$followAddressMainnet","spent":[],"created":[]}"""))?.address,
        )
        val entry = StandInUnshielded.entry(a)
        val tooLarge = entry.replace("\"value\":\"100\"", "\"value\":\"340282366920938463463374607431768211456\"")
        assertNotEquals(entry, tooLarge)
        val broken = listOf(
            """{"address":"$followAddress","incompleteResponse":"no","spent":[],"created":[]}""",
            // An address that is not the text of an unshielded address: hex, another kind of address, upper case.
            """{"address":"0x${"ab".repeat(32)}","spent":[],"created":[]}""",
            """{"address":"${followAddress.replace("mn_addr_", "mn_dust_")}","spent":[],"created":[]}""",
            """{"address":"${followAddress.uppercase()}","spent":[],"created":[]}""",
            """{"spent":[],"created":[]}""",
            // A row that is not a change, a list left out or of another kind, a value above 2^128 − 1.
            """{"address":"$followAddress","spent":[{"intentHash":"0x12"}],"created":[]}""",
            """{"address":"$followAddress","spent":[]}""",
            """{"address":"$followAddress","spent":[],"created":{}}""",
            """{"address":"$followAddress","spent":[],"created":[$tooLarge]}""",
            "[]",
        )
        for (value in broken) {
            assertNull(value, frameOf(message(value), wallet))
            assertNull(value, readUnshieldedChanges(JSON.value(value)))
        }
        // One message of another shape breaks the frame, whatever its other messages hold.
        val good = """{"topic":"unshielded.changes","value":{"address":"$followAddress","spent":[],"created":[$entry]}}"""
        val bad = """{"topic":"unshielded.changes","value":{"address":"$followAddress","spent":[{"intentHash":"0x12"}],"created":[]}}"""
        assertNotNull(frameOf("""{"type":"height","height":"10","messages":[$good]}""", wallet))
        assertNull(frameOf("""{"type":"height","height":"10","messages":[$good,$bad]}""", wallet))
        assertNull(frameOf("""{"type":"height","height":"10","messages":[{"topic":"unshielded.changes"}]}""", wallet))
    }

    @Test
    fun testAFrameOfTheNextHeightAppliesWithNoRequest(): Unit = runBlocking {
        val t = alone(7)
        val mock = t.mock
        val wallet = t.wallet
        val reader = anyWallet()
        val a = mock.create(3, 0, "100")
        val b = mock.create(5, 1, "40")
        // Nothing read yet: a frame cannot be placed.
        var outcome = wallet.applyFrame(height = 8, hash = null, message = null)
        assertEquals(UnshieldedFrameOutcome.outOfStep, outcome.outcome)
        assertEquals(0L, outcome.changed)
        readUnshielded(t.client, wallet)
        val requests = mock.requests.size
        fun apply(raw: String) = run {
            val frame = unwrap(frameOf(raw, reader))
            wallet.applyFrame(height = unwrap(frame.height), hash = frame.hash, message = frame.unshielded.firstOrNull())
        }
        // Block 8 spends one output and creates two.
        val spending = mock.block(created = listOf(Pair("60", night), Pair("3", otherToken)), spent = listOf(a))
        outcome = apply(spending)
        assertEquals(UnshieldedFrameOutcome.applied, outcome.outcome)
        assertEquals(3L, outcome.changed)
        assertEquals(8L, wallet.state.height)
        assertEquals(mock.hash(8), wallet.state.hash)
        assertEquals(a.intentHash, wallet.state.outputs[0].row.intentHash)
        assertEquals(8L, wallet.state.outputs[0].row.spentHeight)
        assertEquals(0L, wallet.state.outputs[0].row.spentTxIndex)
        assertEquals("the block time a route gave stays", "2026-12-01T00:00:18.000Z", wallet.state.outputs[0].row.blockTime)
        // A row a frame brought: the frame's height, no block time.
        assertEquals(
            UnshieldedOutput(
                row = UnshieldedRow(
                    intentHash = mock.rows[2].intentHash, outputNo = mock.rows[2].outputNo, tokenType = night, value = "60", height = 8, txIndex = 0,
                    blockTime = null, spentHeight = null, spentTxIndex = null, registeredForDustGeneration = false,
                ),
            ),
            wallet.state.outputs[2],
        )
        assertEquals(listOf("$night=100", "$otherToken=3"), sums(wallet))
        // The same frame again changes nothing; a height with no message moves the height alone.
        outcome = apply(spending)
        assertEquals(UnshieldedFrameOutcome.alreadyHeld, outcome.outcome)
        assertEquals(0L, outcome.changed)
        outcome = apply(mock.block())
        assertEquals(UnshieldedFrameOutcome.applied, outcome.outcome)
        assertEquals(0L, outcome.changed)
        assertEquals(9L, wallet.state.height)
        assertEquals(mock.hash(9), wallet.state.hash)
        // An output created and spent in one block is added, then marked.
        val made = mock.create(10, 0, "11")
        mock.spend(made, 10, 1)
        mock.height = 10
        outcome = apply(mock.frame(10, spent = listOf(StandInUnshielded.entry(made, txIndex = 1)), created = listOf(StandInUnshielded.entry(made))))
        assertEquals(UnshieldedFrameOutcome.applied, outcome.outcome)
        assertEquals(2L, outcome.changed)
        assertEquals("11", wallet.state.outputs.lastOrNull()?.row?.value)
        assertEquals(10L, wallet.state.outputs.lastOrNull()?.row?.height)
        assertEquals(10L, wallet.state.outputs.lastOrNull()?.row?.spentHeight)
        assertEquals(1L, wallet.state.outputs.lastOrNull()?.row?.spentTxIndex)
        assertEquals(listOf("$night=100", "$otherToken=3"), sums(wallet))
        // None of these sent a request.
        assertEquals(requests, mock.requests.size)
        // The rows the frames made are the rows the routes give.
        val fresh = UnshieldedWallet(address = followAddress, stateFile = WalletStateFile(storage = MemoryStorage(), key = aloneKey))
        readUnshielded(t.client, fresh)
        fun timeless(outputs: List<UnshieldedOutput>): List<UnshieldedRow> = outputs.map { it.row.copy(blockTime = null) }
        assertEquals(timeless(fresh.state.outputs), timeless(wallet.state.outputs))
        assertEquals(fresh.state.height, wallet.state.height)
        assertEquals(fresh.state.hash, wallet.state.hash)
        assertNull(mock.now(b)?.spentHeight)
    }

    @Test
    fun testAFrameThatMissesAHeightIsIncompleteOrSpendsAnOutputNotHeldAppliesNothing(): Unit = runBlocking {
        val t = alone(7)
        val mock = t.mock
        val wallet = t.wallet
        val reader = anyWallet()
        val a = mock.create(3, 0, "100")
        readUnshielded(t.client, wallet)
        fun apply(raw: String) = run {
            val frame = unwrap(frameOf(raw, reader))
            wallet.applyFrame(height = unwrap(frame.height), hash = frame.hash, message = frame.unshielded.firstOrNull())
        }
        // Height 8 never arrived: the frame of 9 is not the next height.
        mock.block(created = listOf(Pair("5", night)))
        var outcome = apply(mock.block(spent = listOf(a)))
        assertEquals(UnshieldedFrameOutcome.gap, outcome.outcome)
        assertEquals(0L, outcome.changed)
        assertEquals(7L, wallet.state.height)
        assertEquals(listOf("$night=100"), sums(wallet))
        var read = readUnshielded(t.client, wallet)
        assertEquals(UnshieldedRead(kind = "changes", pages = 1, rows = 2, changed = 2, height = 9), read)
        assertEquals("changes since=7 200", mock.requests.lastOrNull())
        assertEquals(listOf("$night=5"), sums(wallet))
        // A block with more changes of the address than a message carries: the message says so and has no rows.
        outcome = apply(mock.block(created = listOf(Pair("1", night), Pair("2", night), Pair("3", night)), incomplete = true))
        assertEquals(UnshieldedFrameOutcome.incomplete, outcome.outcome)
        assertEquals(0L, outcome.changed)
        assertEquals(9L, wallet.state.height)
        read = readUnshielded(t.client, wallet)
        assertEquals(UnshieldedRead(kind = "changes", pages = 2, rows = 3, changed = 3, height = 10), read)
        assertEquals(listOf("$night=11"), sums(wallet))
        // A spend of an output the wallet has no row of: its rows are behind.
        val unknown = ChainRow(
            intentHash = "ee".repeat(32), outputNo = 0, tokenType = night, value = "9", height = 2, txIndex = 0, spentHeight = null,
            spentTxIndex = null,
        )
        val before = wallet.state
        outcome = apply(mock.block(spent = listOf(unknown)))
        assertEquals(UnshieldedFrameOutcome.gap, outcome.outcome)
        assertEquals(0L, outcome.changed)
        assertEquals(before, wallet.state)
        // A spend that names an output the wallet holds with another value: nothing of the frame applies, its created row
        // neither.
        val held = unwrap(mock.rows.lastOrNull())
        val other = ChainRow(
            intentHash = held.intentHash, outputNo = held.outputNo, tokenType = night, value = "4", height = held.height, txIndex = 0,
            spentHeight = null, spentTxIndex = null,
        )
        outcome = apply(mock.frame(11, spent = listOf(StandInUnshielded.entry(other)), created = listOf(StandInUnshielded.entry(unknown))))
        assertEquals(UnshieldedFrameOutcome.gap, outcome.outcome)
        assertEquals(before, wallet.state)
        // A frame of a height the wallet is at or past is already held.
        outcome = apply(mock.frame(10, created = listOf(StandInUnshielded.entry(unknown))))
        assertEquals(UnshieldedFrameOutcome.alreadyHeld, outcome.outcome)
        assertEquals(before, wallet.state)
    }

    // The wallet.

    /**
     * A wallet against the stand-in `mod-shielded` at height 7 (the fixture chain's files, its masks and calls answered
     * as zeros) and a stand-in `mod-unshielded` at height 7 for the wallet's address.
     */
    private class Stand(
        val module: StandInShielded,
        val shielded: ShieldedWithTables,
        val mock: StandInUnshielded,
        val wallet: Wallet,
        val storage: Storage,
        val options: WalletOptions,
    ) {
        val half: UnshieldedWallet get() = unwrap(wallet.unshielded)

        fun view(): UnshieldedView = unwrap(wallet.view().unshielded)

        /** The wallet another session opens over the same store, on `network` when given. */
        fun reopened(network: String? = null): Wallet = Wallet.withKeys(
            server = "http://stand-in", keys = wallet.keys, options = if (network != null) options.copy(network = network) else options,
            storage = storage, transport = mock, scanner = CoreScanner(threads = 2),
        )
    }

    /**
     * The wallet of `secret` (the BIP-39 test phrase of `FollowTests` by default, whose scan finds nothing on the
     * stand-in) with no Dust half unless `dust` is set, opened to read unshielded tokens unless `unshielded` is false,
     * holding the shielded module's files as a sync at height 7 leaves them unless `held` is false.
     */
    private fun setup(
        storage: Storage = MemoryStorage(),
        unshielded: Boolean = true,
        secret: String = followPhrase,
        held: Boolean = true,
        dust: Boolean = false,
    ): Stand {
        val module = StandInShielded(height = 7)
        val shielded = ShieldedWithTables(module)
        val keys = keysFromSecret(secret)
        val mock = StandInUnshielded(address = keys.addresses(network = "preprod").unshielded ?: "", height = 7, inner = shielded)
        val options = WalletOptions(
            dust = dust, unshielded = unshielded, sync = SyncOptions(expectedGenesis = StandInShielded.genesis, heightAheadSeconds = 0.02),
        )
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keys, options = options, storage = storage, transport = mock, scanner = CoreScanner(threads = 2),
        )
        if (held) {
            val w = wallet.shielded
            w.commitments = module.file("commitments", at = 7)
            w.nullifiers = module.file("nullifiers", at = 7)
            w.state = w.state.copy(
                genesis = StandInShielded.genesis, manifest = module.manifest(at = 7), scanned = w.commitmentsHeld, filesHeight = 7,
            )
            wallet.filesAt = FilesAt(7, null)
            wallet.see(7)
        }
        return Stand(module = module, shielded = shielded, mock = mock, wallet = wallet, storage = storage, options = options)
    }

    /** The seconds a follower's clock gives, moved by the test. */
    private class Clock {
        var now = 1000.0
    }

    /** A follower and the clock it runs on (the Swift's tuple). */
    private data class FollowerAndClock(val follow: Follow, val clock: Clock)

    /** A follower of `wallet` on a clock the test moves; its socket is opened by hand (`open`). */
    private fun follower(wallet: Wallet, tailReadSeconds: Double = 10.0): FollowerAndClock {
        val follow = wallet.follow()
        val clock = Clock()
        follow.clock = { clock.now }
        follow.tailReadSeconds = tailReadSeconds
        return FollowerAndClock(follow, clock)
    }

    /** What the server answers the subscription to the unshielded topic with. */
    private enum class TopicAnswer {
        subscribed,
        refused,
        none,
    }

    /**
     * Opens a follower's socket by hand and delivers what the server answers the wallet's subscriptions with: the
     * acknowledgement of the `files` topics (when there are any), then that of the unshielded topic, which names every
     * topic the connection holds, or its refusal. Returns the subscriptions the wallet sent.
     */
    private fun open(follow: Follow, files: List<String> = listOf("shielded.generations"), unshielded: TopicAnswer, at: Long): List<String> {
        follow.connecting()
        val sent = follow.opened()
        val named = files.joinToString(",") { "\"$it\"" }
        if (files.isNotEmpty()) follow.received("""{"type":"subscribed","topics":[$named],"height":"$at"}""")
        when (unshielded) {
            TopicAnswer.subscribed -> {
                val held = if (files.isEmpty()) "" else "$named,"
                follow.received("""{"type":"subscribed","topics":[$held"unshielded.changes"],"height":"$at"}""")
            }
            TopicAnswer.refused -> follow.received("""{"type":"error","error":{"code":"not-found","message":"no topic is named unshielded.changes"}}""")
            TopicAnswer.none -> {}
        }
        return sent
    }

    /**
     * One turn of the follower's owner: the clock's tick, and the follower's work when it asks for it. Returns whether
     * it asked.
     */
    private suspend fun step(follow: Follow): Boolean {
        var asked = false
        follow.tick { asked = true }
        if (asked) follow.work()
        return asked
    }

    /** A follower of the stand's wallet with both subscriptions acknowledged and the routes read once: in step. */
    private suspend fun following(stand: Stand): FollowerAndClock {
        val made = follower(stand.wallet)
        open(made.follow, unshielded = TopicAnswer.subscribed, at = stand.mock.height)
        val asked = step(made.follow)
        assertTrue("the read of the routes that follows the acknowledgement", asked)
        assertTrue(made.follow.unshieldedInStep)
        return made
    }

    /** The outcome of the last message of each of the last `count` frames in the socket's log. */
    private fun outcomes(follow: Follow, last: Int = 1): List<SocketOutcome?> =
        follow.socketView.log.takeLast(last).map { it.messages.lastOrNull()?.outcome }

    /** A message of `shielded.generations` at `height` that brings no entry. */
    private fun shieldedMessage(height: Long): String =
        """{"topic":"shielded.generations","value":{"height":$height,"entries":{"commitments":"","nullifiers":""}}}"""

    private suspend fun until(what: String, seconds: Double = 8.0, condition: suspend () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (System.nanoTime() < end) {
            if (condition()) return
            delay(10)
        }
        fail("waited for: $what")
    }

    /**
     * The follower's owner, as the app's model is (`TopicTests.TopicOwner`, with the owner's syncs): every call to the
     * follower runs on the test's one thread, the follower's work too, so a frame that arrives while the work waits for
     * an answer is taken on the same thread, between the work's steps. `run` follows through stand-in sockets; a test
     * that opens the socket by hand delivers the frames itself (`received`).
     */
    private class Owner(val follow: Follow, private val scope: CoroutineScope) {
        val sockets = ArrayList<FollowTests.StandInSocket>()
        private var busy = false

        suspend fun run(tailReadSeconds: Double) {
            follow.run(
                open = {
                    val socket = FollowTests.StandInSocket()
                    sockets.add(socket)
                    socket
                },
                reconnectSeconds = 0.015, tailReadSeconds = tailReadSeconds, due = { scope.launch { work() } }, changed = {},
            )
        }

        /** The follower's work, one at a time with the owner's syncs. */
        suspend fun work() {
            while (busy) delay(5)
            busy = true
            follow.work()
            busy = false
        }

        /** One turn of the owner: the clock's tick, and the follower's work when it asks for it. */
        suspend fun step(): Boolean {
            var asked = false
            follow.tick { asked = true }
            if (asked) work()
            return asked
        }

        /** A sync in the owner's line of requests, the follower told before it and after it. */
        suspend fun sync(): SyncReport {
            while (busy) delay(5)
            busy = true
            try {
                follow.syncStarted()
                try {
                    return follow.wallet.sync()
                } finally {
                    follow.synced()
                }
            } finally {
                busy = false
            }
        }

        fun received(raw: String) {
            follow.received(raw)
        }

        /**
         * The socket closes and another opens, whose subscriptions the server acknowledges at `height`, the second naming
         * every topic the connection holds.
         */
        fun reconnect(at: Long) {
            follow.closed()
            follow.connecting()
            follow.opened()
            follow.received("""{"type":"subscribed","topics":["shielded.generations"],"height":"$at"}""")
            follow.received("""{"type":"subscribed","topics":["shielded.generations","unshielded.changes"],"height":"$at"}""")
        }

        fun socket(i: Int): FollowTests.StandInSocket? = sockets.getOrNull(i)
        fun sent(i: Int): List<String> = sockets[i].sent
        val view: SocketView get() = follow.socketView
        val unshieldedInStep: Boolean get() = follow.unshieldedInStep
        val unshieldedDueAt: Double? get() = follow.unshieldedDueAt

        /** The outcomes of the messages of each of the last `count` frames. */
        fun outcomes(last: Int): List<List<SocketOutcome>> = follow.socketView.log.takeLast(last).map { line -> line.messages.map { it.outcome } }

        fun stop() = follow.stop()
    }

    @Test
    fun testAWalletHasTheAddressOfItsUnshieldedKeyAndNoneFromAZswapSeedOrWithTheOptionOff(): Unit = runBlocking {
        val stand = setup()
        val half = unwrap(stand.wallet.unshielded)
        // As text: Bech32m under the network's prefix, in lower case; what the wallet shows as its address, gives the
        // server in a request and in the topic's filter, and keeps its rows under.
        assertEquals("mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h", half.address)
        assertEquals(half.address, stand.wallet.view().addresses.unshielded)
        assertEquals(half.address.lowercase(), half.address)
        assertEquals(half.address, half.state.address)
        // Before any read: an address, no row, and whether the server serves the module not known.
        val view = stand.view()
        assertEquals(half.address, view.address)
        assertNull(view.served)
        assertNull(view.problem)
        assertNull(view.height)
        assertEquals(0, view.outputs.size)
        assertEquals(emptyList<String>(), sums(view))
        assertEquals(UnshieldedTopicState.none, view.topic)
        assertFalse(view.inStep)
        assertNull(view.lastRead)
        assertEquals("opening asks nothing", emptyList<String>(), stand.mock.requests)
        // The same words on Mainnet: the same key, written with Mainnet's prefix.
        val mainnet = stand.options.copy(network = "mainnet")
        val main = Wallet.withKeys(server = "http://stand-in", keys = stand.wallet.keys, options = mainnet, storage = MemoryStorage(), transport = stand.mock)
        assertEquals("mn_addr19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpqunjqeq", main.unshielded?.address)
        // Another phrase, another address.
        val about = Wallet.withKeys(
            server = "http://stand-in", keys = keysFromSecret(aboutPhrase), options = stand.options, storage = MemoryStorage(), transport = stand.mock,
        )
        assertEquals("mn_addr_preprod1dwv2rta0a2skyhrvukaw2q9r2sq6yc4jhj63rf7afxpkrrv6g35q49ekgd", about.unshielded?.address)

        // A wallet opened from a Zswap seed (64 hex digits) has no unshielded key: nothing is read, though it was opened
        // to.
        val seeded = setup(secret = Bytes.hex(drawnBytes(5, 32)), held = false)
        assertTrue(seeded.options.unshielded)
        assertNull(seeded.wallet.unshielded)
        assertNull(seeded.wallet.view().addresses.unshielded)
        assertNull(seeded.wallet.view().unshielded)
        assertEquals(JSONValue.`null`, seeded.wallet.view().json["unshielded"])
        val nothing = seeded.wallet.readUnshielded()
        assertNull(nothing)
        val seededReport = seeded.wallet.sync()
        assertNull(seededReport.error)
        assertNull(seededReport.unshielded)
        assertNull(seededReport.json["unshielded"])
        assertEquals(emptyList<String>(), seeded.mock.requests)
        assertEquals(listOf(shieldedSubscription), seeded.wallet.follow().opened())

        // Reading unshielded tokens is off unless the wallet is opened to it: no part, no request, one subscription.
        assertFalse(WalletOptions().unshielded)
        val off = setup(unshielded = false)
        assertNull(off.wallet.unshielded)
        assertEquals("the address is the key's, read or not", followAddress, off.wallet.view().addresses.unshielded)
        assertNull(off.wallet.view().unshielded)
        assertEquals(JSONValue.`null`, off.wallet.view().json["unshielded"])
        off.mock.create(3, 0, "100")
        val report = off.wallet.sync()
        assertNull(report.error)
        assertNull(report.unshielded)
        off.wallet.update(readFiles = true)
        assertNull(off.wallet.lastUpdate?.unshielded)
        assertEquals("no request to the unshielded routes", emptyList<String>(), off.mock.requests)
        assertFalse(off.mock.others.any { it.contains("unshielded") })
        assertFalse((report.requests + (off.wallet.lastUpdate?.requests ?: emptyList())).any { it.path.contains("unshielded") })
        assertFalse(report.phases.any { it.phase == "unshielded" })
        val follow = off.wallet.follow()
        follow.connecting()
        assertEquals(listOf("""{"type":"subscribe","topics":["shielded.generations"]}"""), follow.opened())
        follow.received("""{"type":"subscribed","topics":["shielded.generations"],"height":"7"}""")
        // A frame of a topic the wallet did not subscribe to is of no topic of this wallet.
        follow.received(off.mock.block(created = listOf(Pair("5", night)), before = listOf(shieldedMessage(8))))
        assertEquals(
            listOf(SocketOutcome.applied, SocketOutcome.notATopicOfThisWallet),
            follow.socketView.log.lastOrNull()?.messages?.map { it.outcome },
        )
        assertEquals(UnshieldedTopicState.none, follow.socketView.unshieldedTopic)
        assertNull(follow.socketView.unshieldedHeight)
        assertNull(follow.unshieldedDueAt)
        val asked = step(follow)
        assertFalse(asked)
        assertEquals(emptyList<String>(), off.mock.requests)
    }

    @Test
    fun testAWalletReadsItsRowsAtASyncAfterItsHalvesAndShowsABalanceForEachTokenType(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        mock.create(3, 0, "1000000")
        val b = mock.create(5, 1, "400000")
        mock.create(6, 0, "77", otherToken)
        mock.spend(b, 6, 2)
        val report = wallet.sync()
        assertNull(report.error)
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "outputs", pages = 3, rows = 3, changed = 3, height = 7)), report.unshielded)
        assertNotNull("the shielded half's private read passed", report.shielded)
        assertEquals(true, wallet.served.shielded)
        // The requests are counted with the sync's others, after the two halves', and name neither the address nor a
        // cursor.
        val own = report.requests.filter { it.path.startsWith("unshielded/") }
        assertEquals(
            listOf("unshielded/outputs?address=…", "unshielded/outputs?address=…&cursor=…", "unshielded/changes?address=…&since=7"),
            own.map { it.path },
        )
        assertEquals(listOf("unshielded", "unshielded", "unshielded"), own.map { it.phase })
        assertEquals(listOf(200, 200, 200), own.map { it.status })
        assertEquals("after the shielded half's requests", own, report.requests.takeLast(3))
        assertEquals("unshielded", report.phases.lastOrNull()?.phase)
        assertEquals(3, report.phases.lastOrNull()?.requests)
        assertEquals("every output, then the changes since: 3 rows in 3 pages, at height 7", report.phases.lastOrNull()?.note)
        for (request in report.requests) {
            assertFalse(request.path, request.path.contains("mn_addr") || request.path.contains("7.2"))
        }
        assertEquals(
            listOf(
                "GET /unshielded/outputs?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h&limit=1000",
                "GET /unshielded/outputs?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h&cursor=7.2&limit=1000",
                "GET /unshielded/changes?address=mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h&since=7&limit=1000",
            ),
            mock.wire,
        )
        // The view: a balance for each token type, each output with whether it is spent.
        val view = stand.view()
        assertEquals(true, view.served)
        assertNull(view.problem)
        assertEquals(7L, view.height)
        assertEquals(listOf("$night=1000000/1000000", "$otherToken=77/77"), sums(view))
        assertEquals(listOf("1000000", "400000", "77"), view.outputs.map { it.value })
        assertEquals(listOf(false, true, false), view.outputs.map { it.spent })
        assertEquals(listOf(night, night, otherToken), view.outputs.map { it.type })
        assertEquals(6L, view.outputs[1].spentHeight)
        assertEquals(2L, view.outputs[1].spentTransaction)
        assertEquals(report.unshielded?.read, view.lastRead?.read)
        assertEquals(3L * 120, wallet.view().held.firstOrNull { it.what == "unshielded: output rows" }?.bytes)
        // As JSON, as the web wallet's view writes it, the address as its text.
        val json = unwrap(wallet.view().json["unshielded"])
        assertEquals(listOf("address", "served", "problem", "height", "outputs", "balances", "topic", "inStep", "lastRead"), json.keys)
        assertEquals(JSONValue.string("mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"), json["address"])
        assertEquals(JSONValue.bool(true), json["served"])
        assertEquals(JSONValue.`null`, json["problem"])
        assertEquals(7L, json["height"]?.int)
        assertEquals(
            JSON.value("""[{"type":"$night","value":"1000000","spendable":"1000000"},{"type":"$otherToken","value":"77","spendable":"77"}]"""),
            json["balances"],
        )
        assertEquals(3, json["outputs"]?.array?.size)
        assertEquals(listOf("intentHash", "outputNo", "type", "value", "height", "txIndex", "blockTime", "spent"), json["outputs"]?.get(0)?.keys)
        assertEquals(
            JSON.value(
                """{"intentHash":"${b.intentHash}","outputNo":${b.outputNo},"type":"$night","value":"400000","height":5,"txIndex":1,""" +
                    """"blockTime":"2026-12-01T00:00:30.000Z","spent":true,"spentHeight":6,"spentTransaction":2}""",
            ),
            json["outputs"]?.get(1),
        )
        assertEquals(JSONValue.string("none"), json["topic"])
        assertEquals(JSONValue.bool(false), json["inStep"])
        assertEquals(listOf("kind", "pages", "rows", "changed", "height", "at"), json["lastRead"]?.keys)
        assertEquals(JSONValue.string("outputs"), json["lastRead"]?.get("kind"))
        assertEquals(7L, json["lastRead"]?.get("height")?.int)
        assertEquals(JSON.value("""{"shielded":true,"dust":null}"""), wallet.view().json["served"])
        assertEquals(JSON.value("""{"served":true,"read":{"kind":"outputs","pages":3,"rows":3,"changed":3,"height":7}}"""), report.json["unshielded"])
        assertEquals(listOf("shielded", "unshielded", "log"), report.json.keys?.filter { it in listOf("shielded", "dust", "unshielded", "log") })

        // The next sync reads the changes alone.
        mock.block(created = listOf(Pair("9", night)))
        val next = wallet.sync()
        assertNull(next.error)
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "changes", pages = 1, rows = 1, changed = 1, height = 8)), next.unshielded)
        assertEquals(listOf("unshielded/changes?address=…&since=7"), next.requests.filter { it.path.startsWith("unshielded/") }.map { it.path })
        assertEquals("$night=1000009/1000009", sums(stand.view()).firstOrNull())
        assertEquals("the height the routes answered at", 8L, wallet.heightSeen)
        // An update reads them too while no topic keeps them current; its report carries the read.
        mock.block(spent = listOf(mock.rows[0]))
        wallet.update(readFiles = true)
        val update = unwrap(wallet.lastUpdate)
        assertNull(update.error)
        assertEquals("update", update.kind)
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "changes", pages = 1, rows = 1, changed = 1, height = 9)), update.unshielded)
        // In the order the types first appear among the unspent rows: the first NIGHT output is spent now.
        assertEquals(listOf("$otherToken=77/77", "$night=9/9"), sums(stand.view()))
        // The reports saved with the wallet carry the read: the next session shows it.
        val reopened = stand.reopened()
        assertEquals(next.unshielded, reopened.lastIncrementalSync?.unshielded)
    }

    /**
     * The web wallet's `test/follow.test.ts`: a wallet with both halves subscribes to the two `generations` topics in one
     * message, then to the unshielded topic with its address in a message of its own. The acknowledgement of the second
     * names all three topics and is not the socket connected again.
     */
    @Test
    fun testAFollowerSubscribesToTheGenerationsTopicsThenToTheUnshieldedTopicWithItsAddress(): Unit = runBlocking {
        val options = WalletOptions(unshielded = true)
        val mock = StandInUnshielded(address = followAddress, height = 100)
        mock.create(50, 0, "9")
        val wallet = Wallet.open(server = followServer, secret = followPhrase, options = options, storage = MemoryStorage(), transport = mock)
        assertNotNull(wallet.dust)
        assertNotNull(wallet.unshielded)
        wallet.filesAt = FilesAt(100, 100)
        val (follow, clock) = follower(wallet)
        follow.connecting()
        assertEquals(
            listOf(
                """{"type":"subscribe","topics":["shielded.generations","dust.generations"]}""",
                """{"type":"subscribe","topics":{"unshielded.changes":{"address":["mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"]}}}""",
            ),
            follow.opened(),
        )
        assertEquals(SocketState.connecting, follow.socketView.state)
        assertEquals(listOf("shielded.generations", "dust.generations"), follow.socketView.topics)
        follow.received("""{"type":"subscribed","topics":["shielded.generations","dust.generations"],"height":"100"}""")
        assertEquals(SocketState.connected, follow.socketView.state)
        assertEquals(UnshieldedTopicState.none, follow.socketView.unshieldedTopic)
        var asked = step(follow)
        assertFalse("in step, the unshielded topic not answered yet: nothing is asked", asked)
        // The second acknowledgement: every topic the connection holds. Not a reconnect: the files stay in step.
        follow.received("""{"type":"subscribed","topics":["shielded.generations","dust.generations","unshielded.changes"],"height":"100"}""")
        assertEquals(100L, wallet.filesAt.shielded)
        assertEquals(100L, wallet.filesAt.dust)
        assertTrue(follow.inStep)
        assertEquals(0L, follow.status.gaps)
        assertEquals(0L, follow.socketView.steps)
        assertEquals(UnshieldedTopicState.subscribed, follow.socketView.unshieldedTopic)
        assertEquals(listOf("shielded.generations", "dust.generations", "unshielded.changes"), follow.socketView.topics)
        assertFalse("not before the routes were read", follow.unshieldedInStep)
        assertEquals(emptyList<String>(), mock.requests)
        // The routes are read once: every output, then the changes since; nothing of the two sync modules is asked.
        asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("outputs 200", "changes since=100 200"), mock.requests)
        assertEquals(emptyList<String>(), mock.others)
        assertTrue(follow.unshieldedInStep)
        assertEquals(100L, follow.socketView.unshieldedHeight)
        assertEquals(100L, wallet.filesAt.shielded)
        assertEquals(0L, follow.status.gaps)
        assertEquals("no update", 0L, follow.socketView.steps + follow.socketView.tailReads)
        // The same acknowledgement again is not a subscription taken again.
        follow.received("""{"type":"subscribed","topics":["shielded.generations","dust.generations","unshielded.changes"],"height":"100"}""")
        clock.now += 100
        asked = step(follow)
        assertFalse(asked)
        // A frame of the three topics: each message applies, with no request.
        val frame = mock.block(
            created = listOf(Pair("5", night)),
            before = listOf(
                """{"topic":"shielded.generations","value":{"height":101,"entries":{"commitments":"","nullifiers":""}}}""",
                """{"topic":"dust.generations","value":{"height":101,"entries":{"first-coins":"","first-coins-changes":"","spends":""}}}""",
            ),
        )
        follow.received(frame)
        assertEquals(
            listOf("shielded.generations", "dust.generations", "unshielded.changes"),
            follow.socketView.log.lastOrNull()?.messages?.map { it.topic },
        )
        assertEquals(
            listOf(SocketOutcome.applied, SocketOutcome.applied, SocketOutcome.applied),
            follow.socketView.log.lastOrNull()?.messages?.map { it.outcome },
        )
        assertEquals(101L, wallet.filesAt.shielded)
        assertEquals(101L, wallet.unshielded?.state?.height)
        assertEquals(listOf("$night=14/14"), sums(unwrap(wallet.view().unshielded)))
        asked = step(follow)
        assertFalse(asked)
        assertEquals(2, mock.requests.size)
        assertEquals(emptyList<String>(), mock.others)
    }

    @Test
    fun testFollowingReadsTheRoutesOnceThenTheFramesKeepTheRowsCurrentAndAReconnectReadsTheChanges(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        val module = stand.module
        val a = mock.create(3, 0, "100")
        mock.create(5, 1, "40")
        mock.create(6, 0, "7")
        val (follow, clock) = follower(wallet)
        // Two subscriptions: the files' topic as before, and the unshielded topic with the address as its filter.
        val sent = open(follow, unshielded = TopicAnswer.subscribed, at = 7)
        assertEquals(
            listOf(
                """{"type":"subscribe","topics":["shielded.generations"]}""",
                """{"type":"subscribe","topics":{"unshielded.changes":{"address":["mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"]}}}""",
            ),
            sent,
        )
        assertEquals("the second acknowledgement is not the socket connected again", 7L, wallet.filesAt.shielded)
        assertEquals(0L, follow.status.gaps)
        assertEquals(UnshieldedTopicState.subscribed, stand.view().topic)
        assertFalse(stand.view().inStep)
        var asked = step(follow)
        assertTrue(asked)
        // Every page of outputs once, then the changes since its height.
        assertEquals(listOf("outputs 200", "outputs cursor 200", "changes since=7 200"), mock.requests)
        assertEquals("the files are in step: nothing of the shielded module is asked", 0, module.count)
        var view = stand.view()
        assertEquals(true, view.served)
        assertEquals(UnshieldedTopicState.subscribed, view.topic)
        assertTrue(view.inStep)
        assertEquals(7L, view.height)
        assertEquals(listOf("$night=147/147"), sums(view))
        assertEquals(UnshieldedTopicState.subscribed, follow.socketView.unshieldedTopic)
        assertEquals(7L, follow.socketView.unshieldedHeight)
        assertEquals(listOf("shielded.generations", "unshielded.changes"), follow.socketView.topics)
        assertEquals(JSONValue.string("subscribed"), wallet.view().json["socket"]?.get("unshieldedTopic"))
        assertEquals(7L, wallet.view().json["socket"]?.get("unshieldedHeight")?.int)
        assertEquals(JSONValue.string("subscribed"), wallet.view().json["unshielded"]?.get("topic"))
        assertEquals(JSONValue.bool(true), wallet.view().json["unshielded"]?.get("inStep"))
        clock.now += 100
        asked = step(follow)
        assertFalse("in step: nothing is read", asked)

        // A frame that spends and creates, with the files' message of its height: applied with no request.
        module.height = 8
        val settled = mock.requests.size
        follow.received(mock.block(created = listOf(Pair("60", night)), spent = listOf(a), before = listOf(shieldedMessage(8))))
        assertEquals(8L, half.state.height)
        assertEquals(mock.hash(8), half.state.hash)
        assertEquals(8L, wallet.filesAt.shielded)
        assertEquals(listOf("$night=107/107"), sums(stand.view()))
        val line = unwrap(follow.socketView.log.lastOrNull())
        assertEquals("height", line.type)
        assertEquals(listOf("shielded.generations", "unshielded.changes"), line.messages.map { it.topic })
        assertEquals(listOf(SocketOutcome.applied, SocketOutcome.applied), line.messages.map { it.outcome })
        assertEquals(8L, line.messages.lastOrNull()?.height)
        assertEquals(listOf("created=1", "spent=1"), line.messages.lastOrNull()?.entries?.map { "${it.first}=${it.second}" })
        // The rows a frame changed are stored at once.
        assertEquals(listOf(8L, null, null, null), stand.reopened().unshielded?.state?.outputs?.map { it.row.spentHeight })
        assertEquals(8L, stand.reopened().unshielded?.state?.height)
        // A message of another address in the frame is not this wallet's; a height with no message moves the height.
        val foreign = """{"topic":"unshielded.changes","value":{"address":"$aboutAddress","spent":[],"created":[${StandInUnshielded.entry(a)}]}}"""
        follow.received(mock.block(before = listOf(foreign)))
        assertEquals(listOf(SocketOutcome.notATopicOfThisWallet), follow.socketView.log.lastOrNull()?.messages?.map { it.outcome })
        assertEquals(9L, half.state.height)
        assertEquals(4, half.state.outputs.size)
        asked = step(follow)
        assertFalse(asked)
        assertEquals(settled, mock.requests.size)
        assertTrue(follow.unshieldedInStep)
        // In step, an update reads nothing of the unshielded routes.
        follow.holdFrames()
        wallet.update(readFiles = true)
        follow.releaseFrames()
        assertNull(wallet.lastUpdate?.error)
        assertNull(wallet.lastUpdate?.unshielded)
        assertEquals(settled, mock.requests.size)

        // The socket closes; the chain moves meanwhile. While it is down the updates read the changes with the files.
        assertTrue(follow.closed())
        view = stand.view()
        assertEquals(UnshieldedTopicState.none, view.topic)
        assertFalse(view.inStep)
        mock.block(created = listOf(Pair("1000", night)))
        asked = step(follow)
        assertFalse("not before the interval of the tail reads", asked)
        clock.now += 10
        asked = step(follow)
        assertTrue(asked)
        assertEquals(1L, follow.socketView.tailReads)
        assertEquals(listOf("changes since=9 200"), mock.requests.drop(settled))
        assertEquals(UnshieldedRead(kind = "changes", pages = 1, rows = 1, changed = 1, height = 10), wallet.lastUpdate?.unshielded?.read)
        assertEquals(listOf("$night=1107/1107"), sums(stand.view()))
        assertFalse("the socket is down", follow.unshieldedInStep)

        // On the new socket the wallet subscribes again and reads the changes since the height it is synced to: never
        // every output again.
        mock.block(created = listOf(Pair("1", night)))
        module.height = 11
        val beforeOpen = mock.requests.size
        val again = open(follow, unshielded = TopicAnswer.subscribed, at = 11)
        assertEquals(
            """{"type":"subscribe","topics":{"unshielded.changes":{"address":["mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"]}}}""",
            again.lastOrNull(),
        )
        assertNull("connected again: the files are out of step until an update", wallet.filesAt.shielded)
        asked = step(follow)
        assertTrue(asked)
        assertEquals("once: by the update that puts the files in step", listOf("changes since=10 200"), mock.requests.drop(beforeOpen))
        assertEquals(2, mock.requests.count { it.startsWith("outputs") })
        assertEquals(1L, follow.socketView.steps)
        assertTrue(follow.inStep)
        assertTrue(follow.unshieldedInStep)
        assertEquals(11L, half.state.height)
        assertEquals(listOf("$night=1108/1108"), sums(stand.view()))
        // In step again: the next frame applies with no request.
        val quiet = mock.requests.size
        val asOf = module.count
        follow.received(mock.block(created = listOf(Pair("2", night))))
        assertEquals(12L, half.state.height)
        assertEquals(listOf(SocketOutcome.applied), outcomes(follow))
        clock.now += 100
        asked = step(follow)
        assertFalse(asked)
        assertEquals(quiet, mock.requests.size)
        assertEquals(asOf, module.count)
        assertEquals(listOf("$night=1110/1110"), sums(stand.view()))
    }

    @Test
    fun testAFrameThatDoesNotApplyIsReadByTheRouteAndFramesWaitForAReadAskedFor(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val half = stand.half
        val a = mock.create(3, 0, "100")
        mock.create(5, 1, "40")
        val c = mock.create(6, 0, "7")
        val follow = follower(stand.wallet).follow
        open(follow, unshielded = TopicAnswer.subscribed, at = 7)
        // The read that follows the acknowledgement is asked for: the frames that arrive wait for it. The routes then
        // answer as of block 8; block 9 is committed after them.
        val eight = mock.block(created = listOf(Pair("60", night)), spent = listOf(a))
        val nine = mock.block(created = listOf(Pair("2", night)))
        mock.height = 8
        follow.received(eight)
        follow.received(nine)
        assertEquals(listOf(SocketOutcome.waitingForTheWallet, SocketOutcome.waitingForTheWallet), outcomes(follow, last = 2))
        assertNull(half.state.height)
        assertEquals(emptyList<String>(), mock.requests)
        var asked = step(follow)
        assertTrue(asked)
        mock.height = 9
        assertEquals(listOf("outputs 200", "outputs cursor 200", "changes since=8 200"), mock.requests)
        // Applied after the read by the rule: the height it read is already held, the next one applies.
        assertEquals(listOf(SocketOutcome.alreadyHeld, SocketOutcome.applied), outcomes(follow, last = 2))
        assertEquals(9L, half.state.height)
        assertEquals(listOf("$night=109"), sums(half))
        assertTrue(follow.unshieldedInStep)
        assertEquals(0L, follow.status.gaps)
        asked = step(follow)
        assertFalse(asked)

        // A frame that is not the next height: nothing of it is applied, the route is read; a frame that arrives before
        // that read waits for it.
        mock.block(created = listOf(Pair("5", night)))
        follow.received(mock.block(spent = listOf(c)))
        assertEquals(listOf(SocketOutcome.gap), outcomes(follow))
        assertEquals(9L, half.state.height)
        assertFalse(follow.unshieldedInStep)
        assertFalse(stand.view().inStep)
        assertEquals(1L, follow.status.gaps)
        follow.received(mock.block(created = listOf(Pair("3", night))))
        assertEquals(listOf(SocketOutcome.waitingForTheWallet), outcomes(follow))
        asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("changes since=9 200", "changes since=9 cursor 200"), mock.requests.takeLast(2))
        assertEquals(5, mock.requests.size)
        assertEquals(listOf(SocketOutcome.alreadyHeld), outcomes(follow))
        assertEquals(12L, half.state.height)
        assertEquals(listOf("$night=110"), sums(half))
        assertTrue(follow.unshieldedInStep)

        // An incomplete message (its rows are not in it): the route is read from the synced height.
        follow.received(mock.block(created = listOf(Pair("1", night), Pair("2", night)), incomplete = true))
        assertEquals(listOf(SocketOutcome.incomplete), outcomes(follow))
        assertEquals("incomplete, read by the route", follow.socketView.log.lastOrNull()?.messages?.lastOrNull()?.outcome?.rawValue)
        assertEquals(12L, half.state.height)
        assertFalse(follow.unshieldedInStep)
        asked = step(follow)
        assertTrue(asked)
        assertEquals("changes since=12 200", mock.requests.lastOrNull())
        assertEquals(13L, half.state.height)
        assertEquals(listOf("$night=113"), sums(half))

        // A spend of an output the wallet has no row of: its rows are behind, the route is read.
        val unknown = ChainRow(
            intentHash = "ee".repeat(32), outputNo = 0, tokenType = night, value = "9", height = 2, txIndex = 0, spentHeight = null,
            spentTxIndex = null,
        )
        follow.received(mock.block(spent = listOf(unknown)))
        assertEquals(listOf(SocketOutcome.gap), outcomes(follow))
        assertEquals(13L, half.state.height)
        asked = step(follow)
        assertTrue(asked)
        assertEquals("changes since=13 200", mock.requests.lastOrNull())
        assertEquals(14L, half.state.height)
        assertEquals(3L, follow.status.gaps)
        assertEquals(3L, stand.wallet.view().json["socket"]?.get("gaps")?.int)

        // An older frame is already held: no gap, no read.
        val reads = mock.requests.size
        follow.received(mock.frame(13, created = listOf(StandInUnshielded.entry(unknown))))
        assertEquals(listOf(SocketOutcome.alreadyHeld), outcomes(follow))
        asked = step(follow)
        assertFalse(asked)
        assertEquals(reads, mock.requests.size)
        assertEquals(3L, follow.status.gaps)
        assertTrue(follow.unshieldedInStep)
        assertEquals("the files stayed in step: nothing of the shielded module was asked", 0, stand.module.count)

        // Frames that arrive during the wallet's other work wait for its end.
        follow.holdFrames()
        follow.received(mock.block(created = listOf(Pair("4", night))))
        assertEquals(listOf(SocketOutcome.waitingForTheWallet), outcomes(follow))
        assertEquals(14L, half.state.height)
        follow.releaseFrames()
        assertEquals(listOf(SocketOutcome.applied), outcomes(follow))
        assertEquals(15L, half.state.height)
        assertEquals(reads, mock.requests.size)
    }

    @Test
    fun testAMalformedFrameAppliesNothingPutsTheFilesOutOfStepAndSchedulesAReadOfTheChanges(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        val module = stand.module
        mock.create(3, 0, "100")
        val follow = following(stand).follow
        val before = half.state
        val reads = mock.requests.size
        assertEquals(listOf("outputs 200", "changes since=7 200"), mock.requests)
        // Block 8, its message of the unshielded topic not of the topic's shape, beside a message of the files' topic
        // that would apply.
        val made = mock.block(created = listOf(Pair("5", night)))
        assertNotNull(frameOf(made, wallet))
        val malformed = mock.frame(
            8, spent = listOf("""{"intentHash":"0x12"}"""), created = listOf(StandInUnshielded.entry(mock.rows[1])), before = listOf(shieldedMessage(8)),
        )
        assertFalse(follow.received(malformed))
        assertEquals("unreadable", follow.socketView.log.lastOrNull()?.type)
        assertEquals(0, follow.socketView.log.lastOrNull()?.messages?.size)
        assertEquals(1L, follow.status.gaps)
        assertEquals("an unreadable frame is not a height received", 0L, follow.status.frames)
        // Nothing of it applies: the rows and the files are as they were, the files at no known height.
        assertEquals(before, half.state)
        assertEquals(7L, wallet.shielded.state.filesHeight)
        assertNull(wallet.filesAt.shielded)
        assertFalse(follow.inStep)
        assertFalse(follow.unshieldedInStep)
        assertEquals(reads, mock.requests.size)
        assertEquals(0, module.count)
        // The follower's work: an update at the server's height, which reads the changes too, once.
        val asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("changes since=7 200"), mock.requests.drop(reads))
        assertTrue(module.lines().joinToString("\n"), module.lines().contains(TopicTests.probe))
        assertEquals(1L, follow.socketView.steps)
        assertEquals(7L, wallet.filesAt.shielded)
        assertTrue(follow.inStep)
        assertTrue(follow.unshieldedInStep)
        assertEquals(8L, half.state.height)
        assertEquals(listOf("$night=105"), sums(half))
        assertNull(wallet.lastUpdate?.error)
        assertEquals("changes", wallet.lastUpdate?.unshielded?.read?.kind)
        val again = step(follow)
        assertFalse(again)
    }

    /** A message of `unshielded.changes` for `address` that creates `created` and spends `spent`, as a frame carries it. */
    private fun changesMessage(address: String, spent: List<ChainRow> = emptyList(), created: List<ChainRow> = emptyList()): String =
        """{"topic":"unshielded.changes","value":{"address":"$address","spent":[${spent.joinToString(",") { StandInUnshielded.entry(it) }}],""" +
            """"created":[${created.joinToString(",") { StandInUnshielded.entry(it) }}]}}"""

    /**
     * A frame of the next height whose message does not fit the rows held applies nothing, shows the message as a gap,
     * and the changes are read: a message that creates an output the wallet holds, one that creates an output twice, a
     * spend of an output already spent, two messages for the wallet's address. A frame whose one message is for another
     * address is a height with no change of the wallet's: it applies with no request.
     */
    @Test
    fun testAFrameWhoseMessageDoesNotFitTheRowsHeldAppliesNothingAndTheChangesAreRead(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val half = stand.half
        val a = mock.create(3, 0, "100")
        val b = mock.create(5, 1, "40")
        mock.spend(b, 6, 2)
        val follow = following(stand).follow
        // Each frame at the next height the chain committed (8 to 11), with a message the server would not send.
        val cases: List<Triple<String, (Long) -> String, List<SocketOutcome>>> = listOf(
            Triple("an output the wallet holds created again", { h: Long ->
                mock.block()
                mock.frame(h, created = listOf(StandInUnshielded.entry(a)))
            }, listOf(SocketOutcome.gap)),
            Triple("an output created twice", { h: Long ->
                val made = mock.rows.size
                mock.block(created = listOf(Pair("8", night)))
                mock.frame(h, created = listOf(StandInUnshielded.entry(mock.rows[made]), StandInUnshielded.entry(mock.rows[made])))
            }, listOf(SocketOutcome.gap)),
            Triple("a spend of an output already spent", { h: Long ->
                mock.block()
                mock.frame(h, spent = listOf(StandInUnshielded.entry(b)))
            }, listOf(SocketOutcome.gap)),
            Triple("two messages for the wallet's address", { h: Long ->
                val made = mock.rows.size
                mock.block(created = listOf(Pair("5", night), Pair("6", night)))
                """{"type":"height","height":"$h","hash":"0x${mock.hash(h)}","messages":[""" +
                    changesMessage(followAddress, created = listOf(mock.rows[made])) + "," +
                    changesMessage(followAddress, created = listOf(mock.rows[made + 1])) + "]}"
            }, listOf(SocketOutcome.gap, SocketOutcome.gap)),
        )
        for ((n, c) in cases.withIndex()) {
            val (what, frame, shown) = c
            val h = 8L + n
            val before = half.state
            follow.received(frame(h))
            assertEquals(what, shown, follow.socketView.log.lastOrNull()?.messages?.map { it.outcome })
            assertEquals(what, before, half.state)
            assertEquals(what, (n + 1).toLong(), follow.status.gaps)
            val asked = step(follow)
            assertTrue(what, asked)
            assertEquals(what, "changes since=${h - 1} 200", mock.requests.lastOrNull())
            assertEquals(what, h, half.state.height)
            assertTrue(what, follow.unshieldedInStep)
        }
        // The reads brought what the frames could not: 8, then 5 and 6.
        assertEquals(listOf("$night=119"), sums(half))
        // For contrast: a frame whose one message is for another address applies as a height with no change.
        val reads = mock.requests.size
        follow.received(mock.block(before = listOf(changesMessage(aboutAddress, created = listOf(a)))))
        assertEquals(listOf(SocketOutcome.notATopicOfThisWallet), outcomes(follow))
        assertEquals(12L, half.state.height)
        val asked = step(follow)
        assertFalse(asked)
        assertEquals(reads, mock.requests.size)
        assertEquals(4L, follow.status.gaps)
    }

    /**
     * With the unshielded topic subscribed a `height` frame is placed by its own height and block hash and lists its
     * messages. One with no hash, with `"messages":null`, with no `messages` or with no height applies nothing to the
     * rows, counts as a gap, and the changes are read at once. The server's frame of a height with no change of the
     * address applies with no request.
     */
    @Test
    fun testAHeightFrameWithNoHashNoListOfMessagesOrNoHeightIsAGapAndTheChangesAreRead(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val half = stand.half
        mock.create(3, 0, "100")
        val (follow, clock) = following(stand)
        val cases: List<Pair<String, (Long) -> String>> = listOf(
            Pair("no hash", { h: Long -> """{"type":"height","height":"$h","messages":[]}""" }),
            Pair("messages null", { h: Long -> """{"type":"height","height":"$h","hash":"0x${mock.hash(h)}","messages":null}""" }),
            Pair("no messages", { h: Long -> """{"type":"height","height":"$h","hash":"0x${mock.hash(h)}"}""" }),
            Pair("no height", { h: Long -> """{"type":"height","hash":"0x${mock.hash(h)}","messages":[]}""" }),
        )
        for ((n, c) in cases.withIndex()) {
            val (what, frame) = c
            // The chain commits the next height (8 to 11), with nothing of the address.
            mock.block()
            val h = mock.height
            val before = half.state
            follow.received(frame(h))
            assertEquals(what, (n + 1).toLong(), follow.status.frames)
            assertEquals(what, before, half.state)
            assertEquals(what, (n + 1).toLong(), follow.status.gaps)
            assertEquals("$what: read at once", clock.now, follow.unshieldedDueAt)
            val asked = step(follow)
            assertTrue(what, asked)
            assertEquals(what, "changes since=${h - 1} 200", mock.requests.lastOrNull())
            assertEquals(what, h, half.state.height)
            assertTrue(what, follow.unshieldedInStep)
        }
        // The frame the server sends of a height with no change of the address.
        mock.block()
        val reads = mock.requests.size
        follow.received("""{"type":"height","height":"12","hash":"0x${mock.hash(12)}","messages":[]}""")
        assertEquals(12L, half.state.height)
        assertEquals(mock.hash(12), half.state.hash)
        val asked = step(follow)
        assertFalse(asked)
        assertEquals(reads, mock.requests.size)
        assertEquals(4L, follow.status.gaps)
    }

    /**
     * Frames that arrive while a read of the routes is under way wait for its end, on the owner's thread that runs the
     * follower's work: the read asked for at the acknowledgement, then a sync's. Taken after it by the rule, a frame of
     * the height the read was answered at is held already and the next heights apply in order; the rows end at the last
     * frame's height, the output a frame brought stored at once and the quiet height with the files.
     */
    @Test
    fun testFramesThatArriveWhileAReadIsUnderWayWaitForItsEndAndApplyAfterIt(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val half = stand.half
        mock.create(3, 0, "100")
        val seventh = mock.create(7, 1, "7")
        val follow = follower(stand.wallet).follow
        open(follow, unshielded = TopicAnswer.subscribed, at = 7)
        val owner = Owner(follow, this)
        // The read asked for at the acknowledgement: every output, then the changes since 7, whose answer is held.
        mock.holdingChanges = true
        val working = async { owner.step() }
        until("the answer of the changes held") { mock.held == 1 }
        assertEquals(listOf("outputs 200", "changes since=7 200"), mock.requests)
        // Meanwhile the frame of height 7 arrives, then those of the chain's next blocks: 8 pays the address 40, 9 has
        // nothing of it.
        owner.received(mock.frame(7, created = listOf(StandInUnshielded.entry(seventh))))
        owner.received(mock.block(created = listOf(Pair("40", night))))
        owner.received(mock.block())
        var shown = owner.outcomes(last = 3)
        assertEquals(
            listOf(listOf(SocketOutcome.waitingForTheWallet), listOf(SocketOutcome.waitingForTheWallet), emptyList<SocketOutcome>()),
            shown,
        )
        assertNull("nothing applied while the read waits", half.state.height)
        mock.holdingChanges = false
        working.await()
        shown = owner.outcomes(last = 3)
        assertEquals(listOf(listOf(SocketOutcome.alreadyHeld), listOf(SocketOutcome.applied), emptyList<SocketOutcome>()), shown)
        assertEquals(9L, half.state.height)
        assertEquals(listOf("$night=147"), sums(half))
        var inStep = owner.unshieldedInStep
        assertTrue(inStep)
        assertEquals("no read after it", 2, mock.requests.size)
        assertEquals("the output stored at once", listOf("100", "7", "40"), stand.reopened().unshielded?.state?.outputs?.map { it.row.value })
        stand.wallet.saveFiles()
        assertEquals(half.state, stand.reopened().unshielded?.state)

        // A sync's read, in step: the frames that arrive wait for the sync's end, and are taken when the follower is told.
        mock.holdingChanges = true
        val syncing = async { owner.sync() }
        until("the sync's changes held") { mock.held == 1 }
        owner.received(mock.block(created = listOf(Pair("2", night))))
        owner.received(mock.block())
        shown = owner.outcomes(last = 2)
        assertEquals(listOf(listOf(SocketOutcome.waitingForTheWallet), emptyList<SocketOutcome>()), shown)
        mock.holdingChanges = false
        val report = syncing.await()
        assertEquals(UnshieldedRead(kind = "changes", pages = 1, rows = 0, changed = 0, height = 9), report.unshielded?.read)
        shown = owner.outcomes(last = 2)
        assertEquals(listOf(listOf(SocketOutcome.applied), emptyList<SocketOutcome>()), shown)
        assertEquals(11L, half.state.height)
        assertEquals(listOf("$night=149"), sums(half))
        inStep = owner.unshieldedInStep
        assertTrue(inStep)
    }

    /**
     * A read that began before the socket closed and opened again does not put the rows in step: the new connection's
     * acknowledgement asked for a read of its own, which stays due. The next turn makes it, and the rows are in step.
     */
    @Test
    fun testAReadThatBeganBeforeAReconnectLeavesTheNextReadDue(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        mock.create(3, 0, "100")
        val (follow, clock) = follower(stand.wallet)
        open(follow, unshielded = TopicAnswer.subscribed, at = 7)
        val owner = Owner(follow, this)
        mock.holdingChanges = true
        val working = async { owner.step() }
        until("the answer of the changes held") { mock.held == 1 }
        // Meanwhile the socket closes and another opens; its second acknowledgement names the unshielded topic.
        owner.reconnect(at = 7)
        mock.holdingChanges = false
        working.await()
        assertEquals("the read passed", 7L, stand.half.state.height)
        var inStep = owner.unshieldedInStep
        assertFalse("the read began before the reconnect", inStep)
        val due = owner.unshieldedDueAt
        assertEquals("the next read is due at once", clock.now, due)
        val asked = owner.step()
        assertTrue(asked)
        assertEquals(listOf("outputs 200", "changes since=7 200", "changes since=7 200"), mock.requests)
        inStep = owner.unshieldedInStep
        assertTrue(inStep)
    }

    @Test
    fun testAMarkOnAnOutputSurvivesTheReadsAndKeepsItOutOfWhatCanBeSpent(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        val a = mock.create(3, 0, "100")
        val b = mock.create(5, 1, "40")
        val c = mock.create(6, 0, "7")
        wallet.readUnshielded()
        assertEquals(listOf(null, null, null), half.state.outputs.map { it.sentIn })
        assertEquals(listOf("$night=147/147"), sums(stand.view()))
        // Three transfers sent, each spending one output.
        mark(half, 0, "aa")
        mark(half, 1, "bb")
        mark(half, 2, "cc")
        // Pending outputs stay in the balance and are left out of what a transfer can spend.
        assertEquals(listOf("$night=147"), sums(half))
        assertEquals(emptyList<UnshieldedOutput>(), half.spendable(type = night))
        assertEquals(listOf("$night=147/0"), sums(stand.view()))
        assertEquals(listOf("aa", "bb", "cc"), stand.view().outputs.map { it.sentIn })
        assertEquals(JSONValue.string("aa"), wallet.view().json["unshielded"]?.get("outputs")?.get(0)?.get("sentIn"))
        // The same row applied again keeps its mark, and changes nothing.
        assertEquals(0L, half.apply(half.state.outputs.map { it.row }))
        assertEquals(listOf("aa", "bb", "cc"), half.state.outputs.map { it.sentIn })
        // Block 8 spends the first transfer's output; the wallet reads the changes: the marks stay, and the spent output
        // leaves the balance.
        mock.block(spent = listOf(a))
        val summary = wallet.readUnshielded()
        assertEquals("changes", summary?.read?.kind)
        assertEquals(listOf(8L, null, null), half.state.outputs.map { it.row.spentHeight })
        assertEquals(listOf("aa", "bb", "cc"), half.state.outputs.map { it.sentIn })
        assertEquals(listOf("$night=47/0"), sums(stand.view()))
        // A mark taken off: the output can be spent again; a spent output never can, marked or not.
        mark(half, 1, null)
        assertEquals(listOf(b.key), half.spendable(type = night).map { it.row.key })
        assertEquals(listOf("$night=47/40"), sums(stand.view()))
        mark(half, 0, null)
        assertEquals(listOf(b.key), half.spendable(type = night).map { it.row.key })
        assertEquals(emptyList<UnshieldedOutput>(), half.spendable(type = otherToken))
        mark(half, 0, "aa")
        // A mark survives a read of every output again, after the height was dropped.
        half.state = half.state.copy(height = null)
        val whole = wallet.readUnshielded()
        assertEquals("outputs", whole?.read?.kind)
        assertEquals(listOf(a.key, b.key, c.key), half.state.outputs.map { it.row.key })
        assertEquals(listOf("aa", null, "cc"), half.state.outputs.map { it.sentIn })
        assertEquals(8L, half.state.height)
        // The marks are stored with the rows.
        assertEquals(listOf("aa", null, "cc"), stand.reopened().unshielded?.state?.outputs?.map { it.sentIn })
        // A frame that spends a marked output keeps the mark too.
        val follow = following(stand).follow
        follow.received(mock.block(created = listOf(Pair("3", night)), spent = listOf(c)))
        assertEquals(listOf(SocketOutcome.applied), outcomes(follow))
        assertEquals(listOf("aa", null, "cc", null), half.state.outputs.map { it.sentIn })
        assertEquals(listOf(8L, null, 9L, null), half.state.outputs.map { it.row.spentHeight })
        assertEquals(listOf("$night=43/43"), sums(stand.view()))
        assertEquals(listOf("aa", null, "cc", null), stand.reopened().unshielded?.state?.outputs?.map { it.sentIn })
    }

    @Test
    fun testAServerWithoutTheModuleIsNotAnErrorAndTheShieldedHalfSyncsAndFollowsAsBefore(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        val module = stand.module
        mock.served = false
        val report = wallet.sync()
        // The sync passed: the missing module is the unshielded part's own state, not the sync's error.
        assertNull(report.error)
        assertEquals(UnshieldedSummary(served = false), report.unshielded)
        assertEquals(JSON.value("""{"served":false}"""), report.json["unshielded"])
        var view = stand.view()
        assertEquals(false, view.served)
        assertNull(view.problem)
        assertNull(view.height)
        assertEquals(0, view.outputs.size)
        assertEquals(emptyList<String>(), sums(view))
        assertEquals(7L, wallet.view().shieldedHeight)
        assertEquals(true, wallet.served.shielded)
        assertNotNull(report.shielded)
        assertEquals(listOf("outputs 404"), mock.requests)
        // An update does not ask the routes again.
        wallet.update(readFiles = true)
        assertNull(wallet.lastUpdate?.error)
        assertNull(wallet.lastUpdate?.unshielded)
        assertEquals(listOf("outputs 404"), mock.requests)
        // The socket: the files' topic is held, and the unshielded topic is not asked for: a server whose routes answered
        // that it does not serve the module is not sent the address. The routes are not asked again by updates or on a
        // timer.
        val (follow, clock) = follower(wallet)
        val sent = open(follow, unshielded = TopicAnswer.none, at = 7)
        assertEquals(listOf(shieldedSubscription), sent)
        assertFalse(sent.any { it.contains(mock.address) })
        assertEquals(SocketState.connected, follow.socketView.state)
        assertEquals(UnshieldedTopicState.none, follow.socketView.unshieldedTopic)
        assertEquals("subscribed", follow.socketView.log.lastOrNull()?.type)
        assertTrue(follow.inStep)
        assertEquals(0L, follow.status.gaps)
        step(follow)
        assertTrue(mock.requests.joinToString(", "), mock.requests.all { it == "outputs 404" })
        // At most one request more, at the refusal; none after it.
        val asked = mock.requests.size
        assertTrue("$asked", asked <= 2)
        assertNull(follow.unshieldedDueAt)
        repeat(5) {
            clock.now += 60
            val again = step(follow)
            assertFalse(again)
        }
        follow.holdFrames()
        wallet.update(readFiles = true)
        follow.releaseFrames()
        clock.now += 60
        step(follow)
        assertEquals("no polling of the routes of a module the server does not serve", asked, mock.requests.size)
        view = stand.view()
        assertEquals(false, view.served)
        assertEquals(UnshieldedTopicState.none, view.topic)
        assertFalse(view.inStep)
        assertNull(view.problem)
        // A frame of the files' topic is still followed, with no request.
        module.height = 8
        val before = module.count
        follow.received("""{"type":"height","height":"8","messages":[${shieldedMessage(8)}]}""")
        assertEquals(1L, follow.status.frames)
        assertEquals(listOf(SocketOutcome.applied), outcomes(follow))
        assertEquals(8L, wallet.filesAt.shielded)
        assertEquals(0L, follow.status.gaps)
        val more = step(follow)
        assertFalse(more)
        assertEquals(before, module.count)
        assertEquals(asked, mock.requests.size)
        // The next sync asks once more: a server that gains the module is found then.
        mock.served = true
        mock.create(3, 0, "5")
        follow.syncStarted()
        val next = wallet.sync()
        follow.synced()
        assertNull(next.error)
        assertEquals(true, next.unshielded?.served)
        assertEquals("outputs", next.unshielded?.read?.kind)
        assertEquals(listOf("$night=5/5"), sums(stand.view()))
        assertEquals(true, half.served)
    }

    /**
     * The same through the follower's loop and a stand-in socket: after a sync found the module not served, the socket
     * sends the files' subscription alone; a later sync that finds it served sends the unshielded subscription, with the
     * address, on the open socket then, and once it is acknowledged the rows are read and in step.
     */
    @Test
    fun testTheUnshieldedSubscriptionGoesOutOnTheOpenSocketOnceASyncFindsTheModuleServed(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        mock.served = false
        val first = wallet.sync()
        assertEquals(UnshieldedSummary(served = false), first.unshielded)
        val owner = Owner(wallet.follow(), this)
        val loop = launch { owner.run(tailReadSeconds = 0.1) }
        until("a socket") { owner.socket(0) != null }
        val opened = owner.socket(0)
        val socket = unwrap(opened)
        socket.yield(TopicSocketEvent.opened)
        socket.yield(TopicSocketEvent.message("""{"type":"subscribed","topics":["shielded.generations"],"height":"7"}"""))
        until("connected") { owner.view.state == SocketState.connected }
        var sent = owner.sent(0)
        assertEquals(listOf("""{"type":"subscribe","topics":["shielded.generations"]}"""), sent)
        // The server gains the module; the owner's next sync finds it.
        mock.served = true
        mock.create(3, 0, "5")
        val next = owner.sync()
        assertEquals(true, next.unshielded?.served)
        sent = owner.sent(0)
        assertEquals(
            listOf(
                """{"type":"subscribe","topics":["shielded.generations"]}""",
                """{"type":"subscribe","topics":{"unshielded.changes":{"address":["mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"]}}}""",
            ),
            sent,
        )
        socket.yield(TopicSocketEvent.message("""{"type":"subscribed","topics":["shielded.generations","unshielded.changes"],"height":"7"}"""))
        until("the rows in step") { owner.unshieldedInStep }
        assertEquals(listOf("outputs 404", "outputs 200", "changes since=7 200", "changes since=7 200"), mock.requests)
        owner.stop()
        loop.join()
    }

    /**
     * A `404` from a module that answers the read of the server's height is that half's error, and the module stays
     * served: only a module whose file route answers `404` too is left out with no error.
     */
    @Test
    fun testANotFoundFromAServedModuleIsItsHalfsErrorAndTheModuleStaysServed(): Unit = runBlocking {
        val stand = setup()
        stand.shielded.missing = "/manifest"
        val report = stand.wallet.sync()
        val error = unwrap(report.error, "the shielded half failed")
        assertTrue(error, error.contains("404"))
        assertNotEquals(false, stand.wallet.served.shielded)
        assertNotEquals(false, stand.wallet.view().served.shielded)
        // The unshielded rows were read all the same.
        assertEquals(true, report.unshielded?.served)
        assertNull(report.unshielded?.error)
        // The route answers again: the next sync passes.
        stand.shielded.missing = null
        val again = stand.wallet.sync()
        assertNull(again.error ?: "", again.error)
        assertEquals(true, stand.wallet.served.shielded)
    }

    /**
     * A sync asks again for a module an earlier sync found served: a server that dropped `mod-dust` answers `404` to the
     * Dust half's requests and to the read of its height, and the sync notes the module not served, with no error; the
     * shielded half and the unshielded read pass. An update leaves the module served: the `404` is its error.
     */
    @Test
    fun testASyncNotesAModuleTheServerDroppedAsNotServedWithNoError(): Unit = runBlocking {
        val stand = setup(dust = true)
        val mock = stand.mock
        val wallet = stand.wallet
        assertNotNull(wallet.dust)
        mock.create(3, 0, "100")
        // Both modules served, as an earlier sync leaves it (held in memory only); every path under `/dust/` answers
        // `404` now, as a server without `mod-dust` does.
        wallet.served = wallet.served.copy(shielded = true, dust = true)
        wallet.update(readFiles = true)
        val failed = unwrap(wallet.lastUpdate?.error)
        assertTrue(failed, failed.startsWith("Dust: ") && failed.contains("404"))
        assertEquals(true, wallet.served.dust)
        val report = wallet.sync()
        assertNull(report.error ?: "", report.error)
        assertEquals(false, wallet.served.dust)
        assertEquals(true, wallet.served.shielded)
        assertNotNull(report.shielded)
        assertNull(report.dust)
        assertEquals(true, report.unshielded?.served)
        assertNull(report.unshielded?.error)
        assertTrue(report.log.joinToString("\n"), report.log.contains("dust: the server does not serve mod-dust (404)"))
        assertEquals("the read of its height, after the pass's 404", "/dust/file/spends", mock.others.filter { it.startsWith("/dust/") }.lastOrNull())
        // The next update asks nothing of the module.
        val asked = mock.others.size
        wallet.update(readFiles = true)
        assertNull(wallet.lastUpdate?.error)
        assertFalse(mock.others.drop(asked).any { it.startsWith("/dust/") })
    }

    @Test
    fun testAServerThatServesTheUnshieldedModuleOnlyIsSyncedAndFollowedForItAlone(): Unit = runBlocking {
        // Every path but the unshielded routes answers `404`, as a server without `mod-shielded` and `mod-dust` does.
        val mock = StandInUnshielded(address = followAddress, height = 7)
        val options = WalletOptions(unshielded = true, sync = SyncOptions(heightAheadSeconds = 0.02))
        val storage = MemoryStorage()
        val wallet = Wallet.open(
            server = "http://stand-in", secret = followPhrase, options = options, storage = storage, transport = mock, scanner = CoreScanner(threads = 2),
        )
        assertNotNull(wallet.dust)
        val half = unwrap(wallet.unshielded)
        mock.create(3, 0, "5")
        val report = wallet.sync()
        // Not an error: the two modules are not served, and the unshielded rows were read.
        assertNull(report.error)
        assertEquals(false, wallet.served.shielded)
        assertEquals(false, wallet.served.dust)
        assertNull(report.shielded)
        assertNull(report.dust)
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "outputs", pages = 2, rows = 1, changed = 1, height = 7)), report.unshielded)
        assertEquals(listOf("/shielded/file/commitments", "/dust/file/spends"), mock.others)
        assertEquals(
            "the server serves neither mod-shielded nor mod-dust: no file is read",
            report.phases.firstOrNull { it.phase == "height" }?.note,
        )
        var view = wallet.view()
        assertEquals(false, view.served.shielded)
        assertEquals(false, view.served.dust)
        assertEquals(JSON.value("""{"shielded":false,"dust":false}"""), view.json["served"])
        assertEquals(listOf("$night=5/5"), sums(unwrap(view.unshielded)))
        assertFalse("no Dust pays a fee", view.feeReady)
        assertNull(view.shieldedHeight)
        // An update asks neither module again, and reads the changes.
        wallet.update(readFiles = true)
        assertNull(wallet.lastUpdate?.error)
        assertEquals(UnshieldedRead(kind = "changes", pages = 1, rows = 0, changed = 0, height = 7), wallet.lastUpdate?.unshielded?.read)
        assertEquals(2, mock.others.size)
        // The socket: no subscription to the files' topics, the unshielded topic only; the open socket is the connection.
        val (follow, clock) = follower(wallet)
        follow.connecting()
        assertEquals(
            listOf("""{"type":"subscribe","topics":{"unshielded.changes":{"address":["mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"]}}}"""),
            follow.opened(),
        )
        assertEquals(SocketState.connected, follow.socketView.state)
        assertTrue(follow.status.connected)
        assertTrue("a module not served holds no file out of step", follow.inStep)
        assertTrue(follow.status.inStep)
        assertNull(follow.dueAt)
        var asked = step(follow)
        assertFalse(asked)
        follow.received("""{"type":"subscribed","topics":["unshielded.changes"],"height":"7"}""")
        assertEquals(UnshieldedTopicState.subscribed, follow.socketView.unshieldedTopic)
        assertEquals(listOf("unshielded.changes"), follow.socketView.topics)
        asked = step(follow)
        assertTrue(asked)
        assertEquals("changes since=7 200", mock.requests.lastOrNull())
        assertTrue(follow.unshieldedInStep)
        assertTrue(follow.inStep)
        assertEquals(0L, follow.status.gaps)
        // A frame of the next height that pays the address is applied with no request.
        val before = mock.requests.size
        follow.received(mock.block(created = listOf(Pair("2", night))))
        assertEquals(listOf(SocketOutcome.applied), outcomes(follow))
        assertEquals(8L, half.state.height)
        follow.received(mock.block())
        assertEquals(9L, half.state.height)
        clock.now += 100
        asked = step(follow)
        assertFalse(asked)
        assertEquals(before, mock.requests.size)
        view = wallet.view()
        assertEquals(listOf("$night=7/7"), sums(unwrap(view.unshielded)))
        assertEquals(true, view.unshielded?.inStep)
        assertEquals(true, view.following?.connected)
        assertEquals(true, view.following?.inStep)
        assertEquals("neither module was asked again", 2, mock.others.size)
        // The rows the frames brought are what the next session loads.
        wallet.saveFiles()
        val again = Wallet.open(server = "http://stand-in", secret = followPhrase, options = options, storage = storage, transport = mock)
        assertEquals(half.state, again.unshielded?.state)
        assertEquals(9L, again.unshielded?.state?.height)
    }

    @Test
    fun testRoutesServedAndTheTopicRefusedTheChangesAreReadAtOnceThenAboutEveryTailReadInterval(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val half = stand.half
        mock.create(3, 0, "100")
        val (follow, clock) = follower(stand.wallet, tailReadSeconds = 5.0)
        open(follow, unshielded = TopicAnswer.refused, at = 7)
        assertEquals(UnshieldedTopicState.refused, follow.socketView.unshieldedTopic)
        assertEquals("read at once", clock.now, follow.unshieldedDueAt)
        var asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("outputs 200", "changes since=7 200"), mock.requests)
        var view = stand.view()
        assertEquals(true, view.served)
        assertEquals(UnshieldedTopicState.refused, view.topic)
        assertFalse("no frame keeps the rows current", view.inStep)
        assertEquals(7L, view.height)
        assertEquals(clock.now + 5, follow.unshieldedDueAt)
        // No frame is delivered: the block is found by the next read of the route, an interval later.
        mock.block(created = listOf(Pair("11", night)))
        clock.now += 4.9
        asked = step(follow)
        assertFalse("not before the interval", asked)
        assertEquals(7L, half.state.height)
        clock.now += 0.2
        asked = step(follow)
        assertTrue(asked)
        assertEquals("changes since=7 200", mock.requests.lastOrNull())
        assertEquals(3, mock.requests.size)
        assertEquals(8L, half.state.height)
        assertEquals(listOf("$night=111/111"), sums(stand.view()))
        assertEquals(clock.now + 5, follow.unshieldedDueAt)
        // And so on, an interval after each read; never every output again.
        for (round in 0 until 3) {
            asked = step(follow)
            assertFalse(asked)
            clock.now += 5
            asked = step(follow)
            assertTrue(asked)
            assertEquals(4 + round, mock.requests.size)
            assertEquals("changes since=8 200", mock.requests.lastOrNull())
        }
        assertEquals(1, mock.requests.count { it.startsWith("outputs") })
        assertEquals("the files are in step: nothing of the shielded module is asked", 0, stand.module.count)
        view = stand.view()
        assertEquals(UnshieldedTopicState.refused, view.topic)
        assertFalse(view.inStep)
        // A frame of the socket brings nothing of a topic the server refused: the height is the routes'.
        follow.received(mock.block(created = listOf(Pair("1", night))))
        assertEquals(8L, half.state.height)
        // Stopped: no read is due.
        stand.wallet.stopFollowing()
        assertNull(follow.unshieldedDueAt)
        clock.now += 100
        asked = step(follow)
        assertFalse(asked)
    }

    /**
     * The same through the follower's own loop and a stand-in socket: both subscriptions go out when the socket opens,
     * and with the topic refused the owner is asked for a read of the changes about every interval.
     */
    @Test
    fun testTheLoopSendsBothSubscriptionsAndAsksForTheChangesWhileTheTopicIsRefused(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        mock.create(3, 0, "100")
        val follow = stand.wallet.follow()
        val owner = TopicTests.TopicOwner(stand.wallet, follow, this)
        val loop = launch { owner.run(tailReadSeconds = 0.1) }
        until("a socket") { owner.socket(0) != null }
        val opened = owner.socket(0)
        val socket = unwrap(opened)
        socket.yield(TopicSocketEvent.opened)
        until("both subscriptions sent") { owner.sent(0).size == 2 }
        val sent = owner.sent(0)
        assertEquals(
            listOf(
                """{"type":"subscribe","topics":["shielded.generations"]}""",
                """{"type":"subscribe","topics":{"unshielded.changes":{"address":["mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"]}}}""",
            ),
            sent,
        )
        socket.yield(TopicSocketEvent.message("""{"type":"subscribed","topics":["shielded.generations"],"height":"7"}"""))
        socket.yield(TopicSocketEvent.message("""{"type":"error","error":{"code":"not-found","message":"no topic is named unshielded.changes"}}"""))
        until("the topic refused") { owner.view.unshieldedTopic == UnshieldedTopicState.refused }
        until("the first read") { owner.view.unshieldedHeight == 7L }
        assertEquals(listOf("outputs 200", "changes since=7 200"), mock.requests.take(2))
        // No frame is delivered: the block is found by a later read of the route.
        mock.block(created = listOf(Pair("11", night)))
        until("the block read by the route") { owner.view.unshieldedHeight == 8L }
        val reads = mock.requests.size
        until("two more reads") { mock.requests.size >= reads + 2 }
        // An interval after each read: never more than a read every tenth of a second.
        val started = mock.requests.size
        delay(300)
        assertTrue("${mock.requests.size - started}", mock.requests.size - started <= 4)
        owner.stop()
        loop.join()
        assertEquals(1, mock.requests.count { it.startsWith("outputs") })
        assertTrue(mock.requests.joinToString(", "), mock.requests.drop(1).all { it.startsWith("changes since=") && it.endsWith(" 200") })
        assertEquals(0, stand.module.count)
        val state = owner.view.state
        assertEquals(SocketState.stopped, state)
    }

    @Test
    fun testARefusalThatNamesTheTopicIsTheTopicsAlsoBeforeTheFilesAcknowledgement(): Unit = runBlocking {
        val stand = setup()
        stand.mock.create(3, 0, "100")
        val follow = follower(stand.wallet).follow
        follow.connecting()
        assertEquals(2, follow.opened().size)
        // A refusal that names another topic, before any acknowledgement, is not the unshielded topic's.
        follow.received("""{"type":"error","error":{"code":"not-found","message":"no topic is named dust.generations"}}""")
        assertEquals(UnshieldedTopicState.none, follow.socketView.unshieldedTopic)
        assertNull(follow.unshieldedDueAt)
        follow.received("""{"type":"error","error":{"code":"internal","message":""}}""")
        follow.received("""{"type":"error"}""")
        assertEquals(UnshieldedTopicState.none, follow.socketView.unshieldedTopic)
        var asked = step(follow)
        assertFalse(asked)
        assertEquals(emptyList<String>(), stand.mock.requests)
        // The server's refusal of the topic, in its words, ahead of the files' acknowledgement.
        follow.received("""{"type":"error","error":{"code":"not-found","message":"no topic is named unshielded.changes"}}""")
        assertEquals(UnshieldedTopicState.refused, follow.socketView.unshieldedTopic)
        assertEquals("the files' topics are not acknowledged yet", SocketState.connecting, follow.socketView.state)
        asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("outputs 200", "changes since=7 200"), stand.mock.requests)
        assertEquals(true, stand.view().served)
        // The files' acknowledgement that follows is the first: connected, in step.
        follow.received("""{"type":"subscribed","topics":["shielded.generations"],"height":"7"}""")
        assertEquals(SocketState.connected, follow.socketView.state)
        assertEquals(7L, stand.wallet.filesAt.shielded)
        assertEquals(UnshieldedTopicState.refused, follow.socketView.unshieldedTopic)

        // After the files' acknowledgement, a refusal is the unshielded topic's whatever it names: it is the answer to
        // the one subscription not answered yet.
        val other = setup()
        val second = follower(other.wallet).follow
        open(second, unshielded = TopicAnswer.none, at = 7)
        assertEquals(UnshieldedTopicState.none, second.socketView.unshieldedTopic)
        second.received("""{"type":"error","error":{"code":"invalid-request","message":"topic filters are not supported"}}""")
        assertEquals(UnshieldedTopicState.refused, second.socketView.unshieldedTopic)
        // A wallet that sent no such subscription takes no refusal as its.
        val off = setup(unshielded = false)
        val third = off.wallet.follow()
        third.connecting()
        third.opened()
        third.received("""{"type":"subscribed","topics":["shielded.generations"],"height":"7"}""")
        third.received("""{"type":"error","error":{"code":"not-found","message":"no topic is named unshielded.changes"}}""")
        assertEquals(UnshieldedTopicState.none, third.socketView.unshieldedTopic)
        assertNull(third.unshieldedDueAt)
    }

    @Test
    fun testAFailureOfTheUnshieldedReadStaysOutOfTheSyncsErrorAndLeavesTheEarlierRows(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        mock.create(3, 0, "100")
        mock.failAt = 1
        var report = wallet.sync()
        assertNull(report.error)
        assertNotNull("the shielded half passed", report.shielded)
        assertNotNull(report.unshielded)
        assertNull("not known: the read failed before it was", report.unshielded?.served)
        assertNull(report.unshielded?.read)
        assertTrue(report.unshielded?.error ?: "no error", report.unshielded?.error?.contains("a failure of the test") == true)
        assertEquals(listOf("served", "error"), report.json["unshielded"]?.keys)
        assertEquals(JSONValue.`null`, report.json["unshielded"]?.get("served"))
        var view = stand.view()
        assertNull(view.served)
        assertTrue(view.problem ?: "no problem", view.problem?.contains("a failure of the test") == true)
        assertEquals(0, view.outputs.size)
        assertNull(view.height)
        mock.failAt = null
        report = wallet.sync()
        assertNull(report.error)
        assertEquals(true, report.unshielded?.served)
        assertNull(report.unshielded?.error)
        assertNull(stand.view().problem)
        assertEquals(listOf("$night=100/100"), sums(stand.view()))
        val before = half.state

        // A `500` at a later sync: the earlier rows stay, in memory and in the record; the module is known to be served.
        mock.block(created = listOf(Pair("5", night)))
        mock.failing = true
        report = wallet.sync()
        assertNull(report.error)
        assertEquals(true, report.unshielded?.served)
        assertNull(report.unshielded?.read)
        assertTrue(
            report.unshielded?.error ?: "",
            report.unshielded?.error?.contains("500 internal: unshielded/changes: a failure of the test") == true,
        )
        assertEquals(before, half.state)
        assertEquals(before, stand.reopened().unshielded?.state)
        view = stand.view()
        assertEquals(true, view.served)
        assertEquals(report.unshielded?.error, view.problem)
        assertEquals(7L, view.height)
        assertEquals(listOf("$night=100/100"), sums(view))
        assertEquals(JSONValue.string(unwrap(report.unshielded?.error)), wallet.view().json["unshielded"]?.get("problem"))
        // An answer the wallet cannot read: the same.
        mock.failing = false
        mock.body = "{}"
        report = wallet.sync()
        assertNull(report.error)
        assertTrue(
            report.unshielded?.error ?: "",
            report.unshielded?.error?.contains("the answer is not { height, hash, outputs, nextCursor }") == true,
        )
        assertEquals(before, half.state)
        assertNotNull(stand.view().problem)
        // An update's failure is in its report's own part too.
        wallet.update(readFiles = true)
        assertNull(wallet.lastUpdate?.error)
        assertNotNull(wallet.lastUpdate?.unshielded?.error)
        assertEquals(before, half.state)

        // A failure of the shielded half is the sync's error and does not stop the unshielded read.
        mock.body = null
        stand.shielded.failing = true
        report = wallet.sync()
        assertTrue(report.error ?: "no error", report.error?.contains("a failure of the shielded stand-in") == true)
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "changes", pages = 1, rows = 1, changed = 1, height = 8)), report.unshielded)
        assertNull(stand.view().problem)
        assertEquals(listOf("$night=105/105"), sums(stand.view()))
        assertEquals(half.state, stand.reopened().unshielded?.state)
        assertEquals(8L, half.state.height)
    }

    @Test
    fun testAFollowersReadThatFailsIsTriedAgainAnIntervalLater(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val half = stand.half
        mock.create(3, 0, "100")
        val (follow, clock) = follower(stand.wallet, tailReadSeconds = 5.0)
        open(follow, unshielded = TopicAnswer.subscribed, at = 7)
        mock.failing = true
        var asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("outputs 500"), mock.requests)
        assertNotNull(stand.view().problem)
        assertFalse(follow.unshieldedInStep)
        assertEquals(clock.now + 5, follow.unshieldedDueAt)
        asked = step(follow)
        assertFalse(asked)
        mock.failing = false
        clock.now += 5
        asked = step(follow)
        assertTrue(asked)
        assertEquals(listOf("outputs 500", "outputs 200", "changes since=7 200"), mock.requests)
        assertNull(stand.view().problem)
        assertTrue(follow.unshieldedInStep)
        assertNull(follow.unshieldedDueAt)
        assertEquals(7L, half.state.height)
    }

    /**
     * A sync's read that fails while the frames keep the rows in step is tried again an interval later too: the reason
     * it shows goes once a read passes, with no sync asked for.
     */
    @Test
    fun testASyncsReadThatFailsWhileInStepIsTriedAgainAnIntervalLater(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        mock.create(3, 0, "100")
        val (follow, clock) = following(stand)
        assertTrue(follow.unshieldedInStep)
        val before = mock.requests.size
        mock.failing = true
        follow.syncStarted()
        val report = wallet.sync()
        follow.synced()
        assertNull(report.error)
        assertNotNull(report.unshielded?.error)
        assertNotNull(stand.view().problem)
        assertFalse(follow.unshieldedInStep)
        assertEquals(clock.now + follow.tailReadSeconds, follow.unshieldedDueAt)
        var asked = step(follow)
        assertFalse("not before its interval", asked)
        mock.failing = false
        clock.now += follow.tailReadSeconds
        asked = step(follow)
        assertTrue(asked)
        assertNull(stand.view().problem)
        assertTrue(follow.unshieldedInStep)
        assertEquals("the sync's read that failed, and the one after it", before + 2, mock.requests.size)
    }

    // What is stored.

    /**
     * The store the Android wallet left before it read unshielded tokens (spec 00100's port of `70365fb`, with the route
     * names): its record has no such member. The Swift reads the iOS wallet's store from
     * `Fixtures/state-before-route-names.json`, whose record is an iOS property list, which this wallet cannot read; this
     * file is its Android counterpart, in the same form (each key with its bytes in hex): the same keys and files (the
     * stand-in's `commitments` and `nullifiers` at height 5), and the record as that wallet wrote it, in JSON: the
     * shielded half with its manifest of height 2, 11 entries scanned, the files at height 5, and the coin found at height
     * 2 whose nullifier is the stand-in's entry 7. Fixed bytes, so a change to how a record is written or read that an
     * earlier record no longer meets fails here.
     */
    private fun savedBefore(): MemoryStorage {
        val text = (UnshieldedTests::class.java.getResourceAsStream("/fixtures/state-before-unshielded.json")
            ?: throw java.io.FileNotFoundException("fixtures/state-before-unshielded.json")).use { it.readBytes() }.decodeToString()
        val storage = MemoryStorage()
        for ((key, value) in unwrap(JSON.value(text)["values"]?.members)) storage.write(key, Bytes.fromHex(unwrap(value.string)))
        return storage
    }

    @Test
    fun testTheRowsSavedByOneWalletAreLoadedByTheNext(): Unit = runBlocking {
        val stand = setup()
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        mock.create(3, 0, "100")
        val b = mock.create(5, 1, "40")
        mock.spend(b, 6, 0)
        val report = wallet.sync()
        assertNull(report.error)
        // Stored as a member of the wallet's record, beside the shielded half's.
        val record = WalletStateFile(storage = stand.storage, key = "${wallet.storagePrefix}/wallet.json").record
        assertEquals(half.state, record.unshielded)
        assertEquals(1L, record.unshielded?.format)
        assertEquals("mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h", record.unshielded?.address)
        assertNotNull(record.shielded)
        assertFalse("no key of its own", stand.storage.keys(prefix = "").any { it.contains("unshielded") })
        // The next session's wallet holds them with no request; whether the module is served is asked again.
        val asked = mock.requests.size
        val next = stand.reopened()
        assertEquals(half.state, next.unshielded?.state)
        assertEquals(asked, mock.requests.size)
        val view = unwrap(next.view().unshielded)
        assertEquals(7L, view.height)
        assertNull(view.served)
        assertNull(view.lastRead)
        assertEquals(listOf("$night=100/100"), sums(view))
        assertEquals(listOf(false, true), view.outputs.map { it.spent })
        // Its first read is of the changes since the height stored.
        mock.block(created = listOf(Pair("5", night)))
        val summary = next.readUnshielded()
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "changes", pages = 1, rows = 1, changed = 1, height = 8)), summary)
        assertEquals("changes since=7 200", mock.requests.lastOrNull())

        // The height the frames moved the rows to: rows a frame changed are stored at once, a height with no change of
        // the address within 30 seconds, at a save of the files, and at a stop.
        val (follow, clock) = follower(next)
        open(follow, unshielded = TopicAnswer.subscribed, at = 8)
        step(follow)
        assertTrue(follow.unshieldedInStep)
        follow.received(mock.block(created = listOf(Pair("9", night))))
        assertEquals(9L, stand.reopened().unshielded?.state?.height)
        assertEquals(next.unshielded?.state, stand.reopened().unshielded?.state)
        follow.received(mock.block())
        assertEquals(10L, next.unshielded?.state?.height)
        assertEquals("not yet", 9L, stand.reopened().unshielded?.state?.height)
        clock.now += 29
        follow.tick {}
        assertEquals("not before 30 seconds", 9L, stand.reopened().unshielded?.state?.height)
        clock.now += 2
        follow.tick {}
        assertEquals(10L, stand.reopened().unshielded?.state?.height)
        assertEquals(mock.hash(10), stand.reopened().unshielded?.state?.hash)
        follow.received(mock.block())
        assertEquals(10L, stand.reopened().unshielded?.state?.height)
        next.saveFiles()
        assertEquals(11L, stand.reopened().unshielded?.state?.height)
        follow.received(mock.block())
        next.stopFollowing()
        assertEquals(12L, stand.reopened().unshielded?.state?.height)
        assertEquals(next.unshielded?.state, stand.reopened().unshielded?.state)

        // A stored state of another address counts as none: the same wallet opened on another network.
        val preview = stand.reopened(network = "preview")
        assertEquals("mn_addr_preview19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq8xczf2", preview.unshielded?.address)
        assertEquals(emptyList<UnshieldedOutput>(), preview.unshielded?.state?.outputs)
        assertNull(preview.unshielded?.state?.height)
        assertEquals(preview.unshielded?.address, preview.unshielded?.state?.address)
        // And one of another format.
        val file = WalletStateFile(storage = stand.storage, key = "${wallet.storagePrefix}/wallet.json")
        val kept = unwrap(file.record.unshielded)
        file.update { it.copy(unshielded = it.unshielded?.copy(format = 2)) }
        val other = stand.reopened()
        assertEquals(emptyList<UnshieldedOutput>(), other.unshielded?.state?.outputs)
        assertNull(other.unshielded?.state?.height)
        assertEquals(1L, other.unshielded?.state?.format)
        file.update { it.copy(unshielded = kept) }
        assertEquals(kept, stand.reopened().unshielded?.state)

        // Forgetting the synced data drops the rows, in memory and in the store.
        val last = stand.reopened()
        last.forget()
        assertEquals(emptyList<UnshieldedOutput>(), last.unshielded?.state?.outputs)
        assertNull(last.unshielded?.state?.height)
        assertNull(stand.storage.read("${wallet.storagePrefix}/wallet.json"))
        assertEquals(emptyList<UnshieldedOutput>(), stand.reopened().unshielded?.state?.outputs)
        assertNull(stand.reopened().unshielded?.state?.height)
        assertNull(unwrap(last.view().unshielded).height)
        // The next read is of every output again.
        val whole = last.readUnshielded()
        assertEquals("outputs", whole?.read?.kind)
        assertEquals(12L, last.unshielded?.state?.height)
    }

    @Test
    fun testARecordWrittenBeforeTheUnshieldedPartOpensAndSyncs(): Unit = runBlocking {
        val storage = savedBefore()
        val keysBefore = storage.keys(prefix = "")
        val stand = setup(storage = storage, held = false)
        val mock = stand.mock
        val wallet = stand.wallet
        assertTrue("the keys are the ones this wallet reads: $keysBefore", keysBefore.all { it.startsWith("${wallet.storagePrefix}/") })
        val file = WalletStateFile(storage = storage, key = "${wallet.storagePrefix}/wallet.json")
        assertNull("written without the member", file.record.unshielded)
        assertNotNull(file.record.shielded)
        // Opened: the shielded half as it was saved, the unshielded part with nothing read yet.
        assertEquals(5L, wallet.shielded.state.filesHeight)
        assertEquals(listOf(listOf(7L)), wallet.shielded.state.coins.map { it.spentEntries })
        val half = unwrap(wallet.unshielded)
        assertNull(half.state.height)
        assertEquals(emptyList<UnshieldedOutput>(), half.state.outputs)
        assertEquals(emptyList<String>(), mock.requests)
        assertNull(stand.view().height)
        // A sync goes on from the files saved and reads the rows.
        mock.create(3, 0, "100")
        val report = wallet.sync()
        assertNull(report.error)
        assertEquals("incremental", report.kind)
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "outputs", pages = 2, rows = 1, changed = 1, height = 7)), report.unshielded)
        assertEquals(7L, wallet.shielded.state.filesHeight)
        assertArrayEquals(stand.module.file("commitments", at = 7), wallet.shielded.commitments)
        assertEquals(listOf(listOf(7L)), wallet.shielded.state.coins.map { it.spentEntries })
        // The record now holds both; the next session loads both.
        val record = WalletStateFile(storage = storage, key = "${wallet.storagePrefix}/wallet.json").record
        assertEquals(half.state, record.unshielded)
        assertEquals(7L, record.shielded?.filesHeight)
        val next = stand.reopened()
        assertEquals(half.state, next.unshielded?.state)
        assertEquals(7L, next.shielded.state.filesHeight)
        // A wallet not opened to read them leaves the record's member as it is.
        val off = setup(storage = storage, unshielded = false, held = false)
        assertNull(off.wallet.unshielded)
        val again = off.wallet.sync()
        assertNull(again.error)
        assertEquals(half.state, WalletStateFile(storage = storage, key = "${wallet.storagePrefix}/wallet.json").record.unshielded)
    }

    @Test
    fun testASaveThatFailsDuringAReadLeavesTheRowsTheHeightAndTheMarksAndIsTheReadsFailure(): Unit = runBlocking {
        val storage = FailingStorage()
        val stand = setup(storage = storage)
        val mock = stand.mock
        val wallet = stand.wallet
        val half = stand.half
        val a = mock.create(3, 0, "100")
        mock.create(5, 1, "40")
        // A first read whose rows cannot be saved keeps nothing.
        storage.failingSuffix = "/wallet.json"
        var summary = wallet.readUnshielded()
        assertEquals("every page came", listOf("outputs 200", "changes since=7 200"), mock.requests)
        assertNull(summary?.read)
        assertTrue(summary?.error ?: "no error", summary?.error?.contains("the store is full") == true)
        assertNull(half.state.height)
        assertEquals(emptyList<UnshieldedOutput>(), half.state.outputs)
        assertNull(half.lastRead)
        assertTrue(stand.view().problem?.contains("the store is full") == true)
        assertNull(storage.read("${wallet.storagePrefix}/wallet.json"))
        assertNull(stand.reopened().unshielded?.state?.height)
        // Saved, with a mark.
        storage.failingSuffix = null
        summary = wallet.readUnshielded()
        assertEquals("outputs", summary?.read?.kind)
        assertNull(stand.view().problem)
        mark(half, 1, "bb")
        half.save()
        val before = half.state
        val lastRead = half.lastRead?.read
        assertEquals(7L, before.height)
        // The chain moves; the read of the changes comes whole and its save fails: the rows, the height and the marks are
        // as before the read, in memory and in the store, and the failure is the read's.
        mock.block(created = listOf(Pair("5", night)), spent = listOf(a))
        storage.failingSuffix = "/wallet.json"
        summary = wallet.readUnshielded()
        assertEquals("changes since=7 200", mock.requests.lastOrNull())
        assertEquals(true, summary?.served)
        assertNull(summary?.read)
        assertTrue(summary?.error ?: "no error", summary?.error?.contains("the store is full") == true)
        assertEquals(before, half.state)
        assertEquals(listOf(null, "bb"), half.state.outputs.map { it.sentIn })
        assertEquals(lastRead, half.lastRead?.read)
        assertEquals(summary?.error, stand.view().problem)
        assertEquals(listOf("$night=140/100"), sums(stand.view()))
        storage.failingSuffix = null
        assertEquals(before, stand.reopened().unshielded?.state)
        // A save of the files does not write what the failed read brought.
        wallet.saveFiles()
        assertEquals(before, stand.reopened().unshielded?.state)
        // The next read takes the changes and saves them.
        summary = wallet.readUnshielded()
        assertEquals(UnshieldedSummary(served = true, read = UnshieldedRead(kind = "changes", pages = 1, rows = 2, changed = 2, height = 8)), summary)
        assertEquals(listOf(null, "bb", null), half.state.outputs.map { it.sentIn })
        assertEquals(half.state, stand.reopened().unshielded?.state)
        assertNull(stand.view().problem)
    }
}
