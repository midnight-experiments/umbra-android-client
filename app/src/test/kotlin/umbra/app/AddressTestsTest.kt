// Config's Test buttons (`AddressTests.kt`) against a stand-in server and node on 127.0.0.1: what each reports when the
// address answers as it should, each failure in the iOS app's words, and the refusal of plain text to an address that
// is not local, before any request. A server's module that answers `404` is named as absent, and the test fails only
// when the server serves none of the three (`mod-shielded`, `mod-dust`, `mod-unshielded`).

package umbra.app

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

class AddressTestsTest {
    private lateinit var server: MockWebServer
    private val genesis = "a".repeat(64)
    private val base: String get() = "http://127.0.0.1:${server.port}"
    private val socketAddress: String get() = "ws://127.0.0.1:${server.port}"

    @Before
    fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @After
    fun stop() {
        server.shutdown()
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    /** A socket that answers each text with what `reply` gives for it (nothing for null), and a close with its own. */
    private fun socket(reply: (String) -> String?) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            reply(text)?.let { webSocket.send(it) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    })

    private val subscribes = socket { if (it.contains("\"subscribe\"")) """{"type":"subscribed","topics":["shielded.generations"]}""" else null }

    /** What a served `mod-unshielded` answers a request with no address. */
    private val noAddress = json("""{"error":"address is required"}""").setResponseCode(400)

    private val notFound = MockResponse().setResponseCode(404)

