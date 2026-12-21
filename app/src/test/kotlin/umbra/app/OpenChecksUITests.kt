// The checks phases 5 and 6 of plan 00067 left open (task 7.0.1), as screen tests on the JVM: Save Changes and Sync
// with a wallet open, each padding policy, keeping synced data off, the start date, Restore Default Settings, the Copy
// buttons, Read where coins were spent, a wallet opened from a Zswap seed, a new wallet's Copy, the incremental update on
// a return after a minute (plan 00072: with nothing found, no manifest, mask or call), the background entered in the
// middle of a sync, and a sync that fails while following; and the helpers the other files use (Config's switches, its
// padding picker, Save, the sync sections' headers, the app sent to the background and brought back).
//
// The live wallets sync through the stand-in server (`scripts/stand-in-server.mjs --control`, started by
// `scripts/app-stand-in-tests.sh` in front of this Mac's Preprod server; its address reaches the tests as `STAND_IN`),
// whose control routes mark its log, hold a request or close every request of a module while a test runs; a test that
// needs it is skipped when `STAND_IN` is not set. No test wallet's words are typed or pasted here: the wallets are the
// BIP-39 test phrase of zero entropy, a made-up Zswap seed, a wallet created by the test and thrown away (its words are
// neither printed nor written), and the fixture wallet. What a test reads on the screens is written to the folder
// `CHECKS` names and printed (`CHECK …`).
//
// The iOS app's background and return are its activity's stop and start here. On a device the process's lifecycle
// follows its activities and tells the app's model (`AppLifecycle`: an update after a minute away, the socket closed and
// opened again); Robolectric runs no `androidx.startup` initializer, so `ProcessLifecycleOwner` is never tied to the
// application and stays `INITIALIZED`: the tests move it as a device does (`launchApp`, `pressHome`, `activate`). An iOS
// launch is a new process, and the end of a test or a new launch the old process's end: here the earlier launch's models
// stop their work then (`endProcess`), and the next models are tied to a new process lifecycle (`newProcessLifecycle`;
// `AppLifecycle` ties a process's models once, so the tests let it tie each launch's).
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/OpenChecksUITests.swift.

package umbra.app

import androidx.compose.ui.test.hasText
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The padding policies and the line Config shows under each. */
val paddings: List<Pair<String, String>> = listOf(
    "full" to "Always 32 requests. The server learns nothing from sizes",
    "pad8" to "8 when 8 or fewer rows are read, 32 otherwise",
    "pad4" to "4, 16 or 32",
    "pow2" to "The next power of two, at least 1. The server cannot tell 0 rows from 1",
    "none" to "No padding, and no call with nothing to read. The server learns the exact counts",
)

/** Appends a line to `CHECKS/<file>`, when `CHECKS` is set. */
fun record(file: String, line: String) {
    val folder = System.getenv("CHECKS") ?: return
    File(folder).mkdirs()
    File(folder, file).appendText(line + "\n")
}

/** Scrolls until `element` is on the screen and can be tapped. */
fun WalletUITest.bring(element: WalletUITest.Element) = reveal(element)

/** Checks `condition` until it holds or `timeout` seconds pass; returns whether it held. */
fun WalletUITest.poll(timeout: Double, condition: () -> Boolean): Boolean = waitFor(timeout, condition)

/** Sets a switch of Config: a tap on its row, brought into view first. */
fun WalletUITest.setSwitch(id: String, on: Boolean) {
    val s = el(id)
    bring(s)
    centre(s)
    assertTrue(id, s.waitForExistence(5.0))
    if ((s.value == "1") != on) s.tap()
    assertTrue(id, waitFor(5.0) { s.value == if (on) "1" else "0" })
}

/** Chooses a padding policy in Config's picker. */
fun WalletUITest.choosePadding(name: String) {
    val picker = el("padding-picker")
    bring(picker)
    centre(picker)
    picker.tap()
    val item = Element(name, listOf(androidx.compose.ui.test.hasText(name) and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("menu")) to false))
    assertTrue("the menu's $name", item.waitForExistence(5.0))
    item.tap()
    val text = paddings.first { it.first == name }.second
    assertTrue("Config shows $text", el(text).waitForExistence(5.0))
}

