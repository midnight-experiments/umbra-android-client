// The two public test transactions proved at a real proof server (`ProofServer`), skipped unless `UMBRA_PROOF_SERVER`
// names one (for example `http://127.0.0.1:10671`, a `midnightntwrk/proof-server` of the chain's ledger release run on
// this machine). Only the test transactions go there: made-up keys, no wallet's secret.
//
// Each is proved and bound, and its hash read; each answer is the size of a real proof (thousands of bytes, where the
// stand-in's empty proof is 27), and the transaction proved is larger than the one with empty proofs. This does not
// verify the proofs: with `UMBRA_PROOF_SERVER_OUT` naming a folder, the proved bytes are written there
// (`<kind>.proved.bin`) for the verifiers, which are not the prover (`scripts/verify-proved.mjs`, the ledger package's
// `wellFormed`, and the Rust library's `tests/prove_server.rs`, the ledger crate's, with `PROVED_AT_SERVER` naming the
// folder). Only the figures are printed (`PROOF-SERVER-LIVE`).
// Android's own: the iOS wallet has no proof server.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.ps_client.ProofServerRequests
import uniffi.ps_client.transactionHash
import java.io.File

class ProofServerLiveTests {
    @Test
    fun testTheTestTransactionsAreProvedAtARealProofServer() {
        val base = System.getenv("UMBRA_PROOF_SERVER")
        assumeTrue("UMBRA_PROOF_SERVER names a proof server", base != null)
        val out = System.getenv("UMBRA_PROOF_SERVER_OUT")?.let { File(it).apply { mkdirs() } }
        for ((kind, count) in listOf("zswap-transfer" to 3, "dust-spend" to 1)) {
            val server = ProofServer(base!!)
            val started = System.nanoTime()
            val proved = server.prove(testTransactionBytes(kind))
            val seconds = (System.nanoTime() - started) / 1e9
            val hash = transactionHash(proved)
            assertEquals(64, hash.length)
            assertEquals("$kind: one request a proof", count, server.calls.size)
            assertTrue("$kind: answers of real proofs", server.calls.all { it.down > 1000 })
            // The same transaction bound with the stand-in's empty proofs, for its size.
            val unbound = ProofServerRequests(testTransactionBytes(kind)).use { r ->
                r.bind(testTransactionBytes(kind), List(r.count().toInt()) { emptyProofAnswer }).size
            }
            assertTrue("$kind: the proofs are in the transaction", proved.size > unbound + server.calls.sumOf { it.down } / 2)
            out?.let { File(it, "$kind.proved.bin").writeBytes(proved) }
            println(
                "PROOF-SERVER-LIVE $kind at $base: ${server.calls.size} proofs in ${"%.2f".format(seconds)} s " +
                    "(${server.calls.joinToString(", ") { "${it.circuit} ${it.up} B up, ${it.down} B down, ${"%.0f".format(it.ms)} ms" }}); " +
                    "${proved.size} bytes proved and bound, hash ${hash.take(16)}…",
            )
        }
    }
}
