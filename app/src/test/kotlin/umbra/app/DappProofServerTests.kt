// SC-001's proof server case (spec 00104, Part 4; Decision 1), on the JVM: with Config's Prover at a stand-in proof
// server, a dApp's fee and its circuit are proved there and none of them in the app. The session (`DappSession`) runs
// over the transfer fixture (whose Dust pays a fee), fed the messages a WebView's listener would give it, as in
// `DappSessionTests`; the calls and the page's key material are the example dApp counter's (the library's fixture
// `wallet/src/test/resources/fixtures/dapp-counter.json`: its deploy, one check and one proof).
//
// The app starts clean, so it holds no proving material, and Config's material source is a port where nothing listens,
// so no proof could be made in the app: the deploy's fee intent goes to the stand-in's `/prove` and is bound without
// sealing, then sealed and checked as well formed (the wallet's own check does not verify Dust proofs, and the stand-in's
// are empty); the counter's check goes to its `/check` (the stand-in answers as a proof server answers that check:
// three transcript checks with no value) and its proof to its `/prove`, with the page's key material in the body. The
// prover's requests are all the server's, and no material or circuit parameters file was written. Nothing reaches a
// node: the transaction is handed back, not submitted. The fixture's Dust chain waits for its paths
// (`-UmbraUITestPathsWait`): the fee is drafted after a sync for them (Decision 8 of spec 00105), as the iOS app's
// counter test in `DappUITests` does.
//
// Android's own, as the web wallet's: the iOS app proves on the device only.

package umbra.app

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.test.core.app.ApplicationProvider
import androidx.webkit.JavaScriptReplyProxy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONValue
import java.io.File
import java.net.ServerSocket
import java.util.Base64

class DappProofServerTests : WalletUITest() {
    /** A document's reply proxy: what the app posts through it, kept. */
    private class Proxy : JavaScriptReplyProxy() {
        val posted = ArrayList<String>()

        override fun postMessage(message: String) {
            posted.add(message)
        }

        override fun postMessage(arrayBuffer: ByteArray) {
            posted.add("${arrayBuffer.size} bytes")
        }

        fun messages(): List<JSONValue> = posted.mapNotNull { runCatching { JSON.value(it) }.getOrNull() }

        /** The replies posted with `id`. */
        fun replies(id: Int): List<JSONValue> = messages().filter { it["id"]?.int == id.toLong() }.mapNotNull { it["reply"] }
    }

    private val origin = "http://127.0.0.1:10999"

    /** The library's fixture of the example dApp counter, read from the wallet module beside this one. */
    private val fixture: JsonObject by lazy {
        val name = "wallet/src/test/resources/fixtures/dapp-counter.json"
        val file = listOf(File("../$name"), File(name)).first { it.exists() }
        Json.parseToJsonElement(file.readText()).jsonObject
    }
    private val circuit: JsonObject get() = fixture["circuit"]!!.jsonObject

    private fun circuitField(name: String): String = circuit[name]!!.jsonPrimitive.content

    /** Config's prover picker set to `name`, from its menu (as `ProofServerUITests` sets it). */
    private fun chooseProver(name: String) {
        tab("Config")
        val picker = el("prover-picker")
        assertTrue(picker.waitForExistence(10.0))
        bring(picker)
        centre(picker)
        picker.tap()
        val item = Element(name, listOf(hasText(name) and hasAnyAncestor(hasTestTag("menu")) to false))
        assertTrue("the menu's $name", item.waitForExistence(5.0))
        item.tap()
        assertTrue("Config shows $name", waitFor(5.0) { picker.value == name })
    }

    private fun call(session: DappSession, proxy: Proxy, id: Int, token: String, method: String, args: String = "[]") {
        session.received("""{"id":$id,"token":"$token","method":"$method","args":$args}""", origin = origin, isMainFrame = true, proxy = proxy)
    }

    /** The asks for the page's key material answered so far, by id. */
    private val answered = HashSet<Long>()

    /**
     * The reply with `id` posted through `proxy`, waited for, while the asks for the page's key material posted meanwhile
     * are answered with the counter's pieces (and counted in `asked`).
     */
    private fun reply(session: DappSession, proxy: Proxy, id: Int, asked: MutableList<String>, timeout: Double = 30.0): JSONValue {
        val came = waitFor(timeout) {
            for (m in proxy.messages()) {
                val ask = m["ask"]?.int ?: continue
                if (!answered.add(ask)) continue
                val piece = m["piece"]?.string ?: ""
                asked.add(piece)
                val bytes = when (piece) {
                    "getZKIR" -> circuitField("ir")
                    "getProverKey" -> circuitField("proverKey")
                    "getVerifierKey" -> circuitField("verifierKey")
                    else -> throw AssertionError("an ask for $piece")
                }
                assertEquals(m.compactText, circuitField("keyLocation"), m["location"]?.string)
                session.received("""{"answer":$ask,"reply":{"ok":true,"bytes":"$bytes"}}""", origin = origin, isMainFrame = true, proxy = proxy)
            }
            proxy.replies(id).isNotEmpty()
        }
        assertTrue("a reply to $id", came)
        return proxy.replies(id).first()
    }

    private fun assertOk(reply: JSONValue) = assertEquals(reply.compactText, true, reply["ok"]?.bool)

    private fun base64(hex: String): String = Base64.getEncoder().encodeToString(Bytes.fromHex(hex))

