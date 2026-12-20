// The table-layout vectors (`vectors/table-layout/`), read as a client developer reads them: the profile's sizes, the
// shape rule and balanced tables, where records lie, and the four worked examples. The same assertions as UmbraDB's
// `test/private-sync/tables/vectors.test.ts`, case by case.
// Ported from the iOS wallet's `Tests/UmbraClientTests/TableLayoutVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TableLayoutVectorTests {
    private val p = Profile.ipirSp1

    @Test
    fun testSizes() {
        val v = Vectors.json("table-layout/sizes.json")
        val profile = unwrap(v["profile"])
        assertSameJSON(
            j(
                "name" to j(p.name), "ring" to j(p.ring), "cellBytes" to j(p.cellBytes), "maxRows" to j(p.maxRows), "maxCells" to j(p.maxCells),
                "callRequests" to j(p.callRequests), "headerBytes" to j(p.headerBytes), "keyBytes" to j(p.keyBytes), "queryBits" to j(p.queryBits),
                "answerBits" to j(p.answerBits), "answerDigestBytes" to j(p.answerDigestBytes), "maskBits" to j(p.maskBits),
                "packingBytes" to j(p.packingBytes),
            ),
            profile, "the profile",
        )
        val shapes = unwrap(v["shapes"]?.array)
        assertTrue(shapes.size > 10)
        for (s in shapes) {
            val shape = Shape(rows = s["rows"]!!.int!!, cols = s["cols"]!!.int!!)
            assertSameJSON(
                j(
                    "rows" to j(shape.rows), "cols" to j(shape.cols), "requestBytes" to j(p.requestBytes(rows = shape.rows)),
                    "answerBytes" to j(p.answerBytes(cols = shape.cols)), "columnBlocks" to j(p.columnBlocks(cols = shape.cols)),
                    "masksBytes" to j(p.masksBytes(cols = shape.cols)), "cellsBytes" to j(p.cellsBytes(shape)), "memoryBytes" to j(p.memoryBytes(shape)),
                ),
                s, "shape ${shape.rows} × ${shape.cols}",
            )
        }
        val calls = unwrap(v["calls"]?.array)
        assertFalse(calls.isEmpty())
        for (c in calls) {
            val size = p.callSize(Shape(rows = c["rows"]!!.int!!, cols = c["cols"]!!.int!!), tables = c["tables"]!!.int!!)
            assertSameJSON(
                j("rows" to c["rows"]!!, "cols" to c["cols"]!!, "tables" to c["tables"]!!, "requests" to j(size.requests), "up" to j(size.up), "down" to j(size.down)),
                c, "call ${c.compactText}",
            )
        }
    }

    @Test
    fun testShapes() {
        val v = Vectors.json("table-layout/shapes.json")
        val records = unwrap(v["records"]?.array)
        assertFalse(records.isEmpty())
        for (r in records) {
            val a = p.tablesFor(recordBytes = r["recordBytes"]!!.int!!, records = r["records"]!!.int!!)
            assertSameJSON(
                j("recordBytes" to r["recordBytes"]!!, "records" to r["records"]!!, "tables" to j(a.tables), "rows" to j(a.rows), "cols" to j(a.cols)),
                r, "records ${r.compactText}",
            )
        }
        val nullifierBytes = namedTable(module = SyncModule.shielded, name = "nullifiers").recordBytes
        assertTrue(records.any { it["recordBytes"]?.int == nullifierBytes })
        val builds = unwrap(v["builds"]?.array)
        assertFalse(builds.isEmpty())
        for (b in builds) {
            val module = unwrap(SyncModule.fromRawValue(b["module"]!!.string!!))
            val t = namedTable(module = module, name = b["name"]!!.string!!)
            assertEquals(b["recordBytes"]!!.int, t.recordBytes)
            assertEquals(b["chunk"]!!.int, t.defaultChunk)
            val build = p.planBuild(recordBytes = t.recordBytes, entries = b["entries"]!!.int!!, chunk = b["chunk"]!!.int!!)
            assertSameJSON(
                j(
                    "module" to b["module"]!!, "name" to b["name"]!!, "recordBytes" to b["recordBytes"]!!, "entries" to b["entries"]!!, "chunk" to b["chunk"]!!,
                    "tables" to j(build.tables), "rows" to j(build.rows), "cols" to j(build.cols), "capacity" to j(build.capacity),
                ),
                b, "build ${b.compactText}",
            )
        }
    }

    @Test
    fun testPlacement() {
        val v = Vectors.json("table-layout/placement.json")
        for (r in unwrap(v["records"]?.array)) {
            val place = p.placeRecord(
                recordBytes = r["recordBytes"]!!.int!!, layout = Layout(rows = r["rows"]!!.int!!, tables = r["tables"]!!.int!!), key = r["key"]!!.int!!,
            )
            assertSameJSON(
                j(
                    "recordBytes" to r["recordBytes"]!!, "rows" to r["rows"]!!, "tables" to r["tables"]!!, "key" to j(place.key), "table" to j(place.table),
                    "index" to j(place.index), "unit" to j(place.unit), "row" to j(place.row), "slot" to j(place.slot), "firstBlock" to j(place.firstBlock),
                    "lastBlock" to j(place.lastBlock), "firstColumn" to j(place.firstColumn), "lastColumn" to j(place.lastColumn),
                ),
                r, "record ${r.compactText}",
            )
        }
        for (r in unwrap(v["recordsInTable"]?.array)) {
            val tables = r["tables"]!!.int!!
            assertEquals(ints(r["records"]), (0 until tables).map { recordsInTable(entries = r["entries"]!!.int!!, tables = tables, table = it) })
        }
        for (b in unwrap(v["blocksHoldingRecords"]?.array)) {
            assertEquals(
                b.compactText, b["blocks"]!!.int,
                p.blocksHoldingRecords(
                    recordBytes = b["recordBytes"]!!.int!!, shape = Shape(rows = b["rows"]!!.int!!, cols = b["cols"]!!.int!!), records = b["records"]!!.int!!,
                ),
            )
        }
        for (r in unwrap(v["requestsPerTable"]?.array)) {
            assertEquals(r["requests"]!!.int, p.requestsPerTable(tables = r["tables"]!!.int!!))
        }
        for (g in unwrap(v["groups"]?.array)) {
            val place = groupOf(position = g["position"]!!.int!!)
            assertSameJSON(
                j("position" to j(place.position), "group" to j(place.group), "offset" to j(place.offset), "firstByte" to j(place.firstByte), "lastByte" to j(place.lastByte)),
                g, "group of ${place.position}",
            )
        }
        for (t in unwrap(v["trees"]?.array)) {
            val size = t["treeSize"]!!.int!!
            assertSameJSON(
                j("treeSize" to j(size), "groups" to j(groupCount(treeSize = size)), "fullGroups" to j(fullGroups(treeSize = size))), t,
                "tree of $size",
            )
        }
    }

    @Test
    fun testExample1MainnetOneTable() {
        val example = unwrap(Vectors.json("table-layout/examples.json")["examples"]?.get(0))
        val c = example["commitments"]!!
        val g = p.recordGeometry(recordBytes = c["recordBytes"]!!.int!!)
        val a = p.tablesFor(recordBytes = c["recordBytes"]!!.int!!, records = c["entries"]!!.int!!)
        val at = p.placeRecord(recordBytes = c["recordBytes"]!!.int!!, layout = a.layout, key = c["key"]!!.int!!)
        assertSameJSON(
            j(
                "tables" to j(a.tables), "rows" to j(a.rows), "cols" to j(a.cols), "cellsPerRecord" to j(g.cellsPerRecord),
                "blocksPerRecord" to j(g.blocksPerRecord), "recordsPerRow" to j(g.recordsPerRow), "recordsPerBlock" to j(g.recordsPerBlock(rows = a.rows)),
                "table" to j(at.table), "index" to j(at.index), "unit" to j(at.unit), "row" to j(at.row), "slot" to j(at.slot),
                "columns" to j(listOf(at.firstColumn, at.lastColumn)), "blocks" to j(listOf(at.firstBlock, at.lastBlock)),
                "requestsPerTable" to j(p.requestsPerTable(tables = a.tables)),
            ),
            c["expect"]!!, "example 1, commitments",
        )

        val paths = example["paths"]!!
        val group = groupOf(position = paths["position"]!!.int!!)
        val pg = p.recordGeometry(recordBytes = paths["recordBytes"]!!.int!!)
        val treeSize = paths["treeSize"]!!.int!!
        val pa = p.tablesFor(recordBytes = paths["recordBytes"]!!.int!!, records = groupCount(treeSize = treeSize))
        val pat = p.placeRecord(recordBytes = paths["recordBytes"]!!.int!!, layout = pa.layout, key = group.group)
        val expect = paths["expect"]!!
        assertSameJSON(
            j(
                "group" to j(group.group), "offset" to j(group.offset), "groups" to j(groupCount(treeSize = treeSize)),
                "fullGroups" to j(fullGroups(treeSize = treeSize)), "openGroup" to j(groupCount(treeSize = treeSize) - 1), "tables" to j(pa.tables),
                "rows" to j(pa.rows), "cols" to j(pa.cols), "cellsPerRecord" to j(pg.cellsPerRecord), "blocksPerRecord" to j(pg.blocksPerRecord),
                "unit" to j(pat.unit), "row" to j(pat.row), "blocks" to j(listOf(pat.firstBlock, pat.lastBlock)),
            ),
            expect, "example 1, paths",
        )
        assertTrue(isOpenGroup(expect["openGroup"]!!.int!!, treeSize = treeSize))
    }

    @Test
    fun testExample2FiftyMillionThreeTables() {
        val example = unwrap(Vectors.json("table-layout/examples.json")["examples"]?.get(1))
        val c = example["commitments"]!!
        val recordBytes = c["recordBytes"]!!.int!!
        val entries = c["entries"]!!.int!!
        val g = p.recordGeometry(recordBytes = recordBytes)
        val a = p.tablesFor(recordBytes = recordBytes, records = entries)
        val at = p.placeRecord(recordBytes = recordBytes, layout = a.layout, key = c["key"]!!.int!!)
        val perTable = (0 until a.tables).map {
            p.blocksHoldingRecords(recordBytes = recordBytes, shape = a.shape, records = recordsInTable(entries = entries, tables = a.tables, table = it))
        }
        assertSameJSON(
            j(
                "cellsOneTable" to j(entries * g.cellsPerRecord), "tables" to j(a.tables), "rows" to j(a.rows), "cols" to j(a.cols),
                "blocksPerTable" to j(a.cols / p.ring), "recordsPerBlock" to j(g.recordsPerBlock(rows = a.rows)), "table" to j(at.table),
                "index" to j(at.index), "unit" to j(at.unit), "indexInBlock" to j(at.row * g.recordsPerRow + at.slot), "row" to j(at.row),
                "slot" to j(at.slot), "columns" to j(listOf(at.firstColumn, at.lastColumn)), "requestsPerTable" to j(p.requestsPerTable(tables = a.tables)),
                "requests" to j(p.callSize(a.shape, tables = a.tables).requests), "maskBlocks" to j(perTable.sum()),
            ),
            c["expect"]!!, "example 2, commitments",
        )

        val paths = example["paths"]!!
        val group = groupOf(position = paths["position"]!!.int!!)
        val treeSize = paths["treeSize"]!!.int!!
        val pa = p.tablesFor(recordBytes = paths["recordBytes"]!!.int!!, records = groupCount(treeSize = treeSize))
        val pat = p.placeRecord(recordBytes = paths["recordBytes"]!!.int!!, layout = pa.layout, key = group.group)
        assertSameJSON(
            j(
                "group" to j(group.group), "open" to j(isOpenGroup(group.group, treeSize = treeSize)), "tables" to j(pa.tables), "rows" to j(pa.rows),
                "cols" to j(pa.cols), "table" to j(pat.table), "index" to j(pat.index), "unit" to j(pat.unit), "row" to j(pat.row),
                "blocks" to j(listOf(pat.firstBlock, pat.lastBlock)),
            ),
            paths["expect"]!!, "example 2, paths",
        )
    }

    @Test
    fun testExample3FiftyMillionNullifiers() {
        val example = unwrap(Vectors.json("table-layout/examples.json")["examples"]?.get(2))
        val n = example["nullifiers"]!!
        assertEquals(namedTable(module = SyncModule.shielded, name = "nullifiers").recordBytes, n["recordBytes"]!!.int)
        val recordBytes = n["recordBytes"]!!.int!!
        val entries = n["entries"]!!.int!!
        val key = n["key"]!!.int!!
        val fileBytes = n["fileBytes"]!!.int!!
        val g = p.recordGeometry(recordBytes = recordBytes)
        val a = p.tablesFor(recordBytes = recordBytes, records = entries)
        val at = p.placeRecord(recordBytes = recordBytes, layout = a.layout, key = key)
        assertSameJSON(
            j(
                "entryBytes" to j(listOf(key * fileBytes, (key + 1) * fileBytes)), "tables" to j(a.tables), "rows" to j(a.rows), "cols" to j(a.cols),
                "mostPerTable" to j(p.mostRecordsPerTable(recordBytes = recordBytes)), "cellsPerRecord" to j(g.cellsPerRecord),
                "recordsPerRow" to j(g.recordsPerRow), "recordsPerBlock" to j(g.recordsPerBlock(rows = a.rows)), "table" to j(at.table),
                "index" to j(at.index), "unit" to j(at.unit), "indexInBlock" to j(at.row * g.recordsPerRow + at.slot), "row" to j(at.row),
                "slot" to j(at.slot), "columns" to j(listOf(at.firstColumn, at.lastColumn)), "requestsPerTable" to j(p.requestsPerTable(tables = a.tables)),
                "maskBlocks" to j(
                    p.blocksHoldingRecords(recordBytes = recordBytes, shape = a.shape, records = recordsInTable(entries = entries, tables = a.tables, table = 0)),
                ),
            ),
            n["expect"]!!, "example 3, nullifiers",
        )
    }

    @Test
    fun testExample4DustOnMainnet() {
        val example = unwrap(Vectors.json("table-layout/examples.json")["examples"]?.get(3))
        val f = example["firstCoins"]!!
        val g = p.recordGeometry(recordBytes = f["recordBytes"]!!.int!!)
        val a = p.tablesFor(recordBytes = f["recordBytes"]!!.int!!, records = f["entries"]!!.int!!)
        val at = p.placeRecord(recordBytes = f["recordBytes"]!!.int!!, layout = a.layout, key = f["key"]!!.int!!)
        assertSameJSON(
            j(
                "tables" to j(a.tables), "rows" to j(a.rows), "cols" to j(a.cols), "cellsPerRecord" to j(g.cellsPerRecord), "recordsPerRow" to j(g.recordsPerRow),
                "recordsPerBlock" to j(g.recordsPerBlock(rows = a.rows)), "unit" to j(at.unit), "row" to j(at.row), "slot" to j(at.slot),
                "columns" to j(listOf(at.firstColumn, at.lastColumn)),
            ),
            f["expect"]!!, "example 4, first coins",
        )

        // The Dust commitment groups at their starting shape: today's groups plus one chunk.
        val paths = example["paths"]!!
        val build = p.planBuild(recordBytes = paths["recordBytes"]!!.int!!, entries = paths["groupsToday"]!!.int!!, chunk = paths["chunk"]!!.int!!)
        val group = groupOf(position = paths["position"]!!.int!!)
        val pat = p.placeRecord(recordBytes = paths["recordBytes"]!!.int!!, layout = build.allocation.layout, key = group.group)
        assertSameJSON(
            j(
                "tables" to j(build.tables), "rows" to j(build.rows), "cols" to j(build.cols), "group" to j(group.group), "offset" to j(group.offset),
                "bytes" to j(listOf(group.firstByte, group.lastByte)), "unit" to j(pat.unit), "row" to j(pat.row),
                "blocks" to j(listOf(pat.firstBlock, pat.lastBlock)),
            ),
            paths["expect"]!!, "example 4, paths",
        )

        val gp = example["generationPaths"]!!
        val gen = groupOf(position = gp["position"]!!.int!!)
        val ga = p.tablesFor(recordBytes = gp["recordBytes"]!!.int!!, records = groupCount(treeSize = gp["treeSize"]!!.int!!))
        val gat = p.placeRecord(recordBytes = gp["recordBytes"]!!.int!!, layout = ga.layout, key = gen.group)
        assertSameJSON(
            j(
                "tables" to j(ga.tables), "rows" to j(ga.rows), "cols" to j(ga.cols), "group" to j(gen.group), "row" to j(gat.row),
                "blocks" to j(listOf(gat.firstBlock, gat.lastBlock)),
            ),
            gp["expect"]!!, "example 4, generation paths",
        )
    }

    @Test
    fun testTheFolderHoldsTheFourFilesTested() {
        assertEquals(listOf("examples.json", "placement.json", "shapes.json", "sizes.json"), Vectors.files("table-layout"))
        assertEquals(4, Vectors.json("table-layout/examples.json")["examples"]?.array?.size)
    }
}
