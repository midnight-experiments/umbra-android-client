// dApps in the app (spec 00104, Part 4), as instrumented tests on an emulator or a device: Config → dApps, the dApp's
// modal with its address and Close, the injected connector and its approvals, against Android's copy of the stand-in
// dApp page (`scripts/stand-in-dapp.mjs`, started by `scripts/dapp-tests.sh`; its address reaches the tests as the
// instrumentation argument `DAPP_STAND_IN`, at 127.0.0.1 through `adb reverse`), which writes each answer on a line of
// its own. The page is reached through a redirect (`/go`). Robolectric runs no page's script, so these run on a device.
//
// - `testDappConnectsReadsAndIsRefused` (transfer fixture, network `local-test`): the list (an http address of the
//   internet refused, an https one added and deleted); the modal's address after the redirect; the injected entry;
//   connect refused (`Rejected`), then approved after the app went to the background and came back with the approval
//   open; the connection's status, configuration, addresses and balances; a method not implemented; a frame of another
//   origin posting to the bridge object itself (refused); a transfer and a submission of bytes the wallet did not build,
//   each refused at its approval; a navigation of the page while an approval is open (the approval goes); Close.
// - `testDappPaysAFeeAndProvesACircuit` (transfer fixture, the stand-in node and material): the fee of the example
//   dApp's counter deploy drafted, approved, proved and sealed (`balanceUnsealedTransaction`); a transfer refused while
//   that fee holds the wallet's only Dust chain; the deploy submitted with no approval, being bytes this connection
//   returned (to the stand-in node); the counter's `increment` checked and proved from the page's key material, the
//   proof's reply reaching the page after the app went to the background during it; a wallet circuit checked from the
//   wallet's own material, the page asked nothing; a verifier key over the limit refused with its size; the fee's record
//   in Details.
// - `testExampleDappInTheWebView` (`DAPP_EXAMPLE`: the example dApp of spec 00102, served apart; the fixture wallet,
//   network `preprod`): it loads in the WebView (its WebAssembly, its private state in IndexedDB, its reads of UmbraDB
//   from another origin), lists the app's wallet, connects after an approval held across a trip to the background,
//   attaches to a counter (`DAPP_COUNTER`) and reads it, and calls `increment`: the circuit is checked and proved in the
//   app, then the fee is refused, the fixture's Dust being made up, so nothing is submitted. Config's node is a port
//   where nothing listens. What it read goes to `checks/dapp-example.txt`.
// - `testDappThroughAndroidsLifecycle` (Android's own, spec 00104's SC-001): Back during an approval does nothing; a
//   turn of the screen with the approval open keeps the activity, its WebView, the session and the approval; Back
//   closes the modal once the approval is decided; the renderer ended during a session: the session ends, a new
//   WebView shows the dApp's address, and its page connects again.
//
// Where XCUITest reads and taps a web view's accessibility elements, these read the page's lines and click its buttons
// through the WebView's `evaluateJavascript`; the app's own screens go through Compose's test rule. A trip to the
// background is the activity stopped and started again (`ActivityScenario`), as the home button and a tap on the app do.
//
// The debug build reads launch arguments under Robolectric only (`Fixtures.arguments`), so each test sets them itself
// (`LaunchArguments`) before the application's models are made, and makes those models again for the next test, as a
// new process of the iOS app starts. Each test starts from nothing (`-UmbraUITestReset`): the device's wallet,
// configuration and proving material are deleted. What the tests read goes to the app's `files/checks/` (pulled by the
// runner) and to the log under the tag `DappUITests`. No test types a wallet's words; the fixture wallets are made up.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/DappUITests.swift.

package umbra.app

