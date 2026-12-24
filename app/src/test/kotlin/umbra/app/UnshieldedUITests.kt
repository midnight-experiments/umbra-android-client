// The unshielded tokens on the screens (spec 00099, part 2), as screen tests on the JVM.
//
// On the fixture wallet (made-up outputs, no request sent): the Wallet screen's switch, on from the first sync, with a
// row a token type, its outputs (unspent, sent and not seen yet, spent) and an output's figures, and turned off with what
// the server would learn; what Details and Receive say in each state; the switch kept as set over Restore Default
// Settings and a move to another server, and on again for the next wallet after Logout; a server that does not serve
// the unshielded module, a read that failed, and a server that serves the unshielded module alone.
//
// Through the stand-in server (`scripts/stand-in-server.mjs --topics --control`, started by
// `scripts/app-stand-in-tests.sh`; the test is skipped unless `STAND_IN` names it), with the wallet of the public BIP-39
// test phrase: from the first sync the wallet asks `/unshielded/outputs` and `/unshielded/changes` with its address as
// Bech32m text and subscribes to `unshielded.changes` on the socket it holds; a return from the background sends the
// subscription again and reads the changes; a made-up frame of that topic that cannot be read makes it read the changes
// again; a failed read shows its reason and leaves the shielded tokens and the Dust as they were; a server without the
// module shows as not served; and with the switch turned off, nothing under `/unshielded/` is asked and no subscription
// names the topic, at a sync or at a return from the background. The names on the wire are written out here, not built
// from the app's own.
//
// The iOS tests hand the fixture its configuration, saved with the switch on, in the launch's arguments (the arguments'
// domain of the user defaults, read over what `-UmbraUITestReset` deleted); here it is written to the app's shared
// preferences before a launch that resets nothing, as `testConfigAddresses` hands over an earlier build's: a reset would
// delete it, the fixture keeps nothing in the Keystore and reads nothing of the app's folder, and each test starts from
// an empty one. The background and the return are the activity's stop and start with the process's lifecycle moved, as
// in OpenChecksUITests.kt (`launchApp`, `pressHome`, `activate`). XCUITest's own pace leaves the switch's work the time
// to end before the next step; where a step needs it ended, the test here waits for the sync to end.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/UnshieldedUITests.swift.

package umbra.app

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fixture wallet with the switch on from the start, as a configuration saved with it on, and the fixture's case of
 * the unshielded outputs (`notServed`, `problem`, `alone`; empty: a read that passed).
 */
fun WalletUITest.launchFixtureReadingUnshielded(state: String = "") {
    terminate()
    ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("umbra-settings", Context.MODE_PRIVATE).edit()
        .putString("umbra-wallet-config", """{"unshielded":true}""").commit()
    launch(listOf("-UmbraUITestFixture") + if (state.isEmpty()) emptyList() else listOf("-UmbraUITestFixtureUnshielded", state))
}

/** The first element whose identifier starts with `prefix` and whose label contains `text`. */
fun WalletUITest.element(identifierPrefix: String, labelContains: String): WalletUITest.Element =
    Element(
        "$identifierPrefix… with \"$labelContains\"",
        listOf(
            SemanticsMatcher("an identifier that starts with $identifierPrefix and a label that contains $labelContains") { node ->
                (node.config.getOrNull(SemanticsProperties.TestTag) ?: "").startsWith(identifierPrefix) && label(node).contains(labelContains)
            } to false,
        ),
    )

/** The text Receive shows over the unshielded address. */
fun WalletUITest.receiveUnshieldedText(): String {
    openReceive()
    assertTrue(el("address-unshielded").waitForExistence(5.0))
    val text = Element(
        "Receive's unshielded text",
        listOf(
            SemanticsMatcher("a text that begins \"Night and other unshielded tokens.\"") { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith("Night and other unshielded tokens.") }
            } to true,
        ),
    )
    val label = if (text.exists) text.label else ""
    el("Done").tap()
    return label
}

