// The date map vectors (`vectors/date-map/`), read as a client developer reads them: a worked case, a generated chain
// with days that have no block, and Mainnet's chain for both modules. The same assertions as UmbraDB's
// `test/private-sync/tables/files/date-map-vectors.test.ts`: the blocks written give the bytes, the bytes decode to T0
// and the pointers a direct scan of the blocks finds, and each lookup gives its day and pointer.
// Ported from the iOS wallet's `Tests/UmbraClientTests/DateMapVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DateMapVectorTests {
    private data class Block(val height: Long, val time: Long, val before: DateMapCounters)

    private fun blocks(v: JSONValue): List<Block> =
        v["blocks"]!!.array!!.map { b ->
            val x = ints(b)
            Block(height = x[0], time = x[1], before = DateMapCounters(x[2], x[3]))
        }

    /** The date map the writer makes of `blocks`, each step committed once its bytes are taken. */
    private fun write(blocks: List<Block>, writer: DateMapWriter = DateMapWriter()): ByteArray {
        var writer = writer
        var bytes = ByteArray(0)
        for (block in blocks) {
            val step = writer.block(time = block.time, before = block.before)
            writer = writer.commit(step)
            bytes += step.bytes
        }
        return bytes
    }

    /**
     * The pointers of `blocks` found by a direct scan, apart from the writer: for each day j up to the last block's, the
     * counters before the first block whose time is on or after T0 + 86,400 j.
     */
    private fun scanPointers(blocks: List<Block>): List<DateMapCounters> {
        val t0 = blocks[0].time
        val lastDay = blocks.maxOf { (it.time - t0) / 86_400 }
        return (0..lastDay).map { day -> blocks.first { it.time >= t0 + 86_400 * day }.before }
    }

    private fun check(name: String) {
        val v = Vectors.json("date-map/$name")
        val bytes = Bytes.fromHex(v["bytes"]!!.string!!)
        val chain = blocks(v)
        assertEquals(name, 2, v["counters"]?.array?.size)

        // Its blocks, given to the writer, make its bytes; a writer resumed from the first half's bytes makes the rest.
        assertEquals(name, v["bytes"]!!.string, Bytes.hex(write(chain)))
        val half = chain.size / 2
        val first = write(chain.subList(0, half))
        assertArrayEquals("$name: resumed", bytes, first + write(chain.subList(half, chain.size), writer = DateMapWriter.resume(first)))

        // Its bytes decode to T0 and its pointers, which a direct scan of its blocks finds too.
        val map = decodeDateMap(bytes)
        assertEquals(name, v["t0"]!!.int, map.t0)
        assertEquals(name, chain[0].time, map.t0)
        assertEquals(name, v["pointers"]!!.array!!.map { ints(it) }, map.pointers.map { it.pair })
        assertEquals(name, map.pointers, scanPointers(chain))

        // Its lookups give each date's day and pointer.
        val lookups = unwrap(v["lookups"]?.array)
        assertFalse(lookups.isEmpty())
        for (lookup in lookups) {
            val x = ints(lookup)
            val pointer = dateMapPointer(map, date = x[0])
            assertEquals("$name: lookup ${x[0]}", x.subList(1, 4), listOf(dateMapDay(map, date = x[0]), pointer.first, pointer.second))
            // The start a wallet of that date takes with no step back is the same pointer.
            val start = dateStart(t0 = map.t0, pairs = pairsOf(bytes), date = maxOf(0L, x[0]), stepBackDays = 0)
            if (x[0] >= 0) assertEquals("$name: dateStart ${x[0]}", pointer.pair, start.positions)
        }
    }

    /** The map's pairs as written (day 0 the counters, every later day their growth). */
    private fun pairsOf(bytes: ByteArray): List<List<Long>> {
        val pairs = mutableListOf<List<Long>>()
        var at = dateMapT0Bytes
        while (at < bytes.size) {
            val a = decodeLEB128(bytes, at = at)
            val b = decodeLEB128(bytes, at = a.next)
            pairs.add(listOf(a.value.toLong(), b.value.toLong()))
            at = b.next
        }
        return pairs
    }

    @Test fun testSmall() = check("small.json")

    @Test fun testGenerated() = check("generated.json")

    @Test fun testMainnetShielded() = check("mainnet-shielded.json")

    @Test fun testMainnetDust() = check("mainnet-dust.json")

    @Test
    fun testTheRecordedChain() {
        val shielded = Vectors.json("date-map/mainnet-shielded.json")
        val dust = Vectors.json("date-map/mainnet-dust.json")
        assertEquals("recorded-chain.sql", shielded["source"]?.get("query")?.string)
        assertFalse(Vectors.text("date-map/recorded-chain.sql").isEmpty())
        assertSameJSON(
            unwrap(shielded["source"]?.get("parameters")),
            j("first" to j(0), "last" to j(3_610_536), "k0" to j("zswap-output"), "k1" to j("zswap-input")),
            "the shielded source",
        )
        assertSameJSON(
            unwrap(dust["source"]?.get("parameters")),
            j("first" to j(3_346_139), "last" to j(3_610_536), "k0" to j("dust-spend-processed"), "k1" to j("dust-initial-utxo")),
            "the Dust source",
        )
        assertEquals(listOf(254, 19), listOf(shielded["pointers"]!!.array!!.size, dust["pointers"]!!.array!!.size))
        // Pointer 252 of mod-shielded holds the 38,053 outputs of the design's example manifest.
        assertEquals(listOf(38_053L, 18_900L), ints(shielded["pointers"]!![252]))
        // Mainnet's genesis is a day and a half before block 1: day 1's first block is block 1.
        assertEquals(listOf(0L, 1L), blocks(shielded).take(2).map { it.height })
        assertTrue(blocks(shielded)[1].time - shielded["t0"]!!.int!! > 86_400)
    }

    @Test
    fun testAStepBackGoesBackDaysNeverBelowDayZero() {
        val map = decodeDateMap(Bytes.fromHex(Vectors.json("date-map/small.json")["bytes"]!!.string!!))
        assertEquals(DateMapCounters(12, 300), dateMapPointer(map, date = 260_200, stepBackDays = 1))
        assertEquals(DateMapCounters(5, 2), dateMapPointer(map, date = 260_200, stepBackDays = 2))
        assertEquals(DateMapCounters(0, 0), dateMapPointer(map, date = 260_200, stepBackDays = 30))
    }

    @Test
    fun testTheFolderHoldsTheVectorsTested() {
        assertEquals(
            listOf("generated.json", "mainnet-dust.json", "mainnet-shielded.json", "recorded-chain.sql", "small.json"),
            Vectors.files("date-map"),
        )
    }
}
