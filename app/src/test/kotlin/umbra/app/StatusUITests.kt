// The status's popover (plan 00067, task 7.0.12; plan 00072, task 6.9), as screen tests on the JVM: its eight rows read
// against the fixture wallet (Last sync, KB up, KB down, WebSocket enabled, Files, Files' last height, Incoming, Last
// update), Incremental Sync, Full Sync (a full sync, and the wallet still open) and Details; and at rest while following,
// on the Wallet, Details and Config screens at the default and the largest text size, every row and button inside the
// popover and the popover inside the screen. The text size is a font scale given at the launch, as the iOS tests give
// the launch argument `-UIPreferredContentSizeCategoryName`.
//
// Through the stand-in server (`scripts/stand-in-server.mjs --control`, started by `scripts/app-stand-in-tests.sh`; the
// tests are skipped unless `STAND_IN` names it): during a sync held at its manifest (both sync buttons disabled, the step
// under way in the first row) and with a problem (every Dust request closed: its message), on the Wallet, Details and
// Config screens at the default and the largest text size; and a Full Sync of a live wallet that keeps its key (a new
// launch opens it from the Keystore) and follows again. What the tests read is written to `CHECKS/status.txt`, the
// screenshots to `SHOTS`.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/StatusUITests.swift.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A row's value in the status's popover: `status-last-sync`, `status-up`, `status-down`, `status-socket`,
 * `status-files`, `status-height`, `status-incoming`, `status-update`.
 */
fun WalletUITest.statusValue(id: String): String = el(id).value ?: ""

/** Opens the status's popover on the screen shown. */
fun WalletUITest.openStatus() {
    el("sync-status").tap()
    assertTrue("the status's popover", el("sync-incremental").waitForExistence(5.0))
}

/** Closes the status's popover by a tap outside it, at the screen's left edge. */
fun WalletUITest.closeStatus() {
    tapScreen(0.03f, 0.55f)
    assertTrue("the popover closed", el("sync-incremental").waitForNonExistence(5.0))
}

/**
 * The popover on each of the three screens, a screenshot of each as it opens (`<name>-wallet`, `-details`, `-config`),
 * then `check`, then a screenshot as `check` left it (`…-end`: scrolled to its end, when it scrolls).
 */
fun WalletUITest.statusOnEachScreen(name: String, check: () -> Unit = {}) {
    for (screen in listOf("Wallet", "Details", "Config")) {
        tab(screen)
        openStatus()
        shot("$name-${screen.lowercase()}")
        check()
        shot("$name-${screen.lowercase()}-end")
        closeStatus()
    }
}

/**
 * Every row and button of the popover is inside it, scrolled to when it scrolls, none wider than it; the popover is
 * inside the screen and no wider than an iPhone 13's screen (390 points) less 20 points a side.
 */
fun WalletUITest.statusFits(what: String) {
    val screen = this.screen
    val list = el("status-popover")
    assertTrue("the popover's list $what", list.exists)
    val l = list.frame
    assertTrue("the popover inside the screen $what: $l", l.left >= screen.left - 0.5f && l.top >= screen.top - 0.5f &&
        l.right <= screen.right + 0.5f && l.bottom <= screen.bottom + 0.5f)
    assertTrue("the popover's width $what", l.width <= 350f)
    val rows = ArrayList<String>()
    for (id in listOf(
        "status-last-sync", "status-up", "status-down", "status-socket", "status-files", "status-height", "status-incoming", "status-update",
        "sync-incremental", "sync-full", "status-details",
    )) {
        val e = el(id)
        e.scrollTo()
        val f = e.frame
        val inside = e.exists && f.width > 0 && f.height > 0 && f.left >= l.left - 0.5f && f.top >= l.top - 0.5f && f.right <= l.right + 0.5f &&
            f.bottom <= l.bottom + 0.5f
        assertTrue("$id $what", e.exists)
        assertTrue("$id inside the popover $what: $f in $l", inside)
        rows.add("$id ${f.left.toInt()},${f.top.toInt()} ${f.width.toInt()}×${f.height.toInt()}")
    }
    record("status.txt", "fits $what\tpopover $l\t${rows.joinToString("; ")}")
}

