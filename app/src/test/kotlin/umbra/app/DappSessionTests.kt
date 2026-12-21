// A dApp session's documents and reply proxies (spec 00104, Part 4, Android's own: SC-001's cases that need no page),
// on the JVM: the session (`DappSession`) over the fixture wallet, fed the messages a WebView's listener would give it,
// each through a reply proxy that keeps what the app posts through it (WebView 124 gives one proxy per document). A
// call from a frame, from another origin or through another proxy is refused; after a navigation, the earlier
// document's proxy is refused with either token, and its hello too; a hello whose value is not `true` is refused; a
// call under way when its document ends is answered `Disconnected` at once and never again; an ask of the page's key
// material ends with its document, and the page's late answer through that document's proxy is dropped; an answer is
// taken from the document's proxy and origin only; a frame's message, one that is not text and one over the longest a
// page sends are refused before their text is read, with the id they start with; once the session ends, a hello and a
// call are refused with its reason.
//
// The page's own side (the injected script, the bridge object, the modal's WebView) runs on an emulator only, in
// `app/src/androidTest/kotlin/umbra/app/DappUITests.kt`.

package umbra.app

import androidx.test.core.app.ApplicationProvider
import androidx.webkit.JavaScriptReplyProxy
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.JSON
import umbra.client.JSONValue

class DappSessionTests : WalletUITest() {
    /** A document's reply proxy: what the app posts through it, kept. */
    private class Proxy : JavaScriptReplyProxy() {
        val posted = ArrayList<String>()

        override fun postMessage(message: String) {
            posted.add(message)
        }

        override fun postMessage(arrayBuffer: ByteArray) {
            posted.add("${arrayBuffer.size} bytes")
        }

        /** The replies posted with `id`. */
        fun replies(id: Int): List<JSONValue> =
            posted.mapNotNull { runCatching { JSON.value(it) }.getOrNull() }.filter { it["id"]?.int == id.toLong() }.mapNotNull { it["reply"] }
    }

    private val origin = "http://127.0.0.1:10999"
    private var network = ""

    /** A session over the fixture wallet, as the modal opens one for `origin`'s page. */
    private fun session(): DappSession {
        launch(fixture = true)
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        assertTrue("the fixture wallet opens", waitFor(30.0) { app.model.state != null })
        network = app.model.state!!.view.network
        return DappSession("$origin/page.html").also { it.attach(app = app.model, prover = app.prover, transfer = app.transfer) }
    }

    /** The reply with `id` posted through `proxy`, waited for. */
    private fun reply(proxy: Proxy, id: Int, timeout: Double = 10.0): JSONValue {
        assertTrue("a reply to $id", waitFor(timeout) { proxy.replies(id).isNotEmpty() })
        return proxy.replies(id).first()
    }

    private fun hello(session: DappSession, proxy: Proxy, id: Int = 1, mainFrame: Boolean = true): JSONValue {
        session.received("""{"id":$id,"hello":true}""", origin = origin, isMainFrame = mainFrame, proxy = proxy)
        return reply(proxy, id)
    }

    /** A document's hello: its token. */
    private fun token(session: DappSession, proxy: Proxy, id: Int = 1): String {
        val said = hello(session, proxy, id)
        assertEquals(said.compactText, true, said["ok"]?.bool)
        return said["value"]?.string ?: throw AssertionError("no token: ${said.compactText}")
    }

    private fun call(
        session: DappSession,
        proxy: Proxy,
        id: Int,
        token: String,
        method: String,
        args: String = "[]",
        from: String = origin,
        mainFrame: Boolean = true,
    ) {
        session.received("""{"id":$id,"token":"$token","method":"$method","args":$args}""", origin = from, isMainFrame = mainFrame, proxy = proxy)
    }

    /** Connects the document of `token` through `proxy`, approved. */
    private fun connect(session: DappSession, proxy: Proxy, id: Int, token: String) {
        call(session, proxy, id, token, "connect", """["$network"]""")
        assertTrue("the approval", waitFor(10.0) { session.approvals.head != null })
        session.approvals.decide(session.approvals.head!!.id, approve = true)
        assertEquals("""{"ok":true,"value":{"${'$'}undefined":true}}""", reply(proxy, id).compactText)
    }

    private fun assertRefused(reply: JSONValue, code: String, reason: String) {
        assertEquals(reply.compactText, false, reply["ok"]?.bool)
        assertEquals(reply.compactText, code, reply["error"]?.get("code")?.string)
        assertEquals(reply.compactText, reason, reply["error"]?.get("reason")?.string)
    }

    private fun status(reply: JSONValue): String? = reply["value"]?.get("status")?.string

    private val otherDocument = DappSession.otherDocument

