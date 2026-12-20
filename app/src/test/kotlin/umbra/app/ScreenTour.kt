// A screenshot of the first screen and of each screen of the fixture wallet, with the tab bar under it (three entries
// with no wallet open, five with one), Details folded and with its sections open, and Logout's confirmation, written to
// the folder `SHOTS` names, to look at what was built: clipped, overlapping or empty content shows there. The iOS tour
// is skipped unless `SHOTS` is set; this one runs in every run of the tests, its checks with it, and takes its
// screenshots only when `SHOTS` is set. The fixture wallet's figures are made up; no request is sent and no secret is
// near. What each screen read is written to `SHOTS/tour.txt` (heights, balances, coin positions).
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/ScreenTour.swift.

package umbra.app

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTour : WalletUITest() {
    private val notes = ArrayList<String>()

    @Test
    fun testTourFixture() {
        // No wallet open: the first screen, and the tab bar's three entries.
        launch(listOf("-UmbraUITestReset"))
        assertTrue(el("create-wallet").waitForExistence(20.0))
        shot("first-screen")
        notes.add("tab bar, no wallet: ${tabLabels().joinToString(", ")}")
        terminate()

        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture"))
        val status = el("sync-status")
        assertTrue(status.waitForExistence(20.0))
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        shot("wallet")
        notes.add("status: ${status.label}")
        notes.add("tab bar, a wallet open: ${tabLabels().joinToString(", ")}")

        val token = el("token-twUSDC")
        token.tap()
        val coin = el("coin-70001")
        assertTrue(coin.waitForExistence(5.0))
        coin.tap()
        shot("token-coins")
        notes.add("${token.label}; ${coin.label}")
        coin.tap()
        token.tap()

        el("dust-balance").tap()
        assertTrue(el("chain-1052").waitForExistence(5.0))
        shot("dust-chains")
        el("dust-balance").tap()

        status.tap()
        assertTrue(el("sync-incremental").waitForExistence(5.0))
        shot("status")
        el("status-details").tap()
        // Details folded, then the last full sync open, its total and its requests.
        assertTrue(sectionHeader("last-full").waitForExistence(5.0))
        shot("details")
        notes.add("details: ${listOf("last-full", "last-incremental", "socket", "sizes", "scan", "parameters").joinToString(" | ") { sectionHeader(it).label }}")
        openSection("last-full")
        shot("details-full")
        swipeUp()
        shot("details-total")
        el("requests-full").tap()
        swipeUp()
        shot("details-requests")
        closeSection("last-full")
        openSection("scan")
        reveal(el("measure-scan"))
        el("measure-scan").tap()
        assertTrue(el("75,000 entries").waitForExistence(10.0))
        openSection("parameters")
        swipeUp()
        shot("details-scan-parameters")
        closeSection("scan")
        closeSection("parameters")

        // Six more syncs: the last incremental one at the top, four of the five earlier syncs listed, and the sheet of all.
        repeat(6) {
            status.tap()
            assertTrue(el("sync-incremental").waitForExistence(5.0))
            el("sync-incremental").tap()
            pause(1.0)
            assertTrue(status.label, waitFor(20.0) { !status.label.contains("syncing") })
        }
        openSection("earlier")
        reveal(el("earlier-all"))
        shot("details-earlier")
        notes.add("earlier: ${el("earlier-all").label}")
        el("earlier-all").tap()
        assertTrue(el("syncs-count").waitForExistence(5.0))
        shot("details-syncs-sheet")
        el("Done").tap()

        tab("Config")
        assertTrue(el("address-server").waitForExistence(5.0))
        shot("config")
        swipeUp()
        shot("config-sync")
        reveal(el("logout"))
        // The list's end: Logout and its text above the tab bar.
        swipeUp()
        shot("config-wallet")
        // Logout's confirmation, cancelled.
        el("logout").tap()
        assertTrue(el("alert").waitForExistence(5.0))
        shot("config-logout-confirmation")
        alertButton("Cancel").tap()
        assertTrue(el("alert").waitForNonExistence(5.0))

        tab("Wallet")
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        shot("receive")
        el("Done").tap()
        openSend()
        assertTrue(el("send-review").waitForExistence(5.0))
        el("send-review").tap()
        shot("send-form")
        el("Close").tap()

        // The fixture's made-up following: the banner of a coin seen and not fetched, the status and the WebSocket's card.
        terminate()
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture", "-UmbraUITestFixtureFollowing"))
        assertTrue(el("pending-when").waitForExistence(20.0))
        shot("wallet-following")
        notes.add("following: ${el("pending-when").label}; status: ${el("sync-status").label}")
        el("sync-status").tap()
        assertTrue(el("sync-incremental").waitForExistence(5.0))
        shot("status-following")
        el("status-details").tap()
        openSection("socket")
        shot("details-socket")

        System.getenv("SHOTS")?.let { File(it).mkdirs(); File(it, "tour.txt").writeText(notes.joinToString("\n") + "\n") }
    }
}
