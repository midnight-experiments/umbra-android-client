// The Dust commitment path vectors (`vectors/dust-commitment-path/`): a Dust chain's commitment groups at two heights
// with the paths they give, and the one call of a wallet's sync that reads every coin its walk reached. Asserted here as
// far as the vectors' own data allows without the ledger's tree hash, which the Rust library gives in phase 3: the
// manifests, each read's place, record, slot and direction bits, the siblings that need no hash (the neighbouring leaf,
// the neighbouring group's root, every empty subtree's zero), the roots against the manifest's and the ledger's, and the
// walk's call, reads and chains. What needs the hash (each group's root from its record, the other siblings, the path's
// root, the refreshed path not leading to the later root) and the Dust functions (each candidate's derived commitment)
// is listed in the plan under task 2.4, for phases 3 and 4.
// Ported from the iOS wallet's `Tests/UmbraClientTests/DustCommitmentPathVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DustCommitmentPathVectorTests {
    private fun groups(): JSONValue = Vectors.json("dust-commitment-path/groups.json")

    private fun check(): JSONValue = Vectors.json("dust-commitment-path/check.json")

    @Test
    fun testTwoHeightsTheOpenPositionReadAgainAfterItsGroupClosed() {
        val v = groups()
        assertEquals(Profile.ipirSp1.name, v["profile"]?.string)
        assertEquals(3L, v["eraFirstHeight"]?.int)
        val heights = unwrap(v["heights"]?.array)
        assertEquals(2, heights.size)
        val first = heights[0]
        val later = heights[1]
        assertEquals(listOf(false, true), first["reads"]!!.array!!.map { it["open"]!!.bool!! })
        assertEquals(listOf(false, true), later["reads"]!!.array!!.map { it["open"]!!.bool!! })
        assertEquals(first["reads"]!![1]!!["position"]!!.int, later["reads"]!![0]!!["position"]!!.int)
        assertTrue(first["reads"]!!.array!!.any { Bytes.fromHex(it["commitment"]!!.string!!)[nodeBytes - 1] != 0.toByte() })
        // Refreshed: the root moved, and the lower siblings changed as the group filled.
        val before = first["reads"]!![1]!!
        val after = later["reads"]!![0]!!
        assertNotEquals(before["root"]?.string, after["root"]?.string)
        assertNotEquals(before["siblings"]!!.array!!.take(8), after["siblings"]!!.array!!.take(8))
    }

    @Test
    fun testEachHeightTheManifestTheClosedRootsAndEachRead() {
        val v = groups()
        for (h in unwrap(v["heights"]?.array)) {
            val height = h["height"]!!.int!!
            val text = h["manifest"]!!.string!!
            val manifest = parseManifest(SyncModule.dust, text)
            assertEquals(listOf(height, v["eraFirstHeight"]!!.int), listOf(manifest.height, manifest.eraFirstHeight))
            assertEquals("the canonical text at $height", text, writeManifest(manifest))
            val entry = unwrap(manifest.names["paths"])
            assertEquals(h["ledgerRoot"]?.string, entry.root)
            val size = manifest.treeSize("paths")
            assertEquals(entry.leaves, size)
            val closedRoots = Bytes.fromHex(h["filePaths"]!!.string!!)
            assertEquals(size / groupSize * nodeBytes, closedRoots.size.toLong())
            assertEquals(manifest.fileLength("paths"), closedRoots.size.toLong())
            val openRoot = Bytes.fromHex(entry.openRoot!!)
            val roots = GroupRoots(size = size, closedRoots = closedRoots, openRoot = openRoot)
            for (read in unwrap(h["reads"]?.array)) {
                val position = read["position"]!!.int!!
                val at = "position $position at $height"
                val place = manifest.pathOf("paths", position = position)
                assertSameJSON(
                    j("group" to j(place.group), "slot" to j(place.offset), "open" to j(place.open), "table" to j(place.place.table), "row" to j(place.place.row)),
                    j("group" to read["group"]!!, "slot" to read["slot"]!!, "open" to read["open"]!!, "table" to read["table"]!!, "row" to read["row"]!!), at,
                )
                assertEquals(at, listOf(place.place.firstBlock, place.place.firstBlock + 1), ints(read["blocks"]))
                assertEquals(at, place.place.firstColumn, read["firstColumn"]!!.int)
                val record = Bytes.fromHex(read["record"]!!.string!!)
                val cells = recordCells(record)
                assertArrayEquals(record, bytesOfCells(cells))
                assertArrayEquals(
                    at, record,
                    Profile.ipirSp1.recordOfRow(recordBytes = 8192, layout = Layout(rows = entry.rows!!, tables = entry.tables!!), key = place.group, rowCells = cells),
                )
                // The slot holds the whole commitment, byte 31 included.
                val slot = place.offset.toInt()
                assertEquals(at, read["commitment"]?.string, Bytes.hex(record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes)))
                val filled = minOf(groupSize.toLong(), size - place.group * groupSize).toInt()
                assertTrue(at, record.copyOfRange(filled * nodeBytes, record.size).all { it == 0.toByte() })
                assertEquals(at, read["goesLeft"]!!.array!!.map { it.bool!! }, directions(position))
                assertEquals(at, h["ledgerRoot"]?.string, read["root"]?.string)
                assertEquals(at, entry.root, read["root"]?.string)

                // The siblings that need no hash.
                val siblings = read["siblings"]!!.array!!.map { Bytes.fromHex(it.string!!) }
                assertEquals(treeDepth, siblings.size)
                assertTrue(siblings.all { it.size == nodeBytes })
                val neighbour = slot xor 1
                val leaf = if (neighbour < filled) degrade(record.copyOfRange(neighbour * nodeBytes, (neighbour + 1) * nodeBytes)) else zeroNode()
                assertArrayEquals("$at: the neighbouring leaf", leaf, siblings[0])
                // The library's siblings, with a stand-in hash, at every level the vector's need none.
                val standIn = StandInTreeHash()
                val lower = lowerSiblings(standIn, record = record, slot = slot, filled = filled)
                assertArrayEquals("$at: the library's neighbouring leaf", siblings[0], lower.siblings[0])
                val upper = upperSiblings(standIn, roots = roots, group = place.group)
                var hashFree = 0
                for (u in 0 until upperDepth) {
                    val subtree = (place.group shr u) xor 1L
                    val firstGroup = subtree shl u
                    if (firstGroup * groupSize >= size) {
                        assertArrayEquals("$at: the empty subtree at level ${groupDepth + u}", zeroNode(), siblings[groupDepth + u])
                    } else if (u == 0) {
                        val groupRoot = if (firstGroup < size / groupSize) {
                            closedRoots.copyOfRange((firstGroup * nodeBytes).toInt(), ((firstGroup + 1) * nodeBytes).toInt())
                        } else {
                            openRoot
                        }
                        assertArrayEquals("$at: the neighbouring group's root", groupRoot, siblings[groupDepth])
                    } else {
                        continue
                    }
                    assertArrayEquals("$at: the library's sibling at level ${groupDepth + u}", siblings[groupDepth + u], upper[u])
                    hashFree += 1
                }
                assertTrue("$at: the upper siblings that need no hash", hashFree >= upperDepth - 2)
            }
        }
    }

    @Test
    fun testTheWalkAtTheHead() {
        val walk = unwrap(check()["headWalk"])
        assertEquals(listOf(13L, 775L, 13L), listOf(walk["height"], walk["leaves"], walk["spendsHeight"]).map { it?.int })
        val manifest = parseManifest(SyncModule.dust, unwrap(groups()["heights"]?.get(1)?.get("manifest")?.string))
        assertEquals(walk["leaves"]?.int, manifest.treeSize("paths"))
        val call = listOf(10L, 200, 261, 523, 773, 50, 524, 774, 90, 422, 771)
        assertEquals(listOf(call), walk["calls"]?.array?.map { ints(it) })
        checkReads(walk, call = call, manifest = manifest)
        val chains = unwrap(walk["chains"]?.array)
        assertEquals(listOf("A", "B", "C", "D"), chains.map { it["name"]!!.string!! })
        assertSameJSON(
            JSONValue.`object`(chains.map { it["name"]!!.string!! to it["dropped"]!! }),
            j("A" to j(listOf(200L, 773L)), "B" to j(emptyList<Long>()), "C" to j(listOf(422L)), "D" to j(emptyList<Long>())), "the coins dropped",
        )
        val held = walk["reads"]!!.array!!.associate { it["position"]!!.int!! to it["held"]!!.string!! }
        for (c in chains) {
            val name = c["name"]!!.string!!
            assertEquals(name, "checked", c["status"]?.string)
            val position = c["position"]!!.int!!
            assertEquals(name, listOf(position / groupSize, position % groupSize), listOf(c["group"]!!.int!!, c["slot"]!!.int!!))
            // The chain ends at a coin that passed: its slot held the commitment.
            assertEquals(name, c["commitment"]?.string, held[position])
            // Its first coin and its steps are in the call.
            assertTrue(name, (listOf(c["first"]!!.int!!) + ints(c["steps"]) + ints(c["dropped"])).all { call.contains(it) })
            assertEquals(name, position, ints(c["steps"]).lastOrNull() ?: c["first"]!!.int!!)
        }
        // A2 (523) and B2 (774) are the coins groups.json reads at height 13.
        val reads = unwrap(groups()["heights"]?.get(1)?.get("reads")?.array)
        for (read in reads) assertEquals(read["commitment"]?.string, held[read["position"]!!.int!!])
    }

    @Test
    fun testTheWalkPastTheLeaves() {
        val walk = unwrap(check()["pastLeaves"])
        assertEquals(listOf(8L, 422L, 13L), listOf(walk["height"], walk["leaves"], walk["spendsHeight"]).map { it?.int })
        assertEquals(
            listOf(listOf("A", "not-checkable", "261"), listOf("B", "not-checkable", "50"), listOf("C", "not-checkable", "90")),
            walk["chains"]!!.array!!.map { listOf(it["name"]!!.string!!, it["status"]!!.string!!, it["position"]!!.int!!.toString()) },
        )
        // One call: the first coins and the coins reached below 422; none at or past it.
        val call = listOf(10L, 200, 261, 50, 90)
        assertEquals(listOf(call), walk["calls"]?.array?.map { ints(it) })
        assertTrue(call.all { it < walk["leaves"]!!.int!! })
        checkReads(walk, call = call, manifest = null)
        // The coins both walks read held the same commitment.
        val head = check()["headWalk"]!!["reads"]!!.array!!.associate { it["position"]!!.int!! to it["held"]!!.string!! }
        for (read in walk["reads"]!!.array!!) assertEquals(head[read["position"]!!.int!!], read["held"]?.string)
        for (c in walk["chains"]!!.array!!) {
            assertEquals(head[c["position"]!!.int!!], c["commitment"]?.string)
        }
    }

    /** Each read's group and slot, in the call's order; with the manifest, the call is one full call of `paths`. */
    private fun checkReads(walk: JSONValue, call: List<Long>, manifest: Manifest?) {
        val reads = unwrap(walk["reads"]?.array)
        assertEquals(call, reads.map { it["position"]!!.int!! })
        for (read in reads) {
            val position = read["position"]!!.int!!
            assertEquals(listOf(position / groupSize, position % groupSize), listOf(read["group"]!!.int!!, read["slot"]!!.int!!))
            assertEquals(nodeBytes, Bytes.fromHex(read["held"]!!.string!!).size)
        }
        if (manifest == null) return
        val rows = call.map { position ->
            val place = manifest.pathOf("paths", position = position).place
            RowRead(table = place.table, row = place.row)
        }
        val plans = manifest.planCalls("paths", reads = rows, call = CallChoice.full, random = { 0L })
        assertEquals("every coin the walk reached, read in one padded call", 1, plans.size)
        assertEquals(Profile.ipirSp1.callRequests, plans[0].layout.requests)
    }

    @Test
    fun testTheFolderHoldsTheVectorsTestedAndTheirWriter() {
        assertEquals(listOf("check.json", "groups.json", "write-vectors.ts"), Vectors.files("dust-commitment-path"))
    }
}
