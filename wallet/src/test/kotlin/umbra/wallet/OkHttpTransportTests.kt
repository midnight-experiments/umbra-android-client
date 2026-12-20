// The wallet's HTTP transport over OkHttp (`OkHttpTransport`, in `net/ModuleClient.kt`) against OkHttp's
// `MockWebServer` on 127.0.0.1: the request's method, headers and body as given, the answer's headers by lower-case
// name, no cookie kept between two requests, a request whose coroutine is cancelled, a server that is not there, a
// redirect, which is the answer and is not followed, and connections the server closed while they sat in the pool.
// The iOS wallet has no such test (its transport is tried against a live server only), so this one has no Swift
// original.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.assertThrowsError
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.TimeUnit

class OkHttpTransportTests {
    /**
     * A redirect is the answer, not followed: the app checks each address before a request (plain HTTP only to a local
     * address), and a request sent on to the redirect's address would reach one it never checked.
     */
    @Test
    fun testARedirectIsTheAnswerAndIsNotFollowed(): Unit = runBlocking {
        val target = MockWebServer()
        target.start(InetAddress.getByName("127.0.0.1"), 0)
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            val elsewhere = target.url("/shielded/manifest").toString()
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", elsewhere))
            server.enqueue(MockResponse().setResponseCode(301).addHeader("Location", elsewhere.replace("http://", "https://")))
            val transport = OkHttpTransport()
            val url = URI(server.url("/shielded/manifest").toString())
            assertEquals(302, transport.send(HTTPRequest(method = "GET", url = url, headers = emptyMap(), body = null)).status)
            assertEquals(301, transport.send(HTTPRequest(method = "GET", url = url, headers = emptyMap(), body = null)).status)
            assertEquals(2, server.requestCount)
            assertEquals(0, target.requestCount)
        } finally {
            server.shutdown()
            target.shutdown()
        }
    }

    /**
     * Connections the server closed while they sat idle in the pool (a server ends an idle connection after a few seconds,
     * Node's after 5): the first request on one of them fails, and the next opens a new connection rather than taking the
     * next closed one, so a pool of them costs the wallet one of its three attempts, not all of them. OkHttp's own resend,
     * which would hide the failure, is off (the wallet's attempts are counted and bounded).
     */
    @Test
    fun testConnectionsClosedWhileIdleCostOneAttempt(): Unit = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            // Three requests at once, each on a connection of its own, which the server closes after its answer.
            repeat(3) {
                server.enqueue(
                    MockResponse().setBody("x").setHeadersDelay(300, TimeUnit.MILLISECONDS).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
                )
            }
            server.enqueue(MockResponse().setBody("new"))
            server.enqueue(MockResponse().setBody("again"))
            val transport = OkHttpTransport()
            val url = URI(server.url("/shielded/manifest").toString())
            val get = HTTPRequest(method = "GET", url = url, headers = emptyMap(), body = null)
            val answers = (1..3).map { async(Dispatchers.IO) { transport.send(get) } }.awaitAll()
            assertEquals(listOf(200, 200, 200), answers.map { it.status })
            delay(200)
            assertThrowsError<IOException>("the first request on a closed connection") { transport.send(get) }
            assertArrayEquals("new".toByteArray(), transport.send(get).body)
            assertArrayEquals("again".toByteArray(), transport.send(get).body)
            // The failed request never reached the server; the last two came on one new connection.
            assertEquals(5, server.requestCount)
            repeat(3) { assertEquals(0, server.takeRequest(5, TimeUnit.SECONDS)!!.sequenceNumber) }
            val new = server.takeRequest(5, TimeUnit.SECONDS)!!
            val again = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals(0, new.sequenceNumber)
            assertEquals(1, again.sequenceNumber)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testARequestAndItsAnswerAsGivenWithNoCookieKept(): Unit = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            server.enqueue(
                MockResponse().setResponseCode(206).setBody("abc")
                    .addHeader("Content-Range", "bytes 0-2/10").addHeader("ETag", "\"ab\"").addHeader("X-Umbra-Height", "7")
                    .addHeader("Set-Cookie", "session=1"),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            val transport = OkHttpTransport()
            val url = URI(server.url("/shielded/file/commitments").toString())
            val answer = transport.send(HTTPRequest(method = "GET", url = url, headers = mapOf("Range" to "bytes=0-"), body = null))
            assertEquals(206, answer.status)
            assertArrayEquals("abc".toByteArray(), answer.body)
            assertEquals("bytes 0-2/10", answer.headers["content-range"])
            assertEquals("\"ab\"", answer.headers["etag"])
            assertEquals("7", answer.headers["x-umbra-height"])
            val first = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", first.method)
            assertEquals("bytes=0-", first.getHeader("Range"))
            // A body of the wallet's own type, and no cookie from the earlier answer.
            val query = URI(server.url("/shielded/3/query/paths?counts=1").toString())
            val posted = transport.send(
                HTTPRequest(method = "POST", url = query, headers = mapOf("Content-Type" to "application/octet-stream"), body = byteArrayOf(1, 2, 3)),
            )
            assertEquals(200, posted.status)
            val second = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("POST", second.method)
            assertEquals("/shielded/3/query/paths?counts=1", second.path)
            assertEquals("application/octet-stream", second.getHeader("Content-Type"))
            assertArrayEquals(byteArrayOf(1, 2, 3), second.body.readByteArray())
            assertNull(second.getHeader("Cookie"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testACancelledRequestAndAServerThatIsNotThere(): Unit = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            // An answer that never comes: the request ends when its coroutine is cancelled, not at a timeout.
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val transport = OkHttpTransport()
            val url = URI(server.url("/shielded/manifest").toString())
            val started = monotonicMilliseconds()
            val request = async { transport.send(HTTPRequest(method = "GET", url = url, headers = emptyMap(), body = null)) }
            // Waited for off the test's one thread, which the request's coroutine needs to start.
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
            delay(50)
            request.cancel()
            assertThrowsError<CancellationException>("a cancelled request") { withTimeout(5_000) { request.await() } }
            assertTrue(monotonicMilliseconds() - started < 5_000)
        } finally {
            server.shutdown()
        }
        // A port where nothing listens: the request throws an IOException, which the module client sends again.
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertThrowsError<IOException>("nothing listens") {
            OkHttpTransport().send(HTTPRequest(method = "GET", url = URI("http://127.0.0.1:$port/x"), headers = emptyMap(), body = null))
        }
    }
}
