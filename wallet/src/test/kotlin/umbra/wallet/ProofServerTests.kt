// A transfer's proofs at a proof server (`ProofServer`), against a stand-in proof server (OkHttp's MockWebServer) on
// the JVM, with the two public test transactions and the Rust library's `ProofServerRequests`:
//
// - the requests are the web wallet's: one `POST <base>/prove` a proof, `Content-Type: application/octet-stream`, each
//   body the payload the web wallet's ledger package makes for the same proof (`fixtures/proof-server-requests.json`,
//   made by `scripts/proof-server-requests.mjs` with `@midnightntwrk/ledger-v9` 1.0.1, the web wallet's), in the order
//   the ledger asks for them, under the base URL's path;
// - the answers are bound into the proved transaction; a refusal names the circuit, the status and the server's text
//   when it is text, and the answer's size when it is not; an unreachable server, an address that is not HTTP or holds
//   a control character, an answer that is not a proof or is over 1 MiB, and a redirect are refused;
// - each request is sent once: no redirect is followed, with any client given, and a `503` with `Retry-After: 0` is
//   not sent again;
// - a cancellation ends the requests under way at once;
// - in the prover (`Prover`), a request at a proof server is not refused for the room the system reports (the memory
//   rule), which is never read for it, where the same request in the app is; a cancellation while it proves ends it at
//   once; one cancelled while it waits sends nothing; one that fails lets the next request prove.
//
// The stand-in's proofs are empty: binding does not verify them (`ProofServerLiveTests` proves at a real server).
// Android's own: the iOS wallet has no proof server.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import uniffi.ps_client.PsException
import uniffi.ps_client.transactionHash
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** The stand-in's answer: `midnight:proof-versioned:`, version 1 and an empty proof (pinned by the Rust library's test). */
val emptyProofAnswer: ByteArray =
    "6d69646e696768743a70726f6f662d76657273696f6e65643a0100".chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** A test transaction's unproved bytes (public: made-up keys). */
fun testTransactionBytes(kind: String): ByteArray =
    TestTransaction::class.java.getResourceAsStream("/umbra/wallet/TestTransactions/$kind.unproven.bin")!!.use { it.readBytes() }

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** One request the stand-in received: what `ProofServerTests` checks of it. */
data class ProveRequest(val method: String, val path: String, val contentType: String?, val sha256: String, val bytes: Int)

/**
 * A stand-in proof server: each request recorded and answered by `answer` (by default with an empty proof), or by
 * `answerWith` when set, which is given the body too.
 */
class StandInProofServer(var answer: (ProveRequest) -> MockResponse = { MockResponse().setBody(Buffer().write(emptyProofAnswer)) }) {
    val server = MockWebServer()
    val received = java.util.Collections.synchronizedList(ArrayList<ProveRequest>())
    var answerWith: ((ProveRequest, ByteArray) -> MockResponse)? = null

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readByteArray()
                val r = ProveRequest(request.method ?: "", request.path ?: "", request.getHeader("Content-Type"), sha256(body), body.size)
                received.add(r)
                return answerWith?.invoke(r, body) ?: answer(r)
            }
        }
        server.start()
    }

    fun base(path: String = "/"): String = server.url(path).toString()

    /** Waits until `count` requests arrived; fails after 10 s. */
    fun waitFor(count: Int) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (received.size < count) {
            if (System.nanoTime() > deadline) fail("$count requests expected, ${received.size} arrived in 10 s")
            Thread.sleep(10)
        }
    }

    fun close() = server.shutdown()
}

class ProofServerTests {
    private lateinit var standIn: StandInProofServer

    @Before
    fun start() {
        standIn = StandInProofServer()
    }

    @After
    fun stop() {
        standIn.close()
    }

    /** The web wallet's requests for a test transaction, from the fixture: the key location and the body's SHA-256. */
    private fun webWalletRequests(kind: String): List<Pair<String, String>> {
        val text = javaClass.getResourceAsStream("/fixtures/proof-server-requests.json")!!.use { it.readBytes().decodeToString() }
        val transaction = Json.parseToJsonElement(text).jsonObject["transactions"]!!.jsonObject[kind]!!.jsonObject
        assertEquals("the fixture's transaction is the bundled one", sha256(testTransactionBytes(kind)), transaction["unproven"]!!.jsonObject["sha256"]!!.jsonPrimitive.content)
        return (transaction["requests"] as JsonArray).map { r ->
            val o = r as JsonObject
            o["keyLocation"]!!.jsonPrimitive.content to o["sha256"]!!.jsonPrimitive.content
        }
    }

