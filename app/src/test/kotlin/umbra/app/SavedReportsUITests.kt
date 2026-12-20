// The two sync sections of Details after a relaunch (plan 00067, task 7.0.13), as a screen test on the JVM through the
// stand-in (skipped unless `STAND_IN` names it: `scripts/app-stand-in-tests.sh` starts it): a full sync and an
// incremental one, then a new launch whose own sync the stand-in holds at its manifest; both headers read with their
// durations and times, equal to those before the launch, while that sync still waits. The size of the saved reports
// (`reports.json` in the wallet's folder; `reports.plist` on iOS) is written to `CHECKS/saved-reports.txt`, the
// screenshot of Details after the launch to `SHOTS`. The wallet is the BIP-39 test phrase of zero entropy (public).
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/SavedReportsUITests.swift.

package umbra.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedReportsUITests : WalletUITest() {
    @Test
    fun testSyncSectionsAfterARelaunch() {
        launch(fixture = false)
        configureStandIn(persist = true, follow = false)
        restore(publicPhrase)
        openStatus()
        el("sync-incremental").tap()
        idle(1.0)
        waitForSynced()
        tab("Details")
        val full = syncHeader(full = true).label
        val incremental = syncHeader(full = false).label
        assertTrue(full, full.startsWith("Last full sync, ") && full.endsWith(" UTC"))
        assertTrue(incremental, incremental.startsWith("Last incremental sync, ") && incremental.endsWith(" UTC"))
        val saved = walletsFolder()
        val sizes = files(under = saved).filter { it.endsWith("/reports.json") }.map { path -> "$path ${File(saved, path).length()} bytes" }
        assertEquals("one saved file of reports: $sizes", 1, sizes.size)
        record("saved-reports.txt", "before the launch\t$full\t$incremental\t${sizes.joinToString(" ")}")

        // A new launch: its sync waits at the manifest while both headers are read.
        control("mark", body = "relaunch, the launch's sync held")
        control("hold", body = """{"match":"^/shielded/[0-9]+/manifest","ms":40000,"times":1}""")
        terminate()
        launch(emptyList())
        assertTrue("the launch's sync held", poll(30.0) { control("held", method = "GET").contains(""""waiting":1""") })
        tab("Details")
        assertTrue("the wallet opened from the Keystore", sectionHeader("last-full").waitForExistence(20.0))
        val fullAgain = syncHeader(full = true).label
        val incrementalAgain = syncHeader(full = false).label
        assertEquals("the last full sync after the launch", full, fullAgain)
        assertTrue("the last incremental sync after the launch: $incrementalAgain", incrementalAgain.startsWith(incremental))
        assertTrue("read before the launch's sync ended", control("held", method = "GET").contains(""""waiting":1"""))
        record("saved-reports.txt", "after the launch, its sync held\t$fullAgain\t$incrementalAgain")
        shot("details-after-relaunch")
        // Open, the last full sync shows its phases as before.
        openSection("last-full")
        assertTrue(el("shielded · scan").waitForExistence(5.0))
        shot("details-after-relaunch-full")
        waitForSynced()
        println("SYNC saved reports: ${sizes.joinToString(" ")}; after the launch, its sync held: \"$fullAgain\" and \"$incrementalAgain\"")
    }
}
