// The `etag`s of UmbraDB's example manifests (`manifest/`): no file lies behind an example manifest, so each `etag` is
// the file etag of a file whose bytes are the label `manifest/etags.json` gives it, with the genesis, the
// `eraFirstHeight` (0 when absent) and the module of the manifest it is in, and the name. Each is computed again here
// with `fileEtag`, as UmbraDB's `test/private-sync/tables/manifest-etags.test.ts` does, and a `changes.json` case's
// recorded `ifMatch` is its new manifest's `etag` of the name.
// Ported from the iOS wallet's `Tests/UmbraClientTests/ManifestEtagsVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestEtagsVectorTests {
    private class Example(val file: String, val case: String?, val side: String?, val module: String, val text: String) {
        val key: String get() = listOfNotNull(file, case, side).joinToString(", ")
    }

    /** Every example manifest of the folder: where it is, its module and its text. */
    private fun examples(): List<Example> {
        val found = mutableListOf<Example>()
        for ((file, module) in listOf(
            "shielded-mainnet.json" to "mod-shielded", "dust-mainnet.json" to "mod-dust", "shielded-50-million.json" to "mod-shielded",
            "shielded-table-0-ahead.json" to "mod-shielded",
        )) {
            found.add(Example(file = file, case = null, side = null, module = module, text = Vectors.text("manifest/$file")))
        }
        for (c in unwrap(Vectors.json("manifest/changes.json")["cases"]?.array)) {
            for (side in listOf("copy", "now")) {
                found.add(Example(file = "changes.json", case = c["name"]!!.string!!, side = side, module = c["module"]!!.string!!, text = c[side]!!.string!!))
            }
        }
        for (c in unwrap(Vectors.json("manifest/refusals.json")["cases"]?.array)) {
            found.add(Example(file = "refusals.json", case = c["why"]!!.string!!, side = null, module = c["module"]!!.string!!, text = c["manifest"]!!.string!!))
        }
        return found.toList()
    }

    /** A manifest's names that hold an `etag`, with it: from its JSON, whatever else in it a client refuses. */
    private fun etags(text: String): Map<String, String> {
        val out = HashMap<String, String>()
        for ((name, entry) in unwrap(JSON.value(text).members)) {
            val etag = entry["etag"]?.string
            if (etag != null) out[name] = etag
        }
        return out
    }

    @Test
    fun testEachIsTheFileEtagOfItsLabelWithItsManifestsGenesisEraAndModule() {
        val given = unwrap(Vectors.json("manifest/etags.json")["manifests"]?.array)
        val rows = HashMap<String, JSONValue>()
        for (row in given) {
            val key = listOfNotNull(row["file"]?.string, row["case"]?.string, row["side"]?.string).joinToString(", ")
            rows[key] = row
        }
        var checked = 0
        for (m in examples()) {
            val row = unwrap(rows[m.key], m.key)
            val value = JSON.value(m.text)
            val genesis = unwrap(value["genesis"]?.string, m.key)
            val era = value["eraFirstHeight"]?.int ?: 0
            assertEquals(m.key, m.module, row["module"]?.string)
            assertEquals(m.key, genesis, row["genesis"]?.string)
            assertEquals(m.key, era, row["era"]?.int)
            val named = etags(m.text)
            val labelled = unwrap(row["etags"]?.members, m.key)
            assertEquals(m.key, named.keys.sorted(), labelled.map { it.first }.sorted())
            for ((name, etag) in named) {
                val entry = unwrap(row["etags"]?.get(name), "${m.key}: $name")
                val label = unwrap(entry["label"]?.string).toByteArray(Charsets.UTF_8)
                val context = FileEtagContext(genesis = genesis, era = era, module = m.module, name = name)
                assertEquals("${m.key}: $name", Bytes.sha256Hex(label), entry["contentHash"]?.string)
                assertEquals("${m.key}: $name", etag, fileEtag(context, bytes = label))
                assertEquals("${m.key}: $name", etag, entry["etag"]?.string)
                checked += 1
            }
            rows.remove(m.key)
        }
        assertEquals("entries of etags.json for no manifest", emptyList<String>(), rows.keys.sorted())
        assertEquals(357, checked)
    }

    @Test
    fun testAChangesCasesIfMatchIsItsNewManifestsEtagOfTheName() {
        var checked = 0
        for (c in unwrap(Vectors.json("manifest/changes.json")["cases"]?.array)) {
            val now = etags(c["now"]!!.string!!)
            for (n in c["expect"]?.get("names")?.array ?: emptyList()) {
                val ifMatch = n["file"]?.get("ifMatch")?.string ?: continue
                assertEquals("${c["name"]!!.string!!}: ${n["name"]!!.string!!}", now[n["name"]!!.string!!], ifMatch)
                checked += 1
            }
        }
        assertTrue(checked > 20)
    }

    @Test
    fun testALabelOneByteOtherOrTheGenesisOrEraGivesAnotherEtag() {
        val row = unwrap(Vectors.json("manifest/etags.json")["manifests"]?.array?.firstOrNull { it["file"]?.string == "dust-mainnet.json" })
        val genesis = row["genesis"]!!.string!!
        val era = row["era"]!!.int!!
        val label = row["etags"]!!["spends"]!!["label"]!!.string!!
        val etag = row["etags"]!!["spends"]!!["etag"]!!.string!!
        fun other(text: String): String = text.dropLast(1) + (if (text.endsWith("0")) "1" else "0")
        fun value(module: String, genesis: String, era: Long, label: String): String =
            fileEtag(FileEtagContext(genesis = genesis, era = era, module = module, name = "spends"), bytes = label.toByteArray(Charsets.UTF_8))
        assertEquals(etag, value("mod-dust", genesis, era, label))
        assertNotEquals(etag, value("mod-dust", genesis, era, other(label)))
        assertNotEquals(etag, value("mod-dust", other(genesis), era, label))
        assertNotEquals(etag, value("mod-dust", genesis, era + 1, label))
        assertNotEquals(etag, value("mod-shielded", genesis, era, label))
    }
}
