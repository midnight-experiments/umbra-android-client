// The app killed while a transaction it submitted waits for finality (Android's own; the iOS tests have none). The
// transfer fixture (`-UmbraUITestTransferFixture`, debug builds only: a made-up chain whose keys are public, no test
// wallet's words) sends 1,500,000 of its token of type 0 to the stand-in node's `/no-final` path, which puts the
// transaction in a block and never finalizes it, while the app waits for finality (3 minutes after the block).
// During that wait the test takes what a killed process leaves: a copy of the app's no-backup folder, where the wallet's
// store and the proving material are. It stops the models' work and launches a new process whose folders are that copy.
// The new process shows the transfer in Transfers sent as submitted, with no block (the block comes with the answer
// that ends the wait, which a killed process never gets); the two coins it spends are "sent, not seen yet" and the Dust
// chain its fee spends is marked with its hash, so neither is offered again; the coin it does not spend is unspent; the
// node received one submission.
//
// Skipped unless `NODE_STAND_IN` (the stand-in node on the fixture's chain, `scripts/stand-in-node.mjs`), `NODE_LOG` (its
// log) and `MATERIAL_STAND_IN` (the proving material's stand-in source, `scripts/stand-in-material.mjs`) are set:
// `scripts/app-stand-in-tests.sh` starts them and runs this. The fixture's launch (a node given 5 s to answer, each step
// held 1.5 s), Config's addresses, the node's log, a coin's line and Transfers sent are the Send tests' helpers
// (`SendUITests.kt`).

package umbra.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class KillDuringSubmissionUITests : WalletUITest() {
    /** The copy the new process opens; deleted at the end. */
    private var killed: File? = null

    @After
    fun foldersBack() {
        AppFolders.use(ApplicationProvider.getApplicationContext())
        killed?.deleteRecursively()
    }

    /** The wallet's stored records of the transfers sent, as the file holds them now; null before the first. */
    private fun storedTransfers(folder: File): String? =
        folder.walkTopDown().firstOrNull { it.isFile && it.name == "transfers.json" }?.readText()

    /** Ends the models' work, as a killed process's ends: no step after this point runs, cleanup or not. */
    private fun stopModels(app: UmbraWalletApp) {
        for (model in listOf<Any>(app.model, app.prover, app.transfer)) {
            val field = model.javaClass.getDeclaredField("scope").apply { isAccessible = true }
            (field.get(model) as CoroutineScope).cancel()
        }
    }

    @Test
    fun testKilledWhileTheNodeHasTheTransaction() {
        assumeTrue("NODE_STAND_IN, NODE_LOG and MATERIAL_STAND_IN: run scripts/app-stand-in-tests.sh", nodeStandIn.isNotEmpty() && nodeLog.isNotEmpty() && materialStandIn.isNotEmpty())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val submitted = submissions()
        launchTransferFixture(reset = true)
        setAddress("address-node", "$nodeStandIn/no-final")
        setAddress("address-material", "$materialStandIn/good/")
        save(expect = "Saved and synced.")
        assertTrue(coinLine(1).contains("unspent"))
        assertTrue(coinLine(3).contains("unspent"))
        assertTrue(coinLine(6).contains("unspent"))

        // The review, the material downloaded from it, Send now.
        openSend()
        type("send-address", fixtureRecipient)
        type("send-amount", "1500000")
        el("send-review").tap()
        assertTrue("the review", el("review-amount").waitForExistence(10.0))
        val download = el("send-material-download")
        if (download.exists) {
            download.tap()
            assertTrue("the material downloaded from the review", waitFor(180.0) { !el("send-material-download").exists })
        }
        val sendNow = el("send-now")
        bring(sendNow)
        assertTrue("Send now", sendNow.isEnabled)
        sendNow.tap()

        // The node took it and answered with its first status (in a block): the coins and the Dust chain are marked, then
        // the app waits for finality, which never comes.
        val step = el("transfer-step-submit")
        assertTrue(
            "the node received the submission and answered: ${step.label}",
            waitFor(300.0) { submissions() == submitted + 1 && step.label.contains(": running") && !step.label.endsWith("sent to the node") },
        )
        pause(2.0)
        bring(step)
        assertTrue("the submission still waits: ${step.label}", step.label.contains(": running"))
        val wallets = File(context.noBackupFilesDir, "UmbraWallet")
        val stored = storedTransfers(wallets)?.let { text -> Regex("\"status\"\\s*:\\s*\"([a-z ]+)\"").findAll(text).map { it.groupValues[1] }.toList() }
        println("KILLED while ${step.label.substringBefore(";")}: the records stored then, by status: ${stored ?: "no file"}")

        // The kill: what the process leaves is what its folder holds now.
        val copy = Files.createTempDirectory("umbra-killed").toFile().also { killed = it }
        context.noBackupFilesDir.copyRecursively(copy)
        val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
        stopModels(app)
        terminate()

        // A new process over that folder.
        AppFolders::class.java.getDeclaredField("base").apply { isAccessible = true }.set(null, copy)
        launchTransferFixture(reset = false)
        val rows = transfersSent()
        assertEquals("one transfer sent: $rows", 1, rows.size)
        val row = rows[0]
        assertTrue(row, row.contains("; submitted; ") && row.contains("height none") && row.contains("coins 3 6") && row.contains("change 200000"))
        val hash = Regex("hash ([0-9a-f]{64})").find(row)?.groupValues?.get(1) ?: throw AssertionError("no hash in $row")
        assertTrue(coinLine(3), coinLine(3).contains("sent, not seen yet"))
        assertTrue(coinLine(6), coinLine(6).contains("sent, not seen yet"))
        assertTrue(coinLine(1), coinLine(1).contains("unspent"))
        val view = app.model.view ?: throw AssertionError("no wallet open")
        assertEquals("the coins marked with its hash", listOf(3L, 6L), view.coins.filter { it.sentIn == hash }.map { it.position })
        val chains = view.dust?.chains ?: emptyList()
        assertEquals("the Dust chain its fee spends, marked with its hash: $chains", 1, chains.count { it.sentIn == hash })
        assertEquals("one submission reached the node", submitted + 1, submissions())
        println("KILLED record: ${row.substringBefore("; fee")}; coins 3 and 6 sent, not seen yet; the Dust chain marked; 1 submission")
    }
}