/** The header of Details' "Unshielded outputs", with what it says under its name. */
fun WalletUITest.unshieldedHeader(): String {
    tab("Details")
    val header = sectionHeader("unshielded")
    reveal(header)
    assertTrue("Details' Unshielded outputs", header.waitForExistence(5.0))
    return header.label
}

class UnshieldedUITests : WalletUITest() {
    /** The process of the test's last launch ends with the test. */
    @After
    fun endTheProcess() {
        endProcess()
    }

    /**
     * The switch is on from the first sync: the section shows one row a token type and its outputs, and Details and
     * Receive follow; turned off, the section says what turning it on tells the server and nothing of them shows; turned
     * on again, the rows return.
     */
    @Test
    fun testUnshieldedSwitchAndRows() {
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        val toggle = el("unshielded-switch")
        bring(toggle)
        assertEquals("on from the first sync", "1", toggle.value)
        assertFalse(el("unshielded-off").exists)
        val night = el("unshielded-token-NIGHT")
        assertTrue("the NIGHT row of the first sync", night.waitForExistence(30.0))
        bring(night)
        assertTrue(night.label, night.label.contains("2 outputs, 1 spent, 1 sent and not seen yet"))
        assertTrue(night.label, night.label.contains("5,000"))
        val other = Element(
            "another unshielded token's row",
            listOf(
                SemanticsMatcher("an identifier that starts with unshielded-token- and is not unshielded-token-NIGHT") { node ->
                    val id = node.config.getOrNull(SemanticsProperties.TestTag) ?: ""
                    id.startsWith("unshielded-token-") && id != "unshielded-token-NIGHT"
                } to false,
            ),
        )
        assertTrue("a row a token type: NIGHT and one other", other.exists)
        assertTrue(other.label, other.label.contains("1 output"))
        assertTrue("the other type, in base units: ${other.label}", other.label.endsWith("42"))
        assertTrue(el("unshielded-on").label.contains("is asked for this wallet's unshielded address, in the clear"))
        val lastRead = el("unshielded-wallet-read")
        assertTrue(lastRead.label, lastRead.label.startsWith("Read at "))
        assertTrue(lastRead.label, lastRead.label.contains("UTC, at height 3,652,800."))
        // The shielded token of the same screen is not the unshielded one.
        assertTrue(el("token-twUSDC").exists)

        night.tap()
        val unspent = element(identifierPrefix = "output-", labelContains = "4,000")
        assertTrue(unspent.waitForExistence(5.0))
        assertTrue(unspent.label, unspent.label.contains("unspent"))
        val pending = element(identifierPrefix = "output-", labelContains = "1,000")
        assertTrue(pending.label, pending.label.contains("sent, not seen yet"))
        val spent = element(identifierPrefix = "output-", labelContains = "250")
        assertTrue(spent.label, spent.label.contains("spent"))
        bring(spent)
        centre(spent)
        spent.tap()
        assertTrue("where it was created", labelled("height 3,650,800, transaction 1").waitForExistence(5.0))
        assertTrue("where it was spent", labelled("height 3,652,700, transaction 2").exists)
        assertTrue(labelled("number 0 of the intent").exists)

        // The fixture does not follow: what arrives shows at the next sync.
        val receive = receiveUnshieldedText()
        assertTrue(receive, receive.contains("What arrives shows on the Wallet screen at the next sync."))
        val header = unshieldedHeader()
        assertTrue(header, header.contains("4 outputs at height 3,652,800"))
        openSection("unshielded")
        val served = el("unshielded-served")
        reveal(served)
        assertEquals("yes", served.label)
        assertEquals("4, 3 unspent", el("unshielded-held").label)
        val read = el("unshielded-last-read").label
        assertTrue(read, read.contains("every output, then the changes since, 4 rows in 2 pages"))
        assertEquals("not subscribed", el("unshielded-topic").label)

        // Off: what turning it on tells the server, and nothing of the outputs.
        tab("Wallet")
        setSwitch("unshielded-switch", false)
        // The wallet opened again without the unshielded part, and synced.
        waitForSynced()
        val off = el("unshielded-off")
        assertTrue(off.waitForExistence(30.0))
        assertTrue(off.label, off.label.contains("each read names this wallet's unshielded address to the server"))
        assertTrue(off.label, off.label.contains("Nothing of the shielded tokens or the Dust is in those requests."))
        assertFalse(el("unshielded-token-NIGHT").exists)
        val receiveOff = receiveUnshieldedText()
        assertTrue(receiveOff, receiveOff.contains("This wallet does not read them"))
        val headerOff = unshieldedHeader()
        assertTrue(headerOff, headerOff.contains("Not read: off on the Wallet screen"))

        // On again: the rows return.
        tab("Wallet")
        setSwitch("unshielded-switch", true)
        assertTrue("the NIGHT row after the switch's sync", el("unshielded-token-NIGHT").waitForExistence(30.0))
    }

