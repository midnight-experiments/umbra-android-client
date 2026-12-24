// The NIGHT rows a dApp's fee allowance counts (spec 00105, Decisions 10 and 11), against the stand-in `mod-unshielded`
// of `StandInUnshielded.kt`; no server.
//
// - `testTheFlagAndTheBlockTimeAreKept`: a route's row keeps `registeredForDustGeneration` and its block time; a later
//   route row without them never takes them away; a topic's frame carries the flag, not the block time.
// - `testTheUnspentNightRowsAreWhatTheLibraryTakes`: one `NightOutput` per unspent NIGHT row, at its block time in
//   milliseconds rounded down (a row without one at the draft's time), its flag as held (null included); a spent row
//   and another token are left out, a row in a transfer already sent is not. A probe's rows: the probed without their
//   flag, the others with theirs or false.
// - `testWhatTheRowsLackIsReadFromTheChangesAboveTheLowest`: the block time and the flag of the unspent NIGHT rows that
//   lack one, from `changes` above the height before the lowest of them, every page, those two fields alone, saved.
// - `testARowAtHeightZeroIsReadFromEveryOutput`, `testNothingIsReadWhenNoRowLacks`.
// - `testOnlyWhatTheDraftCountsIsRead`: nothing is read when the draft counts none of the rows that lack one; else
//   from the height before the lowest it counts, and a failed read's words are chosen among the rows it counts.
// - `testAFailedReadKeepsNothingAndGivesTheWebWalletsWords`: the read fails or cannot be saved: nothing kept, and the
//   refusal in the web wallet's words (`InternalError`): the creation time while a counted row lacks its block time,
//   else whether its NIGHT generates Dust; never the address; the web wallet's names of the unshielded errors.
//
// The web wallet's `test/unshielded.test.ts` and `test/follow.test.ts` hold the same cases (`readBlockTimes`).

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON

private const val address = "mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"
private const val key = "w/wallet.json"
private val night = StandInUnshielded.night

class NightRowsTests {
    /** A wallet's rows alone over `storage`, read by a client of `mock`. */
    private class Alone(val mock: StandInUnshielded, val storage: Storage, val client: UnshieldedClient, val wallet: UnshieldedWallet)

    private fun alone(height: Long, storage: Storage = MemoryStorage()): Alone {
        val mock = StandInUnshielded(address = address, height = height)
        return Alone(
            mock = mock, storage = storage, client = UnshieldedClient(base = "http://stand-in", transport = mock),
            wallet = UnshieldedWallet(address = address, stateFile = WalletStateFile(storage = storage, key = key)),
        )
    }

    /** `row` as the wallet holds it: as a route gives it, or as a topic's frame gave it (no block time, no flag). */
    private fun held(row: ChainRow, framed: Boolean = false, generates: Boolean? = false, sentIn: String? = null): UnshieldedOutput =
        UnshieldedOutput(
            row = UnshieldedRow(
                intentHash = row.intentHash, outputNo = row.outputNo, tokenType = row.tokenType, value = row.value, height = row.height,
                txIndex = row.txIndex, blockTime = if (framed) null else StandInUnshielded.blockTime(row.height), spentHeight = null,
                spentTxIndex = null, registeredForDustGeneration = if (framed) null else generates,
            ),
            sentIn = sentIn,
        )

    /** What another session's wallet of the address loads from the record. */
    private fun stored(storage: Storage): UnshieldedStored {
        val wallet = UnshieldedWallet(address = address, stateFile = WalletStateFile(storage = storage, key = key))
        wallet.load()
        return wallet.state
    }

    /** A `NightOutput` as text: its fields, the intent hash as hex. */
    private fun text(o: uniffi.ps_client.NightOutput): String =
        "${Bytes.hex(o.intentHash)}/${o.outputNo} ${o.value} at ${o.blockTimeMs} ${o.registeredForDustGeneration}"