/** Save Changes (and Sync, with a wallet open) on Config, and waits for its notice. */
fun WalletUITest.save(expect: String) {
    val button = el("save-config")
    bring(button)
    if (expect == "Saved and synced.") centre(button)
    val shown = el("config-notice")
    button.tap()
    if (expect == "Saved and synced.") {
        // The notice of an earlier Save goes while this one runs: wait for it to go, then for the new one.
        shown.waitForNonExistence(20.0)
    }
    assertTrue("the notice $expect", shown.waitForExistence(WalletUITest.syncTimeout))
    assertEquals(expect, shown.label)
}

/**
 * The header of the last full or the last incremental sync on Details, scrolled into view: its label is "Last full
 * sync, 1.37 s" and the time, with "failed: …" after a failure, or the name alone before the first of its kind.
 */
fun WalletUITest.syncHeader(full: Boolean): WalletUITest.Element {
    val header = sectionHeader(if (full) "last-full" else "last-incremental")
    reveal(header)
    return header
}

/** The earlier syncs' rows on Details (the last 4), joined: their kinds and times; and the button to all of them. */
fun WalletUITest.earlierSyncs(): String {
    openSection("earlier")
    val all = el("earlier-all")
    if (all.exists) bring(all)
    val rows = texts("an earlier sync's row") { text ->
        text.endsWith(" UTC") && (text.contains(" sync, ") || text.startsWith("read of where"))
    }
    return (rows + if (all.exists) listOf(all.label) else emptyList()).joinToString(" | ")
}

/**
 * A Zswap seed made up for these tests (SHA-256 of a sentence): a shielded-only wallet with no coin on Preprod (read by
 * `umbra-sync` on 2026-12-01). Not a secret.
 */
const val madeUpSeed = "ddfb8383a3248813cddf26df4158a808fbfd95f94cd5dfdfc6040a3f3c538fb4"

/** Its shielded address on Preprod, as `umbra-sync` derives it. */
const val madeUpSeedAddress =
    "mn_shield-addr_preprod1gn00fvedf5lzhcds2pj7watkdtlk9xuc8kl9fjzujvartvw40w6rpp08u6m89xxnt0ssgrhrmxvaw6hzqnzaky2tl674k3cjwf4xl4gmklv83"

/** The stand-in server's address (`STAND_IN`); empty when it is not set. */
val standInServer: String get() = System.getenv("STAND_IN") ?: ""