    @Test
    fun testTheRequestsAreTheWebWalletsAndTheAnswersAreBound() {
        for ((kind, count) in listOf("zswap-transfer" to 3, "dust-spend" to 1)) {
            standIn.received.clear()
            val server = ProofServer(standIn.base("/proofs/"))
            val unproven = testTransactionBytes(kind)
            val proved = server.prove(unproven)
            // A proved, bound transaction: the Rust library reads it as one and hashes it.
            assertEquals(64, transactionHash(proved).length)
            val expected = webWalletRequests(kind)
            assertEquals(count, expected.size)
            val got = standIn.received.toList()
            assertEquals("$kind: one request a proof", expected.size, got.size)
            for (r in got) {
                assertEquals("POST", r.method)
                assertEquals("the base URL's path, then prove", "/proofs/prove", r.path)
                assertEquals("application/octet-stream", r.contentType)
            }
            // The same bodies; sent at once, they may arrive in any order.
            assertEquals("$kind: the web wallet's payloads", expected.map { it.second }.sorted(), got.map { it.sha256 }.sorted())
            assertEquals(expected.map { it.first }, server.calls.map { it.circuit })
            assertTrue(server.calls.all { it.down == emptyProofAnswer.size && it.up > 0 })
            println("PROOF-SERVER $kind: ${got.size} requests, ${got.sumOf { it.bytes }} bytes up, ${server.calls.sumOf { it.down }} down; ${proved.size} bytes proved and bound")
        }
    }

    @Test
    fun testARefusalNamesTheCircuitTheStatusAndTheServersText() {
        // The spend's body is the largest of the three (598 bytes, the outputs' 484 and 483).
        standIn.answer = { r ->
            if (r.bytes > 590) MockResponse().setResponseCode(400).setBody("couldn't find key midnight/zswap/spend\nat the server") else MockResponse().setBody(Buffer().write(emptyProofAnswer))
        }
        try {
            ProofServer(standIn.base()).prove(testTransactionBytes("zswap-transfer"))
            fail("a refusal is an error")
        } catch (e: WalletError) {
            assertEquals("the proof server refused to prove midnight/zswap/spend (400): couldn't find key midnight/zswap/spend at the server", e.message)
        }
    }

    @Test
    fun testAnUnreachableServerAndAnAddressThatIsNotHTTPAreSaid() {
        val port = ServerSocket(0).use { it.localPort }
        try {
            ProofServer("http://127.0.0.1:$port").prove(testTransactionBytes("dust-spend"))
            fail("an unreachable server is an error")
        } catch (e: WalletError) {
            assertEquals("the proof server at http://127.0.0.1:$port/prove is unreachable", e.message)
        }
        try {
            ProofServer("ftp://127.0.0.1").prove(testTransactionBytes("dust-spend"))
            fail("an address that is not HTTP is an error")
        } catch (e: WalletError) {
            assertEquals("the proof server's address is not an http:// or https:// address", e.message)
        }
    }

    @Test
    fun testAnAddressWithASpaceOrAControlCharacterIsRefusedBeforeAnyRequest() {
        // Kotlin's `trim()` drops a control character the app's own trimming keeps (U+001C): the check and the requests
        // read the address alike, and one with a space or a control character anywhere is none.
        for (base in listOf("\u001C" + standIn.base(), standIn.base() + "\u001F", " " + standIn.base(), standIn.base().replaceFirst("://", "://\u0000"))) {
            assertNull(base, ProofServer.proveUrl(base))
            try {
                ProofServer(base).prove(testTransactionBytes("dust-spend"))
                fail("an address with a control character is an error")
            } catch (e: WalletError) {
                assertEquals("the proof server's address is not an http:// or https:// address", e.message)
            }
        }
        assertEquals(0, standIn.received.size)
        assertEquals("${standIn.base("/proofs/")}prove", ProofServer.proveUrl(standIn.base("/proofs//")).toString())
    }

    @Test
    fun testA503WithRetryAfterZeroIsNotSentAgain() {
        // OkHttp sends a request again after such an answer, unless its body may not be sent twice.
        standIn.answer = { MockResponse().setResponseCode(503).setHeader("Retry-After", "0").setBody("busy") }
        try {
            ProofServer(standIn.base()).prove(testTransactionBytes("dust-spend"))
            fail("a 503 is a refusal")
        } catch (e: WalletError) {
            assertEquals("the proof server refused to prove midnight/dust/spend (503): busy", e.message)
        }
        assertEquals("the request was sent once", 1, standIn.received.size)
    }

    @Test
    fun testAnAnswerOverOneMiBIsRefused() {
        standIn.answer = { MockResponse().setBody(Buffer().write(ByteArray((1 shl 20) + 1))) }
        try {
            ProofServer(standIn.base()).prove(testTransactionBytes("dust-spend"))
            fail("an answer over 1 MiB is an error")
        } catch (e: WalletError) {
            assertEquals("the proof server's answer for midnight/dust/spend is over 1 MiB", e.message)
        }
    }

