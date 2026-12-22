// The Rust library's Part 4 exports (spec 00104, SC-007) called through the host library on the JVM, with the example
// dApp counter (`fixtures/dapp-counter.json`: its deploy, its call, and the `increment` circuit's check and proof as
// the page hands them over) on the synthetic chain whose Dust the transfer fixture holds (`SentTransferTests`). The
// export's own tests are the Rust library's (`tests/circuits.rs`, `tests/balance.rs`); these show the bindings carry
// them. The proofs need the proving material: the system property `umbra.material`, set from UMBRA_MATERIAL, names a
// folder of its 12 files, which for the counter's proof holds `bls_midnight_2p6` too; without them those tests are
// skipped, as `UnshieldedTransferLiveTests` is.
//
// Android only: the iOS package tests reach these exports through the app.

package umbra.wallet

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.assertThrowsError
import uniffi.ps_client.CircuitMaterial
import uniffi.ps_client.MaterialFile
import uniffi.ps_client.ProvingMaterial
import uniffi.ps_client.checkCircuit
import uniffi.ps_client.checkDappBalance
import uniffi.ps_client.circuitCheckAnswer
import uniffi.ps_client.circuitLimits
import uniffi.ps_client.circuitRows
import uniffi.ps_client.isWalletCircuit
import uniffi.ps_client.parametersFile
import uniffi.ps_client.proveCircuit
import uniffi.ps_client.proveUnsealed
import uniffi.ps_client.readDappTransaction
import uniffi.ps_client.sealDappBalance

class DappExportsTests {
    private val counter: JSONValue by lazy {
        JSON.value(javaClass.getResourceAsStream("/fixtures/dapp-counter.json")!!.use { it.readBytes().decodeToString() })
    }
    private val network: String get() = counter["network"]!!.string!!
    private fun circuit(name: String): String = counter["circuit"]!![name]!!.let { it.string ?: it.int!!.toString() }
    private fun base64(name: String): ByteArray = java.util.Base64.getDecoder().decode(circuit(name))
    private val location: String get() = circuit("keyLocation")
    private val ir: ByteArray get() = base64("ir")

    /** A proof server's `/check` answer of three blocks, none held: the counter's (the Rust library's test bytes). */
    private val threeUnheld = Bytes.fromHex("6d69646e696768743a766563286f7074696f6e2875363429293a0c000000")

    @Test
    fun testTheLimitsAndTheCountersCircuitAreReadThroughTheBindings() {
        val limits = circuitLimits()
        assertEquals(15, limits.rows.toInt())
        assertEquals(4L shl 20, limits.irBytes.toLong())
        assertEquals(32L shl 20, limits.proverKeyBytes.toLong())
        assertEquals(1L shl 20, limits.verifierKeyBytes.toLong())
        assertEquals(16L shl 20, limits.preimageBytes.toLong())
        assertFalse(isWalletCircuit(location))
        assertTrue(isWalletCircuit("midnight/dust/spend"))
        assertEquals(6, circuitRows(ir).toInt())
        val parameters = parametersFile(6u)
        assertEquals("bls_midnight_2p6" to 12_676L, parameters.name to parameters.size.toLong())
        val refused = assertThrowsError<Exception> { parametersFile(16u) }
        assertTrue(refused.toString(), refused.toString().contains("a circuit of 2^16 rows is above the wallet's limit of 2^15"))
    }

    @Test
    fun testTheCountersDeployAndCallAreReadThroughTheBindings() {
        val deploy = readDappTransaction(Bytes.fromHex(counter["deploy"]!!.string!!), network)
        assertEquals(1, deploy.deploys.size)
        assertTrue(deploy.calls.isEmpty())
        val call = readDappTransaction(Bytes.fromHex(counter["call"]!!.string!!), network)
        assertTrue(call.deploys.isEmpty())
        assertEquals(1, call.calls.size)
        assertEquals(deploy.deploys[0], call.calls[0].address)
        assertEquals("increment", call.calls[0].entryPoint)
    }

    @Test
    fun testTheCountersCheckInTheAppIsTheProofServersAnswer() {
        ProvingMaterial(emptyList()).use { none ->
            val checked = checkCircuit(Bytes.fromHex(circuit("checkPreimage")), location, ir, none)
            assertEquals(circuit("checkSkips").toInt(), checked.size)
            assertEquals(circuitCheckAnswer(threeUnheld), checked)
        }
    }

    @Test
    fun testAProofOfTheCountersInputIsMadeInTheApp() {
        val folder = System.getProperty("umbra.material")?.takeIf { it.isNotEmpty() }?.let(::File)
        assumeTrue("umbra.material is not set: UMBRA_MATERIAL names the material's folder", folder != null)
        val file = File(folder, "bls_midnight_2p6")
        assumeTrue("the material's folder has no bls_midnight_2p6, the counter's parameters", file.isFile)
        ProvingMaterial(listOf(MaterialFile(name = "bls_midnight_2p6", bytes = file.readBytes()))).use { material ->
            val started = System.nanoTime()
            val proof = proveCircuit(
                Bytes.fromHex(circuit("provePreimage")), location, circuit("overwriteBindingInput"),
                CircuitMaterial(ir = ir, proverKey = base64("proverKey"), verifierKey = base64("verifierKey")), material, 2u,
            )
            assertArrayEquals("midnight:proof[v5]:".toByteArray(), proof.copyOfRange(0, 19))
            assertEquals(circuit("proofBytes").toInt(), proof.size)
            println("DAPP counter's increment: ${proof.size} bytes proved in ${"%.2f".format((System.nanoTime() - started) / 1e9)} s")
        }
    }

    @Test
    fun testTheDeploysFeeIsDraftedProvedInTheAppSealedAndChecked(): Unit = runBlocking {
        val standIn = materialStandIn()
        val folder = temporaryFolder("material-dapp")
        try {
            val store = MaterialStore(folder)
            store.download(from = "${standIn.address}/good/")
            store.material().use { material ->
                val wallet = SentTransferTests.seeded(MemoryStorage())
                val now = SentTransferTests.fixture["now"]!!.int!!.toULong()
                val deploy = Bytes.fromHex(counter["deploy"]!!.string!!)
                // The chain's ledger parameters as its server gave them (the seeded wallet keeps none of a sync).
                val draft = draftDappBalance(
                    keys = wallet.keys, dust = wallet.dust, network = wallet.network,
                    parameters = SentTransferTests.fixture["sync"]!!["parameters"]!!, transaction = deploy, night = emptyList(), now = now,
                )
                val started = System.nanoTime()
                val provedFee = try {
                    draft.withTransaction { proveUnsealed(unproven = it, material = material, threads = 4u) }
                } finally {
                    draft.clear()
                }
                val sealed = sealDappBalance(
                    transaction = deploy, provedFee = provedFee, fee = draft.review.fee, networkId = draft.network,
                    ledgerParameters = draft.ledgerParameters,
                )
                checkDappBalance(
                    keys = wallet.keys, proved = sealed.transaction, night = draft.night, networkId = draft.network,
                    ledgerParameters = draft.ledgerParameters, now = now,
                )
                assertNotNull(sealed.transaction)
                println(
                    "DAPP deploy's fee ${draft.review.fee} specks from Dust chains ${draft.review.feeChains.joinToString { "${it.chain}" }}: proved in " +
                        "${"%.2f".format((System.nanoTime() - started) / 1e9)} s, sealed (${sealed.transaction.size} bytes) and checked",
                )
                wallet.keys.close()
            }
        } finally {
            folder.deleteRecursively()
            standIn.close()
        }
    }
}