/** A call to the stand-in's control routes; returns the answer's text. */
fun control(route: String, method: String = "POST", body: String = ""): String {
    if (standInServer.isEmpty()) return ""
    return try {
        val connection = URL("$standInServer/__stand-in/$route").openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        if (method == "POST") {
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val stream = if (connection.responseCode < 400) connection.inputStream else connection.errorStream
        stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
    } catch (e: Exception) {
        "no answer: $e"
    }
}

/** The first number of a control call's answer (`{"count":12}`); -1 when it has none. */
private fun firstNumber(text: String): Int = Regex("[0-9]+").find(text)?.value?.toIntOrNull() ?: -1

/** How many requests the stand-in received so far whose path starts with `prefix`. */
fun received(prefix: String): Int = firstNumber(control("count?prefix=${URLEncoder.encode(prefix, "UTF-8")}", method = "GET"))

/** How many requests the stand-in received so far whose path matches the regular expression `match`. */
fun receivedMatching(match: String): Int = firstNumber(control("count?match=${URLEncoder.encode(match, "UTF-8")}", method = "GET"))

/**
 * The text under the last full or the last incremental sync on Details, its section opened (the other one folded, whose
 * text is the same but for its figures): its requests, bytes, PIR calls and padding.
 */
fun WalletUITest.syncFooter(full: Boolean): String {
    closeSection(if (full) "last-incremental" else "last-full")
    openSection(if (full) "last-full" else "last-incremental")
    val footer = Element("the sync's footer", listOf(hasText("The files and masks are the same for every wallet", substring = true) to true))
    bring(footer)
    assertTrue("the sync's footer", footer.exists)
    return footer.label
}

/** A line the stand-in script prints for the record (`CHECK …`), and the same in `CHECKS/<file>`. */
fun checkLine(file: String, line: String) {
    record(file, line)
    println("CHECK ${file.removeSuffix(".txt")}: ${line.replace("\t", " | ")}")
}

// The process's lifecycle.

/** The process's lifecycle (`ProcessLifecycleOwner`'s), moved to `state` as a device moves it with the app's activities. */
fun processLifecycle(state: Lifecycle.State) {
    (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState = state
}

/**
 * A new process's lifecycle: `ProcessLifecycleOwner` (one a JVM here) given a new registry, so that the models of earlier
 * launches, which belong to no running process, hear nothing of this one's.
 */
fun newProcessLifecycle() {
    val owner = ProcessLifecycleOwner.get()
    ProcessLifecycleOwner::class.java.getDeclaredField("registry").apply { isAccessible = true }.set(owner, LifecycleRegistry(owner))
}

/**
 * The end of the process of the last launch, if its models were made: the following's socket closed and every model's
 * work stopped (no request is sent and nothing is shown after it, as after a killed process); the process's lifecycle
 * down to `CREATED`, where the next process's starts.
 */
fun WalletUITest.endProcess() {
    val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
    val models = UmbraWalletApp::class.java.getDeclaredField("models\$delegate").apply { isAccessible = true }.get(app) as Lazy<*>
    if (models.isInitialized()) {
        val wallet = app.model.model
        runCatching { runBlocking { withTimeout(10_000) { wallet.handle(WalletRequest.unfollow) } } }
        for (owner in listOf<Any>(app.model, app.prover, app.transfer, wallet)) {
            (owner.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(owner) as CoroutineScope).cancel()
        }
    }
    processLifecycle(Lifecycle.State.CREATED)
}

/**
 * Launches the app as a new process: the earlier launch's ended, a new process lifecycle, the models tied to it as they
 * are made (`AppLifecycle` starts once a process), and the process's lifecycle up with its first activity.
 */
fun WalletUITest.launchApp(arguments: List<String>) {
    endProcess()
    newProcessLifecycle()
    AppLifecycle::class.java.getDeclaredField("started").apply { isAccessible = true }.setBoolean(null, false)
    launch(arguments)
    processLifecycle(Lifecycle.State.RESUMED)
    compose.waitForIdle()
}

fun WalletUITest.launchApp(fixture: Boolean) {
    launchApp(listOf("-UmbraUITestReset") + if (fixture) listOf("-UmbraUITestFixture") else emptyList())
}

/**
 * The Home button (`XCUIDevice.shared.press(.home)`): the activity stopped, then the process's `ON_STOP`, which a device
 * sends 0.7 s after the last activity stopped.
 */
fun WalletUITest.pressHome() {
    activity.moveToState(Lifecycle.State.CREATED)
    pause(0.7)
    processLifecycle(Lifecycle.State.CREATED)
}

/** The app brought back to the foreground (`XCUIApplication.activate`): the activity resumed, the process's lifecycle with it. */
fun WalletUITest.activate() {
    activity.moveToState(Lifecycle.State.RESUMED)
    processLifecycle(Lifecycle.State.RESUMED)
    compose.waitForIdle()
}

class OpenChecksUITests : WalletUITest() {
    /** The process of the test's last launch ends with the test. */
    @After
    fun endTheProcess() {
        endProcess()
    }

    /** Restore Default Settings: what was saved goes back to the defaults, and they are kept for the next launch. */
    @Test
    fun testDefaults() {
        launch(fixture = false)
        tab("Config")
        val server = el("address-server")
        assertTrue(server.waitForExistence(10.0))
        server.clearText()
        server.tap()
        server.typeText("http://127.0.0.1:1\n")
        // The delay before a private read: 2 blocks.
        val stepper = el("delay-stepper-Increment")
        bring(stepper)
        stepper.tap()
        stepper.tap()
        assertTrue(labelled("Read what is found after 2 blocks").waitForExistence(5.0))
        choosePadding("full")
        setSwitch("persist-switch", false)
        setSwitch("follow-switch", false)
        setSwitch("start-date-switch", true)
        save(expect = "Saved.")

        // Kept: a new launch shows what was saved.
        terminate()
        launch(emptyList())
        tab("Config")
        assertTrue(el("address-server").waitForExistence(10.0))
        assertEquals("http://127.0.0.1:1", el("address-server").value)
        bring(el("persist-switch"))
        assertEquals("0", el("persist-switch").value)
        assertTrue(el(paddings[0].second).exists)

        // Restore Default Settings.
        val defaults = el("defaults")
        bring(defaults)
        assertEquals("Restore Default Settings", defaults.label)
        defaults.tap()
        val notice = el("config-notice")
        assertTrue(notice.waitForExistence(5.0))
        assertEquals("Default settings restored; an open wallet takes them at Save Changes and Sync.", notice.label)
        fun checkDefaults() {
            bring(el("address-server"))
            assertEquals(publicServer, el("address-server").value)
            assertEquals(publicNode, el("address-node").value)
            bring(el("start-date-switch"))
            assertEquals("0", el("start-date-switch").value)
            bring(el("persist-switch"))
            assertEquals("1", el("persist-switch").value)
            assertEquals("1", el("follow-switch").value)
            assertTrue(labelled("Read what is found at once (0)").exists)
            assertTrue("pow2", el(paddings[3].second).exists)
        }
        checkDefaults()
        // And kept.
        terminate()
        launch(emptyList())
        tab("Config")
        assertTrue(el("address-server").waitForExistence(10.0))
        checkDefaults()
    }

    /**
     * Receive's three Copy buttons: what each puts on the clipboard is the address shown (pasted back on the Restore
     * screen, whose Paste button takes it off the clipboard).
     */
    @Test
    fun testCopyButtons() {
        for (which in listOf("shielded", "unshielded", "dust")) {
            launch(fixture = true)
            assertTrue(el("token-twUSDC").waitForExistence(20.0))
            openReceive()
            val address = el("address-$which")
            bring(address)
            assertTrue(address.waitForExistence(5.0))
            val shown = address.label
            val copy = el("copy-$which")
            bring(copy)
            copy.tap()
            assertTrue(el("Copied").waitForExistence(5.0))
            el("Done").tap()
            logout()
            assertTrue(el("restore-wallet").waitForExistence(10.0))
            el("restore-wallet").tap()
            val paste = if (el("paste-words").exists) el("paste-words") else el("Paste")
            assertTrue(paste.waitForExistence(5.0))
            paste.tap()
            el("words-eye").tap()
            val field = wordsField()
            assertTrue(field.toString(), waitFor(5.0) { field.value == shown })
            record("copy.txt", "$which\tpasted back equal to the address shown")
            el("back").tap()
            terminate()
        }
    }

    // Config: Save Changes and Sync, padding, keeping synced data, the start date.

    /**
     * With a wallet open and keeping synced data off: each padding policy chosen in Config, Save Changes and Sync, and the
     * sync's requests in Details (written to `CHECKS/padding.txt`; the stand-in's log, marked before each, has their bytes
     * for the comparison with `umbra-sync --padding`). Each is a first sync, as nothing is kept; and a new launch opens the
     * wallet from the Keystore and syncs from nothing again.
     */
    @Test
    fun testSaveAndSyncEachPadding() {
        launchApp(fixture = false)
        configureStandIn(persist = false, follow = false)
        control("mark", body = "padding pow2 (the restore)")
        restore(publicPhrase)
        for ((name, _) in paddings) {
            control("mark", body = "padding $name")
            tab("Config")
            choosePadding(name)
            save(expect = "Saved and synced.")
            tab("Details")
            // Every sync is a full one, as nothing is kept and nothing follows.
            val title = syncHeader(full = true).label
            assertTrue(title, title.startsWith("Last full sync, "))
            assertEquals("no incremental sync", "Last incremental sync", syncHeader(full = false).label)
            val footer = syncFooter(full = true)
            assertTrue(footer, footer.contains("($name)"))
            checkLine("padding.txt", "$name\t$title\t$footer")
        }
        // Nothing kept: the next launch opens the wallet from the Keystore, with no words, and reads everything again.
        control("mark", body = "launch again, nothing kept")
        terminate()
        launchApp(emptyList())
        waitForSynced()
        tab("Details")
        val title = syncHeader(full = true).label
        assertTrue(title, title.startsWith("Last full sync, "))
        checkLine("padding.txt", "launch again\t$title\t${syncFooter(full = true)}")
    }

    /**
     * A start date: the first sync reads the date map of each module and starts its files there; with the date off again,
     * Save Changes and Sync reads every file from its start.
     */
    @Test
    fun testStartDate() {
        launchApp(fixture = false)
        configureStandIn(persist = false, follow = false, startDate = true)
        control("mark", body = "start date on")
        restore(publicPhrase)
        tab("Details")
        openSection("last-full")
        for (phase in listOf("shielded · date map", "dust · date map")) {
            val row = el(phase)
            bring(row)
            assertTrue("the phase $phase", row.exists)
            row.tap()
            val note = Element("the date map's note", listOf(hasText(" days; start at ", substring = true) to true))
            assertTrue(note.waitForExistence(5.0))
            checkLine("start-date.txt", "$phase\t${note.label}")
            row.tap()
        }
        checkLine("start-date.txt", "with the date\t${syncFooter(full = true)}")
        // The date off: every file from its start.
        control("mark", body = "start date off")
        tab("Config")
        setSwitch("start-date-switch", false)
        save(expect = "Saved and synced.")
        tab("Details")
        revealSection("last-full")
        assertFalse(el("shielded · date map").exists)
        checkLine("start-date.txt", "without the date\t${syncFooter(full = true)}")
    }

    // The Wallet screen.

    /**
     * Read where coins were spent: the public phrase's coin is spent at a height the sync does not read; the button reads
     * it (the height `umbra-sync --history` reads) and goes.
     */
    @Test
    fun testReadWhereCoinsWereSpent() {
        launchApp(fixture = false)
        configureStandIn(persist = true, follow = false)
        restore(publicPhrase)
        val token = publicPhraseToken()
        assertTrue(token.waitForExistence(10.0))
        token.tap()
        val coin = el("coin-69310")
        assertTrue(coin.waitForExistence(5.0))
        coin.tap()
        assertTrue(el("height not read yet").waitForExistence(5.0))
        val read = el("Read where coins were spent")
        bring(read)
        assertTrue(read.exists)
        control("mark", body = "read where coins were spent")
        read.tap()
        val height = el("height 3,424,230")
        bring(height)
        assertTrue("the spend's height", height.waitForExistence(60.0))
        assertFalse(el("Read where coins were spent").exists)
        // In Details, among the earlier syncs, by its own name: neither a full sync nor an incremental one.
        tab("Details")
        assertEquals("Last incremental sync", syncHeader(full = false).label)
        val earlier = earlierSyncs()
        assertTrue(earlier, earlier.startsWith("read of where coins were spent, "))
        checkLine("read-spends.txt", earlier)
    }

    /**
     * A wallet opened from a Zswap seed: it syncs its shielded half, says it has no Dust key, has the shielded address
     * alone (the one `umbra-sync` derives), and follows new heights with no sync of its own (only the first, the open's).
     */
    @Test
    fun testZswapSeedWallet() {
        launchApp(fixture = false)
        useStandIn()
        restore(madeUpSeed)
        assertEquals("No shielded coin found.", el("no-coins").label)
        val noDust = el("no-dust")
        assertTrue(noDust.exists)
        assertTrue(noDust.label, noDust.label.startsWith("This wallet has no Dust key"))
        shot("seed-wallet")
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        assertEquals(madeUpSeedAddress, el("address-shielded").label)
        assertFalse(el("address-unshielded").exists)
        assertFalse(el("address-dust").exists)
        el("Done").tap()
        // Following: the shielded topic only; a few heights, and no sync but the open's.
        tab("Details")
        val state = sectionHeader("socket")
        revealSection("socket")
        val connected = waitFor(60.0) { state.label.contains("Connected") }
        assertTrue(state.label, connected)
        val start = statusHeight()
        assertTrue("two heights followed", poll(90.0) { statusHeight() >= start + 2 })
        val full = syncHeader(full = true).label
        val header = syncHeader(full = false).label
        assertFalse(full, full.contains("failed: "))
        assertEquals("no sync of the follower's own", "Last incremental sync", header)
        checkLine("seed.txt", "$full\t$header\t${syncFooter(full = true)}")
    }

    /**
     * A new wallet's Copy: the 24 words pasted back on the Restore screen open the same wallet (its shielded address
     * equal). The wallet is made by the test and thrown away; its words are in no message, line or file of the test.
     */
    @Test
    fun testNewWordsCopy() {
        launchApp(fixture = false)
        useStandIn()
        el("create-wallet").tap()
        val words = el("new-words")
        assertTrue(words.waitForExistence(30.0))
        val shown = words.label
        el("copy-words").tap()
        assertTrue(el("Copied").waitForExistence(5.0))
        waitForSynced()
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        val address = el("address-shielded").label
        el("Done").tap()
        el("hide-words").tap()
        logout()
        assertTrue(el("restore-wallet").waitForExistence(10.0))
        el("restore-wallet").tap()
        val paste = if (el("paste-words").exists) el("paste-words") else el("Paste")
        assertTrue(paste.waitForExistence(5.0))
        paste.tap()
        el("words-eye").tap()
        val field = wordsField()
        assertTrue("the words pasted back are the ones shown", waitFor(5.0) { field.value == shown })
        el("open-wallet").tap()
        waitForSynced()
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        assertEquals(address, el("address-shielded").label)
        el("Done").tap()
        checkLine("copy.txt", "new words\tpasted back, the same wallet opened")
    }

    // The background and the return.

    /**
     * Not following: back within a minute, nothing read; back after more than a minute, an incremental update: the
     * server's height, every file's missing bytes as of it and the scan, and as the public phrase's scan finds nothing, no
     * manifest, mask or call (every request a file's, or the unshielded part's, read from the first sync, which no topic
     * keeps current here), and no sync: Details' last update is of the return.
     */
    @Test
    fun testUpdateOnReturnAfterAMinute() {
        launchApp(fixture = false)
        configureStandIn(persist = true, follow = false)
        restore(publicPhrase)
        val files = { receivedMatching(fileRoutes) }
        val unshieldedReads = { received("/unshielded/") }
        val all = received("/")
        val filesBefore = files()
        val unshieldedBefore = unshieldedReads()
        control("mark", body = "home, back after 15 s")
        pressHome()
        pause(15.0)
        activate()
        pause(8.0)
        assertEquals("nothing read within a minute", all, received("/"))
        control("mark", body = "home, back after 70 s")
        pressHome()
        pause(70.0)
        activate()
        assertTrue("the files' tails on the return", poll(60.0) { files() > filesBefore })
        pause(5.0)
        assertEquals(
            "nothing found: every request on the return a file's or the unshielded part's, no manifest, mask or call",
            received("/") - all,
            files() - filesBefore + unshieldedReads() - unshieldedBefore,
        )
        tab("Details")
        val header = syncHeader(full = false)
        assertEquals("no sync on the return", "Last incremental sync", header.label)
        val check = sectionHeader("last-update")
        revealSection("last-update")
        assertTrue(check.label, check.label.contains("update, "))
        checkLine(
            "return.txt",
            "after 70 s\t${files() - filesBefore} file requests, ${unshieldedReads() - unshieldedBefore} unshielded, ${received("/") - all} in all\t" +
                check.label,
        )
    }

    /**
     * The background entered while Incremental Sync waits for an answer the stand-in holds (the Dust manifest, 20 s), with
     * and without following: the app returns after the hold ended, and the wallet ends synced, unchanged, and following
     * again when it followed.
     */
    @Test
    fun testBackgroundDuringSync() {
        launchApp(fixture = false)
        useStandIn()
        restore(publicPhrase)
        val token = publicPhraseToken()
        assertTrue(token.waitForExistence(10.0))
        assertTrue(token.label, token.label.contains("0 coins, 1 spent"))
        val status = el("sync-status")
        val following = { status.label.endsWith("following new heights") }
        val followed = waitFor(60.0, following)
        assertTrue(status.label, followed)

        // Following: Incremental Sync, held in its Dust half (the follower starts no sync of its own).
        control("mark", body = "hold while following")
        control("hold", body = """{"match":"^/dust/[0-9]+/manifest","ms":20000,"times":1}""")
        val held = { control("held", method = "GET").contains("\"waiting\":1") }
        openStatus()
        el("sync-incremental").tap()
        assertTrue("a request held", poll(60.0, held))
        control("mark", body = "home during the held sync")
        pressHome()
        pause(25.0)
        control("mark", body = "back")
        activate()
        val followingAgain = waitFor(120.0, following)
        assertTrue(status.label, followingAgain)
        assertTrue(publicPhraseToken().label.contains("0 coins, 1 spent"))
        tab("Details")
        val state = sectionHeader("socket")
        revealSection("socket")
        val connected = waitFor(60.0) { state.label.contains("Connected") }
        assertTrue(state.label, connected)
        // The earlier syncs' section shows once a report is neither the last full sync, the last incremental one nor the
        // last update. On the simulator the steps since the return take about 30 s, in which the follower updates the
        // wallet at new heights more than once; on the JVM they take a second, before the second update: its time is
        // given here, as the socket's above.
        waitFor(90.0) { sectionHeader("earlier").exists }
        checkLine("background.txt", "following\t${syncHeader(full = false).label}\t${earlierSyncs()}")

        // Not following: Incremental Sync, held the same way.
        tab("Config")
        setSwitch("follow-switch", false)
        save(expect = "Saved and synced.")
        tab("Wallet")
        control("mark", body = "hold, not following")
        control("hold", body = """{"match":"^/dust/[0-9]+/manifest","ms":20000,"times":1}""")
        openStatus()
        el("sync-incremental").tap()
        assertTrue("a request held", poll(60.0, held))
        control("mark", body = "home during the held sync, not following")
        pressHome()
        pause(25.0)
        control("mark", body = "back, not following")
        activate()
        waitForSynced()
        assertTrue(publicPhraseToken().label.contains("0 coins, 1 spent"))
        tab("Details")
        checkLine("background.txt", "not following\t${syncHeader(full = false).label}\t${earlierSyncs()}")
    }

    /**
     * While following, the Dust routes close every connection: Incremental Sync fails, the wallet keeps what it showed and
     * keeps following (the follower starts no sync of its own); once they answer again, the next Incremental Sync passes
     * and the files go on with the heights.
     */
    @Test
    fun testSyncFailsWhileFollowing() {
        launchApp(fixture = false)
        useStandIn()
        restore(publicPhrase)
        val status = el("sync-status")
        val following = waitFor(60.0) { status.label.endsWith("following new heights") }
        assertTrue(status.label, following)
        tab("Details")
        control("mark", body = "Dust routes failing")
        control("fail", body = """{"prefix":"/dust/"}""")
        openStatus()
        el("sync-incremental").tap()
        // The failure shows in the header of the last incremental sync.
        val header = syncHeader(full = false)
        val failed = waitFor(90.0) { header.label.contains("failed: ") }
        assertTrue(header.label, failed)
        val reason = header.label
        val heightAtFailure = statusHeight()
        // The wallet keeps what it showed, and keeps following.
        val state = sectionHeader("socket")
        revealSection("socket")
        assertTrue(state.label, state.label.contains("Connected"))
        tab("Wallet")
        assertTrue(publicPhraseToken().label.contains("0 coins, 1 spent"))
        tab("Details")
        control("mark", body = "Dust routes answer again")
        control("clear")
        openStatus()
        el("sync-incremental").tap()
        revealSection("last-incremental")
        val passed = waitFor(90.0) { !header.label.contains("failed: ") }
        assertTrue(header.label, passed)
        assertTrue("the files moved on", poll(60.0) { statusHeight() > heightAtFailure })
        checkLine("fail-following.txt", "$reason\t${header.label}\t${earlierSyncs()}")
    }
}
