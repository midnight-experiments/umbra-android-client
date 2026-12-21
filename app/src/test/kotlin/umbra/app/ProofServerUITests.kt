// Config's prover, as screen tests on the JVM: Android's own, as the web wallet's Config (`proving`, `prover`), where the
// iOS app has no proof server.
//
// - `testTheProverSetting`: Config starts on "In this app", with no proof server's field; "External proof server"
//   shows the field, its Test and the warning that the server is given the coins' secret keys and that the memory check
//   does not apply; Save with no address is refused and saves nothing; an address saved is kept over a new launch, in
//   the configuration's JSON (`proving`, `proofServer`); Restore Default Settings brings back "In this app".
// - `testTheProofServersTest`: Test against a stand-in proof server (OkHttp's MockWebServer): its version and its jobs,
//   from `GET /version` and `GET /ready` alone; an address that answers but not as a proof server; a port where
//   nothing listens.
// - `testSendAtAProofServer`: on the transfer fixture, with the room Android reports below what a proof needs
//   (`-UmbraUITestProverRoom 400`, which refuses a proof in the app: `SendUITests.testSendProofFails`), a transfer
//   sent with a stand-in proof server set: the review says where the proofs are made and asks for no material; one
//   `POST /prove` a proof, `application/octet-stream`; the node's verdict and the submission follow; accepted. The
//   stand-in's proofs are empty and the stand-in node checks none. Needs the stand-in node and the material's source:
//   `scripts/app-stand-in-tests.sh`.

package umbra.app

import android.content.Context
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.test.core.app.ApplicationProvider
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.Collections

/**
 * A stand-in proof server: its version and readiness, an empty proof for each `/prove`, and for each `/check` the answer a
 * proof server gives the example dApp counter's check (`DappProofServerTests`); every request recorded.
 */
internal class StandInProofServer {
    data class Seen(val method: String, val path: String, val contentType: String?, val bytes: Int)