    @Test
    fun testTheFlagAndTheBlockTimeAreKept() {
        val t = alone(20)
        val a = t.mock.create(3, 0, "100")
        val route = held(a).row
        t.wallet.state = t.wallet.state.copy(height = 20, hash = t.mock.hash(20))
        assertEquals(1L, t.wallet.apply(listOf(route)))
        assertEquals(false, t.wallet.state.outputs[0].row.registeredForDustGeneration)
        // A later row without them (a server without `core-dust-generations`, a row read before it ran) changes nothing.
        assertEquals(0L, t.wallet.apply(listOf(route.copy(blockTime = null, registeredForDustGeneration = null))))
        assertEquals(route, t.wallet.state.outputs[0].row)
        // A row that says it now generates is taken.
        assertEquals(1L, t.wallet.apply(listOf(route.copy(registeredForDustGeneration = true))))
        assertEquals(true, t.wallet.state.outputs[0].row.registeredForDustGeneration)
        // A frame carries the flag its message gives (the stand-in's: false), and no block time.
        val frame = t.mock.block(created = listOf(Pair("40", night)))
        val message = readUnshieldedChanges(JSON.value(frame)["messages"]!!.array!!.first()["value"]!!)!!
        val applied = t.wallet.applyFrame(height = 21, hash = t.mock.hash(21), message = message)
        assertEquals(UnshieldedFrameOutcome.applied, applied.outcome)
        val created = t.wallet.state.outputs.first { it.row.key == t.mock.rows[1].key }.row
        assertNull(created.blockTime)
        assertEquals(false, created.registeredForDustGeneration)
        // The record keeps the flag, and one stored before the wallet kept it reads as null.
        t.wallet.save()
        assertEquals(t.wallet.state, stored(t.storage))
        val old = t.storage.read(key)!!.decodeToString().replace(",\"registeredForDustGeneration\":true", "").replace(",\"registeredForDustGeneration\":false", "")
        assertFalse(old.contains("registeredForDustGeneration"))
        t.storage.write(key, old.toByteArray())
        assertEquals(listOf(null, null), stored(t.storage).outputs.map { it.row.registeredForDustGeneration })
    }

    @Test
    fun testTheUnspentNightRowsAreWhatTheLibraryTakes() {
        val t = alone(20)
        val whole = t.mock.create(3, 0, "100")
        val unsaid = t.mock.create(4, 0, "200")
        val sent = t.mock.create(5, 0, "300")
        val spent = t.mock.create(6, 0, "400")
        val other = t.mock.create(7, 0, "500", tokenType = StandInUnshielded.otherToken)
        val framed = t.mock.create(8, 0, "600")
        val generating = t.mock.create(9, 0, "700")
        t.wallet.state = t.wallet.state.copy(
            outputs = listOf(
                held(whole), held(unsaid, generates = null), held(sent, sentIn = "ab".repeat(32)),
                held(spent).let { it.copy(row = it.row.copy(spentHeight = 12, spentTxIndex = 0)) }, held(other), held(framed, framed = true),
                held(generating, generates = true),
            ),
            height = 20,
        )
        // 1796083200000 + height × 6000 ms (`StandInUnshielded.blockTime`).
        assertEquals(
            listOf(
                "${whole.intentHash}/${whole.outputNo} 100 at 1796083218000 false",
                "${unsaid.intentHash}/${unsaid.outputNo} 200 at 1796083224000 null",
                "${sent.intentHash}/${sent.outputNo} 300 at 1796083230000 false",
                "${framed.intentHash}/${framed.outputNo} 600 at 1796169680000 null",
                "${generating.intentHash}/${generating.outputNo} 700 at 1796083254000 true",
            ),
            t.wallet.nightOutputs(now = 1796169680uL).map(::text),
        )
        assertArrayEquals(Bytes.fromHex(whole.intentHash), t.wallet.nightOutputs(now = 0uL)[0].intentHash)
        // A probe of the draft: the probed rows without their flag, every other with its flag or false.
        assertEquals(
            listOf("false", "false", "null", "null", "true"),
            t.wallet.nightOutputs(now = 1796169680uL, probing = setOf(sent.key, framed.key)).map { "${it.registeredForDustGeneration}" },
        )
        // A block time in milliseconds, rounded down; a time that does not read, or before 1970, is none.
        assertEquals(1796166078700L, blockTimeMilliseconds("2026-12-01T23:01:18.700Z"))
        assertEquals(1796166078700L, blockTimeMilliseconds("2026-12-01T23:01:18.7009Z"))
        assertEquals(1796166078000L, blockTimeMilliseconds("2026-12-01T23:01:18Z"))
        assertEquals(1796162478000L, blockTimeMilliseconds("2026-12-01T23:01:18+01:00"))
        assertEquals(0L, blockTimeMilliseconds("1970-01-01T00:00:00.000Z"))
        assertNull(blockTimeMilliseconds("1969-12-31T23:59:59.999Z"))
        assertNull(blockTimeMilliseconds("yesterday"))
        t.wallet.state = t.wallet.state.copy(outputs = listOf(held(whole).let { it.copy(row = it.row.copy(blockTime = "yesterday")) }))
        assertEquals(listOf("${whole.intentHash}/${whole.outputNo} 100 at 7000 false"), t.wallet.nightOutputs(now = 7uL).map(::text))
    }