    @Test
    fun testCallsFromAFrameAnotherOriginOrAnotherProxyAreRefused() {
        val session = session()
        val page = Proxy()
        val token = token(session, page)
        connect(session, page, 2, token)
        call(session, page, 3, token, "getConnectionStatus")
        assertEquals("connected", status(reply(page, 3)))

        // A frame of the page, with the document's token: refused.
        call(session, page, 4, token, "getConnectionStatus", mainFrame = false)
        assertRefused(reply(page, 4), "InvalidRequest", "the wallet answers the page's main frame only")
        // Another origin with the document's token: refused.
        call(session, page, 5, token, "getConnectionStatus", from = "http://localhost:10999")
        assertRefused(reply(page, 5), "InvalidRequest", "the call comes from http://localhost:10999, not from $origin, the page the wallet answers")
        // Another proxy with the document's token (a document that learned it): refused.
        val other = Proxy()
        call(session, other, 6, token, "getConnectionStatus")
        assertRefused(reply(other, 6), "Disconnected", otherDocument)
        // A frame's hello: refused, and the document keeps its token and its connection.
        assertRefused(hello(session, other, id = 7, mainFrame = false), "InvalidRequest", "the wallet answers the page's main frame only")
        call(session, page, 8, token, "getConnectionStatus")
        assertEquals("connected", status(reply(page, 8)))
        // Nothing reached the other proxy but its own two refusals.
        assertEquals(other.posted.joinToString("\n"), 2, other.posted.size)
    }

    @Test
    fun testAnEarlierDocumentsProxyIsRefusedAndAnEndedDocumentsAnswersDropped() {
        val session = session()
        val first = Proxy()
        val firstToken = token(session, first)
        connect(session, first, 2, firstToken)

        // The main frame moves (its `onPageStarted`): the next document says hello through its own proxy.
        session.documentGone()
        val second = Proxy()
        val secondToken = token(session, second)
        assertNotEquals(firstToken, secondToken)
        // The earlier document's proxy, with its own token or with the new one: refused.
        call(session, first, 10, firstToken, "getConnectionStatus")
        assertRefused(reply(first, 10), "Disconnected", otherDocument)
        call(session, first, 11, secondToken, "getConnectionStatus")
        assertRefused(reply(first, 11), "Disconnected", otherDocument)
        // The connection went with the earlier document.
        call(session, second, 12, secondToken, "getConnectionStatus")
        assertEquals("disconnected", status(reply(second, 12)))
        // A hello through the earlier document's proxy is refused too: the document after it keeps its token.
        assertRefused(hello(session, first, id = 20), "Disconnected", otherDocument)
        call(session, second, 21, secondToken, "getConnectionStatus")
        assertEquals("disconnected", status(reply(second, 21)))
        // A hello whose value is not `true` is no hello: refused, and the document keeps its token.
        session.received("""{"id":22,"hello":1}""", origin = origin, isMainFrame = true, proxy = second)
        assertRefused(reply(second, 22), "InvalidRequest", "a malformed hello: its value is true")
        call(session, second, 23, secondToken, "getConnectionStatus")
        assertEquals("disconnected", status(reply(second, 23)))

        // A call under way when its document ends: answered `Disconnected` at once, its approval gone, and never again.
        call(session, second, 13, secondToken, "connect", """["$network"]""")
        assertTrue("the approval", waitFor(10.0) { session.approvals.head != null })
        session.documentGone()
        assertRefused(reply(second, 13), "Disconnected", DappSession.moved)
        assertNull("the approval goes with its document", session.approvals.head)
        pause(1.0)
        assertEquals(second.replies(13).joinToString { it.compactText }, 1, second.replies(13).size)

        // An ask of the page's key material whose document ends: the ask fails, and the page's late answer through
        // that document's proxy is dropped.
        val third = Proxy()
        val thirdToken = token(session, third)
        var asked: Result<JSONValue>? = null
        session.scope.launch { asked = runCatching { session.askPage(handle = "kmp-1", piece = "getZKIR", location = "contract:test", max = 1024) } }
        assertTrue("the ask", waitFor(10.0) { third.posted.any { it.contains("\"ask\":") } })
        val ask = JSON.value(third.posted.first { it.contains("\"ask\":") })
        assertEquals(ask.compactText, thirdToken, ask["token"]?.string)
        assertEquals(ask.compactText, "kmp-1", ask["handle"]?.string)
        assertEquals(ask.compactText, "getZKIR", ask["piece"]?.string)
        assertEquals(ask.compactText, "contract:test", ask["location"]?.string)
        assertEquals(ask.compactText, 1024L, ask["max"]?.int)
        session.documentGone()
        assertTrue("the ask ends with its document", waitFor(10.0) { asked != null })
        assertTrue(asked.toString(), asked!!.isFailure)
        val posted = third.posted.size
        session.received("""{"answer":${ask["ask"]?.int},"reply":{"ok":true,"bytes":"AAE="}}""", origin = origin, isMainFrame = true, proxy = third)
        pause(0.5)
        assertEquals(third.posted.joinToString("\n"), posted, third.posted.size)
    }

