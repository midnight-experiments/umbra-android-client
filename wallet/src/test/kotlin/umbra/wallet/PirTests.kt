// The web wallet's `test/pir.test.ts`, case for case, over the Rust library's `PsClient`: every setup identifier of the
// profile; and a table's masks file put together from its blocks at each step, loaded by the client, and the recorded
// answers of the vector's call.
//
// The vector's requests are built from fixed randomness, and the web wallet's test hands that randomness to the client.
// The Rust library's wallet build takes no randomness from its caller (the Rust client's `request_from_randomness` is
// behind the feature `seeded-requests`, off in the mobile library, so no wallet's request can be made predictable): here
// a request is built fresh for each of the vector's rows and checked for its size, each recorded answer for its size, and
// a recorded answer, made for the vector's request and not for the fresh one, must not decode to the vector's cells.
// Decoding answers is checked end to end by every sync against the server, whose records are then checked against
// commitments and roots.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/PirTests.swift`.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.MasksFile
import umbra.client.Vectors
import umbra.client.unwrap
import uniffi.ps_client.PsClient
import uniffi.ps_client.responseBytes

class PirTests {
    /** "computes every setup identifier of the profile". */
    @Test
    fun testComputesEverySetupIdentifierOfTheProfile() {
        val setups = unwrap(Vectors.json("setup-identifier/identifiers.json")["setups"]?.array)
        assertEquals(16, setups.size)
        for (setup in setups) {
            assertEquals(setup["setupId"]?.string, Bytes.hex(MasksFile.setupIdentifier(rows = setup["rows"]!!.int!!)))
        }
    }

    /**
     * "puts a table's masks file together from its blocks and decodes the recorded answers", as far as a client with no
     * seeded request can (see the file's comment).
     */
    @Test
    fun testPutsATablesMasksFileTogetherFromItsBlocksAndTheRecordedAnswers() {
        val table = Vectors.json("ipir-sp/table.json")
        val rows = table["rows"]!!.int!!
        val build = Vectors.data("ipir-sp/block-masks-build.bin")
        val grow = Vectors.data("ipir-sp/block-masks-grow.bin")
        val blocks = listOf(build.copyOfRange(0, blockMasksBytes), build.copyOfRange(blockMasksBytes, build.size), grow)
        var refused = 0
        for (step in unwrap(table["steps"]?.array)) {
            val served = step["served"]!!.int!!
            val masks = MasksFile.file(rows = rows, blocks = blocks.take(served.toInt()))
            assertEquals(step["masksFileBytes"]?.int, masks.size.toLong())
            assertEquals(step["masksFileSha256"]?.string, Bytes.sha256Hex(masks))
            val client = PsClient(rows = rows.toUInt(), cols = (served * 2048).toUInt(), masks = masks)
            try {
                assertEquals(table["setupId"]?.string, Bytes.hex(client.setupId()))
                val answers = Vectors.data("ipir-sp/${step["answers"]!!.string!!}")
                assertEquals(step["answersSha256"]?.string, Bytes.sha256Hex(answers))
                val answerBytes = step["answerBytes"]!!.int!!
                val requests = unwrap(table["requests"]?.array)
                assertEquals(requests.size * answerBytes, answers.size.toLong())
                assertEquals(answerBytes, responseBytes(cols = (served * 2048).toUInt()).toLong())
                val reads = step["reads"]!!.array ?: listOf(step["reads"]!!)
                for ((i, request) in requests.withIndex()) {
                    val row = request["row"]!!.int!!
                    val fresh = client.request(row = row.toUInt())
                    try {
                        assertEquals(request["requestBytes"]?.int, fresh.bytes().size.toLong())
                        val recorded = answers.copyOfRange((i * answerBytes).toInt(), ((i + 1) * answerBytes).toInt())
                        val read = reads.firstOrNull { it["row"]?.int == row } ?: continue
                        val cells = runCatching { client.decode(request = fresh, answer = recorded) }.getOrNull()
                        if (cells != null) {
                            assertNotEquals("row $row: another request's answer", read["cellsSha256"]?.string, Bytes.sha256Hex(cells))
                        } else {
                            refused += 1
                        }
                    } finally {
                        fresh.close()
                    }
                }
            } finally {
                client.close()
            }
        }
        assertTrue("$refused", refused > 0)
    }
}