class StatusUITests : WalletUITest() {
    /** The fixture wallet: the eight rows, then Incremental Sync, Full Sync and Details. */
    @Test
    fun testStatusPopover() {
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        openStatus()
        val last = statusValue("status-last-sync")
        assertTrue(last, Regex("^\\d\\d:\\d\\d:\\d\\d\u00A0UTC, 1\\.37\u00A0s$").matches(last))
        assertEquals("482.7", statusValue("status-up"))
        assertEquals("3,218.7", statusValue("status-down"))
        assertEquals("No", statusValue("status-socket"))
        assertEquals("Read by syncs only", statusValue("status-files"))
        assertEquals("3,652,800", statusValue("status-height"))
        assertEquals("None", statusValue("status-incoming"))
        assertEquals("None yet", statusValue("status-update"))
        assertTrue(el("Deletes what is synced on this device, keeps the key, and reads everything again").exists)
        assertTrue(el("sync-incremental").isEnabled)
        assertTrue(el("sync-full").isEnabled)
        record(
            "status.txt",
            "fixture\t$last\t${statusValue("status-up")}\t${statusValue("status-down")}\t${statusValue("status-socket")}\t" +
                statusValue("status-height"),
        )
        shot("status-fixture")

        // Incremental Sync: the popover closes, and an incremental sync shows in Details.
        el("sync-incremental").tap()
        assertTrue(el("sync-incremental").waitForNonExistence(5.0))
        pause(1.0)
        waitForSynced()
        tab("Details")
        assertTrue(syncHeader(full = false).label.startsWith("Last incremental sync, 1.37 s"))
        val fullBefore = syncHeader(full = true).label

        // Full Sync: a full sync, newer than the first; the first among the earlier syncs; the wallet still open.
        pause(1.5)
        openStatus()
        el("sync-full").tap()
        pause(1.0)
        waitForSynced()
        val fullAfter = syncHeader(full = true).label
        assertTrue(fullAfter, fullAfter.startsWith("Last full sync, 1.37 s"))
        assertNotEquals("a new full sync", fullBefore, fullAfter)
        val earlier = earlierSyncs()
        assertTrue(earlier, earlier.contains("first sync, "))
        record("status.txt", "full sync\t$fullBefore → $fullAfter\t$earlier")
        assertTrue("the wallet still open", el("token-twUSDC").exists || tabButton("Receive").exists)

        // Details: the popover closes on the Details screen.
        tab("Wallet")
        openStatus()
        el("status-details").tap()
        // Details keeps where it was scrolled (to the earlier syncs, above): its first header brought into view.
        revealSection("last-full")
        assertTrue(sectionHeader("last-full").waitForExistence(5.0))
        assertTrue(tabButton("Details").isSelected)
        assertFalse(el("sync-incremental").exists)
    }

    /**
     * At rest, following (the fixture's made-up following), at the default and the largest text size, on each screen:
     * "Yes, connected", the following's height, every row and button inside the screen.
     */
    @Test
    fun testStatusPopoverAtRest() {
        for (size in listOf(null, largestText)) {
            launch(
                listOf("-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestFixtureFollowing") +
                    (size?.let { listOf("-UIPreferredContentSizeCategoryName", it) } ?: emptyList()),
            )
            assertTrue(el("pending-when").waitForExistence(20.0))
            val name = if (size == null) "status-rest" else "status-rest-large"
            statusOnEachScreen(name) {
                record("status.txt", "$name\t${statusValue("status-last-sync")} | ${statusValue("status-socket")}")
                assertEquals("Yes, connected", statusValue("status-socket"))
                assertEquals("In step with the WebSocket", statusValue("status-files"))
                assertEquals("3,652,802", statusValue("status-height"))
                assertEquals("1 coin", statusValue("status-incoming"))
                statusFits(name)
            }
            terminate()
        }
    }