    @Test
    fun testARefusalThatEchoesTheBodyShowsNoneOfIt() {
        standIn.answerWith = { _, body -> MockResponse().setResponseCode(400).setBody(Buffer().write(body)) }
        try {
            ProofServer(standIn.base()).prove(testTransactionBytes("dust-spend"))
            fail("a refusal is an error")
        } catch (e: WalletError) {
            assertEquals("the proof server refused to prove midnight/dust/spend (400): an answer of 1187 bytes that is not text", e.message)
        }
        // A longer one, read in part.
        standIn.answerWith = { _, body -> MockResponse().setResponseCode(500).setBody(Buffer().write(body + body + body + body)) }
        try {
            ProofServer(standIn.base()).prove(testTransactionBytes("dust-spend"))
            fail("a refusal is an error")
        } catch (e: WalletError) {
            assertEquals("the proof server refused to prove midnight/dust/spend (500): an answer of more than 4096 bytes that is not text", e.message)
        }
        // Text read in part, cut inside a character, is still text; text not cut there is not.
        val cutText = "é".repeat(2048).encodeToByteArray().copyOf(4095)
        assertEquals("é".repeat(300), ProofServer.text(cutText, cut = true))
        assertEquals("an answer of 4095 bytes that is not text", ProofServer.text(cutText, cut = false))
    }

    @Test
    fun testAnAnswerThatIsNotAProofIsRefused() {
        standIn.answer = { MockResponse().setBody("not a proof") }
        try {
            ProofServer(standIn.base()).prove(testTransactionBytes("dust-spend"))
            fail("an answer that is not a proof is an error")
        } catch (e: PsException.Failed) {
            assertEquals("the proof server's answer for midnight/dust/spend is not a proof", e.reason)
        }
    }

    @Test
    fun testARedirectIsNotFollowed() {
        val other = StandInProofServer()
        try {
            standIn.answer = { MockResponse().setResponseCode(307).setHeader("Location", other.base("/prove")) }
            // With the default client, and with a client given that follows redirects.
            for (server in listOf(ProofServer(standIn.base()), ProofServer(standIn.base(), OkHttpClient()))) {
                try {
                    server.prove(testTransactionBytes("dust-spend"))
                    fail("a redirect is a refusal")
                } catch (e: WalletError) {
                    assertTrue(e.message, e.message.startsWith("the proof server refused to prove midnight/dust/spend (307)"))
                }
            }
            assertEquals("nothing reached the address the redirect named", 0, other.received.size)
            assertEquals(2, standIn.received.size)
        } finally {
            other.close()
        }
    }

    @Test
    fun testCancellingEndsTheRequestsAtOnce() {
        val release = CountDownLatch(1)
        standIn.answer = {
            release.await(20, TimeUnit.SECONDS)
            MockResponse().setBody(Buffer().write(emptyProofAnswer))
        }
        val server = ProofServer(standIn.base())
        var error: Throwable? = null
        val proving = thread { error = runCatching { server.prove(testTransactionBytes("zswap-transfer")) }.exceptionOrNull() }
        standIn.waitFor(3)
        val started = System.nanoTime()
        server.cancel()
        proving.join(5_000)
        val ms = (System.nanoTime() - started) / 1e6
        release.countDown()
        assertFalse("prove ended", proving.isAlive)
        assertEquals("the requests to the proof server were cancelled", error?.message)
        assertTrue("it ended at once ($ms ms)", ms < 2_000)
        // A server cancelled before its requests start sends none.
        val before = standIn.received.size
        val cancelled = ProofServer(standIn.base()).apply { cancel() }
        try {
            cancelled.prove(testTransactionBytes("dust-spend"))
            fail("a cancelled server proves nothing")
        } catch (e: WalletError) {
            assertEquals("the requests to the proof server were cancelled", e.message)
        }
        assertEquals(before, standIn.received.size)
    }

    // In the prover.

    /** The system's readings; `reads` counts the room's. */
    private class Readings(val room: ULong?) {
        val reads = AtomicInteger(0)
        val system = ProverSystem(availableMemory = { reads.incrementAndGet(); room }, footprint = { 1uL shl 20 }, beginBackground = { _, _ -> 0 }, endBackground = { })
    }

    private fun system(room: ULong?): ProverSystem = Readings(room).system