    @Test
    fun testWhatTheRowsLackIsReadFromTheChangesAboveTheLowest(): Unit = runBlocking {
        val t = alone(20)
        t.mock.pageSize = 1
        val whole = t.mock.create(3, 0, "100")
        val other = t.mock.create(4, 0, "50", tokenType = StandInUnshielded.otherToken)
        val framed = t.mock.create(5, 0, "200")
        val unsaid = t.mock.create(9, 0, "300")
        // The chain spent the row a frame brought since: the read takes its block time and flag, not its spent height.
        t.mock.spend(framed, height = 15, txIndex = 0)
        val mark = "cd".repeat(32)
        t.wallet.state = t.wallet.state.copy(
            outputs = listOf(
                held(whole), held(other, framed = true), held(framed, framed = true, sentIn = mark),
                held(unsaid).let { it.copy(row = it.row.copy(registeredForDustGeneration = null)) },
            ),
            height = 20, hash = t.mock.hash(20),
        )
        assertEquals(2, fillNightRows(t.client, t.wallet))
        // Above the height before the lowest NIGHT row that lacks one (5): the rows at 5, 9 and 15's spend, a page each.
        assertEquals(listOf("changes since=4 200", "changes since=4 cursor 200"), t.mock.requests)
        assertTrue("every page is asked for at the longest the server gives: ${t.mock.wire}", t.mock.wire.all { it.endsWith("&limit=1000") })
        val rows = t.wallet.state.outputs.map { it.row }
        assertEquals(held(whole).row, rows[0])
        assertEquals("another token's row is not read", held(other, framed = true).row, rows[1])
        assertEquals(held(framed).row, rows[2])
        assertNull(rows[2].spentHeight)
        assertEquals(mark, t.wallet.state.outputs[2].sentIn)
        assertEquals(held(unsaid).row, rows[3])
        assertEquals(20L, t.wallet.state.height)
        assertEquals("saved", t.wallet.state, stored(t.storage))
        // Read again: nothing lacks.
        assertEquals(0, fillNightRows(t.client, t.wallet))
        assertEquals(2, t.mock.requests.size)
    }

    @Test
    fun testARowAtHeightZeroIsReadFromEveryOutput(): Unit = runBlocking {
        val t = alone(20)
        val genesis = t.mock.create(0, 0, "100")
        t.wallet.state = t.wallet.state.copy(outputs = listOf(held(genesis, framed = true)), height = 20, hash = t.mock.hash(20))
        assertEquals(1, fillNightRows(t.client, t.wallet))
        assertEquals(listOf("outputs 200"), t.mock.requests)
        assertTrue("every page is asked for at the longest the server gives: ${t.mock.wire}", t.mock.wire.all { it.endsWith("&limit=1000") })
        assertEquals(held(genesis).row, t.wallet.state.outputs[0].row)
    }

    @Test
    fun testNothingIsReadWhenNoRowLacks(): Unit = runBlocking {
        val t = alone(20)
        val whole = t.mock.create(3, 0, "100")
        val spent = t.mock.create(4, 0, "200")
        t.wallet.state = t.wallet.state.copy(
            outputs = listOf(held(whole), held(spent, framed = true).let { it.copy(row = it.row.copy(spentHeight = 6, spentTxIndex = 0)) }),
            height = 20,
        )
        assertEquals(0, fillNightRows(t.client, t.wallet))
        var probes = 0
        val read = readNightFields(t.client, t.wallet) { probes += 1; true }
        assertEquals(false, read.changed)
        assertNull(read.refusal)
        assertEquals("no probe either", 0, probes)
        assertEquals(emptyList<String>(), t.mock.requests)
    }

