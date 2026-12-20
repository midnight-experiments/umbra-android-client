// The record formats (task 2.3) against the vectors that hold them, beyond the plan's list: the commitments file's
// entries and the read records (`commitments-file/entries.json`, `read-record/`), the Dust spend file's chunks, the
// ranges a returning wallet reads, the file and its index, and a wallet's walk (`dust-spends/`), and the first coins'
// map entries, records, change log and rows (`first-coins/`). Asserted as far as the formats go: what the ledger
// computes from them (a coin's nonce, commitment and generation leaf, a Dust nullifier, which candidate the commitment
// check keeps) is asserted with the Rust library in the wallet's `DustTests`.
// Ported from the iOS wallet's `Tests/UmbraClientTests/RecordFormatsVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordFormatsVectorTests {
    private fun hex(value: JSONValue?): ByteArray = Bytes.fromHex(unwrap(value?.string))

    @Test
    fun testTheCommitmentsFilesEntries() {
        val v = Vectors.json("commitments-file/entries.json")
        assertEquals(commitmentEntryBytes.toLong(), v["entryBytes"]?.int)
        val outputs = unwrap(v["outputs"]?.array)
        assertTrue(outputs.any { it["evidence"]?.string == "none" })
        for (o in outputs) {
            val ciphertext = if (o["ciphertext"]!!.isNull) null else hex(o["ciphertext"])
            val entry = commitmentEntry(ciphertext = ciphertext)
            assertEquals(o["entry"]?.string, Bytes.hex(entry))
            val parts = commitmentEntryParts(entry)
            assertSameJSON(
                parts?.let { j("point" to j(Bytes.hex(it.point)), "tag" to j(Bytes.hex(it.tag))) } ?: JSONValue.`null`, o["parts"]!!,
                "position ${o["treeIndex"]!!.int!!}",
            )
        }
    }

    @Test
    fun testTheReadRecords() {
        val v = Vectors.json("read-record/records.json")
        assertEquals(readRecordBytes.toLong(), v["recordBytes"]?.int)
        val all = unwrap(v["outputs"]?.array) + unwrap(v["fixtureChain"]?.array)
        assertEquals(50, all.size)
        for (o in all) {
            val commitment = hex(o["commitment"])
            val ciphertext = if (o["ciphertext"]!!.isNull) null else hex(o["ciphertext"])
            val record = readRecord(commitment = commitment, ciphertext = ciphertext)
            assertEquals("position ${o["position"]!!.int!!}", o["record"]?.string, Bytes.hex(record))
            val parts = readRecordParts(record)
            assertArrayEquals(commitment.copyOfRange(0, 16), parts.commitment)
            assertEquals(ciphertext == null, parts.elements == null)
            val elements = parts.elements
            if (ciphertext != null && elements != null) {
                // With the ciphertext's own six elements as the pads, each message is zero and each element is
                // rebuilt as its pad: elements 1 to 5 whole (the field arithmetic and the bytes kept, not a decryption).
                val whole = rebuildElements(shortened = elements, pads = ciphertext.copyOfRange(32, ciphertext.size))
                assertArrayEquals("position ${o["position"]!!.int!!}: elements 1 to 5 rebuilt", ciphertext.copyOfRange(64, 224), whole)
            }
        }
        val rows = Vectors.json("read-record/rows.json")
        val entry = rows["commitments"]!!
        val layout = Layout(rows = entry["rows"]!!.int!!, tables = entry["tables"]!!.int!!)
        val position = rows["position"]!!.int!!
        val place = Profile.ipirSp1.placeRecord(recordBytes = readRecordBytes.toLong(), layout = layout, key = position)
        assertSameJSON(
            j(
                "table" to j(place.table), "index" to j(place.index), "block" to j(place.firstBlock), "row" to j(place.row), "slot" to j(place.slot),
                "firstColumn" to j(place.firstColumn), "lastColumn" to j(place.lastColumn),
            ),
            rows["place"]!!, "the place",
        )
        val cells = recordCells(hex(rows["cells"]))
        assertEquals(entry["cols"]!!.int!!, cells.size.toLong())
        val record = Profile.ipirSp1.recordOfRow(recordBytes = readRecordBytes.toLong(), layout = layout, key = position, rowCells = cells)
        assertEquals(rows["record"]?.string, Bytes.hex(record))
        assertEquals(all.firstOrNull { it["source"]?.string == "fixture chain" && it["position"]?.int == position }?.get("record")?.string, rows["record"]?.string)
        for (example in unwrap(rows["examples"]?.array)) {
            val p = Profile.ipirSp1.placeRecord(
                recordBytes = readRecordBytes.toLong(), layout = Layout(rows = example["rows"]!!.int!!, tables = example["tables"]!!.int!!),
                key = example["position"]!!.int!!,
            )
            assertSameJSON(
                j(
                    "table" to j(p.table), "index" to j(p.index), "block" to j(p.firstBlock), "row" to j(p.row), "slot" to j(p.slot),
                    "firstColumn" to j(p.firstColumn), "lastColumn" to j(p.lastColumn),
                ),
                example["place"]!!, example["what"]!!.string!!,
            )
        }
    }

    @Test
    fun testTheSpendChunksAndTheirRefusals() {
        val v = Vectors.json("dust-spends/chunks.json")
        for (c in unwrap(v["chunks"]?.array)) {
            val name = c["name"]!!.string!!
            val bytes = hex(c["bytes"])
            assertEquals(name, c["sha256"]?.string, Bytes.sha256Hex(bytes))
            val chunk = decodeSpendChunk(bytes)
            assertEquals(name, listOf(c["first"]!!.int!!, c["firstHeight"]!!.int!!, c["count"]!!.int!!), listOf(chunk.first, chunk.firstHeight, chunk.count))
            val entries = (0 until chunk.count).map { spendChunkEntry(chunk, it) }
            assertSameJSON(
                JSONValue.array(
                    entries.map { e ->
                        j("prefix" to j(Bytes.hex(e.prefix)), "declaredTime" to j(e.declaredTime), "fee" to j(e.fee.description), "position" to j(e.position))
                    },
                ),
                c["entries"]!!, name,
            )
            val l = spendChunkLayout(bytes)
            assertSameJSON(
                j(
                    "magicAndHeader" to j(l.magicAndHeader), "prefixes" to j(l.prefixes), "feeList" to j(l.feeList), "times" to j(l.times),
                    "fees" to j(l.fees), "positions" to j(l.positions), "total" to j(l.total), "listedFees" to j(l.listedFees),
                    "feesByPlace" to j(l.feesByPlace),
                ),
                c["layout"]!!, "$name: layout",
            )
            assertEquals(name, bytes.size.toLong(), spendChunkEnd(bytes, at = 0).end)
            // Each entry's prefix is found where it is.
            for ((i, e) in entries.withIndex()) assertTrue(name, findSpendPrefix(chunk, prefix = e.prefix).contains(i.toLong()))
        }
        val refusals = unwrap(v["refusals"]?.array)
        assertEquals(7, refusals.size)
        for (r in refusals) {
            assertThrowsError<RangeError>(r["name"]!!.string!!) { decodeSpendChunk(hex(r["bytes"])) }
        }
    }

    @Test
    fun testTheRangesAReturningWalletReads() {
        for (r in unwrap(Vectors.json("dust-spends/ranges.json")["ranges"]?.array)) {
            val name = r["name"]!!.string!!
            val bytes = hex(r["bytes"])
            val chunk = r["chunk"]!!.int!!
            val reason = r["refused"]?.string
            if (reason != null) {
                val error = assertThrowsError<RangeError>(name) { decodeSpendChunks(bytes, chunk = chunk) }
                // The reason the vector gives, in the decoder's words: the entry a range begins at, or the short chunk.
                val message = error.message
                val numbers = reason.split(Regex("[^\\p{N}]+")).filter { it.isNotEmpty() }
                assertTrue("$name: $message", numbers.all { message.contains(it) })
            } else {
                val decoded = decodeSpendChunks(bytes, chunk = chunk)
                assertSameJSON(JSONValue.array(decoded.map { j("first" to j(it.first), "count" to j(it.count)) }), r["decoded"]!!, name)
            }
        }
    }

    @Test
    fun testTheFileAndItsIndexAtEachHeight() {
        val v = Vectors.json("dust-spends/file.json")
        for (h in unwrap(v["heights"]?.array)) {
            val height = h["height"]!!.int!!
            val chunks = h["chunks"]!!.array!!
            val index = hex(h["index"])
            val starts = chunks.map { ints(it["range"])[0] }
            assertEquals("the index at $height", starts, spendIndexStarts(index))
            for (k in starts.indices) {
                assertEquals(
                    "the index from chunk $k at $height", starts.subList(k, starts.size),
                    spendIndexStarts(index.copyOfRange(8 * k, index.size), firstChunk = k.toLong()),
                )
                assertArrayEquals(index.copyOfRange(8 * k, 8 * k + 8), spendIndexEntry(start = starts[k]))
            }
            assertEquals("$height", h["entries"]!!.int!!, chunks.sumOf { it["count"]!!.int!! })
            assertEquals("$height", h["bytes"]!!.int!!, ints(chunks.last()["range"])[1] + 1)
            assertTrue("$height", chunks.dropLast(1).all { it["count"]!!.int!! == spendChunkEntries })
            assertEquals((0 until chunks.size).map { it * spendChunkEntries }, chunks.map { it["first"]!!.int!! })
            assertEquals(
                "where the full chunks end at $height", chunks.dropLast(1).lastOrNull()?.let { ints(it["range"])[1] + 1 } ?: 0L, h["mark"]!!.int!!,
            )
            if (chunks.size == 1) assertEquals("a file of one chunk is that chunk", chunks[0]["sha256"]?.string, h["contentHash"]?.string)
        }
    }

    @Test
    fun testAWalletsWalkThroughTheSpendFile() {
        val v = Vectors.json("dust-spends/walk.json")
        val chunks = decodeSpendChunks(hex(v["file"]))
        assertEquals(1, chunks.size)
        val chunk = chunks[0]
        assertEquals(v["entries"]?.int, chunk.count)
        assertEquals(v["prefixes"]!!.array!!.map { it.string!! }, (0 until chunk.count).map { Bytes.hex(spendChunkEntry(chunk, it).prefix) })
        val falseMatches = v["falseMatches"]!!.array!!.groupBy { it["of"]!!.string!!.take(1) }.mapValues { (_, list) -> list.map { it["entry"]!!.int!! } }
        for (c in unwrap(v["chains"]?.array)) {
            val name = c["name"]!!.string!!
            val kept = c["kept"]!!.array!!
            val dropped = ints(c["dropped"])
            val matched = HashSet<Long>()
            for ((s, search) in c["searches"]!!.array!!.withIndex()) {
                val found = findSpendPrefix(chunk, prefix = hex(search["prefix"]), from = search["from"]!!.int!!)
                matched.addAll(found)
                if (s == 0) {
                    // The first search starts at the first entry whose position is above the first coin's.
                    val firstAbove = chunk.positions.indexOfFirst { it > c["firstCoinPosition"]!!.int!! }
                    val from = if (firstAbove >= 0) firstAbove.toLong() else chunk.count
                    assertEquals(name, from, search["from"]?.int)
                }
            }
            // Every entry a search matched was kept or dropped, and nothing else was.
            assertEquals(name, (kept.map { it["entry"]!!.int!! } + dropped).toSet(), matched)
            // A kept entry gives the coin at its position.
            for (k in kept) assertEquals(name, k["position"]!!.int!!, chunk.positions[k["entry"]!!.int!!.toInt()])
            // The dropped entries are the false matches of the chain's owner.
            assertEquals(name, (falseMatches[name.take(1)] ?: emptyList()).toSet(), dropped.toSet())
        }
    }

    @Test
    fun testTheFirstCoinsMapEntriesRecordsAndChangeLog() {
        val v = Vectors.json("first-coins/records.json")
        val firstCoins = unwrap(v["firstCoins"]?.array)
        for (f in firstCoins) {
            val owner = hex(f["owner"])
            val record = hex(f["record"])
            assertEquals(f["mapEntry"]?.string, Bytes.hex(firstCoinMapEntry(owner = owner)))
            assertEquals(
                listOf(FirstCoinMatch(index = f["index"]!!.int!!, key = 0)),
                firstCoinMatches(hex(f["mapEntry"]), keys = listOf(owner), first = f["index"]!!.int!!),
            )
            val parts = firstCoinRecordParts(record)
            assertArrayEquals("the record written again from its parts", record, firstCoinRecord(parts))
            assertEquals(Bytes.readLittleEndian(record, at = 48, count = 4), parts.position)
        }
        for (u in unwrap(v["updates"]?.array)) {
            val index = u["index"]!!.int!!
            val spentTime = swiftUInt64(u["spentTime"]!!.string!!)!!
            assertEquals(u["change"]?.string, Bytes.hex(firstCoinChange(index = index, spentTime = spentTime)))
            assertEquals(u["spentBytes"]?.string, Bytes.hex(spentTimeBytes(spentTime)))
            assertEquals(listOf(FirstCoinChange(index = index, spentTime = spentTime)), firstCoinChanges(hex(u["change"])))
            assertEquals(emptyList<FirstCoinChange>(), firstCoinChangesOf(hex(u["change"]), indexes = setOf(index + 1)))
        }
        val s = unwrap(v["spentInPlace"])
        val spentTime = swiftUInt64(s["spentTime"]!!.string!!)!!
        val before = hex(s["before"])
        assertEquals(s["after"]?.string, Bytes.hex(withSpentTime(before, spentTime = spentTime)))
        assertArrayEquals(before, withSpentTime(hex(s["after"]), spentTime = null))
        assertNull(firstCoinRecordParts(before).spentTime)
        assertEquals(spentTime, firstCoinRecordParts(hex(s["after"])).spentTime)
        assertEquals(s["change"]?.string, Bytes.hex(firstCoinChange(index = s["index"]!!.int!!, spentTime = spentTime)))
        // The initial value above 2^64 of this coin is read as a 128-bit value, not cut.
        assertTrue(firstCoinRecordParts(before).initialValue > Unsigned128(0uL))
    }

    @Test
    fun testTheFirstCoinsRow() {
        val v = Vectors.json("first-coins/rows.json")
        val index = unwrap(v["index"]?.int)
        val records = mutableListOf<ByteArray>()
        for (h in unwrap(v["heights"]?.array)) {
            val entry = h["entry"]!!
            val layout = Layout(rows = entry["rows"]!!.int!!, tables = entry["tables"]!!.int!!)
            val place = Profile.ipirSp1.placeRecord(recordBytes = firstCoinRecordBytes.toLong(), layout = layout, key = index)
            assertSameJSON(
                j(
                    "table" to j(place.table), "row" to j(place.row), "slot" to j(place.slot), "block" to j(place.firstBlock),
                    "columns" to j(listOf(place.firstColumn, place.lastColumn)),
                ),
                h["place"]!!, "the place at ${h["height"]!!.int!!}",
            )
            val cells = recordCells(hex(h["cells"]))
            assertEquals(entry["cols"]!!.int!!, cells.size.toLong())
            val record = Profile.ipirSp1.recordOfRow(recordBytes = firstCoinRecordBytes.toLong(), layout = layout, key = index, rowCells = cells)
            assertEquals(h["record"]?.string, Bytes.hex(record))
            records.add(record)
        }
        // The second height rewrote bytes 60 to 63 only: the Night was spent.
        assertArrayEquals(records[0].copyOfRange(0, 60), records[1].copyOfRange(0, 60))
        assertNull(firstCoinRecordParts(records[0]).spentTime)
        assertNotNull(firstCoinRecordParts(records[1]).spentTime)
    }
}
