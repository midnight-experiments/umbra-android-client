// A public file's `etag` (`files/FileEtag.kt`) against UmbraDB's vectors: every row of `file-etag/etags.json` (the
// bytes hashed and the etag, the rows that differ from another in one field), and the test chains' vectors that carry
// an `etag`: the fixture chain's `commitments`, the spend file at each height, the first-coins map and its change log,
// and `generation-paths` with the manifest that names it. The running hash gives what a hash of the whole gives.
// Ported from the iOS wallet's `Tests/UmbraClientTests/FileEtagVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class FileEtagVectorTests {
    private fun hex(value: JSONValue?): ByteArray = Bytes.fromHex(unwrap(value?.string))

    @Test
    fun testEveryRowOfTheEtagVectors() {
        val v = Vectors.json("file-etag/etags.json")
        assertEquals(fileEtagDomain, v["domain"]?.string)
        val rows = unwrap(v["rows"]?.array)
        assertEquals(18, rows.size)
        val etags = HashMap<String, String>()
        val names = HashSet<String>()
        for (row in rows) {
            val label = row["label"]!!.string!!
            val context = FileEtagContext(genesis = row["genesis"]!!.string!!, era = row["era"]!!.int!!, module = row["module"]!!.string!!, name = row["name"]!!.string!!)
            val bytes = hex(row["bytes"])
            assertEquals(label, row["contentHash"]?.string, Bytes.sha256Hex(bytes))
            assertArrayEquals(label, hex(row["hashed"]), fileEtagInput(context, contentHash = Bytes.sha256(bytes)))
            assertEquals(label, row["etag"]?.string, fileEtag(context, bytes = bytes))
            assertEquals(label, row["etag"]?.string, fileEtag(context, contentHash = hex(row["contentHash"])))
            // The running hash, fed in two parts, gives the same.
            var running = ContentHash(bytes.copyOfRange(0, bytes.size / 2))
            running = running.append(bytes.copyOfRange(bytes.size / 2, bytes.size))
            assertEquals(label, bytes.size.toLong(), running.count)
            assertEquals(label, row["etag"]?.string, fileEtag(context, hash = running))
            etags[label] = row["etag"]!!.string!!
            if (row["differsFrom"] == null) names.add("${context.module} ${context.name}")
        }
        // Every file name of both modules.
        assertEquals(
            setOf(
                "mod-shielded commitments", "mod-shielded nullifiers", "mod-shielded paths", "mod-shielded date-map", "mod-dust spends",
                "mod-dust spends-chunks", "mod-dust paths", "mod-dust generation-paths", "mod-dust first-coins", "mod-dust first-coins-changes",
                "mod-dust date-map",
            ),
            names,
        )
        // A row that differs from another in one field has another etag.
        for (row in rows) {
            val from = row["differsFrom"]?.string ?: continue
            assertNotNull(row["differsIn"]?.string)
            assertNotEquals(row["label"]!!.string!!, unwrap(etags[from]), etags[row["label"]!!.string!!])
        }
        assertEquals("no two rows share an etag", etags.size, etags.values.toSet().size)
    }

    @Test
    fun testTheFixtureChainsCommitmentsAtEachHeight() {
        val v = Vectors.json("commitments-file/fixture-chain.json")
        val genesis = unwrap(v["genesis"]?.string)
        var running = ContentHash()
        var before = ByteArray(0)
        for (h in unwrap(v["heights"]?.array)) {
            val file = hex(h["file"])
            assertEquals(
                "height ${h["height"]!!.int!!}", h["etag"]?.string,
                fileEtag(genesis = genesis, era = 0, module = "mod-shielded", name = "commitments", bytes = file),
            )
            // The file only grows: the running hash takes the new bytes alone.
            val held = minOf(before.size, file.size)
            assertArrayEquals(before, file.copyOfRange(0, held))
            running = running.append(file.copyOfRange(held, file.size))
            assertEquals(h["etag"]?.string, fileEtag(genesis = genesis, era = 0, module = "mod-shielded", name = "commitments", hash = running))
            before = file
        }
    }

    @Test
    fun testTheSpendFileAtEachHeight() {
        val v = Vectors.json("dust-spends/file.json")
        val context = FileEtagContext(genesis = unwrap(v["genesis"]?.string), era = unwrap(v["eraFirstHeight"]?.int), module = "mod-dust", name = "spends")
        val heights = unwrap(v["heights"]?.array)
        assertFalse(heights.isEmpty())
        for (h in heights) {
            assertEquals("height ${h["height"]!!.int!!}", h["etag"]?.string, fileEtag(context, contentHash = hex(h["contentHash"])))
        }
    }

    @Test
    fun testTheFirstCoinsMapAndItsChangeLogAtEachHeight() {
        val v = Vectors.json("first-coins/fixture-world.json")
        val genesis = unwrap(v["genesis"]?.string)
        val era = unwrap(v["era"]?.int)
        for (h in unwrap(v["heights"]?.array)) {
            val height = h["height"]!!.int!!
            assertEquals(
                "the map at $height", h["mapEtag"]?.string,
                fileEtag(genesis = genesis, era = era, module = "mod-dust", name = "first-coins", bytes = hex(h["map"])),
            )
            assertEquals(
                "the change log at $height", h["changesEtag"]?.string,
                fileEtag(genesis = genesis, era = era, module = "mod-dust", name = "first-coins-changes", bytes = hex(h["changes"])),
            )
        }
    }

    @Test
    fun testTheGenerationPathsFileAndItsManifest() {
        val v = Vectors.json("dust-generation-path/groups.json")
        for (h in unwrap(v["heights"]?.array)) {
            val manifest = parseManifest(SyncModule.dust, unwrap(h["manifest"]?.string))
            val era = unwrap(manifest.eraFirstHeight)
            val etag = fileEtag(genesis = manifest.genesis, era = era, module = "mod-dust", name = "generation-paths", bytes = hex(h["fileGenerationPaths"]))
            assertEquals("height ${h["height"]!!.int!!}", h["etag"]?.string, etag)
            assertEquals(manifest.names["generation-paths"]?.etag, etag)
        }
    }

    @Test
    fun testOneByteGenesisOrEraChangedGivesAnotherEtag() {
        val bytes = ByteArray(200) { it.toByte() }
        val context = FileEtagContext(genesis = "ab".repeat(32), era = 7, module = "mod-dust", name = "spends")
        val etag = fileEtag(context, bytes = bytes)
        val changed = bytes.copyOf()
        changed[199] = (changed[199].toInt() xor 1).toByte()
        assertNotEquals(etag, fileEtag(context, bytes = changed))
        assertNotEquals(etag, fileEtag(FileEtagContext(genesis = "ac".repeat(32), era = 7, module = "mod-dust", name = "spends"), bytes = bytes))
        assertNotEquals(etag, fileEtag(FileEtagContext(genesis = context.genesis, era = 8, module = "mod-dust", name = "spends"), bytes = bytes))
    }

    @Test
    fun testWhatTheServerRefusesIsRefused() {
        val genesis = "00".repeat(32)
        val hash = ByteArray(32)
        for (context in listOf(
            FileEtagContext(genesis = "AB".repeat(32), era = 0, module = "mod-dust", name = "spends"),
            FileEtagContext(genesis = "00".repeat(31), era = 0, module = "mod-dust", name = "spends"),
            FileEtagContext(genesis = genesis, era = -1, module = "mod-dust", name = "spends"),
            FileEtagContext(genesis = genesis, era = maxSafeInteger + 1, module = "mod-dust", name = "spends"),
            FileEtagContext(genesis = genesis, era = 0, module = "Mod-dust", name = "spends"),
            FileEtagContext(genesis = genesis, era = 0, module = "mod-dust", name = "-spends"),
            FileEtagContext(genesis = genesis, era = 0, module = "mod-dust", name = ""),
            FileEtagContext(genesis = genesis, era = 0, module = "mod-dust", name = "a".repeat(65)),
        )) {
            assertThrowsError<RangeError>("$context") { fileEtag(context, contentHash = hash) }
        }
        fileEtag(FileEtagContext(genesis = genesis, era = 0, module = "mod-dust", name = "a".repeat(64)), contentHash = hash)
        assertThrowsError<RangeError> { fileEtag(FileEtagContext(genesis = genesis, era = 0, module = "mod-dust", name = "spends"), contentHash = hash.copyOfRange(0, 31)) }
    }
}
