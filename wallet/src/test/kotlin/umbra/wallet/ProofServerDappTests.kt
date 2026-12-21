// A dApp's checks and proofs at a proof server (spec 00104, Part 4, Decision 1), against a stand-in proof server
// (OkHttp's MockWebServer) on the JVM, with the example dApp counter's circuit (`fixtures/dapp-counter.json`: its
// preimages and the page's key material) and the Rust library's bodies and readers:
//
// - a check is one `POST <base>/check`, `Content-Type: application/octet-stream`, under the base URL's path, its body
//   the library's `circuitCheckBody`; the stand-in answers as a proof server answers the counter's check (30 bytes,
//   given by the Rust lane), which `circuitCheckAnswer` reads as the counter's three skipped transcript checks;
// - a proof is one `POST <base>/prove` a body, all at once and answered in order, its body the library's
//   `circuitProveBody`, which carries the page's prover key; the stand-in's empty proof is read by
//   `circuitProofAnswer`, which does not verify it (a node does);
// - a refusal of a check names the check, the key location, the status and the server's text; an unreachable server,
//   an address that is not HTTP, and an answer over 1 MiB are refused as a transfer's proofs are (`ProofServerTests`);
// - each request is recorded in `calls`.
//
// Android's own, as the web wallet's: the iOS wallet has no proof server.

package umbra.wallet

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import umbra.client.Bytes
import uniffi.ps_client.CircuitMaterial
import uniffi.ps_client.circuitCheckAnswer
import uniffi.ps_client.circuitCheckBody
import uniffi.ps_client.circuitProofAnswer
import uniffi.ps_client.circuitProveBody
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64

/** A proof server's answer to the counter's check: `midnight:vec(option(u64)):` and three absent values. */
val counterCheckAnswer: ByteArray = Bytes.fromHex("6d69646e696768743a766563286f7074696f6e2875363429293a0c000000")

class ProofServerDappTests {
    private lateinit var standIn: StandInProofServer

    @Before
    fun start() {
        // The counter's check answer for `/check`, an empty proof for `/prove`.
        standIn = StandInProofServer { r -> MockResponse().setBody(Buffer().write(if (r.path.endsWith("/check")) counterCheckAnswer else emptyProofAnswer)) }
    }

    @After
    fun stop() {
        standIn.close()
    }

    /** The counter's circuit from the fixture. */
    private val circuit: JsonObject by lazy {
        val text = javaClass.getResourceAsStream("/fixtures/dapp-counter.json")!!.use { it.readBytes().decodeToString() }
        Json.parseToJsonElement(text).jsonObject["circuit"]!!.jsonObject
    }

    private fun field(name: String): String = circuit[name]!!.jsonPrimitive.content

    private fun base64(name: String): ByteArray = Base64.getDecoder().decode(field(name))

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** Runs `body`, which must throw a `WalletError`; its message. */
    private fun refusal(body: () -> Unit): String {
        try {
            body()
        } catch (e: WalletError) {
            return e.message ?: ""
        }
        fail("a WalletError was expected")
        return ""
    }

    @Test
    fun testACircuitsCheckAtTheServer() {
        val location = field("keyLocation")
        val body = circuitCheckBody(preimage = Bytes.fromHex(field("checkPreimage")), keyLocation = location, ir = base64("ir"))
        val server = ProofServer(standIn.base("/proof/"))
        assertEquals(standIn.base("/proof/check"), server.checkUrl.toString())
        val answer = server.check(body, location)
        assertArrayEquals(counterCheckAnswer, answer)

        assertEquals(1, standIn.received.size)
        val r = standIn.received.single()
        assertEquals("POST", r.method)
        assertEquals("/proof/check", r.path)
        assertEquals("application/octet-stream", r.contentType)
        assertEquals("the body as the library made it", sha256(body), r.sha256)
        assertEquals(listOf(location), server.calls.map { it.circuit })
        assertEquals(body.size, server.calls.single().up)
        assertEquals(counterCheckAnswer.size, server.calls.single().down)

        // The counter's check: three transcript checks, none with a value.
        val checked = circuitCheckAnswer(answer)
        assertEquals(field("checkSkips").toInt(), checked.size)
        assertTrue(checked.toString(), checked.all { it == null })
    }