    val seen: MutableList<Seen> = Collections.synchronizedList(ArrayList())
    private val server = MockWebServer()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readByteArray()
                seen.add(Seen(request.method ?: "", request.path ?: "", request.getHeader("Content-Type"), body.size))
                return when (request.path) {
                    "/version" -> MockResponse().setBody("9.0.2")
                    "/html/version" -> MockResponse().setHeader("Content-Type", "text/html").setBody("<!DOCTYPE html><html><body>Hello</body></html>")
                    "/ready" -> MockResponse().setHeader("Content-Type", "application/json")
                        .setBody("""{"status":"ok","jobsProcessing":1,"jobsPending":0,"jobCapacity":4,"timestamp":"2026-12-20T00:00:00Z"}""")
                    // `midnight:proof-versioned:`, version 1 and an empty proof.
                    "/prove" -> MockResponse().setBody(Buffer().write("6d69646e696768743a70726f6f662d76657273696f6e65643a0100".chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
                    // `midnight:vec(option(u64)):` and three absent values: the counter's three skipped transcript checks.
                    "/check" -> MockResponse().setBody(Buffer().write("6d69646e696768743a766563286f7074696f6e2875363429293a0c000000".chunked(2).map { it.toInt(16).toByte() }.toByteArray()))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    val address: String get() = server.url("/").toString().trimEnd('/')

    fun close() = server.shutdown()
}

class ProofServerUITests : WalletUITest() {
    private val standIns = ArrayList<StandInProofServer>()

    @After
    fun closeStandIns() {
        standIns.forEach { it.close() }
    }

    private fun standIn(): StandInProofServer = StandInProofServer().also { standIns.add(it) }

    /** Config's prover picker set to `name`, from its menu. */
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

    /** Tests the proof server's address as typed, and returns what the screen says of it. */
    private fun testProver(address: String): String {
        setAddress("address-prover", address)
        val result = el("test-result-prover")
        val before = if (result.exists) result.label else ""
        val test = el("test-prover")
        bring(test)
        test.tap()
        assertTrue(result.label, waitFor(20.0) { result.label != before && (result.label.startsWith("Works") || result.label.startsWith("Failed")) })
        println("PROVER address-test $address: ${result.label}")
        return result.label
    }

    private fun savedConfiguration(): String =
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("umbra-settings", Context.MODE_PRIVATE).getString("umbra-wallet-config", "") ?: ""

    @Test
    fun testTheProverSetting() {
        launch(fixture = false)
        tab("Config")
        val picker = el("prover-picker")
        assertTrue(picker.waitForExistence(10.0))
        bring(picker)
        assertEquals("In this app", picker.value)
        assertTrue(el("prover-hint").label, el("prover-hint").label.startsWith("A transfer's proofs are made in this app, and the coins' secret keys do not leave the device."))
        assertFalse("no proof server's field", el("address-prover").exists)
        assertFalse(el("test-prover").exists)

        chooseProver("External proof server")
        val field = el("address-prover")
        assertTrue(field.waitForExistence(5.0))
        assertEquals("", field.value)
        assertTrue(labelled("Proof server (base URL)").exists)
        assertTrue(el("test-prover").exists)
        val hint = el("prover-hint").label
        assertTrue(hint, hint.contains("is given the coins' secret keys and the Dust secret key: it should be your own, run without its verbose logging"))
        assertTrue(hint, hint.contains("check that the device has the memory a proof needs does not apply"))
        shot("config-proof-server")

        // No address: refused, and nothing saved.
        val before = savedConfiguration()
        val save = el("save-config")
        bring(save)
        save.tap()
        val problem = el("config-problem")
        assertTrue(problem.waitForExistence(5.0))
        assertEquals("An external proof server needs its address (base URL); nothing was saved.", problem.label)
        assertEquals("nothing saved", before, savedConfiguration())

        // An address, saved, and kept over a new launch.
        setAddress("address-prover", "http://127.0.0.1:6300")
        save(expect = "Saved.")
        val saved = savedConfiguration()
        assertTrue(saved, saved.contains("\"proving\":\"server\"") && saved.contains("\"proofServer\":\"http://127.0.0.1:6300\""))
        terminate()
        launch(emptyList())
        tab("Config")
        assertTrue(el("prover-picker").waitForExistence(10.0))
        assertEquals("External proof server", el("prover-picker").value)
        assertEquals("http://127.0.0.1:6300", el("address-prover").value)

        // Restore Default Settings: in this app again, over a new launch too.
        val defaults = el("defaults")
        bring(defaults)
        defaults.tap()
        assertTrue(waitFor(5.0) { el("prover-picker").value == "In this app" })
        assertFalse(el("address-prover").exists)
        terminate()
        launch(emptyList())
        tab("Config")
        assertTrue(el("prover-picker").waitForExistence(10.0))
        assertEquals("In this app", el("prover-picker").value)
        record("proof-server.txt", "setting\tIn this app by default\tExternal proof server saved and kept\tempty address refused\tdefaults restored")
    }

    @Test
    fun testTheProofServersTest() {
        val server = standIn()
        launch(fixture = false)
        chooseProver("External proof server")

        val good = testProver(server.address)
        assertTrue(good, good.startsWith("Works"))
        assertTrue(good, good.endsWith(": version 9.0.2; ready, 1 of 4 jobs in use."))
        assertEquals("only its version and readiness were asked", listOf("GET /version", "GET /ready"), server.seen.map { "${it.method} ${it.path}" })

        // An address that answers, but not as a proof server: a page, and a 404.
        val notProver = testProver("${server.address}/html")
        assertEquals("Failed: the address answers, but not as a proof server.", notProver)
        val missing = testProver("${server.address}/not-here")
        assertTrue(missing, missing.startsWith("Failed: HTTP 404"))
        val closed = ServerSocket(0).use { it.localPort }
        val unreachable = testProver("http://127.0.0.1:$closed")
        assertTrue(unreachable, unreachable.startsWith("Failed: unreachable"))
        assertFalse("nothing was proved", server.seen.any { it.path.endsWith("/prove") })
        record("proof-server.txt", "test\t$good\t$notProver\t$missing\t$unreachable")
    }

    @Test
    fun testSendAtAProofServer() {
        assumeTrue(
            "NODE_STAND_IN, NODE_LOG and MATERIAL_STAND_IN: run scripts/app-stand-in-tests.sh",
            nodeStandIn.isNotEmpty() && nodeLog.isNotEmpty() && materialStandIn.isNotEmpty(),
        )
        val server = standIn()
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestProverRoom", "400"))
        configureSending("/accept")
        chooseProver("External proof server")
        setAddress("address-prover", server.address)
        save(expect = "Saved and synced.")
        tab("Wallet")
        reviewTransfer(amount = "1500000")

        // The review: where the proofs are made; no material asked for.
        val estimate = el("send-estimate")
        centre(estimate)
        assertTrue(estimate.label, estimate.label.contains("at the proof server ${server.address}, which is given the coins' secret keys"))
        assertFalse("no material asked for", el("send-material-download").exists)
        shot("send-review-proof-server")

        val outcome = sendNow(prefix = "proof-server-")
        assertTrue(outcome, outcome.startsWith("Accepted"))
        val prove = stepLine("prove")
        assertTrue(prove, prove.contains("at the proof server") && prove.contains("proved and bound"))
        val proofs = server.seen.filter { it.path == "/prove" }
        assertTrue("the proofs were asked of the stand-in", proofs.isNotEmpty())
        assertTrue(proofs.toString(), proofs.all { it.method == "POST" && it.contentType == "application/octet-stream" && it.bytes > 0 })
        assertEquals("one submission", 1, submissions() - submitted)
        println("PROVER send at a proof server: ${proofs.size} proofs asked, ${proofs.sumOf { it.bytes }} bytes; $prove; $outcome")
        record("proof-server.txt", "send\t${proofs.size} proofs at the stand-in\t$prove\t$outcome")
    }
}
