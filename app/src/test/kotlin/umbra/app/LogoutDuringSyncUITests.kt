// Logout while a sync runs (plan 00067, task 7.0.16), as screen tests on the JVM through the stand-in server
// (`scripts/stand-in-server.mjs --control`, started by `scripts/app-stand-in-tests.sh`; the tests are skipped unless
// `STAND_IN` names it): Logout is offered while a sync runs, its confirmation says the sync stops, and confirmed it
// closes the wallet within a few seconds with no server waited for; nothing of the wallet is left in the app's folder,
// also once the held request is released and a few seconds pass; a new launch opens no wallet (the Keystore holds no
// key); and the same words open the wallet again with a full sync. Once with a file of an Incremental Sync held (the
// wallet's files of its first sync on disk), once with the server down (every request closed without an answer and the
// topics' socket refused) after a sync, with Incremental Sync tapped just before. The wallet is the BIP-39 test phrase
// of zero entropy (public). What each test read is written to `CHECKS/logout-during-sync.txt`, the screenshots to
// `SHOTS`.
//
// The iOS tests sleep while the app runs in its own process; here the app runs while the test lets it (`idle`), for the
// same real time.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/LogoutDuringSyncUITests.swift.

package umbra.app

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The requests the app sent the stand-in so far (its control routes and the topics' socket aside). */
fun WalletUITest.appRequests(): Int = received(match = "^/(shielded|dust|chain)/")

/** The alert's texts, its buttons' aside (the iOS alert's `staticTexts`). */
private fun WalletUITest.alertTexts(): String =
    compose.onAllNodes(
        hasAnyAncestor(hasTestTag("alert")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
            !hasAnyAncestor(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)),
        useUnmergedTree = true,
    ).fetchSemanticsNodes(atLeastOneRootRequired = false).joinToString(" ") { label(it) }

/**
 * Logout on Config while a request may run: the button offered, its confirmation read and confirmed; returns the
 * confirmation's text and the seconds from the tap on Logout to the first screen. The stand-in's log is marked once the
 * first screen shows.
 */
fun WalletUITest.logoutNow(shotName: String): Pair<String, Double> {
    tab("Config")
    val button = el("logout")
    // Swipes to the list's end, where Logout sits above its text, clear of the tab bar.
    bring(button)
    swipeUp()
    assertTrue("Logout on the screen", button.isHittable)
    assertTrue("Logout offered", button.isEnabled)
    button.tap()
    assertTrue("Logout's confirmation", el("alert").waitForExistence(5.0))
    val text = alertTexts()
    shot(shotName)
    val started = System.nanoTime()
    alertButton("Logout").tap()
    assertTrue("the first screen", el("create-wallet").waitForExistence(30.0))
    val seconds = (System.nanoTime() - started) / 1e9
    control("mark", body = "Logout confirmed: the first screen")
    return text to seconds
}

/** Every file of a wallet in the app's folder. */
fun WalletUITest.walletFiles(): List<String> = files(under = walletsFolder())

/**
 * After Logout: nothing of the wallet in the app's folder; a new launch opens no wallet; the same words open the wallet
 * again with a full sync. `ready` lets the stand-in answer again before the words are typed. Returns the last full
 * sync's header.
 */
fun WalletUITest.afterLogout(ready: () -> Unit): String {
    assertFalse("no wallet shown", el("sync-status").exists)
    terminate()
    launch(emptyList())
    assertTrue(el("create-wallet").waitForExistence(20.0))
    idle(2.0)
    assertFalse("no wallet opened from the Keystore", el("sync-status").exists)
    record("logout-during-sync.txt", "new launch\tthe first screen, no wallet opened")
    ready()
    control("mark", body = "the same words after Logout")
    restore(WalletUITest.publicPhrase)
    tab("Details")
    val header = syncHeader(full = true)
    assertTrue(header.label, header.label.startsWith("Last full sync, "))
    record("logout-during-sync.txt", "opened again\t${header.label}\t${walletFiles().size} files")
    return header.label
}

class LogoutDuringSyncUITests : WalletUITest() {
    /**
     * An Incremental Sync held at the commitments file's read (60 s), the wallet's files of its first sync on disk (not
     * following, so no update of the follower's takes the hold): Logout, confirmed during the hold, shows the first screen
     * within 5 s with no file of the wallet left; none either once the held request is released (the stand-in sends it
     * on, the app no longer asks) and 5 s pass, and no request from the app after Logout.
     */
    @Test
    fun testLogoutDuringAHeldSync() {
        launch(fixture = false)
        configureStandIn(persist = true, follow = false)
        restore(publicPhrase)
        val before = walletFiles()
        assertFalse("the wallet's files of its first sync", before.isEmpty())
        record("logout-during-sync.txt", "held\tfiles before Logout\t${before.size}")
        control("mark", body = "Incremental Sync held at the commitments file; Logout during it")
        control("hold", body = """{"match":"^/shielded/[0-9]+/file/commitments","ms":60000,"times":1}""")
        openStatus()
        el("sync-incremental").tap()
        assertTrue("the commitments file's read held", poll(60.0) { control("held", method = "GET").contains(""""waiting":1""") })
        val status = el("sync-status")
        assertTrue(status.label, status.label.contains("syncing"))
        val during = status.label
        record("logout-during-sync.txt", "held\tstatus\t$during")

        val (text, seconds) = logoutNow(shotName = "logout-during-sync-confirmation")
        val sent = appRequests()
        record("logout-during-sync.txt", "held\tconfirmation\t$text")
        record("logout-during-sync.txt", "held\tfirst screen after\t${"%.2f".format(seconds)} s")
        assertTrue(text, text.contains("Syncing stops now, with no server waited for."))
        assertTrue("the wallet closed within a few seconds: ${"%.2f".format(seconds)} s", seconds < 5)
        assertTrue("the request still held at the stand-in", control("held", method = "GET").contains(""""waiting":1"""))
        shot("logout-during-sync-first-screen")
        assertEquals("nothing of the wallet left", emptyList<String>(), walletFiles())

        assertTrue("the held request released", poll(75.0) { control("held", method = "GET").contains(""""waiting":0""") })
        idle(5.0)
        val after = walletFiles()
        record("logout-during-sync.txt", "held\tfiles 5 s after the release\t${after.size}")
        assertEquals("nothing of the wallet written after the release", emptyList<String>(), after)
        control("mark", body = "5 s after the held request's release")
        assertEquals("no request from the app after Logout", sent, appRequests())
        record("logout-during-sync.txt", "held\trequests after Logout\t${appRequests() - sent}")
        val again = afterLogout {}
        println("SYNC logout during a held sync: ${before.size} files before; status \"$during\"; the first screen ${"%.2f".format(seconds)} s " +
            "after Logout, the request still held; no file and no request after the release; opened again: $again")
    }

    /**
     * The server down after a sync: every request closed without an answer and the topics' socket refused, Incremental
     * Sync tapped, then Logout at once: the first screen within 5 s, no file of the wallet left, none 10 s later (the
     * follower's tail reads come every 10 s), and no request from the app after it.
     */
    @Test
    fun testLogoutWithTheServerDown() {
        launch(fixture = false)
        useStandIn()
        restore(publicPhrase)
        val before = walletFiles()
        assertFalse("the wallet's files", before.isEmpty())
        record("logout-during-sync.txt", "down\tfiles before Logout\t${before.size}")
        control("mark", body = "the server down: every request closed, the socket refused; Incremental Sync, then Logout")
        control("fail", body = """{"prefix":"/"}""")
        control("socket", body = """{"open":false}""")
        openStatus()
        el("sync-incremental").tap()

        val (text, seconds) = logoutNow(shotName = "logout-server-down-confirmation")
        val sent = appRequests()
        record("logout-during-sync.txt", "down\tconfirmation\t$text")
        record("logout-during-sync.txt", "down\tfirst screen after\t${"%.2f".format(seconds)} s")
        assertTrue("the wallet closed within a few seconds: ${"%.2f".format(seconds)} s", seconds < 5)
        assertEquals("nothing of the wallet left", emptyList<String>(), walletFiles())
        idle(10.0)
        assertEquals("nothing of the wallet written after it", emptyList<String>(), walletFiles())
        control("mark", body = "10 s after Logout")
        assertEquals("no request from the app after Logout", sent, appRequests())
        record("logout-during-sync.txt", "down\trequests after Logout\t${appRequests() - sent}")
        val again = afterLogout {
            control("clear")
            control("socket", body = """{"open":true}""")
        }
        println("SYNC logout with the server down: ${before.size} files before; confirmation \"$text\"; the first screen " +
            "${"%.2f".format(seconds)} s after Logout; no file and no request 10 s after; opened again: $again")
    }
}