    @Test
    fun testACircuitsProofAtTheServer() {
        val location = field("keyLocation")
        val proverKey = base64("proverKey")
        val material = CircuitMaterial(ir = base64("ir"), proverKey = proverKey, verifierKey = base64("verifierKey"))
        val body = circuitProveBody(
            preimage = Bytes.fromHex(field("provePreimage")), keyLocation = location,
            overwriteBindingInput = field("overwriteBindingInput"), circuit = material,
        )
        assertTrue("the body carries the page's prover key (${body.size} bytes)", body.size > proverKey.size)
        val server = ProofServer(standIn.base())
        val answers = server.proveBodies(listOf(body), listOf(location))
        assertEquals(1, answers.size)
        assertArrayEquals(emptyProofAnswer, answers.single())

        val r = standIn.received.single()
        assertEquals("POST", r.method)
        assertEquals("/prove", r.path)
        assertEquals("application/octet-stream", r.contentType)
        assertEquals(sha256(body), r.sha256)
        assertEquals(body.size, r.bytes)
        assertEquals(listOf(location), server.calls.map { it.circuit })

        // The proof as the ledger's tagged `proof`, read without verifying it.
        val proof = circuitProofAnswer(answer = answers.single(), keyLocation = location)
        assertTrue("a proof's bytes", proof.isNotEmpty())
    }

    @Test
    fun testBodiesAreAnsweredInOrder() {
        val server = ProofServer(standIn.base())
        standIn.answerWith = { _, body -> MockResponse().setBody(Buffer().write(byteArrayOf(body.size.toByte()))) }
        val answers = server.proveBodies(listOf(ByteArray(3), ByteArray(1), ByteArray(2)), listOf("a", "b", "c"))
        assertEquals(listOf(3, 1, 2), answers.map { it.single().toInt() })
        assertEquals(listOf("a", "b", "c"), server.calls.map { it.circuit })
        assertEquals(emptyList<ByteArray>(), ProofServer(standIn.base()).proveBodies(emptyList(), emptyList()))
    }

    @Test
    fun testACheckIsRefusedAsAProofIs() {
        val location = field("keyLocation")
        // A refusal names the check, the key location, the status and the server's text.
        standIn.answerWith = { _, _ -> MockResponse().setResponseCode(400).setBody("bad preimage") }
        assertEquals(
            "the proof server refused to check $location (400): bad preimage",
            refusal { ProofServer(standIn.base()).check(byteArrayOf(1), location) },
        )
        // A proof's refusal is worded as before.
        assertEquals(
            "the proof server refused to prove $location (400): bad preimage",
            refusal { ProofServer(standIn.base()).proveBodies(listOf(byteArrayOf(1)), listOf(location)) },
        )
        // An answer over 1 MiB.
        standIn.answerWith = { _, _ -> MockResponse().setBody(Buffer().write(ByteArray((1 shl 20) + 1))) }
        assertEquals(
            "the proof server's answer for $location is over 1 MiB",
            refusal { ProofServer(standIn.base()).check(byteArrayOf(1), location) },
        )
        // An address that is not HTTP, or holds a space.
        assertEquals("the proof server's address is not an http:// or https:// address", refusal { ProofServer("ftp://127.0.0.1:1").check(byteArrayOf(1), location) })
        assertEquals("the proof server's address is not an http:// or https:// address", refusal { ProofServer("http://127.0.0.1:1/a b").check(byteArrayOf(1), location) })
        // A port where nothing listens.
        val closed = ServerSocket(0).use { it.localPort }
        assertEquals(
            "the proof server at http://127.0.0.1:$closed/check is unreachable",
            refusal { ProofServer("http://127.0.0.1:$closed").check(byteArrayOf(1), location) },
        )
        // A cancelled server sends nothing more.
        val cancelled = ProofServer(standIn.base())
        cancelled.cancel()
        val before = standIn.received.size
        assertEquals("the requests to the proof server were cancelled", refusal { cancelled.check(byteArrayOf(1), location) })
        assertEquals(before, standIn.received.size)
    }
}
