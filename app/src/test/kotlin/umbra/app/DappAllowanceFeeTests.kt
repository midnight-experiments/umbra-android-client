// A dApp's fee allowance (spec 00105, Decisions 10 and 11) through the connector, on the JVM: the session
// (`DappSession`) over the transfer fixture, fed the messages a WebView's listener would give it, as in
// `DappCarriedFeeTests`. The transactions are the web wallet's (the library's fixture
// `wallet/src/test/resources/fixtures/dapp-allowance.json`): the example counter's deploy with a Dust registration of
// the fixture wallet's NIGHT, its allowance what that NIGHT generated (`covered`) or one speck more (`above`). The
// fixture holds that NIGHT as a topic's frame brought it, with no block time and no `registeredForDustGeneration`
// (`-UmbraUITestNightRow`); the read of what it lacks answers from routes of the fixture's own. No node, no proving
// material, no proof server.
//
// - `testADappFeeTheAllowancePays`: covered: the draft counts the row, so the row is read first, then the fee drafted;
//   the approval says the transaction's Dust pays the whole fee; approved, balanced with nothing proved, and checked
//   with the same rows.
// - `testADappFeeAboveTheAllowanceIsRefused`: above: `InvalidRequest` in the web wallet's words, before any approval.
// - `testAFailedReadOfTheNightIsRefused`: the routes fail (`-UmbraUITestNightRowsFail`): `InternalError` in the web
//   wallet's words, before any approval.
//
// The iOS wallet's App/UmbraWalletAppUITests/DappUITests.swift drives the same cases in the app's web view.

package umbra.app

import androidx.test.core.app.ApplicationProvider
import androidx.webkit.JavaScriptReplyProxy
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.JSON
import umbra.client.JSONValue

class DappAllowanceFeeTests : WalletUITest() {
    /** A document's reply proxy: what the app posts through it, kept. */
    private class Proxy : JavaScriptReplyProxy() {
        val posted = ArrayList<String>()

        override fun postMessage(message: String) {
            posted.add(message)
        }

        override fun postMessage(arrayBuffer: ByteArray) {
            posted.add("${arrayBuffer.size} bytes")
        }

        fun replies(id: Int): List<JSONValue> =
            posted.mapNotNull { runCatching { JSON.value(it) }.getOrNull() }.filter { it["id"]?.int == id.toLong() }.mapNotNull { it["reply"] }
    }

    private val origin = "http://127.0.0.1:10999"

    /** The library's fixture of the deploys with a registration, read from the wallet module beside this one. */
    private val allowance: JSONValue by lazy {
        val name = "wallet/src/test/resources/fixtures/dapp-allowance.json"
        JSON.value(listOf(File("../$name"), File(name)).first { it.exists() }.readText())
    }

    private fun call(session: DappSession, proxy: Proxy, id: Int, token: String, method: String, args: String = "[]") {
        session.received("""{"id":$id,"token":"$token","method":"$method","args":$args}""", origin = origin, isMainFrame = true, proxy = proxy)
    }

    private fun reply(proxy: Proxy, id: Int, timeout: Double = 30.0): JSONValue {
        assertTrue("a reply to $id", waitFor(timeout) { proxy.replies(id).isNotEmpty() })
        return proxy.replies(id).first()
    }

    private fun approval(session: DappSession, title: String): List<String> {
        assertTrue("the approval $title", waitFor(30.0) { session.approvals.head != null })
        val head = session.approvals.head!!
        assertEquals(head.lines.toString(), title, head.title)
        return head.lines
    }

    private fun decide(session: DappSession, approve: Boolean) {
        session.approvals.decide(session.approvals.head!!.id, approve = approve)
    }