    @Test
    fun testOnlyWhatTheDraftCountsIsRead(): Unit = runBlocking {
        val t = alone(20)
        val low = t.mock.create(3, 0, "100")
        val counted = t.mock.create(5, 0, "200")
        val high = t.mock.create(9, 0, "300")
        t.wallet.state = t.wallet.state.copy(
            outputs = listOf(held(low, framed = true), held(counted, generates = null), held(high, framed = true)),
            height = 20, hash = t.mock.hash(20),
        )
        // The draft counts none of them: nothing is read.
        val none = readNightFields(t.client, t.wallet) { false }
        assertEquals(Pair(false, null), Pair(none.changed, none.refusal))
        assertEquals(emptyList<String>(), t.mock.requests)
        // It counts the row at 5: read above 4, though a row at 3 lacks its block time too.
        val probed = ArrayList<Set<String>>()
        val read = readNightFields(t.client, t.wallet) { keys -> probed.add(keys); counted.key in keys }
        assertEquals(true, read.changed)
        assertNull(read.refusal)
        assertEquals(listOf("changes since=4 200"), t.mock.requests)
        assertEquals(setOf(low.key, counted.key, high.key), probed.first())
        assertEquals(listOf(null, false, false), t.wallet.state.outputs.map { it.row.registeredForDustGeneration })
        assertEquals(held(low, framed = true).row, t.wallet.state.outputs[0].row)
        assertEquals(held(high).row, t.wallet.state.outputs[2].row)
        // The read fails: a counted row lacks only its flag, an uncounted one its block time: the flag's words.
        t.wallet.state = t.wallet.state.copy(outputs = listOf(held(low, framed = true), held(counted, generates = null), held(high)))
        t.mock.failing = true
        val failed = readNightFields(t.client, t.wallet) { keys -> counted.key in keys }
        assertEquals(ConnectorErrorCode.internalError, failed.refusal?.code)
        assertTrue(
            "${failed.refusal}",
            failed.refusal!!.reason.startsWith("whether this wallet's NIGHT the transaction registers already generates Dust could not be read: "),
        )
    }

    @Test
    fun testAFailedReadKeepsNothingAndGivesTheWebWalletsWords(): Unit = runBlocking {
        val storage = FailingStorage()
        val t = alone(20, storage = storage)
        val framed = t.mock.create(5, 0, "200")
        val unsaid = t.mock.create(9, 0, "300")
        val unsaidHeld = held(unsaid).let { it.copy(row = it.row.copy(registeredForDustGeneration = null)) }
        t.wallet.state = t.wallet.state.copy(outputs = listOf(held(framed, framed = true), unsaidHeld), height = 20, hash = t.mock.hash(20))
        t.wallet.save()
        val before = t.wallet.state
        t.mock.failing = true
        t.mock.failureNamesTheRequest = true
        // The failure of the read of `changes` above `since`, as the page is told it: its text names the request.
        suspend fun reason(since: Long): String {
            val error = try {
                t.client.changes(address = address, since = since, limit = unshieldedPageLimit)
                null
            } catch (e: Exception) {
                e
            }
            val reason = describeError(error!!).replace(address, "…")
            assertTrue(reason, reason.startsWith("ServerError: ") && reason.contains("since=$since") && !reason.contains(address))
            return reason
        }
        assertEquals(
            ConnectorError(
                ConnectorErrorCode.internalError, "the creation time of this wallet's NIGHT the transaction registers could not be read: ${reason(4)}",
            ),
            readNightFields(t.client, t.wallet) { true }.refusal,
        )
        assertEquals(before, t.wallet.state)
        // Only the flag lacking: the flag's words.
        t.wallet.state = t.wallet.state.copy(outputs = listOf(held(framed), unsaidHeld))
        t.wallet.save()
        assertEquals(
            ConnectorError(
                ConnectorErrorCode.internalError,
                "whether this wallet's NIGHT the transaction registers already generates Dust could not be read: ${reason(8)}",
            ),
            readNightFields(t.client, t.wallet) { true }.refusal,
        )
        // Read, and not saved: nothing kept.
        t.mock.failing = false
        val kept = t.wallet.state
        storage.failingSuffix = key
        val refused = readNightFields(t.client, t.wallet) { true }.refusal
        assertEquals(ConnectorErrorCode.internalError, refused?.code)
        assertEquals(
            refused?.reason,
            "whether this wallet's NIGHT the transaction registers already generates Dust could not be read: " +
                "Error: the store is full: $key was not written",
        )
        assertEquals(kept, t.wallet.state)
        storage.failingSuffix = null
        assertNull(readNightFields(t.client, t.wallet) { true }.refusal)
        assertEquals(false, t.wallet.state.outputs[1].row.registeredForDustGeneration)
        // The unshielded routes' own errors carry the web wallet's names: a server without the module, one behind.
        t.wallet.state = t.wallet.state.copy(outputs = listOf(unsaidHeld))
        t.mock.served = false
        assertEquals(
            "whether this wallet's NIGHT the transaction registers already generates Dust could not be read: " +
                "NotServed: the server does not serve mod-unshielded (unshielded/changes answered 404)",
            readNightFields(t.client, t.wallet) { true }.refusal?.reason,
        )
        t.mock.served = true
        t.mock.height = 5
        val ahead = readNightFields(t.client, t.wallet) { true }.refusal?.reason ?: ""
        assertTrue(
            ahead,
            ahead.startsWith(
                "whether this wallet's NIGHT the transaction registers already generates Dust could not be read: " +
                    "SinceAhead: the server has not reached height 8, the height the wallet's unshielded outputs are synced to",
            ),
        )
    }
}
