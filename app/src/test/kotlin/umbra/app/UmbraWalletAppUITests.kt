// The app's screen tests on the JVM: Robolectric runs the activity and Compose's test rule drives it, as XCUITest drives
// the iOS app on the simulator. The first screen's two paths against a stand-in server (`scripts/stand-in-server.mjs` in
// front of this Mac's Preprod server, started by `scripts/app-stand-in-tests.sh`, whose address reaches the tests as
// `STAND_IN`); the WebSocket's card and its sheet while the wallet follows the stand-in's topics (the server's frames
// relayed, made-up ones between them); Config's two addresses (the UmbraDB server and the Midnight node) and their
// Tests; and each screen, Receive and Send in the tab bar, a token's rows, the incoming banner and the Send form's checks
// on the fixture wallet (`-UmbraUITestFixture`, debug builds only: made-up coins, no request sent). Receive and Send are
// opened through `openReceive()` and `openSend()` only, so the tests do not depend on how the bar is built. A test that
// needs the stand-in, or a port where nothing listens and a node (`CLOSED_PORT`, `NODE`), is skipped when they are not
// set.
//
// Config starts from the public Preprod servers. No test syncs from them: a test that opens a live wallet first points
// Config at the stand-in (its address typed in the server's field). The server's Test reaches the stand-in (on iOS this
// Mac's UmbraDB server), typed in the same way; the node's Test reaches `NODE` (by default the public Preprod node, asked
// for its genesis and finalized height only).
//
// No test wallet's words are typed here: the phrases typed are public, the BIP-39 test phrase of zero entropy (valid; the
// fixture wallet's) and the same with its last word changed (its checksum fails). A new wallet's words are counted, never
// printed, written or shot.
//
// The iOS tests are one class spread over files by extensions; here each file holds its own class, and what the files
// share is the base class `WalletUITest` below (and extension functions on it, in the file that defines them on iOS;
// the stand-in's helpers that the iOS tests define in OpenChecksUITests.swift and LogoutUITests.swift are at the end of
// this file, as the Android files of those names leave their stand-in tests out or keep theirs private). An iOS test that
// launches the app again gets a new process; here the work of the application's models ends and they are made again
// (`launch`), and their work ends with the test too, so nothing of one test asks the stand-in anything in the next.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/UmbraWalletAppUITests.swift.