    private fun serve(
        parameters: MockResponse = json("""{"height":"12345","parameters":"00"}"""),
        shielded: MockResponse = json("""{"module":"mod-shielded","genesis":"$genesis","height":12345}"""),
        dust: MockResponse = json("""{"module":"mod-dust","genesis":"$genesis"}"""),
        unshielded: MockResponse = noAddress,
        topics: MockResponse = subscribes,
    ) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/chain/parameters" -> parameters
                "/shielded/manifest" -> shielded
                "/dust/manifest" -> dust
                "/unshielded/outputs" -> unshielded
                "/" -> topics
                else -> notFound
            }
        }
    }

    private fun failure(block: suspend () -> String): String = runBlocking {
        try {
            fail("it passed: ${block()}")
            ""
        } catch (e: AddressTests.Failure) {
            e.description
        }
    }

    // The server.

    @Test
    fun aServerThatAnswersAsUmbraDb() {
        serve()
        assertEquals(
            "height 12,345; genesis as expected; mod-shielded answers; mod-dust answers; mod-unshielded answers; the topics' WebSocket subscribes",
            runBlocking { AddressTests.server("$base/ \n", genesis = genesis) },
        )
        val requests = (1..server.requestCount).map { server.takeRequest() }
        assertTrue(requests.none { it.getHeader("Cookie") != null || it.getHeader("Authorization") != null })
        // The unshielded outputs' route is asked with no address.
        assertEquals(listOf("/unshielded/outputs"), requests.map { it.path!! }.filter { it.startsWith("/unshielded/") })
    }

    @Test
    fun noGenesisExpectedNamesTheServers() {
        serve()
        assertTrue(runBlocking { AddressTests.server(base, genesis = "") }.contains("genesis aaaaaaaaaaaa…;"))
    }

    @Test
    fun theHeightFromTheManifestWhenTheParametersHaveNone() {
        serve(parameters = json("""{"height":12}"""), shielded = json("""{"genesis":"$genesis","height":777}"""))
        assertTrue(runBlocking { AddressTests.server(base, genesis = genesis) }.startsWith("height 777; "))
    }

    @Test
    fun anotherGenesisFails() {
        serve()
        assertEquals("its genesis aaaaaaaaaaaa… is not the one expected (bbbbbbbbbbbb…)", failure { AddressTests.server(base, genesis = "b".repeat(64)) })
    }

    @Test
    fun noDustModuleIsSaid() {
        serve(dust = notFound)
        assertEquals(
            "height 12,345; genesis as expected; mod-shielded answers; no mod-dust (Dust unavailable); mod-unshielded answers; the topics' " +
                "WebSocket subscribes",
            runBlocking { AddressTests.server(base, genesis = genesis) },
        )
    }

    @Test
    fun noUnshieldedModuleIsSaid() {
        serve(unshielded = notFound)
        assertEquals(
            "height 12,345; genesis as expected; mod-shielded answers; mod-dust answers; no mod-unshielded; the topics' WebSocket subscribes",
            runBlocking { AddressTests.server(base, genesis = genesis) },
        )
    }

    @Test
    fun noShieldedModuleSubscribesToTheDustsTopic() {
        val sent = ArrayList<String>()
        serve(
            shielded = notFound,
            topics = socket { text ->
                synchronized(sent) { sent.add(text) }
                """{"type":"subscribed","topics":["dust.generations"]}"""
            },
        )
        assertEquals(
            "height 12,345; no mod-shielded (shielded tokens unavailable); mod-dust answers; mod-unshielded answers; the topics' WebSocket subscribes",
            runBlocking { AddressTests.server(base, genesis = genesis) },
        )
        assertEquals(listOf("""{"type":"subscribe","topics":["dust.generations"]}"""), synchronized(sent) { sent.toList() })
    }

    @Test
    fun theUnshieldedModuleAloneOpensTheSocketAndSubscribesToNothing() {
        val sent = ArrayList<String>()
        serve(
            shielded = notFound,
            dust = notFound,
            topics = socket { text ->
                synchronized(sent) { sent.add(text) }
                null
            },
        )
        assertEquals(
            "height 12,345; no mod-shielded (shielded tokens unavailable); no mod-dust (Dust unavailable); mod-unshielded answers; the topics' " +
                "WebSocket opens",
            runBlocking { AddressTests.server(base, genesis = genesis) },
        )
        assertEquals(emptyList<String>(), synchronized(sent) { sent.toList() })
    }

    @Test
    fun aServerOfNoneOfTheModulesFails() {
        serve(shielded = notFound, dust = notFound, unshielded = notFound)
        assertEquals(
            "height 12,345; no mod-shielded (shielded tokens unavailable); no mod-dust (Dust unavailable); no mod-unshielded: it serves none of " +
                "the wallet's modules",
            failure { AddressTests.server(base, genesis = genesis) },
        )
    }

    @Test
    fun aModuleThatAnswersAnotherStatusFails() {
        serve(dust = MockResponse().setResponseCode(500))
        assertEquals("mod-dust: HTTP 500", failure { AddressTests.server(base, genesis = genesis) })
        serve(shielded = MockResponse().setResponseCode(503))
        assertEquals("mod-shielded: HTTP 503", failure { AddressTests.server(base, genesis = genesis) })
        serve(unshielded = MockResponse().setResponseCode(500))
        assertEquals("mod-unshielded: HTTP 500", failure { AddressTests.server(base, genesis = genesis) })
        // A `200` is read as JSON.
        serve(unshielded = MockResponse().setBody("<html>a page</html>"))
        assertEquals("mod-unshielded: the address answers, but not as an UmbraDB server", failure { AddressTests.server(base, genesis = genesis) })
    }

    @Test
    fun anAddressThatIsNoUmbraDbServer() {
        serve(parameters = MockResponse().setBody("<html>a page</html>"))
        assertEquals("the ledger parameters: the address answers, but not as an UmbraDB server", failure { AddressTests.server(base, genesis = "") })
        serve(shielded = json("[]"))
        assertEquals("mod-shielded: the address answers, but not as an UmbraDB server", failure { AddressTests.server(base, genesis = "") })
        serve(parameters = MockResponse().setResponseCode(500))
        assertEquals("HTTP 500", failure { AddressTests.server(base, genesis = "") })
    }

    @Test
    fun aTopicsSocketThatDoesNotSubscribe() {
        serve(topics = socket { "not json" })
        assertEquals(
            "height 12,345; genesis as expected; mod-shielded answers; mod-dust answers; mod-unshielded answers; but the topics' WebSocket at " +
                "$socketAddress: answered, but not as the topics",
            failure { AddressTests.server(base, genesis = genesis) },
        )
        serve(topics = MockResponse().setResponseCode(404))
        val words = failure { AddressTests.server(base, genesis = genesis) }
        assertTrue(words, words.contains("but the topics' WebSocket at $socketAddress: the connection failed: "))
    }

    @Test
    fun anUnreachableServer() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val words = failure { AddressTests.server("http://127.0.0.1:$port", genesis = "") }
        assertTrue(words, words.startsWith("unreachable: "))
    }

    @Test
    fun aServerThatDoesNotAnswerIsGivenUpAfterEightSeconds() {
        serve(parameters = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        assertEquals("no answer in 8 s", failure { AddressTests.server(base, genesis = "") })
    }

    @Test
    fun notAnHttpAddress() {
        assertEquals("not an HTTP address (http:// or https://)", failure { AddressTests.server("ftp://127.0.0.1", genesis = "") })
        assertEquals("not an HTTP address (http:// or https://)", failure { AddressTests.server("", genesis = "") })
    }

    @Test
    fun plainTextToAnAddressThatIsNotLocalIsRefusedBeforeAnyRequest() {
        assertEquals(
            "example.com is not a local address: plain http:// goes only to this device, the emulator's host or a private network; use https://",
            failure { AddressTests.server("http://example.com", genesis = "") },
        )
        assertEquals(
            "example.com is not a local address: plain ws:// goes only to this device, the emulator's host or a private network; use wss://",
            failure { AddressTests.node("ws://example.com:9944", genesis = "") },
        )
        assertEquals(0, server.requestCount)
    }

    // The node.

    private fun answers(call: JsonObject): String? {
        val id = call["id"]!!.jsonPrimitive.content
        return when (call["method"]!!.jsonPrimitive.content) {
            "system_chain" -> """{"jsonrpc":"2.0","id":$id,"result":"Midnight Preprod"}"""
            "chain_getBlockHash" -> """{"jsonrpc":"2.0","id":$id,"result":"0x$genesis"}"""
            "chain_getFinalizedHead" -> """{"jsonrpc":"2.0","id":$id,"result":"0x${"c".repeat(64)}"}"""
            "chain_getHeader" -> """{"jsonrpc":"2.0","id":$id,"result":{"number":"0x3039","parentHash":"0x00"}}"""
            else -> null
        }
    }

    private fun node(reply: (JsonObject) -> String?) {
        server.enqueue(socket { reply(Json.parseToJsonElement(it).jsonObject) })
    }

    @Test
    fun aNodeThatAnswers() {
        val calls = ArrayList<JsonObject>()
        node {
            synchronized(calls) { calls.add(it) }
            answers(it)
        }
        assertEquals("Midnight Preprod; genesis as expected; finalized height 12,345", runBlocking { AddressTests.node(" $socketAddress ", genesis = genesis) })
        val methods = synchronized(calls) { calls.map { it["method"]!!.jsonPrimitive.content } }
        assertEquals(listOf("system_chain", "chain_getBlockHash", "chain_getFinalizedHead", "chain_getHeader"), methods)
        // The header asked is the finalized head's.
        assertEquals("0x${"c".repeat(64)}", synchronized(calls) { calls.last()["params"].toString().trim('[', ']', '"') })
    }

    @Test
    fun aNodeOfAnotherChain() {
        node { answers(it) }
        assertEquals(
            "its genesis aaaaaaaaaaaa… is not the one expected (dddddddddddd…)",
            failure { AddressTests.node(socketAddress, genesis = "d".repeat(64)) },
        )
    }

    @Test
    fun aNodeThatRefusesACall() {
        node {
            if (it["method"]!!.jsonPrimitive.content == "chain_getBlockHash") {
                """{"jsonrpc":"2.0","id":2,"error":{"code":-32601,"message":"Method not found"}}"""
            } else {
                answers(it)
            }
        }
        assertEquals("the node refused a call: Method not found", failure { AddressTests.node(socketAddress, genesis = "") })
    }

    @Test
    fun aNodeWhoseHeaderHasNoHeight() {
        node {
            if (it["method"]!!.jsonPrimitive.content == "chain_getHeader") """{"jsonrpc":"2.0","id":4,"result":{}}""" else answers(it)
        }
        assertEquals("the node's header has no height", failure { AddressTests.node(socketAddress, genesis = "") })
    }

    @Test
    fun anAddressThatIsNoNode() {
        node { "hello" }
        assertEquals("the address answers, but not as a node", failure { AddressTests.node(socketAddress, genesis = "") })
        assertEquals("not a WebSocket address (ws:// or wss://)", failure { AddressTests.node(base, genesis = "") })
    }

    @Test
    fun aNodeThatDoesNotAnswerIsGivenUpAfterEightSeconds() {
        node { null }
        assertEquals("no answer in 8 s", failure { AddressTests.node(socketAddress, genesis = "") })
    }

    // The proof server.

    private fun serveProver(version: MockResponse = MockResponse().setBody("9.0.2\n"), ready: MockResponse = json("""{"status":"ok","jobsProcessing":2,"jobsPending":1,"jobCapacity":10}""")) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/version" -> version
                "/ready" -> ready
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    @Test
    fun aProofServerThatAnswers() {
        serveProver()
        assertEquals("version 9.0.2; ready, 3 of 10 jobs in use", runBlocking { AddressTests.prover("$base/ \n") })
        val requests = (1..server.requestCount).map { server.takeRequest() }
        assertEquals("only its version and readiness", listOf("GET /version", "GET /ready"), requests.map { "${it.method} ${it.path}" })
        assertTrue(requests.none { it.getHeader("Cookie") != null || it.getHeader("Authorization") != null })
    }

    @Test
    fun anAddressThatIsNoProofServer() {
        serveProver(version = MockResponse().setBody("<!DOCTYPE html><html></html>"))
        assertEquals("the address answers, but not as a proof server", failure { AddressTests.prover(base) })
        serveProver(version = MockResponse().setBody("9." + "0".repeat(40)))
        assertEquals("the address answers, but not as a proof server", failure { AddressTests.prover(base) })
    }

    @Test
    fun aProofServerThatIsNotReady() {
        serveProver(ready = json("""{"status":"busy","jobsProcessing":10,"jobsPending":4,"jobCapacity":10}""").setResponseCode(503))
        assertEquals("version 9.0.2, but not ready: HTTP 503", failure { AddressTests.prover(base) })
        serveProver(ready = MockResponse().setBody("{\"status\":"))
        assertEquals("version 9.0.2, but not ready: its readiness is not JSON", failure { AddressTests.prover(base) })
        serveProver(ready = MockResponse().setBody("ok"))
        assertEquals("version 9.0.2, but not ready: its readiness is not a JSON object", failure { AddressTests.prover(base) })
        serveProver(ready = json("""{"status":"starting","jobsProcessing":0,"jobsPending":0,"jobCapacity":2}"""))
        assertEquals("version 9.0.2; status starting, 0 of 2 jobs in use", runBlocking { AddressTests.prover(base) })
    }

    @Test
    fun aProofServerIsAskedAsItsClientReadsItAndNoRedirectIsFollowed() {
        // A redirect is the answer, as for the proofs, which follow none.
        serveProver(version = MockResponse().setResponseCode(307).setHeader("Location", "$base/ready"))
        assertEquals("HTTP 307", failure { AddressTests.prover(base) })
        assertEquals(1, server.requestCount)
        // An address with a control character is none, as for the proofs.
        serveProver()
        assertEquals("not an HTTP address (http:// or https://)", failure { AddressTests.prover("\u001C$base") })
        assertEquals(1, server.requestCount)
    }
}
