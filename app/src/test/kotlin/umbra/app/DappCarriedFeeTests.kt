// A dApp's fee and the Dust its transaction carries (spec 00105, Decision 6), and a dApp's drafts before their syncs
// for the paths (Decision 8), on the JVM: the session (`DappSession`) over the transfer fixture, fed the messages a
// WebView's listener would give it, as in `DappProofServerTests`. The transactions are the example counter's deploy
// carrying Dust toward its fee (the library's fixture `wallet/src/test/resources/fixtures/dapp-carried.json`, the iOS
// wallet's `Fixtures/dapp-carried.json`): part of the fee, and all of it. No node, no proving material, no proof server.
//
// - `testADappFeeCarriedByItsTransaction`: part of it carried: the approval says what the carried Dust pays and what
//   this wallet pays, adding up to the fee; refused. All of it: the approval says this wallet pays none; approved, the
//   deploy is balanced with nothing proved and nothing held, so a transfer's fee still finds the wallet's chain; its
//   record holds no chain.
// - `testADappFeeCarriedWholeIsDraftedWithNoSync`: the Dust chain's paths wait and the sync for them keeps failing
//   (`-UmbraUITestPathsWait`, `-UmbraUITestPathsSyncFails`). The deploy whose carried Dust pays its whole fee takes no
//   chain: drafted with no sync, approved, balanced. The one that carries part of it takes a chain: refused after the
//   syncs, before any approval, told how many chains are not synced; so is a transfer, told how many coins and chains.
//
// Ported from the iOS wallet's `App/UmbraWalletAppUITests/DappUITests.swift` (`testDappFeeCarriedByItsTransaction`,
// `testDappFeeCarriedWholeIsDraftedWithNoSync`), which drive the stand-in dApp's page in the app's web view; the page's
// own side runs on an emulator only (`app/src/androidTest/kotlin/umbra/app/DappUITests.kt`).

package umbra.app

import androidx.test.core.app.ApplicationProvider
import androidx.webkit.JavaScriptReplyProxy
import java.io.File
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.JSON
import umbra.client.JSONValue

class DappCarriedFeeTests : WalletUITest() {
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

    /** The library's fixture of the deploys carrying Dust, read from the wallet module beside this one. */
    private val carried: JSONValue by lazy {
        val name = "wallet/src/test/resources/fixtures/dapp-carried.json"
        JSON.value(listOf(File("../$name"), File(name)).first { it.exists() }.readText())
    }

    /** The transfer fixture's recipient: a shielded address of its network. */
    private val recipient: String by lazy {
        val name = "wallet/src/test/resources/fixtures/transfer-web-wallet.json"
        JSON.value(listOf(File("../$name"), File(name)).first { it.exists() }.readText())["recipient"]!!.string!!
    }

    private fun call(session: DappSession, proxy: Proxy, id: Int, token: String, method: String, args: String = "[]") {
        session.received("""{"id":$id,"token":"$token","method":"$method","args":$args}""", origin = origin, isMainFrame = true, proxy = proxy)
    }

    private fun reply(proxy: Proxy, id: Int, timeout: Double = 30.0): JSONValue {
        assertTrue("a reply to $id", waitFor(timeout) { proxy.replies(id).isNotEmpty() })
        return proxy.replies(id).first()
    }

    /** The approval on the screen, waited for: its title is `title`; its lines. */
    private fun approval(session: DappSession, title: String): List<String> {
        assertTrue("the approval $title", waitFor(30.0) { session.approvals.head != null })
        val head = session.approvals.head!!
        assertEquals(head.lines.toString(), title, head.title)
        return head.lines
    }

    private fun decide(session: DappSession, approve: Boolean) {
        session.approvals.decide(session.approvals.head!!.id, approve = approve)
    }