    @Test
    fun testADappsFeeAndCircuitAreProvedAtTheProofServer() {
        val server = StandInProofServer()
        try {
            launchTransferFixture(extra = listOf("-UmbraUITestPathsWait"))
            val closed = ServerSocket(0).use { it.localPort }
            setAddress("address-material", "http://127.0.0.1:$closed/")
            chooseProver("External proof server")
            setAddress("address-prover", server.address)
            save(expect = "Saved and synced.")
            val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
            assertEquals(server.address, app.model.config.proofServerInUse)
            assertEquals("no proving material on this device", 0, app.prover.heldCount)
            val network = app.model.state!!.view.network
            assertEquals("the counter's chain is the fixture's", fixture["network"]!!.jsonPrimitive.content, network)

            val session = DappSession("$origin/page.html").also { it.attach(app = app.model, prover = app.prover, transfer = app.transfer) }
            val page = Proxy()
            val asked = ArrayList<String>()
            session.received("""{"id":1,"hello":true}""", origin = origin, isMainFrame = true, proxy = page)
            val token = reply(session, page, 1, asked)["value"]?.string ?: throw AssertionError("no token: ${page.posted}")
            call(session, page, 2, token, "connect", """["$network"]""")
            assertTrue("the approval", waitFor(10.0) { session.approvals.head != null })
            session.approvals.decide(session.approvals.head!!.id, approve = true)
            assertOk(reply(session, page, 2, asked))

            // The deploy's fee: approved, its intent proved at the server, bound without sealing, sealed and checked.
            val deploy = fixture["deploy"]!!.jsonPrimitive.content
            call(session, page, 3, token, "balanceUnsealedTransaction", """["$deploy"]""")
            assertTrue("the approval", waitFor(30.0) { session.approvals.head != null })
            assertEquals("Balance a transaction", session.approvals.head!!.title)
            session.approvals.decide(session.approvals.head!!.id, approve = true)
            val balanced = reply(session, page, 3, asked, timeout = 120.0)
            assertOk(balanced)
            val tx = balanced["value"]?.get("tx")?.string ?: ""
            assertTrue("a balanced transaction (${tx.length} hex digits)", tx.length > deploy.length)
            val feeProofs = server.seen.filter { it.path == "/prove" }
            assertEquals(server.seen.toString(), 1, feeProofs.size)
            assertTrue(feeProofs.toString(), feeProofs.all { it.method == "POST" && it.contentType == "application/octet-stream" && it.bytes > 0 })

            // The counter's circuit: a proving provider standing for the page's key material provider.
            call(session, page, 4, token, "getProvingProvider", """[{"keyMaterial":"kmp-1"}]""")
            val provided = reply(session, page, 4, asked)
            assertOk(provided)
            val provider = provided["value"]?.get("provingProvider")?.string ?: throw AssertionError(provided.compactText)
            val location = circuitField("keyLocation")

            // Its check at the server: the page asked for its ZKIR once; three transcript checks, none with a value.
            val dollar = '$'
            call(session, page, 5, token, "check", """["$provider",{"${dollar}bytes":"${base64(circuitField("checkPreimage"))}"},"$location"]""")
            val checked = reply(session, page, 5, asked, timeout = 60.0)
            assertOk(checked)
            val values = checked["value"]?.array ?: throw AssertionError(checked.compactText)
            assertEquals(checked.compactText, circuitField("checkSkips").toInt(), values.size)
            assertTrue(checked.compactText, values.all { it["${dollar}undefined"]?.bool == true })
            assertEquals(listOf("getZKIR"), asked)
            val checks = server.seen.filter { it.path == "/check" }
            assertEquals(server.seen.toString(), 1, checks.size)
            assertTrue(checks.toString(), checks.all { it.method == "POST" && it.contentType == "application/octet-stream" && it.bytes > 0 })

            // Its proof at the server: the prover key and the verifier key asked (the ZKIR is held), and sent in the body.
            call(
                session, page, 6, token, "prove",
                """["$provider",{"${dollar}bytes":"${base64(circuitField("provePreimage"))}"},"$location",{"${dollar}bigint":"${circuitField("overwriteBindingInput")}"}]""",
            )
            val proved = reply(session, page, 6, asked, timeout = 120.0)
            assertOk(proved)
            val proof = proved["value"]?.get("${dollar}bytes")?.string ?: throw AssertionError(proved.compactText)
            assertTrue("a proof's bytes", Base64.getDecoder().decode(proof).isNotEmpty())
            assertEquals(listOf("getZKIR", "getProverKey", "getVerifierKey"), asked)
            val proofs = server.seen.filter { it.path == "/prove" }
            assertEquals(server.seen.toString(), 2, proofs.size)
            val proverKey = Base64.getDecoder().decode(circuitField("proverKey")).size
            assertTrue("the circuit's body carries the page's prover key: ${proofs.last()}", proofs.last().bytes > proverKey)

            // None of them in the app: every prover request was the server's, and no material or parameters file was written.
            val requests = app.prover.requests
            assertEquals(requests.joinToString { it.label }, listOf("the fee of a dApp's transaction", "a dApp's circuit $location"), requests.map { it.label })
            assertTrue(requests.joinToString { "${it.label}: ${it.server}, ${it.state}" }, requests.all { it.server == server.address && it.state.name == "done" })
            val folders = app.noBackupFilesDir
            val written = listOf("ProvingMaterial", "CircuitParameters").flatMap { name -> File(folders, name).walk().filter { it.isFile }.map { it.name }.toList() }
            assertEquals("no material or parameters file", emptyList<String>(), written)
            assertEquals(0, app.prover.heldCount)
            println(
                "DAPP proof server: fee ${feeProofs.single().bytes} bytes up, balanced ${tx.length / 2} bytes; check ${checks.single().bytes} bytes up, " +
                    "${values.size} values; proof ${proofs.last().bytes} bytes up; asks ${asked.joinToString()}; requests ${requests.joinToString { "${it.label} at ${it.server}" }}",
            )
            session.end("the test ended")
        } finally {
            server.close()
        }
    }
}
