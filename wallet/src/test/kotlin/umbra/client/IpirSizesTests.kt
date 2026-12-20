// The IPIR+SP sizes and the masks file (task 2.5), against vectors beyond the plan's list that hold them: the setup
// identifier of each of the 16 row counts (`vectors/setup-identifier/identifiers.json`: the 283 bytes it hashes and its
// SHA-256), and the IPIR+SP client's tables (`vectors/ipir-sp-client/`: each table's masks file, the length of each
// request and answer). Each masks file is cut into its blocks and assembled again from them, as a wallet assembles it
// from the masks route's blocks. Decoding the answers is the Rust client's (phase 1), not checked here.
// Ported from the iOS wallet's `Tests/UmbraClientTests/IpirSizesTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IpirSizesTests {
    @Test
    fun testTheSetupIdentifierOfEachRowCount() {
        val v = Vectors.json("setup-identifier/identifiers.json")
        assertEquals(IpirSp1.profileName, v["profile"]?.string)
        val setups = unwrap(v["setups"]?.array)
        assertEquals(IpirSp1.rowCounts, setups.map { it["rows"]!!.int!! })
        for (setup in setups) {
            val rows = setup["rows"]!!.int!!
            assertEquals("$rows rows: the bytes hashed", setup["hashInput"]?.string, Bytes.hex(MasksFile.setupIdentifierInput(rows = rows)))
            assertEquals("$rows rows: the identifier", setup["setupId"]?.string, Bytes.hex(MasksFile.setupIdentifier(rows = rows)))
        }
    }

    @Test
    fun testEachTablesMasksFileItsBlocksAndTheLengthsOfItsRequestsAndAnswers() {
        val v = Vectors.json("ipir-sp-client/round-trips.json")
        val tables = unwrap(v["tables"]?.array)
        assertEquals(5, tables.size)
        for (table in tables) {
            val rows = table["rows"]!!.int!!
            val cols = table["cols"]!!.int!!
            val what = "$rows × $cols"
            assertNull(what, IpirSp1.shapeProblem(rows = rows, cols = cols))
            assertEquals(what, table["setupId"]?.string, Bytes.hex(MasksFile.setupIdentifier(rows = rows)))
            val file = Vectors.bytes("ipir-sp-client/${table["masks"]!!.string!!}")
            assertEquals(what, table["masksBytes"]?.int, file.size.toLong())
            assertEquals(what, IpirSp1.masksBytes(cols = cols), file.size.toLong())
            assertEquals(what, Profile.ipirSp1.masksBytes(cols = cols) + IpirSp1.headerBytes, file.size.toLong())
            assertEquals(what, table["masksSha256"]?.string, Bytes.sha256Hex(file))
            val blocks = MasksFile.blocks(of = file, rows = rows, cols = cols)
            assertEquals(what, cols / IpirSp1.ring, blocks.size.toLong())
            assertTrue(what, blocks.all { it.size.toLong() == Profile.ipirSp1.blockMasksBytes })
            assertArrayEquals("$what: the file from its blocks", file, MasksFile.file(rows = rows, blocks = blocks))
            for (read in unwrap(table["reads"]?.array)) {
                val answer = Vectors.bytes("ipir-sp-client/${read["answer"]!!.string!!}")
                assertEquals(what, read["answerBytes"]?.int, answer.size.toLong())
                assertEquals(what, IpirSp1.responseBytes(cols = cols), answer.size.toLong())
                assertEquals(what, Profile.ipirSp1.answerBytes(cols = cols), answer.size.toLong())
                assertEquals(what, read["answerSha256"]?.string, Bytes.sha256Hex(answer))
                assertArrayEquals("$what: an answer names its setup", MasksFile.setupIdentifier(rows = rows), answer.copyOfRange(4, 36))
                assertEquals(4, ints(read["firstCells"]).size)
            }
        }
        for (request in unwrap(Vectors.json("ipir-sp-client/requests.json")["requests"]?.array)) {
            val rows = request["rows"]!!.int!!
            assertEquals(IpirSp1.requestBytes(rows = rows), request["length"]?.int)
            assertEquals(Profile.ipirSp1.requestBytes(rows = rows), request["length"]?.int)
            assertEquals(Bytes.hex(MasksFile.setupIdentifier(rows = rows)), request["setupId"]?.string)
            assertEquals("a request names its setup", request["setupId"]?.string, request["firstBytes"]!!.string!!.drop(8).take(64))
        }
    }

    @Test
    fun testTheSizesOfTheProfileAndTheRefusedShapes() {
        assertEquals(40_228L, IpirSp1.requestBytes(rows = 2048))
        assertEquals(5_700L, IpirSp1.responseBytes(cols = 2048))
        assertEquals(14_884L, IpirSp1.masksBytes(cols = 2048))
        assertEquals(4_096L, IpirSp1.rowBytes(cols = 2048))
        assertEquals(16, IpirSp1.rowCounts.size)
        assertNotNull(IpirSp1.rowsProblem(1024))
        assertNotNull(IpirSp1.colsProblem(2049))
        assertNotNull(IpirSp1.shapeProblem(rows = 32768, cols = 65536))
        assertNull(IpirSp1.shapeProblem(rows = 32768, cols = 32768))
    }
}