package umbra.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** What every screen test shares: the app's launches, its elements as XCUITest finds them, and the waits. */
@RunWith(AndroidJUnit4::class)
abstract class WalletUITest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    /** Whether the app was launched in this test: a later launch is a new process's. */
    private var launchedOnce = false

    companion object {
        /** The BIP-39 test phrase of 32 zero bytes of entropy, from the BIP-39 test vectors: not a secret. */
        val publicPhrase = List(23) { "abandon" }.joinToString(" ") + " art"

        /** Its shielded address on Preprod, as `umbra-sync` derives it from the phrase. */
        const val publicPhraseAddress =
            "mn_shield-addr_preprod1jsy2ala7ahrtndz7r0xxy8g6yulmvlmhmclkt0amrq2dsnutv5j08tnsd0egept2gpmfpdrgpqd87ksj8efr2qdknapet27d0cvsx2cmgn54w"

        /** Its unshielded address on Preprod, as the package's tests have it. */
        const val publicPhraseUnshieldedAddress = "mn_addr_preprod19kxg8sxrsty37elmm6yd68tuy7prryjst2r48eapf2fdtd8z4gpq88xj6h"

        /** The same with its last word changed: every word is in the list, and the checksum fails. */
        val badChecksum = List(24) { "abandon" }.joinToString(" ")

        /** A first sync of a new wallet through the stand-in reads every file: give it time. */
        const val syncTimeout = 240.0

        /**
         * The addresses Config starts from (the build's defaults), and this Mac's UmbraDB server for Preprod, typed in
         * Config and saved with no wallet open: no request reaches it.
         */
        const val publicServer = "https://preprod-umbradb.zkdojo.com"
        const val publicNode = "wss://preprod-rpc.zkdojo.com"
        const val localServer = "http://127.0.0.1:10620"

        /** The largest accessibility text size, as the iOS tests name it. */
        const val largestText = "UICTContentSizeCategoryAccessibilityXXXL"

        /**
         * The iOS text sizes the tests launch with, as Android's font scales: an accessibility size large (iOS's body at
         * 33 points), and the largest Android offers (iOS's largest is 53 points).
         */
        val fontScales = mapOf("UICTContentSizeCategoryAccessibilityL" to 1.8f, largestText to 2.0f)
    }

    @Before
    fun startClean() {
        FakeAndroidKeyStore.install()
        LaunchArguments.arguments = emptyList()
        RuntimeEnvironment.setFontScale(1f)
    }

    @After
    fun end() {
        terminate()
        endProcess()
        restoreStandIn()
        RuntimeEnvironment.setFontScale(1f)
    }

    // The app's launches.

    fun launch(fixture: Boolean) {
        launch(listOf("-UmbraUITestReset") + if (fixture) listOf("-UmbraUITestFixture") else emptyList())
    }

    /**
     * Launches the app with these launch arguments, as the iOS tests give them: each flag an intent extra, `true` or the
     * value after it; `-UIPreferredContentSizeCategoryName` the font scale of its size. A launch after another in the same
     * test is a new process's: the application's models are made again and read the new arguments.
     */
    fun launch(arguments: List<String>) {
        terminate()
        if (launchedOnce) newProcess()
        launchedOnce = true
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, MainActivity::class.java)
        var scale = 1f
        var i = 0
        while (i < arguments.size) {
            val name = arguments[i]
            val value = arguments.getOrNull(i + 1)?.takeIf { !it.startsWith("-") }
            when {
                name == "-UIPreferredContentSizeCategoryName" -> scale = fontScales[value] ?: 1f
                value != null -> intent.putExtra(name, value)
                else -> intent.putExtra(name, true)
            }
            i += if (value != null) 2 else 1
        }
        RuntimeEnvironment.setFontScale(scale)
        scenario = ActivityScenario.launch(intent)
        compose.waitForIdle()
    }

    /** Ends the activity (`XCUIApplication.terminate`). */
    fun terminate() {
        scenario?.close()
        scenario = null
    }

    /** The activity's scenario, to move it through its lifecycle. */
    val activity: ActivityScenario<MainActivity> get() = scenario ?: throw AssertionError("the app is not launched")

    /**
     * What a new launch of the iOS app starts from, a new process: the application's models made again at their next
     * use, and the launch arguments taken again from the next activity's intent.
     */
    private fun newProcess() {
        endProcess()
        LaunchArguments.arguments = emptyList()
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        val models = Class.forName("umbra.app.UmbraWalletApp\$Models").getDeclaredConstructor(UmbraWalletApp::class.java)
        models.isAccessible = true
        UmbraWalletApp::class.java.getDeclaredField("models\$delegate").apply { isAccessible = true }.set(app, lazy { models.newInstance(app) })
        UmbraWalletApp::class.java.getDeclaredField("argumentsTaken").apply { isAccessible = true }.setBoolean(app, false)
    }

    /**
     * Ends the work of the application's models, as the end of the iOS app's process ends its own: the follower's socket
     * closed, and every request, sync and wait of the models cancelled. The iOS app's next launch is a new process that
     * leaves nothing of the one before; here the models live on in the JVM after their activity, and a wallet that
     * follows the stand-in's topics would go on asking it for its files beside the next launch's wallet, and in the
     * tests after.
     */
    private fun endProcess() {
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        val models = UmbraWalletApp::class.java.getDeclaredField("models\$delegate").apply { isAccessible = true }.get(app) as Lazy<*>
        if (!models.isInitialized()) return
        val wallet = app.model.model
        // The socket closed by the model's own request, waited for 5 seconds at most: the model's thread may be in a scan.
        val unfollow = CoroutineScope(Dispatchers.IO).launch { runCatching { wallet.handle(WalletRequest.unfollow) } }
        runBlocking { withTimeoutOrNull(5_000) { unfollow.join() } }
        for (model in listOf<Any>(app.model, wallet, app.prover, app.transfer)) {
            (model.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(model) as CoroutineScope).cancel()
        }
    }

    // The stand-in server's control routes (the iOS tests' `control` and `received`, in OpenChecksUITests.swift).

    /** What this test changed of what the stand-in answers: undone at its end, so a test that fails half-way leaves none. */
    private val standInChanges = HashSet<String>()

    /**
     * A call to the stand-in's control routes (`/__stand-in/<route>`); returns the answer's text, or "" with no stand-in.
     */
    fun control(route: String, method: String = "POST", body: String = ""): String {
        val base = System.getenv("STAND_IN") ?: ""
        if (base.isEmpty()) return ""
        when (route) {
            "hold", "fail", "malform", "absent" -> standInChanges.add("answers")
            "clear" -> standInChanges.remove("answers")
            "socket" -> if (body.contains("false")) standInChanges.add("socket") else standInChanges.remove("socket")
            "made-up" -> if (body.contains("false")) standInChanges.add("made-up") else standInChanges.remove("made-up")
        }
        val request = Request.Builder().url("$base/__stand-in/$route")
            .method(method, if (method == "GET") null else body.toRequestBody(null))
            .build()
        return try {
            controlClient.newCall(request).execute().use { it.body?.string() ?: "" }
        } catch (e: IOException) {
            "no answer: $e"
        }
    }

    /**
     * How many requests the stand-in received so far whose path starts with `prefix`, or matches the regular expression
     * `match` (the iOS tests' `received(_:)` and `received(match:)`); -1 when it does not say.
     */
    fun received(prefix: String = "", match: String? = null): Int {
        val query = if (match != null) "match=${URLEncoder.encode(match, "UTF-8")}" else "prefix=${URLEncoder.encode(prefix, "UTF-8")}"
        val text = control("count?$query", method = "GET")
        return Regex("[0-9]+").find(text)?.value?.toIntOrNull() ?: -1
    }

    /**
     * How many text frames the stand-in received so far on the topics' sockets whose text is exactly `text` (the iOS
     * tests' `frames(_:)`); -1 when it does not say.
     */
    fun frames(text: String): Int {
        val answer = control("count?frame=${URLEncoder.encode(text, "UTF-8")}", method = "GET")
        return Regex("[0-9]+").find(answer)?.value?.toIntOrNull() ?: -1
    }

    /**
     * The stand-in as the test found it: the holds, failures, malformed answers and absences it set cleared, its socket
     * open and its made-up frames on.
     */
    private fun restoreStandIn() {
        if ("answers" in standInChanges) control("clear")
        if ("socket" in standInChanges) control("socket", body = """{"open":true}""")
        if ("made-up" in standInChanges) control("made-up", body = """{"on":true}""")
        standInChanges.clear()
    }

    private val controlClient: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
    }

    // Time.

    /** Lets `seconds` pass: the background threads' (real), the main thread's handlers' and Compose's (both made up). */
    fun pause(seconds: Double) {
        val ms = (seconds * 1000).roundToLong()
        Thread.sleep(ms)
        compose.mainClock.advanceTimeBy(ms)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }

    /** Checks `condition` every tenth of a second until it holds or `timeout` seconds pass; returns whether it held. */
    fun waitFor(timeout: Double, condition: () -> Boolean): Boolean {
        var waited = 0.0
        while (true) {
            compose.waitForIdle()
            if (condition()) return true
            if (waited >= timeout) return false
            pause(0.1)
            waited += 0.1
        }
    }

    /** Waits until the status at the top names a height and no sync runs. */
    fun waitForSynced() {
        val status = el("sync-status")
        assertTrue(status.waitForExistence(syncTimeout))
        assertTrue(status.label, waitFor(syncTimeout) { status.label.startsWith("Height 3,") && !status.label.contains("syncing") })
    }

    // Elements.

    /** A node's label, as VoiceOver's: its descriptions, then its texts. */
    fun label(node: SemanticsNode): String {
        val c = node.config
        return (c.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + c.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text })
            .joinToString(", ")
    }

    /** A node's value: its state's description, a field's text (dots for a password), a switch's "1" or "0". */
    fun value(node: SemanticsNode): String? {
        val c = node.config
        c.getOrNull(SemanticsProperties.StateDescription)?.let { return it }
        c.getOrNull(SemanticsProperties.EditableText)?.let { return it.text }
        c.getOrNull(SemanticsProperties.ToggleableState)?.let { return if (it == ToggleableState.On) "1" else "0" }
        return null
    }

    /** A rectangle of the screen in points (dp), as XCUITest's frames. */
    fun points(r: Rect): Rect {
        val d = ApplicationProvider.getApplicationContext<Context>().resources.displayMetrics.density
        return Rect(r.left / d, r.top / d, r.right / d, r.bottom / d)
    }

    /** The window's frame, in points (`app.frame`). */
    val screen: Rect
        get() = compose.onAllNodes(isRoot()).fetchSemanticsNodes(atLeastOneRootRequired = false).firstOrNull()?.let { points(it.boundsInRoot) }
            ?: Rect.Zero

    /**
     * An element as XCUITest finds one: by the first of `ways` that finds a node, each a matcher and whether it searches
     * the unmerged tree (where every text is a node of its own) rather than the merged one (where a row is one node).
     */
    inner class Element(val name: String, private val ways: List<Pair<SemanticsMatcher, Boolean>>) {
        private fun first(): Pair<SemanticsNodeInteraction, SemanticsNode>? {
            for ((matcher, unmerged) in ways) {
                val all = compose.onAllNodes(if (unmerged) matcher and notCovered else matcher, useUnmergedTree = unmerged)
                val nodes = all.fetchSemanticsNodes(atLeastOneRootRequired = false)
                if (nodes.isNotEmpty()) return all[0] to nodes[0]
            }
            return null
        }

        val node: SemanticsNode? get() = first()?.second
        val exists: Boolean get() = first() != null
        val label: String get() = node?.let { label(it) } ?: ""
        val value: String? get() = node?.let { value(it) }
        val isEnabled: Boolean get() = node?.let { !it.config.contains(SemanticsProperties.Disabled) } ?: false
        val isSelected: Boolean get() = node?.config?.getOrNull(SemanticsProperties.Selected) ?: false

        /** Its frame in points; empty when it does not exist. */
        val frame: Rect get() = node?.let { points(it.boundsInRoot) } ?: Rect.Zero

        /** Whether it is drawn inside the window, where a tap reaches it. */
        val isHittable: Boolean
            get() {
                val f = frame
                val s = screen
                return exists && f.width > 0 && f.height > 0 && f.center.x in s.left..s.right && f.center.y in s.top..s.bottom
            }

        fun waitForExistence(timeout: Double): Boolean = waitFor(timeout) { exists }

        fun waitForNonExistence(timeout: Double): Boolean = waitFor(timeout) { !exists }

        private fun interaction(): SemanticsNodeInteraction = first()?.first ?: throw AssertionError("no element $name")

        /** Scrolls its list until it is in view (nothing when it is in no list). */
        fun scrollTo() {
            if (!exists) return
            runCatching { interaction().performScrollTo() }
            compose.waitForIdle()
        }

        /** A tap at its centre, brought into view first. */
        fun tap() {
            scrollTo()
            interaction().performClick()
            compose.waitForIdle()
        }

        /** Types `text` at the field's caret; a line's end closes the keyboard on iOS and is not typed here. */
        fun typeText(text: String) {
            interaction().performTextInput(text.removeSuffix("\n"))
            compose.waitForIdle()
        }

        /** Empties a text field. */
        fun clearText() {
            interaction().performTextClearance()
            compose.waitForIdle()
        }

        /** A swipe up over it. */
        fun swipeUp() {
            interaction().performTouchInput { swipeUp() }
            compose.waitForIdle()
        }

        override fun toString(): String = "$name (${if (exists) "\"$label\"" else "absent"})"
    }

    /**
     * Whether no node above it clears what is under it: a sheet, a layer or the privacy cover leaves the screen under it
     * unread, as XCUITest reads nothing under a sheet. The merged tree leaves such nodes out; the unmerged tree keeps
     * them, so every search of it takes this too.
     */
    val notCovered = SemanticsMatcher("not under a sheet, a layer or the cover") { node ->
        generateSequence(node.parent) { it.parent }.none { it.config.isClearingSemantics }
    }

    /** The first element of any kind with this identifier (a row's label and the row itself can both carry it), or label. */
    fun el(id: String): Element =
        Element(id, listOf(hasTestTag(id) to false, hasTestTag(id) to true, (hasText(id) or hasContentDescription(id)) to true))

    /** The first element of any kind whose label is `label`. */
    fun labelled(label: String): Element = Element(label, listOf((hasText(label) or hasContentDescription(label)) to true))

    /** Restore's field for the words in either state: a password field while they are hidden, the shown field else. */
    fun wordsField(): Element = el("mnemonic-field")

    /** A swipe up over the screen (`app.swipeUp`). */
    fun swipeUp() {
        compose.onAllNodes(isRoot())[0].performTouchInput { swipeUp() }
        compose.waitForIdle()
    }

    /** A swipe down over the screen (`app.swipeDown`). */
    fun swipeDown() {
        compose.onAllNodes(isRoot())[0].performTouchInput { swipeDown() }
        compose.waitForIdle()
    }

    /** A tap at a point of the screen, its offsets fractions of its width and height. */
    fun tapScreen(dx: Float, dy: Float) {
        compose.onAllNodes(isRoot())[0].performTouchInput { click(androidx.compose.ui.geometry.Offset(width * dx, height * dy)) }
        compose.waitForIdle()
    }

    /**
     * Scrolls the screen until `element` is on it and can be tapped. Every list of the app composes all its rows, so the
     * list is scrolled to the element at once.
     */
    fun reveal(element: Element) {
        element.scrollTo()
    }

    /** Scrolls until `element` is in the middle of the screen: in view, here. */
    fun centre(element: Element) = reveal(element)

    fun tab(name: String) {
        tabButton(name).tap()
    }

    /** A tab bar's entry, by its name. */
    fun tabButton(name: String): Element = Element(name, listOf((hasText(name) and hasParent(hasTestTag("tab-bar"))) to false))

    /** The tab bar's entries, in order: their labels (`app.tabBars.buttons`). */
    fun tabLabels(): List<String> =
        compose.onAllNodes(hasParent(hasTestTag("tab-bar"))).fetchSemanticsNodes(atLeastOneRootRequired = false).map { label(it) }

    /** Receive's and Send's entries of the tab bar, there while a wallet is open. */
    val receiveEntry: Element get() = tabButton("Receive")
    val sendEntry: Element get() = tabButton("Send")

    /** Opens the Receive sheet over the screen shown: the one place the tests say how. */
    fun openReceive() {
        receiveEntry.tap()
    }

    /** Opens the Send sheet over the screen shown. */
    fun openSend() {
        sendEntry.tap()
    }

    /** A button of the alert shown (Logout's). */
    fun alertButton(name: String): Element =
        Element(name, listOf((hasText(name) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("alert"))) to true))

    /**
     * Logout on Config, confirmed: the wallet closes, its key and what was synced for it are deleted, and the first
     * screen returns.
     */
    fun logout() {
        tab("Config")
        val button = el("logout")
        centre(button)
        button.tap()
        assertTrue("Logout's confirmation", el("alert").waitForExistence(5.0))
        alertButton("Logout").tap()
        assertTrue(el("create-wallet").waitForExistence(10.0))
    }

    /**
     * A screenshot of the screen, written to the folder `SHOTS` names, when it is set: the window drawn into a bitmap
     * (Compose's `captureToImage` waits for a draw that Robolectric's paused main looper never makes).
     */
    fun shot(name: String) {
        val folder = System.getenv("SHOTS") ?: return
        File(folder).mkdirs()
        pause(0.6)
        var image: Bitmap? = null
        activity.onActivity { a ->
            val view = a.window.decorView
            image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File(folder, "$name.png").outputStream().use { image!!.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A field of the Send form. */
    fun field(id: String): Element = el(id)

    fun type(id: String, text: String) {
        val f = field(id)
        f.tap()
        f.clearText()
        f.typeText(text)
    }

    /** A section's header on Details (`FoldingSection`), by its key: its label is what it shows, its value "Open" or "Folded". */
    fun sectionHeader(key: String): Element = el("section-$key")

    /** Scrolls a section's header of Details into view. */
    fun revealSection(key: String) {
        reveal(sectionHeader(key))
    }

    /** Opens a section of Details, the one way the tests do: its header tapped, unless the section is open already. */
    fun openSection(key: String) {
        setSection(key, open = true)
    }

    /** Folds a section of Details. */
    fun closeSection(key: String) {
        setSection(key, open = false)
    }

    private fun setSection(key: String, open: Boolean) {
        val header = sectionHeader(key)
        reveal(header)
        assertTrue("the section $key", header.waitForExistence(5.0))
        val wanted = if (open) "Open" else "Folded"
        if (header.value != wanted) header.tap()
        assertTrue("the section $key $wanted", waitFor(5.0) { header.value == wanted })
    }
}

class UmbraWalletAppUITests : WalletUITest() {
    // The first screen, against the stand-in server.

    /**
     * Create new wallet: 24 words shown once, the wallet syncs through the stand-in, the words go away at "I saved
     * them"; Logout brings the first screen back. The words are counted: never printed, written or shot.
     */
    @Test
    fun testCreateNewWallet() {
        launch(fixture = false)
        useStandIn()
        el("create-wallet").tap()
        val words = el("new-words")
        assertTrue(words.waitForExistence(30.0))
        assertEquals("the number of words", 24, words.label.split(" ").size)
        // The first sync of a new wallet: it finds no shielded coin.
        waitForSynced()
        assertEquals("No shielded coin found.", el("no-coins").label)
        el("hide-words").tap()
        assertFalse(el("new-words").exists)
        logout()
        println("SYNC create: 24 new words shown (not printed), the new wallet synced through the stand-in, no shielded coin; " +
            "the words gone at \"I saved them\"; Logout showed the first screen")
    }

    /**
     * Restore wallet: the field, Back to the choice, a phrase whose checksum fails refused with nothing derived, and a
     * valid phrase opened and synced through the stand-in.
     */
    @Test
    fun testRestoreWallet() {
        launch(fixture = false)
        useStandIn()
        el("restore-wallet").tap()
        val field = wordsField()
        assertTrue(field.waitForExistence(5.0))
        assertTrue(el("open-wallet").exists)
        el("back").tap()
        assertTrue(el("create-wallet").waitForExistence(5.0))

        // An invalid mnemonic: refused, the field emptied, still on the Restore screen.
        el("restore-wallet").tap()
        field.tap()
        field.typeText(badChecksum)
        el("open-wallet").tap()
        val problem = el("problem")
        assertTrue(problem.waitForExistence(5.0))
        assertTrue(problem.label, problem.label.contains("not a valid BIP-39 mnemonic"))
        assertEquals("", field.value ?: "")
        assertFalse(el("sync-status").exists)
        val refused = problem.label

        // An empty field.
        el("open-wallet").tap()
        assertTrue(el("problem").label, el("problem").label.contains("Type your wallet's words"))

        // A valid phrase: the wallet opens and syncs.
        field.tap()
        field.typeText(publicPhrase)
        el("open-wallet").tap()
        waitForSynced()
        assertFalse(field.exists)
        // On Preprod this public phrase holds one coin, spent, of a token the app does not name (read by umbra-sync on
        // 2026-12-01 at height 3,653,303: position 69,310, 777 base units).
        val token = publicPhraseToken()
        assertTrue(token.waitForExistence(5.0))
        assertTrue(token.label, token.label.contains("0 coins, 1 spent"))
        // Its keys are the ones umbra-sync derives: the same shielded address.
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        assertEquals(publicPhraseAddress, el("address-shielded").label)
        el("Done").tap()
        println("SYNC restore: the bad checksum refused (\"$refused\"), the field emptied; the public phrase synced through the stand-in: " +
            "${token.label}; its shielded address as umbra-sync's")
    }

    // Following new heights, through the stand-in's topics.

    /**
     * The WebSocket's card while the wallet follows: connected, the heights received with what became of each frame (the
     * stand-in's made-up frames among them: a frame again, text that is not JSON, another module's topic, a type the
     * wallet does not know, a height 1,000 ahead), the sheet of every frame, Stop WebSocket and Resync.
     */
    @Test
    fun testWebSocketCard() {
        launch(fixture = false)
        useStandIn()
        el("restore-wallet").tap()
        val field = wordsField()
        assertTrue(field.waitForExistence(5.0))
        field.tap()
        field.typeText(publicPhrase)
        el("open-wallet").tap()
        waitForSynced()
        tab("Details")
        // The card's header names the socket's state.
        val state = sectionHeader("socket")
        openSection("socket")
        assertTrue(state.label, waitFor(60.0) { state.label.contains("Connected") })
        assertTrue(el("socket-frames").waitForExistence(5.0))
        assertTrue(el("socket-heights").label, el("socket-heights").label.startsWith("shielded "))
        shot("socket-card-top")
        // Enough frames for the card to list 4 and send the rest to its sheet: the server's and the stand-in's.
        val all = el("socket-all-frames")
        for (i in 0 until 12) {
            if (all.exists && all.isHittable) break
            idle(5.0)
            reveal(all)
        }
        assertTrue(all.waitForExistence(60.0))
        centre(all)
        val rows = compose.onAllNodes(hasTestTag("frame-row")).fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue("${rows.size} frame rows", rows.size >= 4)
        shot("socket-card")
        // The sheet: every frame the log keeps, newest first, with what became of them.
        all.tap()
        val count = el("frames-count")
        assertTrue(count.waitForExistence(5.0))
        assertTrue(count.label, count.label.startsWith("The last "))
        assertTrue(count.label, count.label.endsWith("The log keeps 50."))
        val outcomes = compose.onAllNodes(hasTestTag("frame-row")).fetchSemanticsNodes(atLeastOneRootRequired = false)
            .joinToString(" | ") { label(it) }
        assertTrue(outcomes, outcomes.contains("applied") || outcomes.contains("already held"))
        assertTrue(outcomes, outcomes.contains("unreadable") || outcomes.contains("note") || outcomes.contains("not a topic of this wallet"))
        shot("socket-frames")
        val sheet = count.label
        el("Done").tap()
        assertTrue("the sheet closes", count.waitForNonExistence(10.0))
        // Stop WebSocket: stopped, and Resync offered; Resync syncs, then opens it again.
        val stop = el("socket-stop")
        centre(stop)
        stop.tap()
        val resync = el("socket-resync")
        assertTrue(resync.waitForExistence(10.0))
        // The card's header, scrolled back into view.
        for (i in 0 until 8) {
            if (state.exists && state.isHittable) break
            swipeDown()
        }
        assertTrue(state.label, waitFor(10.0) { state.label.contains("Stopped") })
        shot("socket-stopped")
        centre(resync)
        resync.tap()
        assertTrue("the socket opens again after the sync", stop.waitForExistence(syncTimeout))
        for (i in 0 until 8) {
            if (state.exists && state.isHittable) break
            swipeDown()
        }
        assertTrue(state.label, waitFor(60.0) { state.label.contains("Connected") })
        println("SYNC socket card: ${rows.size} frame rows on the card; the sheet: \"$sheet\"; stopped, Resync, connected again: ${state.label}")
    }

    // Config's two addresses.

    /**
     * Tests one address as typed and returns what the screen says of it. A helper of `testAddressTests`, as on iOS,
     * where XCTest runs no `test…` method that takes arguments.
     */
    private fun testAddress(which: String, address: String?): String {
        val field = el("address-$which")
        reveal(field)
        if (address != null) {
            field.clearText()
            field.tap()
            field.typeText(address + "\n")
        }
        val result = el("test-result-$which")
        val before = if (result.exists) result.label else ""
        el("test-$which").tap()
        assertTrue(result.label, waitFor(20.0) { result.label != before && (result.label.startsWith("Works") || result.label.startsWith("Failed")) })
        println("SYNC address-test $which ${address ?: "(default)"}: ${result.label}")
        return result.label
    }

    /**
     * Each Test against a good address and a wrong one: the UmbraDB server (the stand-in in front of this Mac's Preprod
     * server, typed) and the node (`NODE`), and a port where nothing listens (`CLOSED_PORT`). No proof server is asked
     * anything: Config's prover is in this app, its default, which shows no proof server's field (`ProofServerUITests`
     * tests that one). The iOS test types this Mac's server itself, then the stand-in, and takes the server's topics'
     * socket for a server that answers but is not a node; here all are the stand-in's, which relays them to this Mac's
     * server: the tests reach that server only through the stand-in. The stand-in counts what the server's Test sends,
     * and answers for a server without `mod-unshielded` (`absent`).
     */
    @Test
    fun testAddressTests() {
        val closed = System.getenv("CLOSED_PORT") ?: ""
        val node = System.getenv("NODE") ?: ""
        assumeTrue("CLOSED_PORT, NODE and STAND_IN are not set: run scripts/app-stand-in-tests.sh", closed.isNotEmpty() && node.isNotEmpty() && standIn.isNotEmpty())
        launch(fixture = false)
        tab("Config")
        assertTrue(el("address-server").waitForExistence(10.0))

        // The Test through the stand-in, which counts what it is sent: the four routes and the subscription, each once, under
        // the areas' names, and nothing else (no wallet is open). The unshielded outputs' route is asked with no address.
        val routes = listOf("^/chain/parameters$", "^/shielded/manifest$", "^/dust/manifest$", "^/unshielded/outputs$")
        val subscribe = """{"type":"subscribe","topics":["shielded.generations"]}"""
        val before = routes.map { received(match = it) } + listOf(frames(subscribe), received("/"))
        val server = testAddress("server", standIn)
        assertTrue(server, server.startsWith("Works"))
        assertTrue(
            server,
            server.contains("genesis as expected; mod-shielded answers; mod-dust answers; mod-unshielded answers; the topics' WebSocket subscribes"),
        )
        val after = routes.map { received(match = it) } + listOf(frames(subscribe), received("/"))
        assertEquals("the Test's requests and its subscription, as the stand-in received them", listOf(1, 1, 1, 1, 1, 4), after.zip(before).map { (a, b) -> a - b })
        // A server with no `mod-unshielded` (the stand-in answers its routes `404`, as a server without the module): the
        // Test names it as absent and still passes on the two sync modules.
        control("absent", body = """{"prefix":"/unshielded/"}""")
        val without = testAddress("server", null)
        control("clear")
        assertTrue(without, without.startsWith("Works"))
        assertTrue(without, without.contains("mod-shielded answers; mod-dust answers; no mod-unshielded; the topics' WebSocket subscribes"))
        val wrongServer = testAddress("server", "http://127.0.0.1:$closed")
        assertTrue(wrongServer, wrongServer.startsWith("Failed: unreachable"))

        val goodNode = testAddress("node", node)
        assertTrue(goodNode, goodNode.startsWith("Works"))
        assertTrue(goodNode, goodNode.contains("genesis as expected; finalized height "))
        val wrongNode = testAddress("node", "ws://127.0.0.1:$closed")
        assertTrue(wrongNode, wrongNode.startsWith("Failed"))
        // A server that answers, but is not a node: the UmbraDB server's own topics socket, through the stand-in.
        val notNode = testAddress("node", standIn.replace("http://", "ws://"))
        assertTrue(notNode, notNode.startsWith("Failed"))
        assertFalse("no proof server's field", el("address-prover").exists)
        assertFalse("no proof server's Test", el("test-prover").exists)
    }

    /**
     * Config's addresses: the public Preprod server and node are where Config starts, the node's field named "Midnight
     * Node RPC", with no choice of servers, and the prover in this app with no proof server's field; an address typed and saved is kept over a new launch. A
     * configuration an earlier build saved (with its proof server's address, and this Mac's server chosen) loads with no
     * error and keeps its server: here it is written where the app keeps its configuration before a launch, as the iOS
     * test hands it to the app's user defaults through the launch's arguments. No wallet is open, so no server is asked
     * anything.
     */
    @Test
    fun testConfigAddresses() {
        launch(fixture = false)
        tab("Config")
        val server = el("address-server")
        assertTrue(server.waitForExistence(10.0))
        assertEquals(publicServer, server.value)
        assertEquals(publicNode, el("address-node").value)
        assertTrue("the node's field's name", labelled("Midnight Node RPC").exists)
        assertFalse(labelled("Node (WebSocket URL)").exists)
        assertTrue(labelled("UmbraDB server (base URL)").exists)
        for (gone in listOf("servers-public", "servers-local", "test-prover")) assertFalse(gone, el(gone).exists)
        assertFalse(el("servers-text").exists)
        assertFalse("no proof server's field", el("address-prover").exists)
        assertFalse(labelled("Preprod servers").exists)
        assertFalse(labelled("Proof server (base URL)").exists)
        val hint = Element("hint", listOf(androidx.compose.ui.test.hasText("The private-sync server the wallet syncs from", substring = true) to true))
        assertTrue(hint.exists)
        assertTrue(hint.label.startsWith("The private-sync server the wallet syncs from"))
        assertFalse(hint.label, hint.label.contains("Mac") || hint.label.contains("127.0.0.1"))
        record("config-addresses.txt", "defaults\tserver ${server.value}\tnode ${el("address-node").value}\thint ${hint.label}")
        shot("config-addresses")

        // A server of a developer's own, typed, then Save.
        server.clearText()
        server.tap()
        server.typeText(localServer + "\n")
        save(expect = "Saved.")
        tab("Wallet")
        val line = Element("server-line", listOf(androidx.compose.ui.test.hasText("Server $localServer on Preprod", substring = true) to true))
        assertTrue(line.waitForExistence(5.0))

        // Kept over a new launch.
        terminate()
        launch(emptyList())
        tab("Config")
        val field = el("address-server")
        assertTrue(field.waitForExistence(10.0))
        assertEquals(localServer, field.value)
        assertEquals("the node is not changed", publicNode, el("address-node").value)
        terminate()

        // A configuration saved by an earlier build: every field it saved, the proof server's among them, and this Mac's
        // server (its "This Mac" choice).
        val earlier = """{"delay":0,"follow":false,"genesis":"","materialSource":"https://srs.midnight.network/","network":"preprod",""" +
            """"node":"$publicNode","padding":"pow2","persist":true,"prover":"http://127.0.0.1:10573","scanner":"cpu","server":"$localServer",""" +
            """"startDate":""}"""
        ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("umbra-settings", Context.MODE_PRIVATE).edit()
            .putString("umbra-wallet-config", earlier).commit()
        launch(emptyList())
        assertTrue(el("create-wallet").waitForExistence(20.0))
        val oldLine = Element("server-line", listOf(androidx.compose.ui.test.hasText("Server $localServer on Preprod", substring = true) to true))
        assertTrue("the earlier build's server", oldLine.waitForExistence(5.0))
        assertFalse("no error at launch", el("problem").exists)
        tab("Config")
        assertTrue(el("address-server").waitForExistence(10.0))
        val oldServer = el("address-server").value ?: ""
        assertEquals(localServer, oldServer)
        assertEquals(publicNode, el("address-node").value)
        assertFalse(el("address-prover").exists)
        assertFalse(el("config-problem").exists)
        bring(el("follow-switch"))
        assertEquals("the earlier build's other settings read too", "0", el("follow-switch").value)
        record("config-addresses.txt", "earlier build's configuration\tserver $oldServer\tfollow off\tno error")
    }

    // The fixture wallet.

    /** Each screen shows its content, in the web wallet's order. */
    @Test
    fun testEachScreen() {
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        assertTrue(el("dust-balance").exists)
        assertEquals("50,000", el("dust-balance").label)
        assertTrue(el("token-pssUSD").exists)

        // The status at the top: the height, and its details on a tap.
        val status = el("sync-status")
        assertTrue(status.label, status.label.startsWith("Height 3,652,800"))
        openStatus()
        assertEquals("3,652,800", statusValue("status-height"))
        el("status-details").tap()

        // Details: the last full sync, its phases and requests, the sizes, the scan, the parameters.
        val full = sectionHeader("last-full")
        assertTrue(full.waitForExistence(5.0))
        assertTrue(full.label, full.label.startsWith("Last full sync, 1.37 s"))
        openSection("last-full")
        assertTrue(el("shielded · scan").waitForExistence(5.0))
        assertTrue(el("requests-full").exists)
        el("requests-full").tap()
        assertTrue(el("GET /shielded/3652800/manifest").waitForExistence(5.0))
        openSection("scan")
        reveal(el("measure-scan"))
        el("measure-scan").tap()
        assertTrue(el("75,000 entries").waitForExistence(10.0))
        openSection("parameters")
        assertTrue(sectionHeader("parameters").label.startsWith("Ledger parameters of the last sync"))

        // Config: the two addresses with Test, the network, the sync, this wallet.
        tab("Config")
        assertTrue(el("address-server").waitForExistence(5.0))
        assertEquals(publicServer, el("address-server").value)
        assertEquals(publicNode, el("address-node").value)
        assertFalse(el("address-prover").exists)
        assertTrue(el("test-server").exists)
        assertTrue(el("test-node").exists)
        reveal(el("logout"))
        assertTrue(el("logout").exists)

        // Receive: the three addresses, each with Copy.
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        assertTrue(el("address-shielded").label.startsWith("mn_shield-addr_preprod1"))
        assertTrue(el("address-unshielded").label.startsWith("mn_addr_preprod1"))
        reveal(el("address-dust"))
        assertTrue(el("address-dust").label.startsWith("mn_dust_preprod1"))
        assertTrue(el("copy-shielded").exists)
        el("Done").tap()
    }

    /**
     * Receive and Send in the tab bar: absent with no wallet open (three entries); with the fixture wallet open, five in
     * order; each sheet opened on the first tap from each screen, twice in a row, and after it closes the screen is still
     * the one shown and the one selected, Receive and Send never selected; gone again after Logout.
     */
    @Test
    fun testReceiveAndSendInTheTabBar() {
        launch(fixture = false)
        assertTrue(el("create-wallet").waitForExistence(20.0))
        assertEquals(listOf("Wallet", "Details", "Config"), tabLabels())
        assertFalse(receiveEntry.exists)
        assertFalse(sendEntry.exists)
        terminate()

        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        assertEquals(listOf("Wallet", "Receive", "Send", "Details", "Config"), tabLabels())
        // What shows that a screen is the one shown.
        val screens = listOf("Wallet" to el("dust-balance"), "Details" to sectionHeader("last-full"), "Config" to el("address-server"))
        fun stillShown(name: String, mark: Element, after: String) {
            assertTrue("$name still shown after $after", mark.waitForExistence(5.0))
            assertTrue("$name still selected after $after", tabButton(name).isSelected)
            assertFalse("Receive selected after $after", receiveEntry.isSelected)
            assertFalse("Send selected after $after", sendEntry.isSelected)
            for ((other, _) in screens) {
                if (other != name) assertFalse("$other selected after $after", tabButton(other).isSelected)
            }
        }
        for ((name, mark) in screens) {
            tab(name)
            stillShown(name, mark, after = "its tap")
            for (round in 1..2) {
                openReceive()
                assertTrue("Receive from $name, tap $round", el("address-shielded").waitForExistence(5.0))
                el("Done").tap()
                assertTrue(el("address-shielded").waitForNonExistence(5.0))
                stillShown(name, mark, after = "Receive $round")
            }
            for (round in 1..2) {
                openSend()
                assertTrue("Send from $name, tap $round", el("send-review").waitForExistence(5.0))
                el("Close").tap()
                assertTrue(el("send-review").waitForNonExistence(5.0))
                stillShown(name, mark, after = "Send $round")
            }
        }

        // Logout closes the wallet: the two entries go with it.
        logout()
        assertEquals(listOf("Wallet", "Details", "Config"), tabLabels())
    }

    /** A token's rows: its coins one line each, a coin's details on a tap. */
    @Test
    fun testTokenRows() {
        launch(fixture = true)
        val token = el("token-twUSDC")
        assertTrue(token.waitForExistence(20.0))
        assertTrue(token.label, token.label.contains("twUSDC"))
        assertTrue(token.label, token.label.contains("2 coins, 1 spent"))
        assertTrue(token.label, token.label.contains("13.25"))
        token.tap()
        val coin = el("coin-70001")
        assertTrue(coin.waitForExistence(5.0))
        assertTrue(coin.label, coin.label.contains("12.5"))
        assertTrue(coin.label, coin.label.contains("unspent"))
        assertTrue(el("coin-69990").label.contains("spent"))
        coin.tap()
        assertTrue(el("70,001").waitForExistence(5.0))
        assertTrue(el("to the root of 3,652,800").exists)
        el("coin-69990").tap()
        assertTrue(el("height 3,652,700").waitForExistence(5.0))

        // The Dust chains on a tap.
        swipeDown()
        el("dust-balance").tap()
        assertTrue(el("chain-1052").waitForExistence(5.0))
    }

    /**
     * The banner of an incoming coin whose private read is due while following (a delay of 0, the fixture's made-up
     * following, which never reads): it says the wallet is reading and offers no button; once the wait has passed with
     * the coin still unread (3 s here, `-UmbraUITestShortReadWait`), it offers Sync now again.
     */
    @Test
    fun testPendingBannerWithAReadDue() {
        launch(
            listOf(
                "-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestFixtureFollowing", "-UmbraUITestFixtureReadDue",
                "-UmbraUITestShortReadWait",
            ),
        )
        val `when` = el("pending-when")
        assertTrue(`when`.waitForExistence(20.0))
        assertEquals("Seen on the chain by this device's scan; reading its amount privately…", `when`.label)
        assertEquals("1 incoming coin", el("pending-what").label)
        assertFalse("no button while the wallet reads", el("pending-sync").exists)
        val button = el("pending-sync")
        assertTrue("Sync now once the wait has passed", button.waitForExistence(10.0))
        assertEquals("Seen on the chain by this device's scan; its amount is not read yet. Sync now reads it.", `when`.label)
        assertEquals("Sync now", button.label)
    }

    /**
     * The banner of incoming coins while following with a delay of 5 blocks before a private read (the fixture's made-up
     * following: the coin found 2 heights ago), and the status while following.
     */
    @Test
    fun testPendingBannerWhileFollowing() {
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestFixtureFollowing"))
        val `when` = el("pending-when")
        assertTrue(`when`.waitForExistence(20.0))
        assertEquals("Seen on the chain by this device's scan; an update reads its amount privately in 3 blocks, or Sync now at once.", `when`.label)
        assertEquals("1 incoming coin", el("pending-what").label)
        assertTrue("Sync now while a delay is left", el("pending-sync").exists)
        val status = el("sync-status")
        assertTrue(status.label, status.label.startsWith("Height 3,652,802"))
        assertTrue(status.label, status.label.endsWith("following new heights"))
        openStatus()
        assertEquals("Yes, connected", statusValue("status-socket"))
        assertEquals("3,652,802", statusValue("status-height"))
    }

    /**
     * The Send form's checks, the review's coins and change, and Send now disabled. Opening Send starts a sync (the
     * fixture's held 8 s here): the sheet says so, and Review waits for it.
     */
    @Test
    fun testSendForm() {
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestFixtureSyncSeconds", "8"))
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        waitForSynced()

        // The fixture's own addresses, from Receive.
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        val own = el("address-shielded").label
        val unshielded = el("address-unshielded").label
        el("Done").tap()

        openSend()
        val review = el("send-review")
        assertTrue(review.waitForExistence(5.0))
        val problem = el("send-problem")
        fun refused(text: String) {
            review.tap()
            assertTrue(problem.waitForExistence(5.0))
            assertEquals(text, problem.label)
        }

        // The sync opening Send started (8 s), and Review pressed during it: it waits, then checks the form.
        val syncing = el("send-sync")
        assertTrue("the sync opening Send started", syncing.waitForExistence(2.0))
        assertTrue(syncing.label, syncing.label.startsWith("Syncing: a transfer is built from what this sync reads"))
        review.tap()
        assertEquals("Review, after the sync…", review.label)
        assertFalse("no review before the sync ends", problem.exists)
        shot("send-review-waits-for-the-sync")
        assertTrue("the review after the sync", problem.waitForExistence(15.0))
        assertEquals("Give the address to send to.", problem.label)
        assertFalse(syncing.exists)
        assertFalse(el("send-sync-failed").exists)
        assertEquals("Review", review.label)
        record("send.txt", "opening Send\tsyncing, Review waited, then: ${problem.label}")

        refused("Give the address to send to.")
        type("send-address", "not an address")
        refused("The address is not a Midnight address.")
        type("send-address", unshielded)
        refused("The address is not a shielded address of Preprod (it starts with mn_addr_preprod).")
        type("send-address", own)
        refused("That is this wallet's own address.")
        type("send-address", otherAddress)
        refused("Give an amount of twUSDC, with at most 6 decimals.")
        type("send-amount", "1.1234567")
        refused("Give an amount of twUSDC, with at most 6 decimals.")
        type("send-amount", "0")
        refused("Give an amount of twUSDC, with at most 6 decimals.")
        type("send-amount", "100")
        refused("The wallet can send 13.25 twUSDC now.")

        // Max: every unit that can be sent now; two coins, no change.
        el("send-max").tap()
        assertEquals("13.25", field("send-amount").value)
        review.tap()
        assertTrue(el("review-amount").waitForExistence(5.0))
        assertTrue(el("review-coins").label, el("review-coins").label.contains("2 coins of 13.25"))
        assertTrue(el("review-change").label, el("review-change").label.contains("none"))
        // Send now waits for the prover's material (a clean start holds none), and says so.
        val sendNow = el("send-now")
        bring(sendNow)
        assertTrue(sendNow.exists)
        assertFalse(sendNow.isEnabled)
        val material = el("send-material")
        bring(material)
        assertTrue(material.label, material.label.startsWith("The prover needs its proving material"))

        // One coin that holds the amount, and its change.
        el("send-back").tap()
        type("send-amount", "1")
        review.tap()
        assertTrue(el("review-coins").waitForExistence(5.0))
        assertTrue(el("review-coins").label, el("review-coins").label.contains("1 coin of 12.5"))
        assertTrue(el("review-change").label, el("review-change").label.contains("11.5"))
        bring(el("send-now"))
        assertFalse(el("send-now").isEnabled)

        // A comma typed, as a phone's decimal pad gives in many regions: it shows as a dot and is the decimal separator.
        el("send-back").tap()
        type("send-amount", "1,5")
        assertEquals("1.5", field("send-amount").value)
        review.tap()
        assertTrue(el("review-coins").waitForExistence(5.0))
        assertTrue(el("review-amount").label, el("review-amount").label.contains("1.5"))
        assertTrue(el("review-change").label, el("review-change").label.contains("11"))

        // A token whose coin waits for a sync of its path: it counts, as the transfer syncs the coins it uses before its
        // draft (step Paths, Decision 8 of spec 00105).
        bring(el("send-back"))
        el("send-back").tap()
        el("send-token").tap()
        val eth = Element("twETH", listOf(androidx.compose.ui.test.hasText("twETH", substring = true) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("menu")) to false))
        assertTrue(eth.waitForExistence(5.0))
        eth.tap()
        type("send-amount", "0.02")
        refused("The wallet can send 0.01 twETH now.")
        type("send-amount", "0.01")
        review.tap()
        assertTrue(el("review-coins").waitForExistence(5.0))
        assertTrue(el("review-coins").label, el("review-coins").label.contains("1 coin of 0.01"))
    }

    /**
     * Spec 00105, E3: the review of 1,234,567.123456789012345678 twETH shows every digit, the amount on as many lines as
     * it takes; the fixture wallet's twETH coin holds one base unit more (`-UmbraUITestFixtureEth`), so the change is one
     * base unit. (The iOS test is `SendUITests.testReviewShowsEveryDecimal`; here beside the Send form's test, on the
     * same fixture wallet.)
     */
    @Test
    fun testReviewShowsEveryDecimal() {
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestFixtureEth", "1234567123456789012345679"))
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        openSend()
        val review = el("send-review")
        assertTrue(review.waitForExistence(5.0))
        el("send-token").tap()
        val eth = Element("twETH", listOf(androidx.compose.ui.test.hasText("twETH", substring = true) and androidx.compose.ui.test.hasAnyAncestor(hasTestTag("menu")) to false))
        assertTrue(eth.waitForExistence(5.0))
        eth.tap()
        type("send-address", otherAddress)
        type("send-amount", "1234567.123456789012345678")
        review.tap()
        val amount = el("review-amount")
        assertTrue("the review", amount.waitForExistence(15.0))
        assertTrue(amount.label, amount.label.contains("1,234,567.123456789012345678"))
        assertTrue(el("review-coins").label, el("review-coins").label.contains("1 coin of 1,234,567.123456789012345679"))
        assertTrue(el("review-change").label, el("review-change").label.contains("0.000000000000000001"))
        // Wrapped at its full size: more than one line of the 34-point figure.
        assertTrue("${amount.frame}", amount.frame.height > 60f)
        record("send.txt", "review of 18 decimals\t${amount.label}; ${el("review-change").label}; amount ${amount.frame}")
        shot("review-every-decimal")
    }

    /**
     * The shielded address on Preprod of the BIP-39 test phrase of 16 zero bytes of entropy ("abandon … about"): a wallet
     * other than the fixture's, to send to. Public, computed by `umbra-sync` from that phrase.
     */
    private val otherAddress =
        "mn_shield-addr_preprod1ywxc2p9986usecc9xert79afzq4m9x35u62sx0a4e2tc5w6mta5ulwhc432vhrlpnvygfep3pxcdt8tgzfstesrm6tf7hjc5jgpl20g4qnup6"
}

// The stand-in's helpers, as the iOS tests define them in UmbraWalletAppUITests.swift, OpenChecksUITests.swift and
// LogoutUITests.swift, for every test through the stand-in. Extensions, not members of the base class: a test class's
// own private helpers of the same names (LogoutUITests's) stay its own.

/** The stand-in server's address (`STAND_IN`), or "" when the tests run without it. */
val WalletUITest.standIn: String get() = System.getenv("STAND_IN") ?: ""

/** A file's route, as of a height or the latest (the server's height): what an update with nothing found sends. */
const val fileRoutes = "^/(shielded|dust)/([0-9]+/)?file/"

/** A manifest's route, of a height or the latest. */
const val manifestRoutes = "^/(shielded|dust)/([0-9]+/)?manifest"

/**
 * Lets `seconds` of real time pass with the app running: the iOS tests' `Thread.sleep`, which stops the test while the
 * app runs on in its own process. Here the app's main thread runs only while the test lets it: it is let run throughout.
 */
fun WalletUITest.idle(seconds: Double) {
    val end = System.nanoTime() + (seconds * 1e9).toLong()
    while (System.nanoTime() < end) {
        compose.waitForIdle()
        pause(0.1)
    }
}

/** Points Config at the stand-in and saves, with no wallet open; skips the test when no stand-in runs. */
fun WalletUITest.useStandIn() {
    assumeTrue("STAND_IN is not set: run scripts/app-stand-in-tests.sh", standIn.isNotEmpty())
    tab("Config")
    val field = el("address-server")
    assertTrue(field.waitForExistence(10.0))
    field.clearText()
    // The iOS field's value is then its placeholder ("http://…"); here an empty field's text is empty.
    assertEquals("the field still holds text", "", field.value ?: "")
    field.typeText(standIn + "\n")
    reveal(el("save-config"))
    el("save-config").tap()
    assertTrue(el("config-notice").waitForExistence(5.0))
    tab("Wallet")
    // The first screen's foot names the server saved.
    val line = Element("server-line", listOf(androidx.compose.ui.test.hasText("Server $standIn on Preprod", substring = true) to true))
    assertTrue(line.waitForExistence(5.0))
}

/**
 * Points Config at the stand-in, then sets keeping synced data, following and the start date, and saves; with no
 * wallet open.
 */
fun WalletUITest.configureStandIn(persist: Boolean, follow: Boolean, startDate: Boolean = false) {
    useStandIn()
    tab("Config")
    setSwitch("persist-switch", persist)
    setSwitch("follow-switch", follow)
    setSwitch("start-date-switch", startDate)
    save(expect = "Saved.")
    tab("Wallet")
}

/** Restore with `secret` typed (a public phrase only), then waits for the first sync. */
fun WalletUITest.restore(secret: String) {
    el("restore-wallet").tap()
    val field = wordsField()
    assertTrue(field.waitForExistence(5.0))
    field.tap()
    field.typeText(secret)
    el("open-wallet").tap()
    waitForSynced()
}

/** The token row of the public phrase's one coin, spent. */
fun WalletUITest.publicPhraseToken(): WalletUITest.Element = el("token-12a7a6df…")

/** The height the status at the top names, from its label "Height 3,654,830, …". */
fun WalletUITest.statusHeight(): Int =
    el("sync-status").label.drop("Height ".length).takeWhile { it.isDigit() || it == ',' }.filter { it.isDigit() }.toIntOrNull() ?: 0

/** The folder where the app stores what wallets synced: `<wallet identifier>/<server>/…` under it. */
fun WalletUITest.walletsFolder(): File = File(ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir, "UmbraWallet/wallet")

/** Every file under `folder`, as paths relative to it. */
fun WalletUITest.files(under: File): List<String> =
    under.walkTopDown().filter { it.isFile }.map { it.relativeTo(under).path }.sorted().toList()

/** The stores of each wallet: `<wallet identifier>/<server>` for every folder a server's data is in. */
fun WalletUITest.walletStores(): List<String> = files(under = walletsFolder()).map { it.split("/").take(2).joinToString("/") }.toSet().sorted()