    @Test
    fun testAnAnswerIsTakenFromTheDocumentsProxyAndOriginOnly() {
        val session = session()
        val page = Proxy()
        token(session, page)
        var asked: Result<JSONValue>? = null
        session.scope.launch { asked = runCatching { session.askPage(handle = "kmp-1", piece = "getZKIR", location = "contract:test", max = 1024) } }
        assertTrue("the ask", waitFor(10.0) { page.posted.any { it.contains("\"ask\":") } })
        val ask = JSON.value(page.posted.first { it.contains("\"ask\":") })["ask"]?.int
        val answer = """{"answer":$ask,"reply":{"ok":true,"bytes":"AAE="}}"""
        // Through the document's proxy from another origin, or from a frame: dropped, and the ask still waits.
        session.received(answer, origin = "http://localhost:10999", isMainFrame = true, proxy = page)
        session.received(answer, origin = origin, isMainFrame = false, proxy = page)
        pause(0.5)
        assertNull(asked)
        // Through the document's proxy from its origin: taken.
        session.received(answer, origin = origin, isMainFrame = true, proxy = page)
        assertTrue("the answer", waitFor(10.0) { asked != null })
        assertEquals("AAE=", asked!!.getOrThrow()["bytes"]?.string)
        // No answer is replied to: the hello's reply and the ask only.
        assertEquals(page.posted.joinToString("\n"), 2, page.posted.size)
    }

    @Test
    fun testAnAnswerOverTheLimitEndsItsAsk() {
        val session = session()
        val page = Proxy()
        token(session, page)
        var asked: Result<JSONValue>? = null
        session.scope.launch { asked = runCatching { session.askPage(handle = "kmp-1", piece = "getProverKey", location = "contract:test", max = 1024) } }
        assertTrue("the ask", waitFor(10.0) { page.posted.any { it.contains("\"ask\":") } })
        val ask = JSON.value(page.posted.first { it.contains("\"ask\":") })["ask"]?.int
        val limit = DappSession.messageLimit
        val long = """{"answer":$ask,"reply":{"ok":true,"bytes":"""" + "A".repeat(limit) + """"}}"""
        // From a frame, or from another origin: dropped, and the ask still waits.
        session.received(long, origin = origin, isMainFrame = false, proxy = page)
        session.received(long, origin = "http://localhost:10999", isMainFrame = true, proxy = page)
        pause(0.5)
        assertNull(asked)
        // Through the document's proxy from its origin: the ask ends with the refusal, its bytes unread.
        session.received(long, origin = origin, isMainFrame = true, proxy = page)
        assertTrue("the ask ends", waitFor(10.0) { asked != null })
        val reply = asked!!.getOrThrow()
        assertEquals(reply.compactText, false, reply["ok"]?.bool)
        assertEquals(reply.compactText, "a message of ${int(long.length)} characters is over the wallet's limit of ${int(limit)}", reply["reason"]?.string)
        // No answer is replied to: the hello's reply and the ask only.
        assertEquals(page.posted.joinToString("\n"), 2, page.posted.size)
    }

    @Test
    fun testAMessageIsRefusedUnreadFromAFrameOrOverTheLimit() {
        val session = session()
        val page = Proxy()
        val token = token(session, page)
        // A frame's message is refused before its text is read: not JSON after its start, it gets its refusal with its id.
        session.received("""{"id":3,"token":"$token" and no more JSON""", origin = origin, isMainFrame = false, proxy = page)
        assertRefused(reply(page, 3), "InvalidRequest", "the wallet answers the page's main frame only")
        // A message longer than the longest a page sends (a prover key's answer): refused unread, with its id.
        val limit = DappSession.messageLimit
        val long = """{"id":4,"token":"$token","method":"getConnectionStatus","args":["""" + "x".repeat(limit) + """"]}"""
        session.received(long, origin = origin, isMainFrame = true, proxy = page)
        assertRefused(reply(page, 4), "InvalidRequest", "a message of ${int(long.length)} characters is over the wallet's limit of ${int(limit)}")
        // A message that is not text (an `ArrayBuffer`, which the modal hands on as none): refused, with no id.
        session.received(null, origin = origin, isMainFrame = true, proxy = page)
        val last = JSON.value(page.posted.last())
        assertEquals(last.compactText, "null", last["id"]?.compactText)
        assertRefused(last["reply"] ?: JSONValue.`null`, "InvalidRequest", "a message to the wallet is JSON text")
        // The document goes on.
        call(session, page, 5, token, "getConnectionStatus")
        assertEquals("disconnected", status(reply(page, 5)))
    }

    @Test
    fun testAnEndedSessionRefusesEveryMessage() {
        val session = session()
        val page = Proxy()
        val token = token(session, page)
        connect(session, page, 2, token)
        val closed = "the wallet's page for this dApp was closed: open it again and connect"
        session.end(closed)
        assertTrue(session.ended)
        call(session, page, 3, token, "getConnectionStatus")
        assertRefused(reply(page, 3), "Disconnected", closed)
        val next = Proxy()
        assertRefused(hello(session, next, id = 4), "Disconnected", closed)
        assertNotNull(session.gate.ended)
    }
}