    /**
     * The transfer fixture launched with `extra`, holding the fixture's NIGHT as a frame brought it, its unshielded
     * tokens read (the Wallet screen's switch on); a session over it, its page connected.
     */
    private fun connected(extra: List<String> = emptyList()): Triple<DappSession, Proxy, String> {
        // The row whole, as a server that runs `core-dust-generations` gives it; the fixture holds it as a frame brought it.
        val row = allowance["row"]!!.compactText.removeSuffix("}") + ",\"registeredForDustGeneration\":false}"
        launchTransferFixture(extra = listOf("-UmbraUITestNightRow", row) + extra)
        tab("Wallet")
        setSwitch("unshielded-switch", true)
        val night = el("unshielded-token-NIGHT")
        assertTrue("the NIGHT row", night.waitForExistence(30.0))
        bring(night)
        assertTrue(night.label, night.label.contains("5 outputs"))
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        val network = app.model.state!!.view.network
        assertEquals("the fixture's chain", allowance["network"]?.string, network)
        val session = DappSession("$origin/page.html").also { it.attach(app = app.model, prover = app.prover, transfer = app.transfer) }
        val page = Proxy()
        session.received("""{"id":1,"hello":true}""", origin = origin, isMainFrame = true, proxy = page)
        val token = reply(page, 1)["value"]?.string ?: throw AssertionError("no token: ${page.posted}")
        call(session, page, 2, token, "connect", """["$network"]""")
        approval(session, "Connect")
        decide(session, approve = true)
        assertEquals(true, reply(page, 2)["ok"]?.bool)
        return Triple(session, page, token)
    }

    private fun deploy(name: String): String = allowance[name]!!["transaction"]!!.string!!

    @Test
    fun testADappFeeTheAllowancePays() {
        val (session, page, token) = connected()
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        call(session, page, 3, token, "balanceUnsealedTransaction", """["${deploy("covered")}"]""")
        val lines = approval(session, "Balance a transaction")
        assertEquals("$origin asks this wallet to complete a transaction it built, and to hand it back unsubmitted.", lines.first())
        assertTrue(
            lines.last(),
            lines.last().startsWith("The fee is ") &&
                lines.last().endsWith(" DUST, paid by the Dust the transaction carries: none from this wallet. No other token leaves this wallet or comes back to it."),
        )
        decide(session, approve = true)
        val balanced = reply(page, 3, timeout = 60.0)
        assertEquals(balanced.compactText, true, balanced["ok"]?.bool)
        val tx = balanced["value"]?.get("tx")?.string ?: ""
        assertTrue("a balanced transaction (${tx.length} hex digits)", tx.length > deploy("covered").length)
        assertEquals("nothing proved", emptyList<String>(), app.prover.requests.map { it.label })
        session.end("the test ended")
        println("DAPP allowance covered: \"${lines.last()}\", balanced ${tx.length / 2} bytes, nothing proved")
    }

    @Test
    fun testADappFeeAboveTheAllowanceIsRefused() {
        val (session, page, token) = connected()
        call(session, page, 3, token, "balanceUnsealedTransaction", """["${deploy("above")}"]""")
        val refused = reply(page, 3, timeout = 60.0)
        val web = allowance["above"]!!["web"]!!
        assertEquals(refused.compactText, web["code"]?.string, refused["error"]?.get("code")?.string)
        assertEquals(web["message"]?.string, refused["error"]?.get("reason")?.string)
        assertNull("no approval", session.approvals.head)
        session.end("the test ended")
        println("DAPP allowance above: ${refused["error"]?.compactText}")
    }

    @Test
    fun testAFailedReadOfTheNightIsRefused() {
        val (session, page, token) = connected(extra = listOf("-UmbraUITestNightRowsFail"))
        call(session, page, 3, token, "balanceUnsealedTransaction", """["${deploy("covered")}"]""")
        val refused = reply(page, 3, timeout = 60.0)
        assertEquals(refused.compactText, "InternalError", refused["error"]?.get("code")?.string)
        assertEquals(
            "the creation time of this wallet's NIGHT the transaction registers could not be read: " +
                "ServerError: 500 internal: unshielded/changes: the transfer fixture's routes fail",
            refused["error"]?.get("reason")?.string,
        )
        assertNull("no approval", session.approvals.head)
        session.end("the test ended")
        println("DAPP allowance, the read failed: ${refused["error"]?.compactText}")
    }
}