import android.content.pm.ActivityInfo
import android.util.Log
import android.view.KeyEvent
import android.webkit.WebView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DappUITests {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app: UmbraWalletApp get() = instrumentation.targetContext.applicationContext as UmbraWalletApp

    /** An instrumentation argument (`am instrument -e NAME value`, the runner's), or "". */
    private fun argument(name: String): String = InstrumentationRegistry.getArguments().getString(name) ?: ""

    private val dappStandIn: String get() = argument("DAPP_STAND_IN")
    private val nodeStandIn: String get() = argument("NODE_STAND_IN")
    private val nodeLogUrl: String get() = argument("NODE_LOG_URL")
    private val materialStandIn: String get() = argument("MATERIAL_STAND_IN")

    @After
    fun end() {
        scenario?.close()
        scenario = null
        endProcess()
    }

    // The app's launches.

    /** Launches the app with these launch arguments, as a new process of the iOS app: the models made again. */
    private fun launch(arguments: List<String>) {
        scenario?.close()
        scenario = null
        endProcess()
        newModels()
        LaunchArguments.arguments = arguments
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    /** The app on the transfer fixture from a clean start, with a node given 5 s to answer and each step held 1.5 s. */
    private fun launchTransferFixture(extra: List<String> = emptyList()) {
        launch(listOf("-UmbraUITestReset", "-UmbraUITestTransferFixture", "-UmbraUITestNodeSeconds", "5", "-UmbraUITestStepPause", "1.5") + extra)
        assertTrue("the transfer fixture's coins", waitForExistence("token-00000000…", 30.0))
        val ended = poll(30.0) { exists("sync-status") && !label("sync-status").contains("syncing") }
        assertTrue("the launch's sync ended: ${label("sync-status")}", ended)
    }

    /** The application's models made again at their next use, and the launch arguments taken again. */
    private fun newModels() {
        val models = Class.forName("umbra.app.UmbraWalletApp\$Models").getDeclaredConstructor(UmbraWalletApp::class.java)
        models.isAccessible = true
        val app = app
        UmbraWalletApp::class.java.getDeclaredField("models\$delegate").apply { isAccessible = true }.set(app, lazy { models.newInstance(app) })
        UmbraWalletApp::class.java.getDeclaredField("argumentsTaken").apply { isAccessible = true }.setBoolean(app, false)
    }

    /**
     * Ends the work of the application's models, as the end of the iOS app's process ends its own: the dApp's session
     * closed, the follower's socket closed, and every request, sync and wait of the models cancelled.
     */
    private fun endProcess() {
        val app = app
        val models = UmbraWalletApp::class.java.getDeclaredField("models\$delegate").apply { isAccessible = true }.get(app) as Lazy<*>
        if (!models.isInitialized()) return
        instrumentation.runOnMainSync { app.connector.close() }
        val wallet = app.model.model
        val unfollow = CoroutineScope(Dispatchers.IO).launch { runCatching { wallet.handle(WalletRequest.unfollow) } }
        runBlocking { withTimeoutOrNull(5_000) { unfollow.join() } }
        for (model in listOf<Any>(app.model, wallet, app.prover, app.transfer)) {
            (model.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
        }
    }

    /** The activity stopped for `seconds`, then started again: a trip to the background. */
    private fun background(seconds: Long) {
        val scenario = scenario ?: throw AssertionError("the app is not launched")
        scenario.moveToState(Lifecycle.State.CREATED)
        Thread.sleep(seconds * 1000)
        scenario.moveToState(Lifecycle.State.RESUMED)
    }

    // Elements of the app's screens.

    private fun nodes(tag: String): List<SemanticsNode> =
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false)

    private fun exists(tag: String): Boolean = nodes(tag).isNotEmpty()

    /** A node's label, as TalkBack's: its descriptions, then its texts. */
    private fun label(node: SemanticsNode): String {
        val c = node.config
        return (c.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + c.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text })
            .joinToString(", ")
    }

    private fun label(tag: String): String = nodes(tag).firstOrNull()?.let { label(it) } ?: "absent"

    /** A field's text, or a section's state ("Open" or "Folded"). */
    private fun value(tag: String): String? {
        val c = nodes(tag).firstOrNull()?.config ?: return null
        c.getOrNull(SemanticsProperties.StateDescription)?.let { return it }
        return c.getOrNull(SemanticsProperties.EditableText)?.text
    }

    private fun reveal(tag: String) {
        runCatching { compose.onNodeWithTag(tag).performScrollTo() }
    }

    private fun tap(tag: String) {
        reveal(tag)
        compose.onNodeWithTag(tag).performClick()
    }

    private fun type(tag: String, text: String) {
        reveal(tag)
        val field = compose.onNodeWithTag(tag)
        field.performClick()
        field.performTextClearance()
        field.performTextInput(text)
    }

    /** Checks `condition` every tenth of a second until it holds or `timeout` seconds pass; returns whether it held. */
    private fun poll(timeout: Double, condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + (timeout * 1e9).toLong()
        while (true) {
            if (runCatching(condition).getOrDefault(false)) return true
            if (System.nanoTime() > end) return false
            Thread.sleep(100)
        }
    }

    private fun waitForExistence(tag: String, timeout: Double): Boolean = poll(timeout) { exists(tag) }

    private fun waitForNonExistence(tag: String, timeout: Double): Boolean = poll(timeout) { !exists(tag) }

    private fun tab(name: String) {
        compose.onNode(hasText(name) and hasParent(hasTestTag("tab-bar"))).performClick()
    }

    /** Opens a section of Details: its header tapped, unless the section is open already. */
    private fun openSection(key: String) {
        val tag = "section-$key"
        reveal(tag)
        assertTrue("the section $key", waitForExistence(tag, 5.0))
        if (value(tag) != "Open") tap(tag)
        assertTrue("the section $key opens", poll(5.0) { value(tag) == "Open" })
    }

    // Config, the prover and Details (the iOS tests' shared helpers).

    /** A Config field emptied and typed. */
    private fun setAddress(tag: String, text: String) {
        tab("Config")
        assertTrue(tag, waitForExistence(tag, 10.0))
        type(tag, text)
        assertEquals(text, value(tag))
    }

    /** Save Changes (and Sync, with a wallet open) on Config, and waits for its notice. */
    private fun save(expect: String) {
        reveal("save-config")
        tap("save-config")
        if (expect == "Saved and synced.") waitForNonExistence("config-notice", 20.0)
        assertTrue("the notice $expect", waitForExistence("config-notice", 240.0))
        assertEquals(expect, label("config-notice"))
    }

    /** Config: the node (the stand-in, answering as `path` says) and the proving material's source; saved and synced. */
    private fun configureSending(path: String) {
        assumeTrue("NODE_STAND_IN is not set: run scripts/dapp-tests.sh", nodeStandIn.isNotEmpty())
        assumeTrue("MATERIAL_STAND_IN is not set: run scripts/dapp-tests.sh", materialStandIn.isNotEmpty())
        setAddress("address-node", "$nodeStandIn$path")
        setAddress("address-material", "$materialStandIn/good/")
        save(expect = "Saved and synced.")
        tab("Wallet")
    }

    private fun openProver() {
        tab("Details")
        openSection("prover")
    }

    /** Download, then waits until the 12 files are held. */
    private fun downloadMaterial(timeout: Double) {
        reveal("prover-material")
        assertTrue(label("prover-material"), label("prover-material").startsWith("0 of 12"))
        tap("prover-download")
        assertTrue("the material: ${label("prover-material")}", poll(timeout) { label("prover-material").startsWith("12 of 12 files") })
        reveal("prover-download-note")
        val note = label("prover-download-note")
        assertTrue(note, note.startsWith("Downloaded 12 files (29.95 MB) in "))
        record("dapp.txt", "material: ${label("prover-material")}; $note")
    }

    /** Details' Transfers sent, opened: its rows' labels, newest first. */
    private fun transfersSent(): List<String> {
        tab("Details")
        openSection("transfers")
        return (0 until 50).map { "transfer-sent-$it" }.takeWhile { exists(it) }.map { label(it) }
    }

    /** The submissions the stand-in node received so far, from its log (its `/__stand-in/log`). */
    private fun submissions(): Int {
        if (nodeLogUrl.isEmpty()) return 0
        val connection = URL(nodeLogUrl).openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        return try {
            connection.inputStream.bufferedReader().readLines().count { line ->
                val method = runCatching { Json.parseToJsonElement(line).jsonObject["method"] }.getOrNull()
                (method as? JsonPrimitive)?.contentOrNull == "author_submitAndWatchExtrinsic"
            }
        } finally {
            connection.disconnect()
        }
    }

    /** A line of what a test read: the app's `files/checks/<file>`, and the log. */
    private fun record(file: String, line: String) {
        Log.i("DappUITests", "$file: $line")
        val folder = File(instrumentation.targetContext.filesDir, "checks").apply { mkdirs() }
        File(folder, file).appendText(line + "\n")
    }

    // The dApps screen and the modal.

    /** Config → dApps. */
    private fun openDapps() {
        tab("Config")
        assertTrue("the dApps row", waitForExistence("dapps", 10.0))
        tap("dapps")
        assertTrue("the dApps screen", waitForExistence("dapp-field", 10.0))
    }

    /** Opens the listed `address` in the modal; waits for its page. */
    private fun openDapp(address: String) {
        val row = "dapp-row-$address"
        assertTrue("the dApp's row", waitForExistence(row, 10.0))
        tap(row)
        assertTrue("the modal's address bar", waitForExistence("dapp-address", 10.0))
    }

    /** The session the modal shows, read on the main thread. */
    private fun session(): DappSession? {
        var session: DappSession? = null
        instrumentation.runOnMainSync { session = app.connector.session }
        return session
    }

    private fun webView(): WebView? {
        var web: WebView? = null
        instrumentation.runOnMainSync { web = app.connector.session?.webView }
        return web
    }

    /**
     * The text `expression` gives in the modal's page (a JavaScript expression, run by `evaluateJavascript`); null when
     * no page shows or it gives none in time.
     */
    private fun page(expression: String, timeout: Double = 10.0): String? {
        val done = CountDownLatch(1)
        var result: String? = null
        instrumentation.runOnMainSync {
            val web = app.connector.session?.webView
            if (web == null) {
                done.countDown()
            } else {
                web.evaluateJavascript("(() => { try { return String($expression); } catch (e) { return null; } })()") {
                    result = it
                    done.countDown()
                }
            }
        }
        done.await((timeout * 1000).toLong(), TimeUnit.MILLISECONDS)
        return result?.let { runCatching { Json.parseToJsonElement(it).jsonPrimitive.contentOrNull }.getOrNull() }
    }

    /** A JavaScript string literal. */
    private fun js(text: String): String = JsonPrimitive(text).toString()

    /** The page's line that starts with `name: `, or "absent". */
    private fun pageLine(name: String): String =
        page("([...document.querySelectorAll('p')].map((p) => p.textContent).find((t) => t.startsWith(${js("$name: ")})) ?? 'absent')") ?: "absent"

    /** Waits until the page's line `name` holds an answer; gives it. */
    private fun pageAnswer(name: String, timeout: Double = 30.0): String {
        poll(timeout) {
            val line = pageLine(name)
            line != "absent" && line != "$name: -" && line != "$name: waiting"
        }
        val line = pageLine(name)
        record("dapp.txt", line)
        return line
    }

    /** Clicks the page's button `label` (its text), scrolled into view; waits for it to show. */
    private fun pageTap(label: String, index: Int = 0) {
        val clicked = poll(20.0) {
            page(
                "(() => { const b = [...document.querySelectorAll('button')].filter((b) => b.textContent.trim() === ${js(label)})[$index]; " +
                    "if (!b) return 'absent'; b.scrollIntoView({ block: 'center' }); b.click(); return 'clicked'; })()",
            ) == "clicked"
        }
        assertTrue("the page's button $label", clicked)
    }

    /** How many of the page's buttons say `label`. */
    private fun pageButtons(label: String): Int =
        page("[...document.querySelectorAll('button')].filter((b) => b.textContent.trim() === ${js(label)}).length")?.toIntOrNull() ?: 0

    /** The page's texts, as XCUITest's static texts of a web view: each text node's, trimmed, scripts and styles left out. */
    private val pageTextsExpression =
        "(() => { const w = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT); const out = []; " +
            "while (w.nextNode()) { const p = w.currentNode.parentElement; if (p && (p.tagName === 'SCRIPT' || p.tagName === 'STYLE')) continue; " +
            "const t = w.currentNode.textContent.trim(); if (t.length > 0) out.push(t); } return out; })()"

    /** The first of the page's texts that `test` (a JavaScript function of a text) takes; or null. */
    private fun pageText(test: String): String? = page("($pageTextsExpression.find($test) ?? null)")?.takeIf { it != "null" }

    /** The page's last 40 texts, for the record. */
    private fun pageTexts(): String = page("$pageTextsExpression.slice(-40).join(' | ')") ?: ""

    /** Waits for the approval `title`; gives its lines. */
    private fun approval(title: String, timeout: Double = 30.0): List<String> {
        assertTrue("the approval $title", waitForExistence("approval-title", timeout))
        assertEquals(title, label("approval-title"))
        val lines = mutableListOf(label("approval-origin"))
        for (i in 0 until 8) {
            if (!exists("approval-line-$i")) break
            lines.add(label("approval-line-$i"))
        }
        record("dapp.txt", "approval $title: " + lines.joinToString(" | "))
        return lines
    }

    /** Approves or refuses the approval shown; waits for it to go. */
    private fun decide(approve: Boolean) {
        compose.onNodeWithTag(if (approve) "approval-approve" else "approval-refuse").performClick()
        assertTrue("the approval goes", waitForNonExistence("approval-title", 10.0))
    }

    // The tests.

    @Test
    fun testDappConnectsReadsAndIsRefused() {
        assumeTrue("DAPP_STAND_IN is not set: run scripts/dapp-tests.sh", dappStandIn.isNotEmpty())
        val go = "$dappStandIn/go"
        val origin = dappStandIn
        launchTransferFixture(extra = listOf("-UmbraUITestDapp", go))

        // The list: the stand-in's address (added at launch), an http address of the internet refused, an https one
        // added, then deleted.
        openDapps()
        assertTrue(exists("dapp-row-$go"))
        type("dapp-field", "http://dapp.example.org")
        tap("dapp-add")
        assertTrue(waitForExistence("dapps-problem", 5.0))
        assertEquals(
            "The address cannot be added: plain http is for a local address only (this device or the local network): use https.",
            label("dapps-problem"),
        )
        type("dapp-field", "https://dapp.example.org")
        tap("dapp-add")
        val added = "dapp-row-https://dapp.example.org"
        assertTrue(waitForExistence(added, 5.0))
        assertFalse(exists("dapps-problem"))
        // A swipe to the left deletes the row (iOS: the swipe shows Delete, which is tapped).
        compose.onNodeWithTag(added).performTouchInput { swipeLeft() }
        assertTrue(waitForNonExistence(added, 5.0))

        // The modal: the page after the redirect, the app's entry in `window.midnight`.
        openDapp(go)
        assertTrue(label("dapp-address"), poll(20.0) { label("dapp-address") == "$origin/page.html" })
        assertTrue(pageLine("entry"), poll(20.0) { pageLine("entry").startsWith("entry: UmbraDB PIR Wallet 4.1.0") })

        // Connect: refused, then approved after a trip to the background with the approval open.
        pageTap("Connect")
        val asked = approval("Connect")
        assertEquals(origin, asked.first())
        assertEquals("$origin asks to connect to this wallet on local-test.", asked.drop(1).firstOrNull())
        decide(approve = false)
        assertEquals("connect: Rejected: the user refused: connect", pageAnswer("connect"))
        pageTap("Connect")
        approval("Connect")
        background(3)
        assertTrue("the approval is still open after the background", waitForExistence("approval-title", 10.0))
        decide(approve = true)
        assertEquals("connect: connected", pageAnswer("connect"))

        pageTap("Status")
        // An object's keys come in no set order across the bridge.
        val status = pageAnswer("status")
        assertTrue(status, status.contains(""""status":"connected"""") && status.contains(""""networkId":"local-test"""") && status.length == 55)
        pageTap("Read")
        val read = pageAnswer("read")
        assertTrue(
            read,
            read.startsWith(
                "read: local-test; mn_shield-addr_local-test; mn_shield-cpk_local-test; mn_shield-epk_local-test; " +
                    "mn_addr_local-test; mn_dust_local-test; ",
            ),
        )
        assertTrue(read, read.endsWith("dust cap above 0 balance above 0"))
        pageTap("Sign data")
        assertEquals("signdata: InvalidRequest: signData is not implemented by this wallet yet", pageAnswer("signdata"))

        // A frame of another origin: no entry there, and its own message to the bridge object refused.
        pageTap("Frame")
        val frame = pageAnswer("frame")
        assertTrue(frame, frame.startsWith("frame: entries 0; "))
        assertTrue(frame, frame.contains(""""code":"InvalidRequest"""") && frame.contains("the wallet answers the page's main frame only"))

        // A transfer, and bytes the wallet did not build, each refused at its approval.
        pageTap("Transfer")
        val transfer = approval("Transfer")
        assertTrue(transfer.joinToString(" | "), transfer.any { it.contains("mn_shield-addr_local-test1") })
        decide(approve = false)
        assertEquals("transfer: Rejected: the user refused: transfer", pageAnswer("transfer"))
        pageTap("Submit other")
        val submit = approval("Submit a transaction")
        assertEquals("$origin asks to submit a transaction of 2 bytes that this wallet did not build for it.", submit.drop(1).firstOrNull())
        decide(approve = false)
        assertEquals("submit-other: Rejected: the user refused: submit a transaction", pageAnswer("submit-other"))

        // The page moves while an approval is open: the approval goes with its document.
        pageTap("Connect then leave")
        approval("Connect")
        assertTrue("the approval goes when the page moves", waitForNonExistence("approval-title", 15.0))
        assertTrue(label("dapp-address"), poll(10.0) { label("dapp-address") == "$origin/other.html" })
        assertTrue(poll(10.0) { pageLine("other") == "other: another page of the stand-in dApp" })

        tap("dapp-close")
        assertTrue(waitForNonExistence("dapp-address", 10.0))
        assertTrue("back on the dApps screen", exists("dapp-field"))
    }

    @Test
    fun testDappPaysAFeeAndProvesACircuit() {
        assumeTrue("DAPP_STAND_IN is not set: run scripts/dapp-tests.sh", dappStandIn.isNotEmpty())
        assumeTrue("NODE_LOG_URL is not set: run scripts/dapp-tests.sh", nodeLogUrl.isNotEmpty())
        val go = "$dappStandIn/go"
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestDapp", go))
        configureSending(path = "/accept")
        openProver()
        downloadMaterial(timeout = 120.0)
        openDapps()
        openDapp(go)
        pageTap("Connect")
        approval("Connect")
        decide(approve = true)
        assertEquals("connect: connected", pageAnswer("connect"))

        // The deploy's fee: what it does and costs, approved, proved, sealed and handed back.
        pageTap("Balance deploy")
        val lines = approval("Balance a transaction")
        assertEquals(lines.joinToString(" | "), 4, lines.size)
        assertEquals("$dappStandIn asks this wallet to pay the fee of a transaction it built, and to hand it back unsubmitted.", lines[1])
        assertTrue(lines[2], lines[2].startsWith("Deploys the contract ") && lines[2].length == "Deploys the contract .".length + 64)
        assertTrue(
            lines[3],
            lines[3].startsWith("The fee is ") && lines[3].endsWith(" DUST, paid from this wallet. No other token leaves this wallet or comes back to it."),
        )
        decide(approve = true)
        val balanced = pageAnswer("balance", timeout = 120.0)
        val digits = balanced.split(" ").drop(2).firstOrNull()?.toIntOrNull() ?: 0
        assertTrue(balanced, balanced.startsWith("balance: balanced ") && digits > 9082)

        // The fee holds the wallet's only Dust chain: a transfer cannot pay its own fee until it is free again.
        pageTap("Transfer")
        val transfer = pageAnswer("transfer")
        assertTrue(transfer, transfer.startsWith("transfer: InsufficientFunds: no Dust coin of this wallet can pay a fee now"))

        // The bytes this connection returned go to the node with no approval.
        pageTap("Submit returned")
        assertEquals("submit-returned: submitted", pageAnswer("submit-returned", timeout = 60.0))
        assertFalse(exists("approval-title"))
        assertEquals("one submission reached the stand-in node", 1, submissions() - submitted)

        // The counter's circuit, from the page's key material: checked, then proved while the app is in the background.
        pageTap("Provider")
        assertEquals("provider: function function", pageAnswer("provider"))
        pageTap("Check")
        assertEquals("check: 3 values, 3 undefined; asks 1", pageAnswer("check", timeout = 60.0))
        pageTap("Prove")
        background(5)
        assertEquals("prove: proof 3845 bytes; asks 3", pageAnswer("prove", timeout = 120.0))
        // A wallet circuit: the wallet's own material, the page asked nothing.
        pageTap("Wallet check")
        val walletCheck = pageAnswer("wallet-check", timeout = 60.0)
        assertTrue(walletCheck, walletCheck.endsWith("; asks 0"))
        // A piece over the limits: refused with its size, which alone crossed.
        pageTap("Prove big")
        val big = pageAnswer("prove-big", timeout = 60.0)
        assertTrue(
            big,
            big.startsWith("prove-big: InvalidRequest: the dApp's verifier key for contract:") &&
                big.endsWith(" is 2,097,152 bytes, over the wallet's limit of 1,048,576"),
        )

        tap("dapp-close")
        assertTrue(waitForNonExistence("dapp-address", 10.0))
        val rows = transfersSent()
        record("dapp.txt", "transfers: " + rows.joinToString(" || "))
        val fee = rows.firstOrNull { it.startsWith("fee of a dApp's transaction, Dust chain ") }
        assertNotNull(rows.joinToString(" || "), fee)
        assertTrue(fee ?: "", fee?.contains("; finalized; ") == true && fee.contains("for $dappStandIn"))
    }

    @Test
    fun testExampleDappInTheWebView() {
        val example = argument("DAPP_EXAMPLE")
        assumeTrue("DAPP_EXAMPLE is not set: the example dApp's address", example.isNotEmpty())
        assumeTrue("MATERIAL_STAND_IN is not set: run scripts/dapp-tests.sh", materialStandIn.isNotEmpty())
        val counter = argument("DAPP_COUNTER")
        val closed = argument("CLOSED_PORT")
        assumeTrue("CLOSED_PORT is not set: run scripts/dapp-tests.sh", closed.isNotEmpty())
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestDapp", example))
        // A node where nothing listens: nothing can be submitted. The counter's parameters come from the stand-in.
        setAddress("address-node", "ws://127.0.0.1:$closed")
        setAddress("address-material", "$materialStandIn/good/")
        save(expect = "Saved and synced.")
        val started = System.nanoTime()
        openDapps()
        openDapp(example)
        var isolation: String? = null
        assertTrue("the example dApp's page", poll(90.0) { pageText("(t) => t.startsWith('Cross-origin isolated: ')").also { isolation = it } != null })
        record("dapp-example.txt", "address ${label("dapp-address")}; $isolation; loaded in ${(System.nanoTime() - started) / 1_000_000_000} s")
        assertTrue("the app's wallet in the page's list", poll(30.0) { pageText("(t) => t.trim() === 'UmbraDB PIR Wallet'") != null })
        // Its Connect: the one whose click brings the app's approval (the page lists its bundled web wallet's entry too).
        var asked: List<String> = emptyList()
        val connects = pageButtons("Connect")
        for (i in 0 until connects) {
            pageTap("Connect", index = i)
            if (waitForExistence("approval-title", 10.0)) {
                asked = approval("Connect")
                break
            }
        }
        assertFalse("the app's approval for the page's Connect", asked.isEmpty())
        record("dapp-example.txt", "approval: " + asked.joinToString(" | "))
        background(3)
        assertTrue("the approval is still open after the background", waitForExistence("approval-title", 10.0))
        decide(approve = true)
        var session: String? = null
        assertTrue("the page's session", poll(60.0) { pageText("(t) => t.startsWith('connected to UmbraDB PIR Wallet on preprod')").also { session = it } != null })
        record("dapp-example.txt", "session: $session")
        var store: String? = null
        assertTrue(poll(30.0) { pageText("(t) => t.includes('private state store (IndexedDB) written and read back')").also { store = it } != null })
        record("dapp-example.txt", "store: $store")

        // SC-004's half, the counter's call proved in the app, needs a counter: without one the test is reported skipped,
        // not passed.
        assumeTrue("DAPP_COUNTER is not set: SC-004's counter call is not checked", counter.isNotEmpty())
        // The page keeps the last address it was given: set only when the field holds another, as typing would.
        val field = "document.querySelector('input[placeholder=\"contract address (64 hex digits)\"]')"
        if (page("$field.value") != counter) {
            page(
                "(() => { const f = $field; const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set; " +
                    "set.call(f, ${js(counter)}); f.dispatchEvent(new Event('input', { bubbles: true })); " +
                    "f.dispatchEvent(new Event('change', { bubbles: true })); return f.value; })()",
            )
        }
        assertTrue("the counter's address typed: ${page("$field.value")}", poll(5.0) { page("$field.value") == counter })
        // The counter's panel comes first; the token contract's has an Attach of its own.
        pageTap("Attach")
        if (!poll(60.0) { pageText("(t) => t.includes(${js("address $counter")})") != null }) {
            // What the page said instead goes to the record before the test fails.
            record("dapp-example.txt", "page, not attached: " + pageTexts())
            fail("the counter attached")
            return
        }
        val calling = System.nanoTime()
        pageTap("increment")
        // Checked and proved in the app from the page's key material, then the fee refused: nothing is submitted.
        var refused: String? = null
        assertTrue("the call's fee refused", poll(180.0) { pageText("(t) => t.includes('Dust is made up')").also { refused = it } != null })
        record("dapp-example.txt", "increment: $refused; ${(System.nanoTime() - calling) / 1_000_000_000} s")
        // What the app holds once the fee is refused: the circuit's proof among its prover's requests, the page's key
        // material it was given (the ZKIR a check asks for, the keys a proof adds), the parameters it fetched.
        record("dapp-example.txt", "app: " + circuitsState())
        record("dapp-example.txt", "page: " + pageTexts())
        val requests = proverRequests()
        assertTrue(
            "the counter's increment proved in the app: $requests",
            requests.any { it.label.startsWith("a dApp's circuit contract:$counter/increment") && it.state == "done" && it.server == null },
        )
        assertTrue("no request at a proof server: $requests", requests.all { it.server == null })
        tap("dapp-close")
    }

    /**
     * What the app holds of a dApp's circuits, read on the main thread: its prover's requests (where each was made, its
     * state and time), the pieces of the page's key material the session holds, and the circuit parameters on the device.
     */
    /** One of the app's prover requests: what it proves, its state, and the proof server it went to (null: in the app). */
    private data class ProverRequest(val label: String, val state: String, val server: String?)

    /** The app's prover requests, read on the main thread. */
    private fun proverRequests(): List<ProverRequest> {
        var requests: List<ProverRequest> = emptyList()
        instrumentation.runOnMainSync { requests = app.prover.requests.map { ProverRequest(it.label, it.state.name, it.server?.toString()) } }
        return requests
    }

    private fun circuitsState(): String {
        var line = ""
        instrumentation.runOnMainSync {
            val requests = app.prover.requests.joinToString(" | ") { r ->
                "${r.label}: ${r.state.name} ${r.server?.let { "at $it" } ?: "in the app"}, ${r.seconds?.let { "%.1f s".format(it) } ?: "no time"}, " +
                    "${r.threads} threads${r.error?.let { ", $it" } ?: ""}"
            }
            val held = app.connector.session?.material?.entries?.joinToString(", ") { (key, bytes) ->
                val (_, location, piece) = key.split('\n') + listOf("", "", "")
                "$piece of ${location.substringAfterLast('/').substringBefore('?')} (${bytes.size} bytes)"
            }
            val parameters = File(app.noBackupFilesDir, "CircuitParameters").walk().filter { it.isFile }.joinToString(", ") { "${it.name} (${it.length()} bytes)" }
            line = "prover: ${requests.ifEmpty { "no request" }}; the page's key material held: ${held?.ifEmpty { null } ?: "none"}; " +
                "circuit parameters: ${parameters.ifEmpty { "none" }}"
        }
        return line
    }

    @Test
    fun testDappThroughAndroidsLifecycle() {
        assumeTrue("DAPP_STAND_IN is not set: run scripts/dapp-tests.sh", dappStandIn.isNotEmpty())
        val go = "$dappStandIn/go"
        launchTransferFixture(extra = listOf("-UmbraUITestDapp", go))
        openDapps()
        openDapp(go)
        assertTrue(pageLine("entry"), poll(20.0) { pageLine("entry").startsWith("entry: UmbraDB PIR Wallet 4.1.0") })

        // Back while an approval shows does nothing: the approval and the modal stay.
        pageTap("Connect")
        approval("Connect")
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        Thread.sleep(1000)
        assertTrue("the approval stays after Back", exists("approval-title"))
        assertTrue("the modal stays after Back", exists("dapp-address"))

        // A turn of the screen with the approval open: the same activity, WebView, session and approval.
        var activity: MainActivity? = null
        scenario!!.onActivity { activity = it }
        val web = webView()
        val opened = session()
        assertNotNull("the page's WebView", web)
        scenario!!.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        assertTrue("the screen turned", poll(10.0) {
            var landscape = false
            scenario!!.onActivity { landscape = it.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
            landscape
        })
        var turned: MainActivity? = null
        scenario!!.onActivity { turned = it }
        assertSame("the activity is kept through the turn", activity, turned)
        assertSame("the WebView is kept through the turn", web, webView())
        assertSame("the session is kept through the turn", opened, session())
        assertTrue("the approval is kept through the turn", waitForExistence("approval-title", 5.0))
        decide(approve = true)
        assertEquals("connect: connected", pageAnswer("connect"))
        pageTap("Status")
        val status = pageAnswer("status")
        assertTrue(status, status.contains(""""status":"connected""""))
        scenario!!.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }

        // The renderer ends during the session: the session ends, a new WebView shows the dApp's address, and the page
        // connects again (the connection went with the session).
        assertTrue("this WebView can end its renderer", WebViewFeature.isFeatureSupported(WebViewFeature.GET_WEB_VIEW_RENDERER))
        val ending = webView()
        assertNotNull("the page's WebView", ending)
        var terminated = false
        instrumentation.runOnMainSync { terminated = WebViewCompat.getWebViewRenderProcess(ending!!)?.terminate() == true }
        assertTrue("the renderer ended", terminated)
        assertTrue("a new session", poll(20.0) { session().let { it != null && it !== opened } })
        assertTrue("the ended session", opened!!.ended)
        // The new WebView is made as the modal composes again: the test's clock is let run while it waits.
        assertTrue("a new WebView", poll(20.0) { compose.waitForIdle(); webView().let { it != null && it !== web } })
        assertNotSame(web, webView())
        assertTrue(label("dapp-address"), poll(20.0) { label("dapp-address") == "$dappStandIn/page.html" })
        assertTrue(pageLine("entry"), poll(20.0) { pageLine("entry").startsWith("entry: UmbraDB PIR Wallet 4.1.0") })
        assertEquals("connect: -", pageLine("connect"))
        pageTap("Connect")
        approval("Connect")
        decide(approve = true)
        assertEquals("connect: connected", pageAnswer("connect"))

        // Back with no approval showing closes the modal, as Close does.
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        assertTrue("Back closes the modal", waitForNonExistence("dapp-address", 10.0))
        assertTrue("back on the dApps screen", exists("dapp-field"))
        assertTrue("the session ended", poll(5.0) { session() == null })
    }

    // SC-005's run (spec 00104, Decision 2).

    /**
     * Clicks the page's element `#id` once, scrolled into view; waits for it to show. A retry after an answer lost to the
     * timeout finds the call's mark on the element and does not click again.
     */
    private fun pageClick(id: String) {
        val mark = "click-${System.nanoTime()}"
        val clicked = poll(20.0) {
            page(
                "(() => { const b = document.getElementById(${js(id)}); if (!b) return 'absent'; " +
                    "if (b.dataset.umbraClick === ${js(mark)}) return 'clicked'; b.dataset.umbraClick = ${js(mark)}; " +
                    "b.scrollIntoView({ block: 'center' }); b.click(); return 'clicked'; })()",
            ) == "clicked"
        }
        assertTrue("the page's #$id", clicked)
    }

    /** The page's log (`ol.log`, newest first): each entry's text. */
    private fun pageLog(): List<String> {
        val text = page("JSON.stringify([...document.querySelectorAll('ol.log li')].map((l) => l.textContent.replace(/\\s+/g, ' ').trim()))")
            ?: return emptyList()
        return (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
    }

    /**
     * The page's newest finished line of the step `name` ("done: …" or "failed: …", details included), or null. The log
     * puts the newest entry first.
     */
    private fun stepLine(name: String): String? =
        page(
            "(() => { const li = [...document.querySelectorAll('ol.log li')].find((l) => (l.dataset.status === 'done' || " +
                "l.dataset.status === 'failed') && l.textContent.includes(${js("$name (")})); " +
                "return li ? li.dataset.status + ': ' + li.textContent.replace(/\\s+/g, ' ').trim() : null; })()",
        )?.takeIf { it != "null" }

    /** Waits for the step `name` to finish; its line, or "absent". */
    private fun step(name: String, timeout: Double): String {
        var line: String? = null
        poll(timeout) { stepLine(name).also { line = it } != null }
        return line ?: "absent"
    }

    /** The counter's round as the page shows it ("–" before a read). */
    private fun round(): String = page("document.querySelector('#counter-round')?.value ?? ''") ?: ""

    /** The counter the page has attached ("none" before one), as it shows it. */
    private fun attached(): String = page("document.querySelector('#counter-attached')?.value ?? ''") ?: ""

    /**
     * The transactions the page saw finalized and successful ("transaction <hash> in block <height> on UmbraDB
     * (SucceedEntirely), …"): hash (lowercase, no 0x) and block, newest first.
     */
    private fun pageTransactions(): List<Pair<String, Long>> =
        pageLog().mapNotNull { line ->
            Regex("transaction (?:0x)?([0-9a-fA-F]{64}) in block (\\d+) on UmbraDB \\(SucceedEntirely\\)").find(line)
                ?.let { it.groupValues[1].lowercase() to it.groupValues[2].toLong() }
        }.distinctBy { it.first }

    /** The wallet's DUST as the Wallet screen shows it: its text sits in the DUST fold's label, so in the unmerged tree. */
    private fun dust(): Double {
        tab("Wallet")
        runCatching { compose.onNodeWithTag("dust-balance", useUnmergedTree = true).performScrollTo() }
        val node = compose.onAllNodesWithTag("dust-balance", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).firstOrNull()
        assertNotNull("the Wallet screen's DUST", node)
        val text = label(node!!)
        val shown = text.replace(",", "").trim().toDoubleOrNull()
        assertNotNull("the DUST shown: $text", shown)
        return shown!!
    }

    /** The open wallet's Dust chains, by first coin: each one's fees paid (the Wallet screen's "Fees paid"). */
    private fun feesPaid(): Map<Long, Long> {
        var paid = emptyMap<Long, Long>()
        instrumentation.runOnMainSync { paid = app.model.view?.dust?.chains?.associate { it.index to it.steps } ?: emptyMap() }
        return paid
    }

    /** The server and the node the app's Config holds: those its syncs and its submissions use. */
    private fun configured(): Pair<String, String> {
        var both = Pair("", "")
        instrumentation.runOnMainSync { both = Pair(app.model.config.server, app.model.config.node) }
        return both
    }

    /** The app's last sync failure, or null. */
    private fun syncFailure(): String? {
        var failure: String? = null
        instrumentation.runOnMainSync { failure = app.model.syncFailure }
        return failure
    }

    /** UmbraDB's record of a transaction: its hash (lowercase, no 0x), block, index in the block and outcome. */
    private data class ChainRecord(val hash: String, val height: Long, val index: Long, val outcome: String)

    /** UmbraDB's record of the transaction `hash` (`/chain/transaction` at `UMBRADB`), or null when it holds none. */
    private fun chainTransaction(hash: String): ChainRecord? {
        val wire = "0x" + hash.lowercase().removePrefix("0x")
        val connection = URL("${argument("UMBRADB")}/chain/transaction?hash=$wire").openConnection() as HttpURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        return try {
            val body = Json.parseToJsonElement(connection.inputStream.bufferedReader().readText()).jsonObject
            val t = (body["transactions"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return null
            ChainRecord(
                hash = t["hash"]?.jsonPrimitive?.contentOrNull?.lowercase()?.removePrefix("0x") ?: return null,
                height = t["height"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return null,
                index = t["txIndex"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return null,
                outcome = t["outcome"]?.jsonPrimitive?.contentOrNull ?: return null,
            )
        } catch (e: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }

    /** The transaction `hash` as UmbraDB holds it: successful, in the block `height` when one is given; its record. */
    private fun onChain(hash: String, height: Long?, file: String): ChainRecord {
        // Read again for a minute while UmbraDB holds no record or does not answer, so that a passing failure of the read
        // does not end the run once a transaction has gone.
        var read: ChainRecord? = null
        poll(60.0) { chainTransaction(hash).also { read = it } != null }
        record(file, "UmbraDB: transaction $hash: $read")
        val held = read ?: throw AssertionError("UmbraDB holds no transaction $hash")
        assertEquals("UmbraDB's hash", hash.lowercase().removePrefix("0x"), held.hash)
        assertEquals("the outcome of $hash", "success", held.outcome)
        if (height != null) assertEquals("the block of $hash", height, held.height)
        return held
    }

    /** The run's three proofs, each done in the app: both fees and the `increment` of `counter`; no request elsewhere. */
    private fun proofsInTheApp(counter: String) {
        val requests = proverRequests()
        assertEquals("the prover's requests: $requests", 3, requests.size)
        assertTrue("every request done in the app: $requests", requests.all { it.state == "done" && it.server == null })
        assertEquals("the fees' proofs: $requests", 2, requests.count { it.label == "the fee of a dApp's transaction" })
        assertEquals("the circuit's proof: $requests", 1, requests.count { it.label.startsWith("a dApp's circuit contract:$counter/increment") })
    }

    /** Closes the dApp's modal, then the dApps screen ("< Config"): back on Config. */
    private fun closeDapp() {
        tap("dapp-close")
        assertTrue("the modal closes", waitForNonExistence("dapp-address", 10.0))
        tap("dapps-back")
        assertTrue("back on Config", waitForNonExistence("dapp-field", 10.0) && waitForExistence("save-config", 10.0))
    }

    /** The fee a sheet's line names ("The fee is 3.38 DUST, paid from this wallet. …"), in DUST; null for another line. */
    private fun feeOf(line: String): Double? =
        Regex("^The fee is ([0-9]+(\\.[0-9]+)?) DUST, paid from this wallet\\. ").find(line)?.groupValues?.get(1)?.toDoubleOrNull()

    /**
     * What a fee's sheet must say for the page `origin`: its origin, the ask, `what` (the transaction's one line) and a
     * fee of at most `most` DUST; null when it says so, else what differs.
     */
    private fun feeSheet(origin: String, what: Regex, most: Double): (List<String>) -> String? = { lines ->
        when {
            lines.size != 4 -> "${lines.size} lines: ${lines.joinToString(" | ")}"
            lines[0] != origin -> "the origin ${lines[0]}"
            lines[1] != "$origin asks this wallet to pay the fee of a transaction it built, and to hand it back unsubmitted." -> "the ask: ${lines[1]}"
            !what.matches(lines[2]) -> "what it does: ${lines[2]}"
            (feeOf(lines[3]) ?: Double.MAX_VALUE) > most -> "the fee: ${lines[3]}"
            else -> null
        }
    }

    /** A paid step: the lines of the fee's sheet (none when the wallet did not ask) and the step's finished line. */
    private data class Paid(val sheet: List<String>, val line: String)

    /**
     * The page's action `id` (the counter's Deploy or `increment`), whose step is `name`: the fee's sheet approved if the
     * wallet asks (it does not when its Dust cannot pay) and it says what `expect` takes, else refused and the run ended;
     * then the step's line once it finishes. The sheet's lines and the step's go to the record.
     */
    private fun paidStep(id: String, name: String, file: String, expect: (List<String>) -> String?): Paid {
        pageClick(id)
        // The circuit's check and proof in the app come first for a call; then the fee's draft, and its sheet.
        assertTrue("the fee's sheet or the step's end", poll(1800.0) { exists("approval-title") || stepLine(name) != null })
        var sheet: List<String> = emptyList()
        if (exists("approval-title")) {
            val lines = approval("Balance a transaction")
            sheet = lines
            record(file, "$name: " + lines.joinToString(" | "))
            val wrong = expect(lines)
            if (wrong != null) {
                decide(approve = false)
                record(file, "$name: the sheet refused: $wrong")
                throw AssertionError("$name: the sheet is not the one expected ($wrong); refused, nothing submitted")
            }
            decide(approve = true)
        }
        // The page then submits the bytes the wallet handed back, which asks nothing. Another sheet means it submits
        // other bytes: refused, so nothing is submitted, and the run fails.
        var ended: String? = null
        poll(1800.0) { exists("approval-title") || stepLine(name).also { ended = it } != null }
        if (ended == null && exists("approval-title")) {
            val title = label("approval-title")
            record(file, "$name: after the fee's sheet, the sheet \"$title\": refused")
            decide(approve = false)
            throw AssertionError("$name: the page asked \"$title\" after the fee's sheet; refused, nothing submitted")
        }
        val line = ended ?: "absent"
        record(file, "$name: $line")
        return Paid(sheet, line)
    }

    /** The fee records of the page `origin`'s transactions (Details' Transfers sent), newest first. */
    private fun dappFees(origin: String): List<String> =
        transfersSent().filter { it.startsWith("fee of a dApp's transaction") && it.endsWith("; for $origin") }

    /** A fee record's transaction hash, lowercase and with no 0x; null when it names none. */
    private fun feeHash(fee: String): String? =
        Regex("; hash (?:0x)?([0-9a-fA-F]{64});").find(fee)?.groupValues?.get(1)?.lowercase()

    /**
     * After the page closed and a sync: the fee records of the page `origin`'s transactions, exactly `hashes.size` of
     * them, once each shows `verdict`, their hashes `hashes`; for "finalized", each transaction as UmbraDB holds it; and
     * the fees paid by each Dust chain that paid one, against `before`, by `expectPaid` a fee (1 when its transaction was
     * taken, 0 when the node refused it).
     */
    private fun feesAfter(file: String, origin: String, hashes: Set<String>, verdict: String, before: Map<Long, Long>, expectPaid: Int) {
        val count = hashes.size
        tab("Config")
        save(expect = "Saved and synced.")
        var fees: List<String> = emptyList()
        poll(180.0) {
            fees = dappFees(origin)
            fees.size == count && fees.all { it.contains("; $verdict;") }
        }
        record(file, "fees: " + fees.joinToString(" || "))
        assertEquals("the fee records", count, fees.size)
        for (fee in fees) assertTrue(fee, fee.contains("; $verdict;"))
        val held = fees.map { feeHash(it) }
        assertEquals("the fee records' hashes: ${held.joinToString()}", hashes, held.filterNotNull().toSet())
        if (verdict == "finalized") for (hash in hashes) onChain(hash, height = null, file = file)
        val chains = fees.mapNotNull { Regex("Dust chain (\\d+)").find(it)?.groupValues?.get(1)?.toLong() }
        assertEquals("each fee names its Dust chain", count, chains.size)
        for (c in chains.toSet()) assertTrue("Dust chain $c had a count of fees paid before the run", before.containsKey(c))
        // The chain's fees paid catch up at a sync; one more sync while they have not.
        var after = feesPaid()
        fun caughtUp() = chains.toSet().all { c -> after[c] == before.getValue(c) + expectPaid * chains.count { it == c } }
        var syncs = 0
        while (!caughtUp() && syncs < 3) {
            tab("Config")
            save(expect = "Saved and synced.")
            after = feesPaid()
            syncs += 1
        }
        for (c in chains.toSet()) record(file, "Dust chain $c: fees paid ${before[c]} → ${after[c]}")
        assertTrue("the Dust chains' fees paid", caughtUp())
        // The chains that paid none of the run's fees, recorded and not checked: the wallet's own spends elsewhere (another
        // device, an earlier transfer finalized now) move them too.
        val moved = before.filter { (c, n) -> c !in chains && after[c] != n }
        record(file, "other Dust chains whose fees paid changed: " + moved.keys.joinToString { "$it (${before[it]} → ${after[it]})" }.ifEmpty { "none" })
    }

    /**
     * SC-005, skipped unless `RUN_PREPROD` is set: `scripts/dapp-preprod-run.sh` runs it on the emulator after a wallet's
     * words were typed into Restore wallet (`scripts/type-words.sh`); no word passes through here. The wallet as the
     * words opened it (no reset, no fixture), Config's Prover in the app, the server and the node the build's defaults
     * (`UMBRADB` and `NODE`, checked before any sheet), the material from `MATERIAL_STAND_IN`, the example dApp at
     * `DAPP_EXAMPLE`.
     *
     * `RUN_EXPECT=send`, the run: Connect, the counter deployed (its transaction on UmbraDB, the counter attached and
     * reading 0) and only then its `increment` called (on UmbraDB, reading 1), each fee's sheet checked (the page's
     * origin, the one transaction, a fee bound) before it is approved; then, after a sync, both fees finalized, their
     * hashes the page's two transactions, each on UmbraDB, the proofs made in the app, and one fee more paid by the Dust
     * chain each fee names.
     *
     * `RUN_EXPECT=node-refuses`, the rehearsal, the node a stand-in that refuses every submission: Connect, Deploy, then
     * the counter `DAPP_COUNTER` attached and its `increment` called (its circuit checked and proved in the app); both
     * fees' sheets approved, both steps ended by the stand-in's refusal, two submissions to it, each fee's record kept
     * "returned" (a refused submission's coins stay held, as the web wallet holds them, since the page may submit the
     * bytes again), and no Dust chain pays a fee.
     */
    @Test
    fun testExampleDappOnPreprod() {
        assumeTrue("RUN_PREPROD is not set: the Preprod run is scripts/dapp-preprod-run.sh's", argument("RUN_PREPROD") == "1")
        val example = argument("DAPP_EXAMPLE")
        assertTrue("DAPP_EXAMPLE", Regex("^http://127\\.0\\.0\\.1:\\d{4,5}/$").matches(example))
        val origin = example.trimEnd('/')
        assertTrue("MATERIAL_STAND_IN", materialStandIn.isNotEmpty())
        assertTrue("UMBRADB", argument("UMBRADB").isNotEmpty())
        val sending = when (argument("RUN_EXPECT")) {
            "send" -> true
            "node-refuses" -> false
            else -> throw AssertionError("RUN_EXPECT is send or node-refuses")
        }
        val node = argument("NODE")
        if (sending) {
            assertEquals("NODE: the run's node", "wss://preprod-rpc.zkdojo.com", node)
        } else {
            assertTrue("NODE: the rehearsal's stand-in, which refuses: $node", Regex("^ws://127\\.0\\.0\\.1:\\d{4,5}/refuse$").matches(node))
        }
        val counter = argument("DAPP_COUNTER")
        if (!sending) {
            assertTrue("DAPP_COUNTER: the rehearsal's counter", Regex("[0-9a-f]{64}").matches(counter))
            assertTrue("NODE_LOG_URL: the rehearsal's stand-in node", nodeLogUrl.isNotEmpty())
        }
        val file = "preprod-run.txt"
        val started = System.nanoTime()
        fun seconds() = (System.nanoTime() - started) / 1_000_000_000

        // The wallet the words opened, as it was left: its first sync to its end, with no failure.
        launch(listOf("-UmbraUITestDapp", example))
        assertTrue("the wallet is open", poll(120.0) { exists("first-sync-title") || exists("sync-status") })
        assertTrue(
            "the first sync ended",
            poll(3600.0) { exists("first-sync-failed") || (!exists("first-sync-title") && exists("sync-status") && !label("sync-status").contains("syncing")) },
        )
        assertFalse("the first sync failed", exists("first-sync-failed"))
        assertEquals("the first sync's failure", null, syncFailure())
        record(file, "first sync ended at ${seconds()} s: ${label("sync-status")}")
        // The server and node the build gave, before any sheet: a rehearsal never reaches a real node.
        tab("Config")
        assertEquals("the server", argument("UMBRADB"), value("address-server"))
        assertEquals("the node", node, value("address-node"))
        assertEquals("the server and node the app holds", Pair(argument("UMBRADB"), node), configured())
        // The material from this Mac; saved, which syncs again (a first sync can leave a Dust chain waiting).
        setAddress("address-material", "$materialStandIn/good/")
        reveal("prover-hint")
        assertTrue(label("prover-hint"), label("prover-hint").startsWith("A transfer's proofs are made in this app"))
        save(expect = "Saved and synced.")
        record(file, "server ${value("address-server")}; node ${value("address-node")}; prover in the app; Dust ${dust()}")
        // The 12 files from this Mac: the proofs in the app need them on the device.
        openProver()
        downloadMaterial(timeout = 600.0)
        if (sending) {
            // Enough Dust for both fees (about 3.4 and 0.25 DUST): synced again while it is short, at most 5 times.
            var syncs = 0
            while (dust() < 5.0 && syncs < 5) {
                tab("Config")
                save(expect = "Saved and synced.")
                syncs += 1
            }
            record(file, "Dust ${dust()} after $syncs more syncs")
            assertTrue("Dust for the two fees: ${dust()}", dust() >= 5.0)
        }
        val before = feesPaid()
        record(file, "fees paid by each Dust chain before: $before")
        assertTrue("the Dust chains before the run", before.isNotEmpty())

        // The page, connected after the approval; the node checked once more, the last time before any sheet.
        assertEquals("the server and node the app holds", Pair(argument("UMBRADB"), node), configured())
        openDapps()
        openDapp(example)
        assertTrue("the example dApp's page", poll(90.0) { pageText("(t) => t.startsWith('Cross-origin isolated: ')") != null })
        assertTrue("the app's wallet in the page's list", poll(30.0) { pageText("(t) => t.trim() === 'UmbraDB PIR Wallet'") != null })
        var asked: List<String> = emptyList()
        for (i in 0 until pageButtons("Connect")) {
            pageTap("Connect", index = i)
            if (waitForExistence("approval-title", 10.0)) {
                asked = approval("Connect")
                break
            }
        }
        assertFalse("the app's approval for the page's Connect", asked.isEmpty())
        if (asked.getOrNull(0) != origin || asked.getOrNull(1)?.startsWith("$origin asks to connect to this wallet on preprod.") != true) {
            decide(approve = false)
            throw AssertionError("the Connect sheet is not the page's: ${asked.joinToString(" | ")}; refused")
        }
        decide(approve = true)
        var session: String? = null
        assertTrue("the page's session", poll(60.0) { pageText("(t) => t.startsWith('connected to UmbraDB PIR Wallet on preprod')").also { session = it } != null })
        record(file, "session: $session")
        assertTrue("the private state store", poll(30.0) { pageText("(t) => t.includes('private state store (IndexedDB) written and read back')") != null })

        if (sending) {
            // The deploy: its sheet checked and approved, the fee proved in the app, sealed, handed back and submitted.
            val deploySheet = feeSheet(origin, Regex("^Deploys the contract [0-9a-f]{64}\\.$"), most = 5.0)
            val seenBefore = pageTransactions().map { it.first }.toSet()
            val (deploySheetLines, deployed) = paidStep("counter-deploy", "deploy counter", file, deploySheet)
            assertTrue("the deploy's fee sheet", deploySheetLines.isNotEmpty())
            assertTrue(deployed, deployed.startsWith("done: "))
            val address = Regex("address ([0-9a-f]{64})").find(deployed)?.groupValues?.get(1)
            assertNotNull(deployed, address)
            // The counter deployed is the contract the deploy's sheet named: the call's sheet is checked against it.
            assertEquals("the contract the deploy's sheet named", "Deploys the contract $address.", deploySheetLines[2])
            // Before the call: the deploy's one transaction on UmbraDB, the new counter attached, reading 0.
            var afterDeploy: List<Pair<String, Long>> = emptyList()
            poll(30.0) { afterDeploy = pageTransactions().filter { it.first !in seenBefore }; afterDeploy.size == 1 }
            assertEquals("the page's new transactions after the deploy: $afterDeploy", 1, afterDeploy.size)
            val (deployHash, deployHeight) = afterDeploy.single()
            onChain(deployHash, deployHeight, file)
            assertEquals("the counter attached", address, attached())
            assertTrue("the round after the deploy: ${round()}", poll(180.0) { round() == "0" || run { pageClick("counter-read"); Thread.sleep(5_000); false } })
            record(file, "counter $address: round ${round()} at ${seconds()} s")
            // The call: the circuit checked and proved in the app from the page's key material, its fee's sheet likewise.
            val callSheet = feeSheet(origin, Regex("^Calls increment on the contract $address\\.$"), most = 1.0)
            val (callSheetLines, called) = paidStep("counter-increment", "call increment", file, callSheet)
            assertTrue("the call's fee sheet", callSheetLines.isNotEmpty())
            assertTrue(called, called.startsWith("done: "))
            var afterCall: List<Pair<String, Long>> = emptyList()
            poll(30.0) { afterCall = pageTransactions().filter { it.first !in seenBefore && it.first != deployHash }; afterCall.size == 1 }
            assertEquals("the page's new transactions after the call: $afterCall", 1, afterCall.size)
            val (callHash, callHeight) = afterCall.single()
            onChain(callHash, callHeight, file)
            assertEquals("the counter attached", address, attached())
            assertTrue("the round after the call: ${round()}", poll(180.0) { round() == "1" || run { pageClick("counter-read"); Thread.sleep(5_000); false } })
            record(file, "counter $address: round ${round()} at ${seconds()} s")
            // Every proof in the app: both fees and the counter's circuit, none at a proof server.
            record(file, "app: " + circuitsState())
            proofsInTheApp(address!!)
            record(file, "page log, newest first: " + pageLog().take(40).joinToString(" | "))
            closeDapp()
            feesAfter(file, origin, hashes = setOf(deployHash, callHash), verdict = "finalized", before = before, expectPaid = 1)
        } else {
            // The deploy: its sheet checked and approved, its fee proved and sealed, its submission refused by the stand-in.
            val deploySheet = feeSheet(origin, Regex("^Deploys the contract [0-9a-f]{64}\\.$"), most = 5.0)
            val (deploySheetLines, deployed) = paidStep("counter-deploy", "deploy counter", file, deploySheet)
            assertTrue("the deploy's fee sheet", deploySheetLines.isNotEmpty())
            assertTrue(deployed, deployed.startsWith("failed: ") && deployed.contains("submitTx rejected"))
            // The Preprod counter, attached; its call checked and proved in the app, then refused the same way.
            val field = "document.querySelector('#counter-address')"
            page(
                "(() => { const f = $field; const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set; " +
                    "set.call(f, ${js(counter)}); f.dispatchEvent(new Event('input', { bubbles: true })); " +
                    "f.dispatchEvent(new Event('change', { bubbles: true })); return f.value; })()",
            )
            assertTrue("the counter's address typed", poll(5.0) { page("$field.value") == counter })
            pageClick("counter-attach")
            val attachedLine = step("attach counter", timeout = 180.0)
            record(file, "attach: $attachedLine; attached ${attached()}")
            assertTrue(attachedLine, attachedLine.startsWith("done: "))
            assertEquals("the counter attached", counter, attached())
            val callSheet = feeSheet(origin, Regex("^Calls increment on the contract $counter\\.$"), most = 1.0)
            val (callSheetLines, called) = paidStep("counter-increment", "call increment", file, callSheet)
            assertTrue("the call's fee sheet", callSheetLines.isNotEmpty())
            assertTrue(called, called.startsWith("failed: ") && called.contains("submitTx rejected"))
            record(file, "app: " + circuitsState())
            proofsInTheApp(counter)
            assertEquals("submissions to the stand-in node: one per fee approved", 2, submissions())
            record(file, "fees approved 2; submissions to the stand-in ${submissions()}")
            record(file, "page log, newest first: " + pageLog().take(40).joinToString(" | "))
            closeDapp()
            // Nothing reached a chain, so the records' hashes are taken from the records: two of them, each kept "returned".
            var held: Set<String> = emptySet()
            poll(60.0) {
                held = dappFees(origin).mapNotNull { feeHash(it) }.toSet()
                held.size == 2
            }
            assertEquals("the fee records", 2, held.size)
            feesAfter(file, origin, hashes = held, verdict = "returned", before = before, expectPaid = 0)
        }
    }
}
