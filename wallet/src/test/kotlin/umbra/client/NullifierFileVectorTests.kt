// The nullifier file vector (`vectors/nullifier-file/entries.json`): nullifiers with their entry of `file/nullifiers`
// and their 33-byte record, the file of those entries, and a wallet's coins with every position each matches and where
// the records at all of them settle it. The whole file is made again here from its stream, as UmbraDB's
// `test/private-sync/tables/nullifier-matches.test.ts` makes it (each nullifier the SHA-256 of `<stream>/<label>`, two
// sharing a coin's first 7 bytes), and compared; then each record is read back, as its 33 bytes and as the 34 bytes its
// cells decode to.
// Ported from the iOS wallet's `Tests/UmbraClientTests/NullifierFileVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NullifierFileVectorTests {
    private val stream = "nullifier entries"

    /** 32 bytes drawn from `label`. */
    private fun drawn(label: String): ByteArray = Bytes.sha256(Bytes.ascii("$stream/$label"))

    /** `nullifier`'s first 7 bytes with 25 bytes drawn from `label`: another nullifier with the same entry. */
    private fun sharing(nullifier: ByteArray, label: String): ByteArray = nullifier.copyOfRange(0, 7) + drawn(label).copyOfRange(7, 32)

    private class ChainSpend(val label: String, val nullifier: ByteArray, val height: UInt, val transactionIndex: UInt)

    @Test
    fun testTheVectorIsWhatTheFunctionsGive() {
        val v = Vectors.json("nullifier-file/entries.json")
        assertEquals(stream, v["stream"]?.string)
        val wallet = drawn("wallet coin spent")
        val twice = drawn("wallet coin unspent, its 7 bytes in the file twice")
        val never = drawn("wallet coin unspent")
        val chain = listOf(
            ChainSpend("a", drawn("a"), 3u, 0u),
            ChainSpend("another nullifier with the spent coin's 7 bytes", sharing(wallet, "shares the spent coin's"), 3u, 1u),
            ChainSpend("b", drawn("b"), 5u, 0u),
            ChainSpend("the wallet's spent coin", wallet, 8u, 2u),
            ChainSpend("c", drawn("c"), 8u, 2u),
            ChainSpend("one of two nullifiers with an unspent coin's 7 bytes", sharing(twice, "first"), 9u, 0u),
            ChainSpend("two of two nullifiers with an unspent coin's 7 bytes", sharing(twice, "second"), 12u, 4_294_967_295u),
            ChainSpend("d", drawn("d"), 4_294_967_295u, 0u),
        )
        val spent = chain.map { s ->
            j(
                "label" to j(s.label), "nullifier" to j(Bytes.hex(s.nullifier)), "height" to j(s.height.toLong()),
                "transactionIndex" to j(s.transactionIndex.toLong()), "entry" to j(Bytes.hex(nullifierEntry(s.nullifier))),
                "record" to j(Bytes.hex(nullifierRecord(s.nullifier, height = s.height, transactionIndex = s.transactionIndex))),
            )
        }
        val file = Bytes.concat(chain.map { nullifierEntry(it.nullifier) })
        val records = chain.map { nullifierRecord(it.nullifier, height = it.height, transactionIndex = it.transactionIndex) }
        val coins = listOf(
            "spent, its 7 bytes shared with an earlier entry" to wallet, "unspent, its 7 bytes in two entries of other nullifiers" to twice,
            "unspent, no entry" to never,
        ).map { (label, nullifier) ->
            val matches = nullifierMatches(file, nullifier = nullifier)
            val settled = settleNullifier(nullifier, records = matches.map { NullifierRecordAt(position = it, record = records[it.toInt()]) })
            j(
                "label" to j(label), "nullifier" to j(Bytes.hex(nullifier)), "matches" to j(matches),
                "spent" to (
                    settled?.let {
                        j("position" to j(it.position), "height" to j(it.height.toLong()), "transactionIndex" to j(it.transactionIndex.toLong()))
                    } ?: JSONValue.`null`
                    ),
            )
        }
        assertSameJSON(JSONValue.array(spent), unwrap(v["spent"]), "spent")
        assertEquals(v["file"]?.string, Bytes.hex(file))
        assertSameJSON(JSONValue.array(coins), unwrap(v["coins"]), "coins")
        assertEquals(listOf("about", "stream", "spent", "file", "coins"), v.keys)
    }

    @Test
    fun testEachRecordReadsBackFromItsBytesAndItsCells() {
        val v = Vectors.json("nullifier-file/entries.json")
        val file = Bytes.fromHex(v["file"]!!.string!!)
        val spent = unwrap(v["spent"]?.array)
        assertEquals(spent.size * nullifierEntryBytes, file.size)
        val geometry = Profile.ipirSp1.recordGeometry(recordBytes = NullifierRecordLayout.bytes.toLong())
        assertEquals(NullifierRecordLayout.cellsBytes.toLong(), geometry.cellsPerRecord * Profile.ipirSp1.cellBytes)
        for ((i, s) in spent.withIndex()) {
            val nullifier = Bytes.fromHex(s["nullifier"]!!.string!!)
            val record = Bytes.fromHex(s["record"]!!.string!!)
            assertArrayEquals(Bytes.fromHex(s["entry"]!!.string!!), file.copyOfRange(i * 7, (i + 1) * 7))
            val expected = NullifierSpend(height = s["height"]!!.int!!.toUInt(), transactionIndex = s["transactionIndex"]!!.int!!.toUInt())
            assertEquals(expected, readNullifierRecord(record, nullifier = nullifier))
            // Record i read by PIR: its 17 cells, decoded to 34 bytes, the last zero.
            val cells = recordCells(record, cells = geometry.cellsPerRecord)
            val decoded = bytesOfCells(cells)
            assertArrayEquals(record + byteArrayOf(0), decoded)
            assertEquals(expected, readNullifierRecord(decoded, nullifier = nullifier))
            assertEquals(true, nullifierMatches(file, nullifier = nullifier).contains(i.toLong()))
        }
        // The cells of a stale or mixed answer (the 34th byte not zero) are no record: settled as unread.
        val coin = unwrap(v["coins"]?.get(0))
        val nullifier = Bytes.fromHex(coin["nullifier"]!!.string!!)
        val unread = mutableListOf<Long>()
        val garbled = Bytes.fromHex(spent[3]["record"]!!.string!!) + byteArrayOf(1)
        assertNull(settleNullifier(nullifier, records = listOf(NullifierRecordAt(position = 3, record = garbled)), unread = { unread.add(it) }))
        assertEquals(listOf(3L), unread)
        assertThrowsError<RangeError> { readNullifierRecord(garbled, nullifier = nullifier) }
        // A position given twice is refused.
        val record = Bytes.fromHex(spent[3]["record"]!!.string!!)
        assertThrowsError<RangeError> {
            settleNullifier(nullifier, records = listOf(NullifierRecordAt(position = 3, record = record), NullifierRecordAt(position = 3, record = record)))
        }
    }

    @Test
    fun testTheFolderHoldsTheVectorTested() {
        assertEquals(listOf("entries.json"), Vectors.files("nullifier-file"))
    }
}
