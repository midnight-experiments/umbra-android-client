// OkHttp's WebSocket as a topics socket (`OkHttpTopicSocket`, in `Follow.kt`) against OkHttp's `MockWebServer` on
// 127.0.0.1: the events in order, `opened` first and `closed` last and once; a binary message delivered as its text; a
// message near 16 MiB, past the 1 MiB a socket takes by default on iOS; a close by the server; `close` twice; a close
// by the wallet while the socket is open and while it is still connecting; a socket where nothing listens; and an upgrade
// answered with a redirect, which is not followed. The iOS
// wallet has no such test (its socket is tried against a live server only), so this one has no Swift original.

package umbra.wallet

import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An event in a few words: a long message by its length, so a failure does not print it. */
private fun described(event: TopicSocketEvent): String = when (event) {
    TopicSocketEvent.opened -> "opened"
    is TopicSocketEvent.message -> if (event.text.length > 200) "message of ${event.text.length} characters" else "message ${event.text}"
    TopicSocketEvent.closed -> "closed"
}

/** A server's side of one WebSocket: what it does once open, and the close code it receives from the wallet. */
private class ServerSide(private val onOpened: (WebSocket) -> Unit) : WebSocketListener() {
    val closeReceived = CompletableDeferred<Int>()

    override fun onOpen(webSocket: WebSocket, response: Response) {
        onOpened(webSocket)
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        closeReceived.complete(code)
        webSocket.close(1000, null)
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        closeReceived.completeExceptionally(t)
    }
}

class OkHttpTopicSocketTests {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")

    /**
     * Opened, a text message, a binary one (as its text), one near 16 MiB, then the server closes: the events come in
     * that order and end with `closed`, once; the wallet answers the server's close with its own, and `close` called
     * twice afterwards adds nothing.
     */
    @Test
    fun testEventsInOrderThroughAServerClose(): Unit = runBlocking {
        val text = "{\"type\":\"subscribed\",\"topics\":[\"shielded.generations\"]}"
        val binary = "{\"type\":\"height\",\"note\":\"é – ✓\"}"
        // OkHttp's sender queues at most 16 MiB: the three messages fit in it together.
        val large = "x".repeat((16 shl 20) - 4096)
        val server = MockWebServer()
        val side = ServerSide { ws ->
            ws.send(text)
            ws.send(binary.encodeUtf8())
            ws.send(large)
            ws.close(1000, "done")
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(side))
        server.start(loopback, 0)
        try {
            val socket = OkHttpTopicSocket(url = URI("ws://127.0.0.1:${server.port}/topics"))
            val events = withTimeout(60_000) { socket.events.toList() }
            assertEquals(
                listOf("opened", "message $text", "message $binary", "message of ${large.length} characters", "closed"),
                events.map { described(it) },
            )
            assertTrue((events[3] as TopicSocketEvent.message).text == large)
            assertEquals(1000, withTimeout(10_000) { side.closeReceived.await() })
            socket.close()
            socket.close()
            assertTrue(socket.events.tryReceive().isClosed)
            val request = server.takeRequest()
            assertEquals("/topics", request.path)
            assertEquals("websocket", request.getHeader("Upgrade"))
        } finally {
            server.shutdown()
        }
    }

    /**
     * The wallet closes a socket that is open, twice: its events end with one `closed`, and the server receives a
     * normal closure. A socket closed while the server has not answered its upgrade yet, and one where nothing listens,
     * give `closed` alone.
     */
    /** An upgrade answered with a redirect closes the socket: it opens only at the address the app checked. */
    @Test
    fun testAnUpgradeAnsweredWithARedirectIsNotFollowed(): Unit = runBlocking {
        val target = MockWebServer()
        target.enqueue(MockResponse().withWebSocketUpgrade(ServerSide { ws -> ws.send("hello") }))
        target.start(loopback, 0)
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "http://127.0.0.1:${target.port}/"))
        server.start(loopback, 0)
        try {
            val socket = OkHttpTopicSocket(url = URI("ws://127.0.0.1:${server.port}/"))
            assertEquals(listOf(TopicSocketEvent.closed), withTimeout(10_000) { socket.events.toList() })
            assertEquals(1, server.requestCount)
            assertEquals(0, target.requestCount)
        } finally {
            server.shutdown()
            target.shutdown()
        }
    }

    @Test
    fun testACloseWhileOpenOrConnectingAndASocketWhereNothingListens(): Unit = runBlocking {
        val server = MockWebServer()
        val side = ServerSide { ws -> ws.send("hello") }
        server.enqueue(MockResponse().withWebSocketUpgrade(side))
        server.start(loopback, 0)
        try {
            val socket = OkHttpTopicSocket(url = URI("ws://127.0.0.1:${server.port}/"))
            assertEquals(TopicSocketEvent.opened, withTimeout(10_000) { socket.events.receive() })
            assertEquals(TopicSocketEvent.message("hello"), withTimeout(10_000) { socket.events.receive() })
            socket.close()
            socket.close()
            assertEquals(listOf(TopicSocketEvent.closed), withTimeout(10_000) { socket.events.toList() })
            assertEquals(1000, withTimeout(10_000) { side.closeReceived.await() })
        } finally {
            server.shutdown()
        }
        val silent = MockWebServer()
        silent.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        silent.start(loopback, 0)
        try {
            val connecting = OkHttpTopicSocket(url = URI("ws://127.0.0.1:${silent.port}/"))
            // The upgrade request arrived and is never answered: the socket is still being opened.
            assertEquals("websocket", silent.takeRequest(10, TimeUnit.SECONDS)?.getHeader("Upgrade"))
            connecting.close()
            assertEquals(listOf(TopicSocketEvent.closed), withTimeout(10_000) { connecting.events.toList() })
        } finally {
            silent.shutdown()
        }
        val gone = MockWebServer()
        gone.start(loopback, 0)
        val port = gone.port
        gone.shutdown()
        val refused = OkHttpTopicSocket(url = URI("ws://127.0.0.1:$port/"))
        assertEquals(listOf(TopicSocketEvent.closed), withTimeout(10_000) { refused.events.toList() })
    }
}