    /**
     * Each part alone: a server that does not serve the unshielded module leaves the shielded tokens and the Dust as they
     * are; a read that failed keeps the outputs of the read before it; a server that serves the unshielded module alone
     * shows them, and says of the two others that they are not served.
     */
    @Test
    fun testUnshieldedStatesOfAServer() {
        launchFixtureReadingUnshielded("notServed")
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        assertEquals("50,000", el("dust-balance").label)
        val notServed = el("unshielded-not-served")
        bring(notServed)
        assertTrue(notServed.label, notServed.label.startsWith("This server does not serve unshielded tokens (its module mod-unshielded answers not found)."))
        assertEquals("1", el("unshielded-switch").value)
        assertFalse("not an error", el("problem").exists)
        val receive = receiveUnshieldedText()
        assertTrue(receive, receive.contains("This server does not serve them"))
        val header = unshieldedHeader()
        assertTrue(header, header.contains("Not served by this server"))

        launchFixtureReadingUnshielded("problem")
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        val problem = el("unshielded-problem")
        bring(problem)
        assertTrue(problem.label, problem.label.startsWith("The unshielded outputs could not be read: HTTP 500"))
        assertTrue(problem.label, problem.label.contains("The outputs below are of height 3,652,790"))
        val kept = el("unshielded-token-NIGHT")
        bring(kept)
        assertTrue("the outputs of the read before it: ${kept.label}", kept.label.contains("5,000"))
        assertFalse("the shielded tokens' and the Dust's sync did not fail", el("problem").exists)
        assertTrue(el("sync-status").label, el("sync-status").label.startsWith("Height 3,652,800"))

        launchFixtureReadingUnshielded("alone")
        val night = el("unshielded-token-NIGHT")
        assertTrue("the unshielded tokens of a server with no sync module", night.waitForExistence(20.0))
        assertTrue(el("dust-not-served").exists)
        assertTrue(el("dust-not-served").label.contains("This server does not serve mod-dust"))
        assertTrue(el("shielded-not-served").exists)
        assertFalse("not held at the first sync's screen", el("first-sync-title").exists)
        // The unshielded rows' own height: no module the server does not serve gives the status its height.
        assertTrue(el("sync-status").label, el("sync-status").label.startsWith("Height 3,652,797"))
    }

    /**
     * The switch stays as the user sets it: turned off, Restore Default Settings and a move to another server at Save
     * Changes and Sync leave it off; after Logout, the next wallet opened finds it on and reads them from its first sync.
     */
    @Test
    fun testUnshieldedSwitchStaysAsSetUntilLogout() {
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        val toggle = el("unshielded-switch")
        bring(toggle)
        assertTrue("the NIGHT row of the first sync", el("unshielded-token-NIGHT").waitForExistence(30.0))
        setSwitch("unshielded-switch", false)
        assertTrue("turned off", el("unshielded-off").waitForExistence(30.0))
        // Restore Default Settings is disabled while the switch's work runs.
        waitForSynced()

        tab("Config")
        val defaults = el("defaults")
        bring(defaults)
        defaults.tap()
        assertTrue(el("config-notice").waitForExistence(5.0))
        tab("Wallet")
        bring(toggle)
        assertEquals("Restore Default Settings leaves the switch off", "0", toggle.value)

        tab("Config")
        val field = el("address-server")
        bring(field)
        // In the middle of the screen: at its top the field can be under the navigation bar, where a tap does not reach it.
        centre(field)
        field.clearText()
        field.tap()
        field.typeText("http://127.0.0.1:1\n")
        save(expect = "Saved and synced.")
        tab("Wallet")
        bring(toggle)
        assertEquals("another server: the switch as it was set", "0", toggle.value)
        assertTrue(el("unshielded-off").exists)
        assertFalse(el("unshielded-token-NIGHT").exists)

        logout()
        restore(publicPhrase)
        bring(toggle)
        assertEquals("the next wallet opened finds the switch on", "1", toggle.value)
        assertFalse(el("unshielded-off").exists)
        assertTrue("the next wallet's first sync reads them", el("unshielded-token-NIGHT").waitForExistence(30.0))
    }

