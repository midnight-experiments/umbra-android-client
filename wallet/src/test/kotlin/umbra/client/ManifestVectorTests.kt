// The manifest vectors (`vectors/manifest/`), beyond the plan's list and read by the port all the same (the calls
// vectors are computed from these manifests): each manifest's derived values, single entries, where the spend file is
// read from, the date map's starts, a group's halves, the nullifier records, what a wallet reads again since its copy,
// and the manifests a client refuses. The same assertions as UmbraDB's
// `test/private-sync/tables/manifest-vectors.test.ts`, case by case.
// Ported from the iOS wallet's `Tests/UmbraClientTests/ManifestVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ManifestVectorTests {
    private val modules: Map<String, SyncModule> = mapOf(
        "shielded-mainnet.json" to SyncModule.shielded, "shielded-50-million.json" to SyncModule.shielded,
        "shielded-table-0-ahead.json" to SyncModule.shielded, "dust-mainnet.json" to SyncModule.dust,
    )

    /** Swift's `UInt32(_:)`: the value as 32 bits, refused when it does not fit. */
    private fun uint32(value: Long): UInt {
        assertTrue("$value fits 32 bits", value in 0..0xffff_ffffL)
        return value.toUInt()
    }

    @Test
    fun testTheManifestsReadAndWrittenAgain() {
        for ((file, module) in modules) {
            val text = Vectors.text("manifest/$file")
            val m = parseManifest(module, text)
            // The vector files are written indented; the canonical text is the same value, compact.
            assertEquals(file, JSON.value(text), JSON.value(writeManifest(m)))
            assertEquals(file, m, parseManifest(module, writeManifest(m)))
        }
    }

    @Test
    fun testDerivedEachManifestsFilesTablesGroupsAndMasks() {
        val v = Vectors.json("manifest/derived.json")
        val manifests = unwrap(v["manifests"]?.array)
        assertEquals(4, manifests.size)
        for (entry in manifests) {
            val file = entry["manifest"]!!.string!!
            val m = vectorManifest(SyncModule.fromRawValue(entry["module"]!!.string!!)!!, file)
            val names = entry["names"]!!.array!!
            assertEquals(file, m.presentNames, names.map { it["name"]!!.string!! })
            for (n in names) {
                val name = n["name"]!!.string!!
                val what = "$file $name"
                val d = describeName(m.module, name)
                if (d.fileBytes != null) {
                    assertSameJSON(j("entries" to j(m.fileEntries(name)), "bytes" to j(m.fileLength(name))), n["file"]!!, what)
                } else if (d.chunkEntries != null) {
                    val s = m.spendChunks()
                    assertSameJSON(
                        j(
                            "entries" to j(s.entries), "chunks" to j(s.chunks), "fullChunks" to j(s.fullChunks), "openEntries" to j(s.openEntries),
                            "indexBytes" to j(s.indexBytes),
                        ),
                        n["file"]!!, what,
                    )
                } else {
                    assertSameJSON(j("entries" to j(m.fileEntries(name))), n["file"]!!, what)
                }
                if (d.tree != null) {
                    val g = m.groupsOf(name)
                    assertSameJSON(
                        j(
                            "treeSize" to j(g.treeSize), "groups" to j(g.groups), "fullGroups" to j(g.fullGroups),
                            "openGroup" to (g.openGroup?.let { j(it) } ?: JSONValue.`null`),
                        ),
                        n["groups"]!!, what,
                    )
                } else {
                    assertNull(what, n["groups"])
                }
                if (tableOfName(d) == null) {
                    assertNull(what, n["table"])
                    continue
                }
                val t = m.tablesOf(name)
                val ks = (0 until t.tables).toList()
                val s = m.setupInputs(name, table = 0)
                val call = m.callOf(name)
                assertSameJSON(
                    j(
                        "tables" to j(t.tables), "rows" to j(t.rows), "cols" to j(t.cols), "records" to j(t.records),
                        "cellsPerRecord" to j(t.geometry.cellsPerRecord), "blocksPerRecord" to j(t.geometry.blocksPerRecord),
                        "recordsPerRow" to j(t.geometry.recordsPerRow), "recordsPerBlock" to j(t.recordsPerBlock),
                        "recordsPerTable" to j(ks.map { m.recordsIn(name, table = it) }),
                        "blocksHoldingRecords" to j(ks.map { m.blocksHolding(name, table = it) }),
                        "call" to j("tables" to j(call.tables), "requestsPerTable" to j(call.requestsPerTable), "requests" to j(call.requests)),
                        "setup" to j(
                            "profile" to j(s.profile.name), "rows" to j(s.rows), "seedHex" to j(Bytes.hex(s.seed)), "snapshotHex" to j(Bytes.hex(s.snapshot)),
                        ),
                    ),
                    n["table"]!!, what,
                )
            }
            assertEquals(file, entry["masks"]!!.array!!.map { it.string!! }, m.masksToDownload().map { it.route })
            if (m.module == SyncModule.shielded) {
                assertEquals(file, entry["nullifierReadMasks"]!!.array!!.map { it.string!! }, m.nullifierReadMasks().map { it.route })
            } else {
                assertNull(file, entry["nullifierReadMasks"])
            }
            // Every table of a name lists every block the route serves, 0 to cols / ring − 1.
            val routes = (entry["masks"]!!.array!! + (entry["nullifierReadMasks"]?.array ?: emptyList())).map { it.string!! }
            for (n in names.filter { it["table"] != null }) {
                val table = n["table"]!!
                for (k in 0 until table["tables"]!!.int!!) {
                    if (table["records"]!!.int!! <= 0) continue
                    val blocks = routes.filter { it.split("/")[2] == n["name"]!!.string!! && it.split("/")[3].toLongOrNull() == k }
                        .map { it.split("/")[4].toLong() }
                    assertEquals("$file ${n["name"]!!.string!!} table $k", (0 until table["cols"]!!.int!! / m.profile.ring).toList(), blocks)
                }
            }
        }
        val ahead = unwrap(manifests.firstOrNull { it["manifest"]?.string == "shielded-table-0-ahead.json" })
        assertEquals(listOf(20L, 19L, 19L), ints(ahead["names"]!![0]!!["table"]!!["blocksHoldingRecords"]))
        assertEquals(60, ahead["masks"]!!.array!!.filter { it.string!!.contains("/commitments/") }.size)
    }

    @Test
    fun testDerivedEntriesTheSpendFileAndTheDateMapsStarts() {
        val v = Vectors.json("manifest/derived.json")
        for (r in unwrap(v["entryRanges"]?.array)) {
            val file = r["manifest"]!!.string!!
            val m = vectorManifest(modules[file]!!, file)
            assertEquals(r.compactText, r["bytes"]!!, j(m.entryRange(r["name"]!!.string!!, entry = r["entry"]!!.int!!)))
        }
        val spend = unwrap(v["spendEntries"])
        val dust = vectorManifest(SyncModule.dust, spend["manifest"]!!.string!!)
        for (e in unwrap(spend["entries"]?.array)) {
            val s = dust.spendEntry(e["entry"]!!.int!!)
            assertSameJSON(j("entry" to j(s.entry), "chunk" to j(s.chunk), "indexBytes" to j(s.indexBytes), "skip" to j(s.skip)), e, e.compactText)
        }
        val dates = unwrap(v["datePointers"])
        val t0 = dates["t0"]!!.int!!
        val pairs = dates["pairs"]!!.array!!.map { ints(it) }
        for (c in unwrap(dates["cases"]?.array)) {
            val start = dateStart(t0 = t0, pairs = pairs, date = c["date"]!!.int!!, stepBackDays = c["stepBackDays"]!!.int!!)
            assertSameJSON(
                j("date" to c["date"]!!, "stepBackDays" to c["stepBackDays"]!!, "day" to j(start.day), "positions" to j(start.positions)), c, c.compactText,
            )
        }
        val empty = dates["empty"]!!
        val start = dateStart(t0 = t0, pairs = emptyList(), date = empty["date"]!!.int!!, stepBackDays = empty["stepBackDays"]!!.int!!)
        assertSameJSON(
            j("date" to empty["date"]!!, "stepBackDays" to empty["stepBackDays"]!!, "day" to j(start.day), "positions" to j(start.positions)), empty, "no pair",
        )
    }

    @Test
    fun testDerivedAGroupsHalves() {
        val halves = unwrap(Vectors.json("manifest/derived.json")["groupHalves"])
        val leafBlocks = unwrap(halves["leafBlocks"]?.array)
        assertTrue(leafBlocks.size >= 5)
        for (v in leafBlocks) {
            val file = v["manifest"]!!.string!!
            val p = vectorManifest(modules[file]!!, file).pathOf(v["name"]!!.string!!, position = v["position"]!!.int!!)
            assertSameJSON(
                j(
                    "manifest" to v["manifest"]!!, "name" to v["name"]!!, "position" to v["position"]!!, "group" to j(p.group), "offset" to j(p.offset),
                    "table" to j(p.place.table), "blocks" to j(listOf(p.place.firstBlock, p.place.lastBlock)), "leafBlock" to j(p.leafBlock),
                ),
                v, v.compactText,
            )
        }
        val newLeaves = unwrap(halves["newLeaves"]?.array)
        assertTrue(newLeaves.size >= 8)
        for (v in newLeaves) {
            val file = v["manifest"]!!.string!!
            val leaves = ints(v["leaves"])
            assertEquals(
                v.compactText, v["masks"]!!.array!!.map { it.string!! },
                vectorManifest(modules[file]!!, file).blocksOfLeaves(v["name"]!!.string!!, leaves[0] until leaves[1]).map { it.route },
            )
        }
    }

    @Test
    fun testDerivedNullifierRecords() {
        val records = unwrap(Vectors.json("manifest/derived.json")["nullifierRecords"])
        for (r in unwrap(records["records"]?.array)) {
            val nullifier = Bytes.fromHex(r["nullifierHex"]!!.string!!)
            assertEquals(r["entryHex"]?.string, Bytes.hex(nullifierEntry(nullifier)))
            assertEquals(
                r["recordHex"]?.string,
                Bytes.hex(nullifierRecord(nullifier, height = uint32(r["height"]!!.int!!), transactionIndex = uint32(r["transactionIndex"]!!.int!!))),
            )
        }
        val reads = unwrap(records["reads"]?.array)
        assertTrue(reads.any { it["found"]?.isNull == true })
        assertEquals(
            listOf(false, true),
            reads.filter { it["recordHex"]!!.string!!.length == 2 * NullifierRecordLayout.cellsBytes }.map { it["refused"]?.bool == true },
        )
        for (r in reads) {
            val record = Bytes.fromHex(r["recordHex"]!!.string!!)
            val nullifier = Bytes.fromHex(r["nullifierHex"]!!.string!!)
            if (r["refused"]?.bool == true) {
                assertThrowsError<RangeError>(r.compactText) { readNullifierRecord(record, nullifier = nullifier) }
            } else {
                val found = readNullifierRecord(record, nullifier = nullifier)
                assertSameJSON(
                    found?.let { j("height" to j(it.height.toLong()), "transactionIndex" to j(it.transactionIndex.toLong())) } ?: JSONValue.`null`,
                    r["found"]!!, r.compactText,
                )
            }
        }
    }

    /** `changesSince`'s answer as `JSON.stringify` writes the TypeScript's. */
    private fun json(c: Changes): JSONValue {
        fun part(p: MaskPart): JSONValue = j("name" to j(p.name), "table" to j(p.table), "block" to j(p.block), "route" to j(p.route))
        fun file(f: FileRead): JSONValue = when (f) {
            is FileRead.entries -> j(
                "kind" to j("entries"), "entries" to JSONValue.array(f.entries.map { j(it) }), "bytes" to JSONValue.array(f.bytes.map { j(it) }),
                "ifMatch" to j(f.ifMatch),
            )
            is FileRead.chunks -> j(
                "kind" to j("chunks"), "from" to j(f.from), "chunk" to j(f.chunk), "indexBytes" to j(f.indexBytes), "skip" to j(f.skip),
                "ifMatch" to j(f.ifMatch),
            )
            is FileRead.whole -> j("kind" to j("whole"), "ifMatch" to j(f.ifMatch))
        }
        val top = mutableListOf<Pair<String, JSONValue>>()
        c.restart?.let { top.add("restart" to j(it.rawValue)) }
        top.add("dropped" to JSONValue.array(c.dropped.map { j(it) }))
        top.add(
            "names" to JSONValue.array(
                c.names.map { n ->
                    val members = mutableListOf("name" to j(n.name), "why" to j(n.why.rawValue))
                    n.file?.let { members.add("file" to file(it)) }
                    members.add("masks" to JSONValue.array(n.masks.map { part(it) }))
                    JSONValue.`object`(members.toList())
                },
            ),
        )
        return JSONValue.`object`(top.toList())
    }

    /** The masks a wallet holds after it applies `changesSince(copy, now)` to those it downloaded at `copy`. */
    private fun heldAfter(copy: Manifest, now: Manifest): Set<String> {
        val c = changesSince(copy = copy, now = now)
        val held = HashMap<String, MutableSet<String>>()
        val key = { p: MaskPart -> "${p.name}/${p.table}/${p.block}" }
        if (c.restart == null) for (p in copy.masksToDownload()) held.getOrPut(p.name) { HashSet() }.add(key(p))
        for (name in c.dropped) held.remove(name)
        for (n in c.names) {
            if (n.why != ChangeReason.updated) held[n.name] = HashSet()
            for (p in n.masks) held.getOrPut(n.name) { HashSet() }.add(key(p))
        }
        return held.values.fold(HashSet<String>()) { all, set -> all.apply { addAll(set) } }
    }

    @Test
    fun testChangesWhatAWalletReadsAgain() {
        val cases = unwrap(Vectors.json("manifest/changes.json")["cases"]?.array)
        assertTrue(cases.size >= 15)
        for (c in cases) {
            val what = c["name"]!!.string!!
            val module = SyncModule.fromRawValue(c["module"]!!.string!!)!!
            val copy = parseManifest(module, c["copy"]!!.string!!)
            val now = parseManifest(module, c["now"]!!.string!!)
            assertEquals(what, c["copy"]?.string, writeManifest(copy))
            assertEquals(what, c["now"]?.string, writeManifest(now))
            assertSameJSON(json(changesSince(copy = copy, now = now)), c["expect"]!!, what)
            // Whatever was recorded, a wallet that applies it ends with the masks a fresh wallet downloads.
            assertEquals(what, now.masksToDownload().map { "${it.name}/${it.table}/${it.block}" }.toSet(), heldAfter(copy, now))
        }
    }

    @Test
    fun testRefusalsEachManifestIsRefusedTheProblemNamedInItsField() {
        val cases = unwrap(Vectors.json("manifest/refusals.json")["cases"]?.array)
        assertTrue(cases.size >= 20)
        for (c in cases) {
            val why = c["why"]!!.string!!
            val field = c["field"]!!.string!!
            try {
                parseManifest(SyncModule.fromRawValue(c["module"]!!.string!!)!!, c["manifest"]!!.string!!)
                fail("$why: accepted")
            } catch (error: ManifestError) {
                assertTrue("$why: ${error.message}", error.issues.any { it.contains(field) })
            }
        }
    }

    /**
     * `vectors/dust-generations/era.json`: a test chain whose ledger changes from 8 to 9 at height 10; per height, not
     * ready before the fork, then the Dust manifest of the era, which a wallet reads and writes again byte for byte.
     */
    @Test
    fun testTheDustEraVector() {
        val v = Vectors.json("dust-generations/era.json")
        assertEquals(small.name, v["profile"]?.string)
        val era = unwrap(v["eraFirstHeight"]?.int)
        val heights = unwrap(v["heights"]?.array)
        assertEquals(
            listOf("not-ready", "not-ready", "not-ready", "10", "11", "12", "13"),
            heights.map { if (it["notReady"]?.bool == true) "not-ready" else it["height"]!!.int!!.toString() },
        )
        var before: Manifest? = null
        for (h in heights) {
            if (h["notReady"]?.bool == true) {
                assertTrue(h["height"]!!.int!! < era)
                continue
            }
            val text = h["manifest"]!!.string!!
            val m = parseManifest(SyncModule.dust, text, profiles = listOf(small))
            assertEquals(listOf<Long?>(h["height"]!!.int!!, era), listOf(m.height, m.eraFirstHeight))
            assertTrue(m.oldestHeight >= era)
            assertEquals(text, writeManifest(m, profiles = listOf(small)))
            before?.let { assertNull("one era from $era on", changesSince(copy = it, now = m).restart) }
            before = m
        }
    }

    @Test
    fun testTheWorkedExamples() {
        val v = Vectors.json("manifest/examples.json")
        val examples = unwrap(v["examples"]?.array)
        assertEquals(4, examples.size)
        for (example in examples) {
            val file = example["manifest"]!!.string!!
            val m = vectorManifest(SyncModule.fromRawValue(example["module"]!!.string!!)!!, file)
            for ((key, x) in example.members!!) {
                if (x.members == null || x["expect"] == null) continue
                val name = key
                val expect = x["expect"]!!
                val t = m.tablesOf(name)
                val isGroup = t.layout == TableLayout.groups
                val at = x["position"]?.int ?: x["key"]?.int ?: x["index"]?.int ?: x["entry"]?.int
                val position = unwrap(at, "$file $key: ${x.compactText}")
                val recordKey = if (isGroup) position / groupSize else position
                val place = m.placeKey(name, key = recordKey)
                val computed = HashMap<String, JSONValue>(
                    mapOf(
                        "tables" to j(t.tables), "rows" to j(t.rows), "table" to j(place.table), "index" to j(place.index), "unit" to j(place.unit),
                        "row" to j(place.row), "slot" to j(place.slot), "columns" to j(listOf(place.firstColumn, place.lastColumn)),
                        "blocks" to j(listOf(place.firstBlock, place.lastBlock)), "blocksHoldingRecords" to j(m.blocksHolding(name, table = place.table)),
                        "requestsPerTable" to j(m.profile.requestsPerTable(tables = t.tables)), "cellsOneTable" to j(t.records * t.geometry.cellsPerRecord),
                    ),
                )
                if (isGroup) {
                    val p = m.pathOf(name, position = position)
                    computed["group"] = j(p.group)
                    computed["offset"] = j(p.offset)
                    computed["fileEntries"] = j(p.fileEntries)
                    computed["open"] = j(p.open)
                    computed["openGroup"] = p.openGroup?.let { j(it) } ?: JSONValue.`null`
                    computed["leafBlock"] = j(p.leafBlock)
                    computed["leafBytes"] = j(p.leafBytes)
                } else if (describeName(m.module, name).fileBytes != null) {
                    computed["entryBytes"] = j(m.entryRange(name, entry = position))
                }
                // Each field the example records equals the derivation's.
                for ((field, value) in expect.members!!) {
                    val mine = computed[field] ?: throw AssertionError("$file $key: no derivation of $field")
                    assertSameJSON(mine, value, "$file $key $field")
                }
            }
        }
        for (s in unwrap(v["mainnetShapes"]?.get("shapes")?.array)) {
            val module = SyncModule.fromRawValue(s["module"]!!.string!!)!!
            val file = if (module == SyncModule.shielded) "shielded-mainnet.json" else "dust-mainnet.json"
            val m = vectorManifest(module, file)
            val name = s["name"]!!.string!!
            val t = m.tablesOf(name)
            val a = m.profile.tablesFor(recordBytes = t.recordBytes, records = t.records)
            assertSameJSON(j("module" to s["module"]!!, "name" to s["name"]!!, "tables" to j(a.tables), "rows" to j(a.rows), "cols" to j(a.cols)), s, s.compactText)
        }
    }
}