    @Test
    fun testAtAServerTheMemoryRuleDoesNotApply(): Unit = runBlocking {
        val inApp = AtomicInteger(0)
        val readings = Readings(room = 64uL shl 20)
        val prover = Prover(
            prove = { _, _ -> inApp.incrementAndGet(); ByteArray(0) },
            system = readings.system,
            neededMemory = 798uL shl 20,
        )
        // In the app: refused, with the room and the need named, and not proved.
        val here = HeldTransaction(testTransactionBytes("zswap-transfer"))
        val refused = awaited(prover.ended(prover.submit(here, label = "in the app").id))
        assertEquals(ProvingState.failed, refused.state)
        assertTrue(refused.error, refused.error!!.contains("leaves this app 64 MiB of memory and a proof needs about 798 MiB"))
        assertFalse(here.held)
        assertEquals("the room was read for the request in the app", 1, readings.reads.get())
        // At the server: not refused, proved there, the room not read.
        val there = HeldTransaction(testTransactionBytes("zswap-transfer"))
        val server = ProofServer(standIn.base())
        val done = awaited(prover.ended(prover.submit(there, label = "at the server", server = server).id))
        assertEquals(done.error ?: "", ProvingState.done, done.state)
        assertEquals(server.base, done.server)
        assertEquals("the room is not read at a server", 1, readings.reads.get())
        assertNull(done.availableMemory)
        assertNull("the footprint is not the proofs'", done.peakFootprint)
        assertEquals(3, done.serverCalls.size)
        assertEquals(3, standIn.received.size)
        assertEquals(64, awaited(done.hash).length)
        assertEquals("the app's prover made no proof", 0, inApp.get())
        // The prover cleared the transaction (after the proofs, and again as the request ended); the wallet's own
        // transaction zeroes its bytes when cleared.
        assertFalse(there.held)
        assertTrue(there.clears > 0)
    }

    @Test
    fun testCancellingARequestAtAServerEndsItAtOnce(): Unit = runBlocking {
        val release = CountDownLatch(1)
        standIn.answer = {
            release.await(20, TimeUnit.SECONDS)
            MockResponse().setBody(Buffer().write(emptyProofAnswer))
        }
        val prover = Prover(prove = { _, _ -> ByteArray(0) }, system = system(room = null), neededMemory = 798uL shl 20)
        val transaction = HeldTransaction(testTransactionBytes("zswap-transfer"))
        val r = prover.submit(transaction, label = "at the server", server = ProofServer(standIn.base()))
        standIn.waitFor(3)
        val started = System.nanoTime()
        prover.cancel(r.id)
        val ended = awaited(prover.ended(r.id))
        val ms = (System.nanoTime() - started) / 1e6
        release.countDown()
        assertEquals(ProvingState.cancelled, ended.state)
        assertNull(ended.proved)
        assertTrue("it ended at once ($ms ms)", ms < 2_000)
        assertFalse("the prover cleared the transaction", transaction.held)
        assertTrue(transaction.clears > 0)
    }

    @Test
    fun testARequestAtAServerCancelledWhileWaitingSendsNothing(): Unit = runBlocking {
        // A request in the app proves first and holds the prover; the request at the server waits behind it.
        val gate = CountDownLatch(1)
        val inApp = AtomicInteger(0)
        val prover = Prover(prove = { _, _ -> gate.await(20, TimeUnit.SECONDS); inApp.incrementAndGet(); ByteArray(0) }, hash = { "h" }, system = system(room = null), neededMemory = 798uL shl 20)
        val first = prover.submit(HeldTransaction(), label = "in the app")
        val waiting = HeldTransaction(testTransactionBytes("zswap-transfer"))
        val second = prover.submit(waiting, label = "at the server", server = ProofServer(standIn.base()))
        assertEquals(ProvingState.waiting, prover.request(second.id)?.state)
        prover.cancel(second.id)
        val cancelled = awaited(prover.ended(second.id))
        gate.countDown()
        assertEquals(ProvingState.done, awaited(prover.ended(first.id)).state)
        assertEquals(ProvingState.cancelled, cancelled.state)
        assertEquals("nothing reached the proof server", 0, standIn.received.size)
        assertFalse(waiting.held)
        assertTrue(waiting.clears > 0)
        assertEquals(1, inApp.get())
    }

    @Test
    fun testARequestAtAServerThatFailsLetsTheNextOneProve(): Unit = runBlocking {
        standIn.answer = { MockResponse().setResponseCode(500).setBody("out of memory") }
        val inApp = AtomicInteger(0)
        val prover = Prover(prove = { _, _ -> inApp.incrementAndGet(); ByteArray(0) }, hash = { "h" }, system = system(room = null), neededMemory = 798uL shl 20)
        val atServer = prover.submit(HeldTransaction(testTransactionBytes("dust-spend")), label = "at the server", server = ProofServer(standIn.base()))
        val next = prover.submit(HeldTransaction(), label = "in the app")
        val failed = awaited(prover.ended(atServer.id))
        assertEquals(ProvingState.failed, failed.state)
        assertEquals("the proof server refused to prove midnight/dust/spend (500): out of memory", failed.error)
        assertEquals(ProvingState.done, awaited(prover.ended(next.id)).state)
        assertEquals(1, inApp.get())
    }
}