    /**
     * The wallet of the public phrase through the stand-in, the switch on from the first sync: the routes and the topic
     * are asked by their names with the wallet's address; a return from the background subscribes again and reads the
     * changes; a frame of the topic that cannot be read is answered by a read of the changes; a failed read and a server
     * without the module each show in the section, with the rest of the wallet as it was. Turned off, nothing of the
     * unshielded part is asked: neither a sync nor a return from the background names the address.
     */
    @Test
    fun testUnshieldedThroughTheStandIn() {
        launchApp(fixture = false)
        useStandIn()
        // The stand-in serves the whole suite: what this test changes of its answers and its made-up frames is undone at
        // the test's end (the iOS test's teardown block; here the base class's, after each test).

        // The phrase's unshielded address, and what the stand-in received of it before (other tests open this wallet too).
        val address = publicPhraseUnshieldedAddress
        val subscription = """{"type":"subscribe","topics":{"unshielded.changes":{"address":["$address"]}}}"""
        val outputs = "^/unshielded/outputs\\?address=$address(&cursor=[^&]+)?&limit=1000$"
        val changes = "^/unshielded/changes\\?address=$address&since=[0-9]+(&cursor=[^&]+)?&limit=1000$"
        val outputsBefore = received(match = outputs)
        val changesBefore = received(match = changes)
        val subscribedBefore = frames(subscription)
        restore(publicPhrase)
        openReceive()
        assertTrue(el("address-unshielded").waitForExistence(5.0))
        // The address as the screen shows it: the iOS screen breaks it with zero-width spaces, Android's draws it as it is.
        assertEquals(address, el("address-unshielded").label)
        el("Done").tap()

        // On from the first sync: it read every output, then the changes since; the socket opened after it carries
        // the subscription.
        waitForSynced()
        val toggle = el("unshielded-switch")
        bring(toggle)
        assertEquals("on from the first sync", "1", toggle.value)
        val read = Element(
            "the unshielded rows, or that there is none",
            listOf(
                SemanticsMatcher("no-outputs, or an identifier that starts with unshielded-token-") { node ->
                    val id = node.config.getOrNull(SemanticsProperties.TestTag) ?: ""
                    id == "no-outputs" || id.startsWith("unshielded-token-")
                } to false,
            ),
        )
        assertTrue("the unshielded rows, or that there is none", read.waitForExistence(syncTimeout))
        val outputsRead = received(match = outputs) - outputsBefore
        assertTrue("GET /unshielded/outputs?address=<Bech32m text>: $outputsRead", outputsRead >= 1)
        val changesRead = received(match = changes) - changesBefore
        assertTrue("GET /unshielded/changes?address=<Bech32m text>&since=<height>: $changesRead", changesRead >= 1)
        assertEquals("nothing under the module's name", 0, received("/mod-unshielded"))
        assertTrue("the subscription to unshielded.changes, on the socket the wallet holds", poll(60.0) { frames(subscription) > subscribedBefore })
        assertFalse(el("unshielded-problem").exists)
        val header = unshieldedHeader()
        assertTrue("Details names the height read: $header", header.contains("at height 3,"))
        openSection("unshielded")
        val topic = el("unshielded-topic")
        reveal(topic)
        assertEquals("yes", el("unshielded-served").label)
        assertTrue("the topic subscribed and the rows in step: ${topic.label}", poll(90.0) { topic.label == "subscribed, in step" })

        // A frame of the topic that cannot be read: the wallet reads the changes by the route. The stand-in's own
        // made-up frames are stopped first, so the read is this frame's.
        control("made-up", body = """{"on":false}""")
        idle(8.0)
        // A return from the background: the socket, closed when the app left the foreground, opens again; the
        // subscription is sent again and the changes since the height held are read, with no sync asked for.
        val sent = frames(subscription)
        val asked = received(match = changes)
        pressHome()
        pause(4.0)
        activate()
        assertTrue("the subscription sent again on the socket opened at the return", poll(60.0) { frames(subscription) > sent })
        assertTrue("the changes read at the return", poll(60.0) { received(match = changes) > asked })
        assertTrue("in step again after the return: ${topic.label}", poll(90.0) { topic.label == "subscribed, in step" })
        idle(8.0)
        val settled = received(match = changes)
        val malformed = """{"type":"height","height":"1","hash":"0x00","messages":[{"topic":"unshielded.changes","value":{"address":"$address",""" +
            """"created":[{"intentHash":"not a hash"}],"spent":"none"}}]}"""
        control("frame", body = malformed)
        assertTrue("a read of the changes after the frame that cannot be read", poll(60.0) { received(match = changes) > settled })
        assertFalse("the frame is not a failure of the wallet", el("unshielded-problem").exists)

        // A read that fails: its reason in the section, the shielded tokens and the Dust as they were.
        tab("Wallet")
        control("fail", body = """{"prefix":"/unshielded/"}""")
        openStatus()
        el("sync-incremental").tap()
        val problem = el("unshielded-problem")
        assertTrue(
            "the failed read's reason",
            poll(syncTimeout) {
                bring(problem)
                problem.exists
            },
        )
        assertTrue(problem.label, problem.label.startsWith("The unshielded outputs could not be read: "))
        assertFalse("the sync of the shielded tokens and the Dust did not fail", el("problem").exists)
        assertTrue(el("sync-status").label, el("sync-status").label.startsWith("Height 3,"))
        // The server answers again: the wallet's next read, about every 10 seconds after a failure, clears it.
        control("clear")
        assertTrue("the read after the failure passed", poll(90.0) { !problem.exists })

        // A server without the module: its routes answer 404 and its topic is refused; the section says so.
        control("absent", body = """{"prefix":"/unshielded/","topic":"unshielded.changes"}""")
        openStatus()
        el("sync-incremental").tap()
        val notServed = el("unshielded-not-served")
        assertTrue(
            "the section says the module is not served",
            poll(syncTimeout) {
                bring(notServed)
                notServed.exists
            },
        )
        assertFalse("not an error", el("problem").exists)
        assertTrue(el("sync-status").label, el("sync-status").label.startsWith("Height 3,"))
        control("clear")

        // Off: once the switch's change is applied, nothing names the address, at a sync or at a return from the
        // background.
        tab("Wallet")
        setSwitch("unshielded-switch", false)
        val off = el("unshielded-off")
        assertTrue(
            "the section says it is off",
            poll(syncTimeout) {
                bring(off)
                off.exists
            },
        )
        waitForSynced()
        idle(3.0)
        val unshieldedAtOff = received("/unshielded/")
        val subscribedAtOff = frames(subscription)
        control("mark", body = "the switch off: a sync and a return from the background, nothing under /unshielded/")
        openStatus()
        el("sync-incremental").tap()
        waitForSynced()
        pressHome()
        pause(4.0)
        activate()
        idle(10.0)
        waitForSynced()
        assertEquals("no request under /unshielded/ while the switch is off", unshieldedAtOff, received("/unshielded/"))
        assertEquals("no subscription to unshielded.changes while the switch is off", subscribedAtOff, frames(subscription))
        logout()
    }
}