    /**
     * Through the stand-in, at the default and the largest text size: during a sync held at its manifest, both sync
     * buttons disabled and the step under way in the first row; then with a problem (every Dust request closed), its
     * message and Incremental Sync offered again; on each screen, every row and button inside the screen.
     */
    @Test
    fun testStatusPopoverDuringASyncAndAProblem() {
        // Set up at the default size (Config's fields are reached without scrolling); the largest size is a new launch,
        // which opens the same wallet from the Keystore with the same configuration.
        launch(fixture = false)
        configureStandIn(persist = true, follow = false)
        restore(publicPhrase)
        val read = ArrayList<String>()
        for (size in listOf(null, largestText)) {
            if (size != null) {
                terminate()
                launch(listOf("-UIPreferredContentSizeCategoryName", size))
                waitForSynced()
            }
            val suffix = if (size == null) "" else "-large"

            // During a sync, held at its manifest (after the files' tails and the scan): 58 s (under the request's 60 s
            // timeout), or about 120 s at the largest size, where the checks scroll through eight rows: a request times
            // out after 60 s and is sent again (twice at most), so the first two are held 61 s each and the third is
            // answered.
            control("mark", body = "status: a sync held$suffix")
            control(
                "hold",
                body = if (size == null) """{"match":"^/shielded/[0-9]+/manifest","ms":58000,"times":1}"""
                else """{"match":"^/shielded/[0-9]+/manifest","ms":61000,"times":2}""",
            )
            tab("Wallet")
            openStatus()
            el("sync-incremental").tap()
            assertTrue("the manifest held", poll(20.0) { control("held", method = "GET").contains(""""waiting":1""") })
            // The app tells its screens a sync's phases every 250 ms: the hold can be found before the next report, with the
            // status still naming the sync's first phase. XCUITest's taps take longer than that; here the app runs 0.5 s.
            idle(0.5)
            var step = ""
            statusOnEachScreen("status-syncing$suffix") {
                assertFalse("disabled while a sync runs", el("sync-incremental").isEnabled)
                assertFalse("disabled while a sync runs", el("sync-full").isEnabled)
                assertEquals("Asking the server what it holds", statusValue("status-last-sync"))
                step = statusValue("status-last-sync")
                record("status.txt", "syncing$suffix\t${statusValue("status-last-sync")}")
                statusFits("syncing$suffix")
            }
            read.add("syncing$suffix: $step, the manifest still held: ${control("held", method = "GET").contains(""""waiting":1""")}")
            waitForSynced()

            // A problem: every Dust request closed.
            control("mark", body = "status: a problem$suffix")
            control("fail", body = """{"prefix":"/dust/"}""")
            tab("Wallet")
            openStatus()
            el("sync-incremental").tap()
            val problem = el("status-problem")
            assertTrue("the sync failed", poll(60.0) { el("sync-status").label.endsWith("a problem") })
            var message = ""
            statusOnEachScreen("status-problem$suffix") {
                assertTrue(problem.exists)
                assertTrue(el("sync-incremental").isEnabled)
                message = problem.label
                record("status.txt", "problem$suffix\t${problem.label}")
                statusFits("problem$suffix")
            }
            read.add("problem$suffix: $message")
            control("clear")
        }
        println("SYNC status during a held sync and a problem: ${read.joinToString("; ")}")
    }

    /**
     * Full Sync of a live wallet through the stand-in, following: a full sync (the files read again from their start),
     * following again after it, and the key kept: a new launch opens the wallet from the Keystore.
     */
    @Test
    fun testFullSyncKeepsTheKey() {
        launch(fixture = false)
        useStandIn()
        restore(publicPhrase)
        val status = el("sync-status")
        assertTrue(status.label, waitFor(60.0) { status.label.endsWith("following new heights") })
        tab("Details")
        val before = syncHeader(full = true).label
        control("mark", body = "Full Sync")
        val files = received("/shielded/file/commitments")
        idle(1.5)
        openStatus()
        assertEquals("Yes, connected", statusValue("status-socket"))
        el("sync-full").tap()
        idle(1.0)
        waitForSynced()
        assertTrue(status.label, waitFor(60.0) { status.label.endsWith("following new heights") })
        val after = syncHeader(full = true).label
        assertNotEquals("a new full sync", before, after)
        val filesAfter = received("/shielded/file/commitments")
        assertTrue("the commitments file read again: $files, then $filesAfter", filesAfter > files)
        val stores = walletStores()
        record("status.txt", "full sync, live\t$before → $after\t${stores.joinToString(" ")}")
        // The key kept: a new launch opens the wallet from the Keystore, with no words typed.
        terminate()
        launch(emptyList())
        waitForSynced()
        assertTrue(publicPhraseToken().waitForExistence(10.0))
        println("SYNC full sync, live: $before → $after; the commitments file read $files, then $filesAfter times; " +
            "${stores.size} store; a new launch opened the wallet from the Keystore")
    }
}