    /** A session over the transfer fixture launched with `extra`, its page connected. Returns the session, its page and its token. */
    private fun connected(extra: List<String> = emptyList()): Triple<DappSession, Proxy, String> {
        launchTransferFixture(extra = extra)
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        val network = app.model.state!!.view.network
        assertEquals("the carried deploys' chain is the fixture's", carried["network"]?.string, network)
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

    private fun deploy(name: String): String = carried[name]!!["transaction"]!!.string!!

    private fun transferArgs(): String =
        """[[{"kind":"shielded","type":"${"00".repeat(32)}","value":{"${'$'}bigint":"1"},"recipient":"$recipient"}]]"""

    @Test
    fun testADappFeeCarriedByItsTransaction() {
        val (session, page, token) = connected()
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()

        // Part of the fee carried (0.500046029 DUST): the approval says both parts, which add up to the fee; refused.
        call(session, page, 3, token, "balanceUnsealedTransaction", """["${deploy("part")}"]""")
        val part = approval(session, "Balance a transaction")
        assertEquals(part.joinToString(" | "), 3, part.size)
        assertEquals("$origin asks this wallet to pay the fee of a transaction it built, and to hand it back unsubmitted.", part.first())
        val carriedPart = " DUST: 0.500046029 DUST paid by the Dust the transaction carries, "
        val feeLine = part.last()
        assertTrue(
            feeLine,
            feeLine.startsWith("The fee is ") && feeLine.contains(carriedPart) &&
                feeLine.endsWith(" DUST from this wallet. No other token leaves this wallet or comes back to it."),
        )
        val fee = feeLine.removePrefix("The fee is ").substringBefore(carriedPart)
        val mine = feeLine.substringAfter(carriedPart).substringBefore(" DUST from this wallet.")
        assertEquals(feeLine, BigDecimal(fee) - BigDecimal("0.500046029"), BigDecimal(mine))
        decide(session, approve = false)
        val refused = reply(page, 3)
        assertEquals(refused.compactText, "Rejected", refused["error"]?.get("code")?.string)

        // All of it carried: this wallet pays none; approved, balanced with nothing proved: this run has no material.
        call(session, page, 4, token, "balanceUnsealedTransaction", """["${deploy("whole")}"]""")
        val whole = approval(session, "Balance a transaction")
        assertEquals(whole.joinToString(" | "), 3, whole.size)
        assertEquals("$origin asks this wallet to complete a transaction it built, and to hand it back unsubmitted.", whole.first())
        assertTrue(
            whole.last(),
            whole.last().startsWith("The fee is ") &&
                whole.last().endsWith(" DUST, paid by the Dust the transaction carries: none from this wallet. No other token leaves this wallet or comes back to it."),
        )
        decide(session, approve = true)
        val balanced = reply(page, 4, timeout = 60.0)
        assertEquals(balanced.compactText, true, balanced["ok"]?.bool)
        val tx = balanced["value"]?.get("tx")?.string ?: ""
        assertTrue("a balanced transaction (${tx.length} hex digits)", tx.length > deploy("whole").length)
        assertEquals("nothing proved", emptyList<String>(), app.prover.requests.map { it.label })

        // Nothing held: a transfer's fee still finds the wallet's one Dust chain (its approval comes; refused).
        call(session, page, 5, token, "makeTransfer", transferArgs())
        approval(session, "Transfer")
        decide(session, approve = false)
        assertEquals(reply(page, 5).compactText, "Rejected", reply(page, 5)["error"]?.get("code")?.string)
        session.end("the test ended")

        val rows = transfersSent()
        record("dapp.txt", "transfers: " + rows.joinToString(" || "))
        assertEquals(rows.joinToString(" || "), 1, rows.size)
        val kept = rows.first()
        assertTrue(kept, kept.startsWith("fee of a dApp's transaction, Dust no chain; returned; ") && kept.contains("for $origin"))
        println("DAPP carried: part \"${part.last()}\", refused; whole \"${whole.last()}\", balanced ${tx.length / 2} bytes, nothing proved; record $kept")
    }

    @Test
    fun testADappFeeCarriedWholeIsDraftedWithNoSync() {
        val (session, page, token) = connected(extra = listOf("-UmbraUITestPathsWait", "-UmbraUITestPathsSyncFails"))

        // All of the fee carried: no chain taken, so no sync for the paths that wait: approved and balanced.
        call(session, page, 3, token, "balanceUnsealedTransaction", """["${deploy("whole")}"]""")
        val whole = approval(session, "Balance a transaction")
        assertEquals("$origin asks this wallet to complete a transaction it built, and to hand it back unsubmitted.", whole.first())
        decide(session, approve = true)
        val balanced = reply(page, 3, timeout = 60.0)
        assertEquals(balanced.compactText, true, balanced["ok"]?.bool)

        // Part of it carried: the fee takes a chain, which the syncs cannot read: refused before any approval.
        call(session, page, 4, token, "balanceUnsealedTransaction", """["${deploy("part")}"]""")
        val part = reply(page, 4, timeout = 60.0)
        assertEquals(part.compactText, "InternalError", part["error"]?.get("code")?.string)
        assertEquals(
            "this wallet's Dust could not be synced to pay the fee: 1 Dust chain not synced (after 3 syncs for the paths, the last of which failed)",
            part["error"]?.get("reason")?.string,
        )
        assertNull("no approval", session.approvals.head)

        // A transfer uses a coin and the chain: refused the same way, told how many of each, before any approval.
        call(session, page, 5, token, "makeTransfer", transferArgs())
        val transfer = reply(page, 5, timeout = 60.0)
        assertEquals(transfer.compactText, "InternalError", transfer["error"]?.get("code")?.string)
        assertEquals(
            "the coins this transfer uses could not be synced: 1 coin not synced; 1 Dust chain not synced " +
                "(after 3 syncs for the paths, the last of which failed)",
            transfer["error"]?.get("reason")?.string,
        )
        assertNull("no approval", session.approvals.head)
        println("DAPP carried with the paths unsynced: whole balanced; part ${part["error"]?.compactText}; transfer ${transfer["error"]?.compactText}")
        session.end("the test ended")
    }
}
