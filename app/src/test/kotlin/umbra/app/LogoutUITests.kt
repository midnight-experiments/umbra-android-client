// Config's buttons (plan 00067, task 7.0.10), as a screen test on the JVM: Save Changes (and Sync, with a wallet open)
// and Restore Default Settings, each on a row of its own and as wide as it; and Logout with an open wallet.
//
// Logout through the stand-in server (`testLogout`, skipped unless `STAND_IN` names one: `scripts/app-stand-in-tests.sh`
// starts it in front of this Mac's Preprod server): a wallet of the public BIP-39 test phrase synced from two servers,
// the confirmation, Cancel, nothing of the wallet left in the app's folder, no key in the Keystore and no encrypted words
// in the no-backup folder, a new launch that opens no wallet and keeps Config's settings, the same words again.
//
// `testLogoutForgetsTheProofs` (spec 00105, E2): a transfer from the transfer fixture (`SendUITests.kt`'s stand-ins),
// Logout, and a wallet opened again in the same session: Details lists no proof.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/LogoutUITests.swift.

package umbra.app

import android.content.Context
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.test.core.app.ApplicationProvider
import org.junit.Assume.assumeTrue
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogoutUITests : WalletUITest() {
    /**
     * Save Changes and Restore Default Settings: their words with and without a wallet open, each on a row of its own,
     * the first above the second, both as wide as the row; Logout with an open wallet, and nothing of the two buttons it
     * replaces.
     */
    @Test
    fun testConfigButtons() {
        launch(fixture = false)
        tab("Config")
        val save = el("save-config")
        val defaults = el("defaults")
        bring(defaults)
        assertEquals("Save Changes", save.label)
        assertEquals("Restore Default Settings", defaults.label)
        assertFalse("no wallet open", el("logout").exists)
        terminate()

        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        tab("Config")
        val saveSync = el("save-config")
        val restore = el("defaults")
        bring(restore)
        assertEquals("Save Changes and Sync", saveSync.label)
        assertEquals("Restore Default Settings", restore.label)
        val width = screen.width
        assertTrue("Save Changes and Sync above, on its own row", saveSync.frame.bottom <= restore.frame.top + 0.5f)
        assertTrue("as wide as its row", saveSync.frame.width > width * 0.75f)
        assertEquals("both as wide", saveSync.frame.width, restore.frame.width, 1f)
        assertEquals(saveSync.frame.left, restore.frame.left, 1f)
        record("logout.txt", "rows\t${saveSync.label} ${saveSync.frame}\t${restore.label} ${restore.frame}\tscreen $width")
        shot("config-buttons")
        val logout = el("logout")
        centre(logout)
        assertTrue(logout.exists)
        assertFalse(el("remove-key").exists)
        assertFalse(el("forget-data").exists)
        shot("config-logout")
    }

    private val standIn: String = System.getenv("STAND_IN") ?: ""
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** The folder where the app stores what wallets synced: `<wallet identifier>/<server>/…` under it. */
    private fun walletsFolder(): File = File(context.noBackupFilesDir, "UmbraWallet/wallet")

    /** Every file under `folder`, as paths relative to it. */
    private fun files(folder: File): List<String> =
        folder.walkTopDown().filter { it.isFile }.map { it.relativeTo(folder).path }.sorted().toList()

    /** The stores of each wallet: `<wallet identifier>/<server>` for every folder a server's data is in. */
    private fun walletStores(): List<String> = files(walletsFolder()).map { it.split("/").take(2).joinToString("/") }.toSet().sorted()

    /** The Keystore's keys (the app's one is `umbra-wallet-secret`). */
    private fun keyAliases(): List<String> =
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.aliases().toList()

    /** The words, encrypted with the Keystore's key. */
    private fun secretFile(): File = File(context.noBackupFilesDir, "wallet-secret.bin")

    /** Points Config at the stand-in and saves, with no wallet open. */
    private fun useStandIn() {
        tab("Config")
        val field = el("address-server")
        assertTrue(field.waitForExistence(10.0))
        field.clearText()
        field.typeText(standIn)
        save(expect = "Saved.")
        tab("Wallet")
        val line = Element("server-line", listOf(androidx.compose.ui.test.hasText("Server $standIn on Preprod", substring = true) to true))
        assertTrue("the first screen names the stand-in", line.waitForExistence(5.0))
    }

    /** Restore with `secret` typed (the public phrase only), then waits for the first sync. */
    private fun restore(secret: String) {
        el("restore-wallet").tap()
        val field = wordsField()
        assertTrue(field.waitForExistence(5.0))
        field.tap()
        field.typeText(secret)
        el("open-wallet").tap()
        waitForSynced()
    }

    /** The texts of the alert shown. */
    private fun alertText(): String =
        compose.onAllNodes(hasAnyAncestor(hasTestTag("alert")), useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false)
            .joinToString(" ") { label(it) }

    /**
     * Logout through the stand-in: a wallet synced from two servers (the stand-in, and the same reached as `localhost`)
     * has a store for each; Logout asks first, and Cancel leaves the wallet open; confirmed, the first screen shows and
     * nothing of the wallet is left: no file in the app's folder, no Keystore key, no encrypted words; a new launch opens
     * no wallet and keeps Config's settings; the same words open the wallet again with a full sync, nothing held.
     */
    @Test
    fun testLogout() {
        assumeTrue("STAND_IN is not set: run scripts/app-stand-in-tests.sh", standIn.isNotEmpty())
        launch(fixture = false)
        useStandIn()
        restore(publicPhrase)
        // The second server: the same stand-in by another name, which the wallet stores apart.
        val second = standIn.replace("127.0.0.1", "localhost")
        tab("Config")
        val field = el("address-server")
        bring(field)
        field.clearText()
        field.typeText(second)
        save(expect = "Saved and synced.")
        val before = walletStores()
        assertEquals("one store for each server: $before", 2, before.size)
        assertEquals("of one wallet: $before", 1, before.map { it.substringBefore("/") }.toSet().size)
        assertTrue("the key: ${keyAliases()}", keyAliases().contains("umbra-wallet-secret"))
        assertTrue("the words, encrypted", secretFile().exists())

        // The confirmation, then Cancel: nothing happens.
        tab("Config")
        val button = el("logout")
        bring(button)
        button.tap()
        assertTrue(el("alert").waitForExistence(5.0))
        val text = alertText()
        assertTrue(text, text.contains("Log out of this wallet?") && text.contains("words"))
        alertButton("Cancel").tap()
        assertTrue(el("alert").waitForNonExistence(5.0))
        assertTrue("the wallet still open", el("logout").exists)
        assertEquals(before, walletStores())

        // Confirmed: the first screen, and nothing of the wallet left.
        button.tap()
        assertTrue(el("alert").waitForExistence(5.0))
        alertButton("Logout").tap()
        assertTrue(el("create-wallet").waitForExistence(10.0))
        assertFalse(el("sync-status").exists)
        val left = files(walletsFolder())
        assertEquals("nothing of the wallet left in the app's folder", emptyList<String>(), left)
        assertFalse("no key in the Keystore: ${keyAliases()}", keyAliases().contains("umbra-wallet-secret"))
        assertFalse("no encrypted words", secretFile().exists())

        // A new launch: no key, so no wallet opens; Config's settings stay.
        launch(emptyList())
        assertTrue(el("create-wallet").waitForExistence(20.0))
        pause(2.0)
        assertFalse("no wallet opened", el("sync-status").exists)
        tab("Config")
        assertEquals("the settings stay", second, el("address-server").value)

        // The same words again: a full sync, nothing held.
        tab("Wallet")
        restore(publicPhrase)
        tab("Details")
        val header = syncHeader(full = true)
        assertTrue(header.label, header.label.startsWith("Last full sync, "))
        println("LOGOUT ${before.size} stores of one wallet before; after Logout no file, no Keystore key, no encrypted words; " +
            "a new launch opened no wallet and kept the server; the same words opened it again: ${header.label}")
    }

    /**
     * Spec 00105, E2: after a transfer and a Logout, a wallet opened again in the same app session, with no relaunch,
     * lists none of the proofs. (The transfer's reset at Logout shows nowhere: Send resets it as it opens.) The transfer
     * fixture and the Send tests' stand-ins (`SendUITests.kt`).
     */
    @Test
    fun testLogoutForgetsTheProofs() {
        assumeTrue(
            "NODE_STAND_IN, NODE_LOG and MATERIAL_STAND_IN: run scripts/app-stand-in-tests.sh",
            nodeStandIn.isNotEmpty() && nodeLog.isNotEmpty() && materialStandIn.isNotEmpty(),
        )
        launchTransferFixture()
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "logout-")
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001."))
        el("send-close").tap()
        openProver()
        val proveTests = el("prover-prove-tests")
        centre(proveTests)
        val request = el("prover-request-0")
        assertTrue("the transfer's proof listed", request.exists)
        record("logout.txt", "proofs before Logout\t${request.label}")

        logout()
        el("create-wallet").tap()
        assertTrue("a wallet opened again, in the same session", el(fixtureToken).waitForExistence(30.0))
        openProver()
        centre(proveTests)
        assertTrue(proveTests.exists)
        assertFalse("no proof listed after Logout", el("prover-request-0").exists)
        shot("logout-no-proofs")
        record("logout.txt", "after Logout\tno proof listed")
    }
}
