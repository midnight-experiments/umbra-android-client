// The vectors' list (`vectors/bundle.json`): every item of the specification's list of vectors has a folder that holds
// files, every file is listed with its length and SHA-256, and every writer is one of the four kinds. Checked against
// the copy vendored here: each listed file of a vendored folder has its length and SHA-256, no other file is there, and
// the folders left out are the server's own two (`scripts/vendor-umbradb-vectors.sh`).
// Ported from the iOS wallet's `Tests/UmbraClientTests/BundleTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BundleTests {
    /** The specification's list of vectors, in its words. */
    private val specificationItems = listOf(
        "Manifests with their derived values (the worked examples, the 50-million splits among them)",
        "A date map and the pointers it gives",
        "Spend-file chunks and their entries",
        "A change-log range",
        "Scan inputs and the entries that match",
        "A Dust chain's walk",
        "A group with its roots and the path it gives",
        "IPIR+SP answers for a known table and the rows they decode to",
    )

    /** The folders `scripts/vendor-umbradb-vectors.sh` leaves out: the server's. */
    private val leftOut: Set<String> = setOf("answer-at-a-height", "table-follow")

    @Test
    fun testTheEightItemsAreTheSpecificationsAndEachHasAFolderWithFiles() {
        val list = Vectors.json("bundle.json")
        val items = unwrap(list["items"]?.array)
        assertEquals(specificationItems, items.map { it["words"]!!.string!! })
        assertEquals((1L..8L).toList(), items.map { it["item"]!!.int!! })
        val folders = unwrap(list["folders"]?.array)
        for (item in items) {
            val number = item["item"]!!.int!!
            val named = item["folders"]!!.array!!.map { it.string!! }
            assertFalse("item $number", named.isEmpty())
            for (folder in named) {
                val set = unwrap(folders.firstOrNull { it["folder"]?.string == folder }, "item $number: $folder")
                assertFalse("item $number: $folder", set["files"]!!.array!!.isEmpty())
                assertTrue("item $number: $folder", ints(set["items"]).contains(number))
            }
        }
    }

    @Test
    fun testEveryFileOfAVendoredFolderHasItsLengthAndSHA256() {
        val list = Vectors.json("bundle.json")
        val folders = unwrap(list["folders"]?.array)
        val names = folders.map { it["folder"]!!.string!! }
        assertEquals(names.sorted(), names)
        assertEquals(names.size, names.toSet().size)
        assertEquals(27, names.size)
        assertEquals(113, folders.sumOf { it["files"]!!.array!!.size })
        var checked = 0
        for (folder in folders) {
            val name = folder["folder"]!!.string!!
            assertTrue(name, folder["writers"]!!.array!!.all { listOf("write-mode", "rust-example", "script", "recorded").contains(it["kind"]!!.string!!) })
            assertFalse(name, folder["readers"]!!.array!!.isEmpty())
            assertNotNull(name, folder["about"]?.string)
            val files = folder["files"]!!.array!!
            val present = Vectors.url(name).exists()
            assertEquals("$name is vendored unless it is the server's", !leftOut.contains(name), present)
            if (!present) continue
            assertEquals("$name: the files listed and no other", files.map { it["path"]!!.string!! }.sorted(), Vectors.files(name))
            for (file in files) {
                val path = "$name/${file["path"]!!.string!!}"
                val data = Vectors.data(path)
                assertEquals(path, file["bytes"]!!.int, data.size.toLong())
                assertEquals(path, file["sha256"]!!.string, Bytes.sha256Hex(data))
                checked += 1
            }
        }
        assertEquals(110, checked)
        // The vendored folder holds the listed folders, the list and its page, and nothing else.
        assertEquals(names.toSet() - leftOut + setOf("README.md", "bundle.json"), Vectors.files("").toSet())
    }

    @Test
    fun testThePageNamesTheListsTotalsAndTheVectorsTheirCommit() {
        val readme = Vectors.text("README.md")
        assertTrue(readme.contains("27 folders, 113 files."))
        val commit = File(Vectors.root, "../../../COMMIT").normalize().readText(Charsets.UTF_8)
        assertEquals("07fe26334fddd88baa6bb0a751ab09736e22d6a8", commit.trim())
    }
}
