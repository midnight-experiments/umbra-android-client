// The Details screen folded (plan 00067, task 7.0.11), as a screen test on the fixture wallet: every section folded at
// launch, the last full sync and the last incremental one at the top, each section opened and closed by a tap on its
// header and left as it was while the app runs, the earlier syncs' last 4 and the button to the sheet of all of them
// with their count; folded again at a new launch and after a wallet is opened. What it reads is written to
// `CHECKS/details.txt`, the screenshots to `SHOTS`.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/DetailsUITests.swift.

package umbra.app

import androidx.compose.ui.test.SemanticsMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sections of Details, top to bottom, as the fixture wallet shows them (it has ledger parameters); the transfers
 * sent and the prover (plan 00068) are last.
 */
val detailsSections = listOf("last-full", "last-incremental", "last-update", "socket", "sizes", "scan", "parameters", "transfers", "prover")

/** Incremental syncs from the status's popover, one after the other (the fixture's takes 0.3 s). */
fun WalletUITest.syncAgain(times: Int) {
    repeat(times) {
        openStatus()
        el("sync-incremental").tap()
        pause(1.0)
        waitForSynced()
    }
}

/** The texts of the screen (every node of the unmerged tree but what a sheet or a layer covers) whose label `matches`. */
fun WalletUITest.texts(description: String, matches: (String) -> Boolean): List<String> =
    compose.onAllNodes(SemanticsMatcher(description) { matches(label(it)) } and notCovered, useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).map { label(it) }

class DetailsUITests : WalletUITest() {
    @Test
    fun testDetailsFolded() {
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        tab("Details")
        val headers = detailsSections.map { sectionHeader(it) }
        assertTrue(headers[0].waitForExistence(5.0))
        // Every section folded, in order, the two syncs at the top. The order is compared between the headers' frames,
        // the list scrolled to the top and to its end, for the headers on the screen: the iOS list's rows off the screen
        // do not exist, while here every row is composed and one wholly off the screen has an empty frame.
        val labels = ArrayList<String>()
        for ((key, header) in detailsSections.zip(headers)) {
            if (!header.exists) reveal(header)
            assertTrue(key, header.exists)
            assertEquals(key, "Folded", header.value)
            labels.add(header.label)
        }
        reveal(headers[0])
        for ((above, below) in headers.zip(headers.drop(1))) {
            if (above.isHittable && below.isHittable) assertTrue("${above.name} above ${below.name}", above.frame.top < below.frame.top)
        }
        reveal(headers.last())
        for ((above, below) in headers.zip(headers.drop(1))) {
            if (above.isHittable && below.isHittable) assertTrue("${above.name} above ${below.name}", above.frame.top < below.frame.top)
        }
        reveal(headers[0])
        assertFalse("no phase while folded", el("shielded · scan").exists)
        assertFalse(el("measure-scan").exists)
        assertFalse("one report: no earlier sync", el("section-earlier").exists)
        assertTrue(headers[0].label, headers[0].label.startsWith("Last full sync, 1.37 s"))
        assertTrue(headers[1].label, headers[1].label.startsWith("Last incremental sync"))
        record("details.txt", "folded at launch\t${labels.joinToString(" | ")}")
        shot("details-folded")

        // Each opened, its content there, then closed.
        openSection("last-full")
        assertTrue(el("shielded · scan").waitForExistence(5.0))
        assertTrue(el("requests-full").exists)
        shot("details-full-open")
        closeSection("last-full")
        assertFalse(el("shielded · scan").exists)
        openSection("last-incremental")
        assertTrue(el("none-incremental").waitForExistence(5.0))
        assertEquals("None yet", el("none-incremental").label)
        closeSection("last-incremental")
        openSection("last-update")
        assertTrue(el("none-update").waitForExistence(5.0))
        assertEquals("None yet", el("none-update").label)
        closeSection("last-update")
        openSection("socket")
        assertTrue("the fixture does not follow", el("socket-resync").waitForExistence(5.0))
        closeSection("socket")
        openSection("sizes")
        assertTrue(el("Held on this device").waitForExistence(5.0))
        closeSection("sizes")
        openSection("scan")
        assertTrue(el("measure-scan").waitForExistence(5.0))
        closeSection("scan")
        openSection("parameters")
        assertTrue(el("A shielded path's root stays accepted").waitForExistence(5.0))
        shot("details-parameters-open")
        closeSection("parameters")
        openSection("transfers")
        assertTrue("the fixture sent nothing", el("transfers-none").waitForExistence(5.0))
        closeSection("transfers")
        openSection("prover")
        // Its content runs past the screen's foot: brought into view before it is looked for.
        val download = el("prover-download")
        reveal(download)
        assertTrue(download.exists)
        closeSection("prover")
        assertFalse(download.exists)

        // Six incremental syncs: the last at the top, five earlier (the full one stays at the top).
        syncAgain(times = 6)
        tab("Details")
        val incremental = sectionHeader("last-incremental")
        revealSection("last-incremental")
        assertTrue(incremental.label, incremental.label.startsWith("Last incremental sync, 1.37 s"))
        assertTrue(sectionHeader("last-full").label.startsWith("Last full sync, 1.37 s"))
        openSection("earlier")
        val all = el("earlier-all")
        reveal(all)
        val rows = texts("an earlier incremental sync") { it.startsWith("incremental sync, ") && it.endsWith(" UTC") }
        assertEquals("the last 4", 4, rows.size)
        assertEquals("See all 5 syncs", all.label)
        record("details.txt", "earlier\t${rows.size} rows\t${all.label}")
        shot("details-earlier")
        all.tap()
        val count = el("syncs-count")
        assertTrue(count.waitForExistence(5.0))
        assertTrue(count.label, count.label.startsWith("5 earlier syncs, newest first"))
        // The sheet covers the screen: what is under it is not read.
        assertEquals(5, texts("a sync of the sheet") { it.startsWith("incremental sync, ") }.size)
        record("details.txt", "sheet\t${count.label}")
        shot("details-syncs-sheet")
        el("Done").tap()
        assertTrue(count.waitForNonExistence(5.0))

        // Left as they were while the app runs: Earlier syncs open after a visit to another screen.
        tab("Wallet")
        tab("Details")
        revealSection("earlier")
        assertEquals("Open", sectionHeader("earlier").value)

        // Folded again after a wallet is opened (Logout, then the fixture again) and at a new launch.
        logout()
        el("restore-wallet").tap()
        val field = wordsField()
        assertTrue(field.waitForExistence(5.0))
        field.tap()
        field.typeText(publicPhrase)
        el("open-wallet").tap()
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        tab("Details")
        assertTrue(headers[0].waitForExistence(5.0))
        for ((key, header) in detailsSections.zip(headers)) {
            if (!header.exists) reveal(header)
            assertEquals("$key after an open", "Folded", header.value)
        }
        terminate()
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        tab("Details")
        val first = sectionHeader("last-full")
        assertTrue(first.waitForExistence(5.0))
        for (key in detailsSections) {
            val header = sectionHeader(key)
            if (!header.exists) reveal(header)
            assertEquals("$key at a new launch", "Folded", header.value)
        }
    }
}
