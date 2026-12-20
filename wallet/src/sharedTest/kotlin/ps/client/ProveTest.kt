// One proof of each synthetic test transaction (the wallet's `TestTransactions/`, made-up keys, public): the 12 files of
// the proving material checked against the sizes and SHA-256 the library lists, held in a `ProvingMaterial`, and each
// transaction proved with `prove` and read back with `transactionHash`. Runs on the JVM (the host library) and on a
// device or emulator; the material comes from `MaterialFiles`, which each source set gives, and the test is skipped
// when none is named. It writes one `PROVE` line a transaction (its time, threads, sizes, the process's peak memory).
package ps.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.ps_client.MaterialFile
import uniffi.ps_client.ProvingMaterial
import uniffi.ps_client.prove
import uniffi.ps_client.provingMaterialFiles
import uniffi.ps_client.transactionHash
import java.security.MessageDigest

class ProveTest {
    private fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun testTransaction(kind: String): ByteArray =
        ProveTest::class.java.getResourceAsStream("/umbra/wallet/TestTransactions/$kind.unproven.bin")!!.use { it.readBytes() }

    @Test
    fun proveTheTestTransactions() {
        assumeTrue("no proving material named (${MaterialFiles.how})", MaterialFiles.available())
        val expected = provingMaterialFiles()
        assertEquals(12, expected.size)
        assertEquals(29_947_618uL, expected.sumOf { it.size })
        val files = expected.map { file ->
            val bytes = MaterialFiles.bytes(file.name)
            assertEquals(file.name, file.size, bytes.size.toULong())
            assertEquals(file.name, file.sha256, hex(MessageDigest.getInstance("SHA-256").digest(bytes)))
            MaterialFile(file.name, bytes)
        }
        val threads = minOf(Runtime.getRuntime().availableProcessors(), 8)
        ProvingMaterial(files).use { material ->
            assertEquals(expected.map { it.name }.sorted(), material.names())
            for ((kind, proofs) in listOf("zswap-transfer" to 3, "dust-spend" to 1)) {
                val unproven = testTransaction(kind)
                val start = System.nanoTime()
                val proved = prove(unproven, material, threads.toUInt())
                val ms = (System.nanoTime() - start) / 1e6
                val hash = transactionHash(proved)
                assertEquals(64, hash.length)
                assertTrue("$kind: the proved transaction is longer than the unproved one", proved.size > unproven.size)
                println(
                    "PROVE {\"platform\":\"${MaterialFiles.platform}\",\"kind\":\"$kind\",\"proofs\":$proofs,\"threads\":$threads," +
                        "\"ms\":${"%.0f".format(ms)},\"unprovenBytes\":${unproven.size},\"provedBytes\":${proved.size}," +
                        "\"peakResidentKiB\":${MaterialFiles.peakResidentKiB()}}",
                )
            }
        }
    }
}
