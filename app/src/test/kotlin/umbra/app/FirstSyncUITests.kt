// The first sync on the Wallet screen (plan 00067, task 7.0.8), as screen tests on the JVM through the stand-in server
// (`scripts/stand-in-server.mjs --control`, started by `scripts/app-stand-in-tests.sh`; the tests are skipped unless
// `STAND_IN` names it): a first sync held at two of its requests (the commitments file, then the ledger parameters, its
// last) shows "Syncing", a bar whose value is larger at the later hold and the phases under way (the shielded and Dust
// halves run at the same time), then the balances; a first sync whose shielded and unshielded requests fail (with
// nothing shielded synced and no unshielded rows the Wallet screen has nothing to show; a Dust half that fails alone
// leaves the shielded result, plan 00072 task 6.6) shows its reason and Try again, and no bar, and Try again syncs once
// the requests answer. The wallet is the BIP-39 test phrase of zero entropy (public). What each read is written to
// `CHECKS/first-sync.txt`, the screenshots to `SHOTS`.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/FirstSyncUITests.swift.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bar's value as a whole percent, from its value ("38 percent: …"). */
fun WalletUITest.percent(bar: WalletUITest.Element): Int = (bar.value ?: "").takeWhile { it.isDigit() }.toIntOrNull() ?: -1

/** Restore with the public phrase typed, and OK, without waiting for the sync. */
fun WalletUITest.openPublicPhrase() {
    el("restore-wallet").tap()
    val field = wordsField()
    assertTrue(field.waitForExistence(5.0))
    field.tap()
    field.typeText(WalletUITest.publicPhrase)
    el("open-wallet").tap()
}

class FirstSyncUITests : WalletUITest() {
    /**
     * A first sync held at the commitments file (12 s), then at the ledger parameters (12 s): "Syncing", the bar and the
     * phases at each hold, the bar larger at the second, then the balances and no bar.
     */
    @Test
    fun testFirstSyncProgress() {
        launch(fixture = false)
        configureStandIn(persist = false, follow = false)
        control("mark", body = "first sync, held at the commitments file and at the ledger parameters")
        control("hold", body = """{"match":"^/shielded/[0-9]+/file/commitments","ms":12000,"times":1}""")
        control("hold", body = """{"prefix":"/chain/parameters","ms":12000,"times":1}""")
        openPublicPhrase()

        val title = el("first-sync-title")
        val bar = el("first-sync-bar")
        val step = el("first-sync-step")
        assertTrue(title.waitForExistence(60.0))
        assertEquals("Syncing", title.label)
        assertTrue(step.label, waitFor(30.0) { step.label.startsWith("Reading the commitments file") })
        val atFiles = percent(bar)
        val filesRead = "${bar.value} | ${step.label}"
        assertTrue(filesRead, atFiles >= 0)
        assertTrue(filesRead, atFiles < 100)
        assertFalse("no balance of nothing while it runs", el("dust-balance").exists)
        assertFalse(el("no-coins").exists)
        shot("first-sync-files")
        record("first-sync.txt", "held at the commitments file: $filesRead")

        assertTrue(step.label, waitFor(60.0) { step.label == "Reading the ledger's parameters" })
        val atParameters = percent(bar)
        val parametersRead = "${bar.value} | ${step.label}"
        assertTrue("the bar moved on: $filesRead, then $parametersRead", atParameters > atFiles)
        assertTrue(parametersRead, atParameters < 100)
        shot("first-sync-parameters")
        record("first-sync.txt", "held at the ledger parameters: $parametersRead")

        waitForSynced()
        assertTrue(publicPhraseToken().waitForExistence(10.0))
        assertTrue(el("dust-balance").exists)
        assertFalse(title.exists)
        assertFalse(bar.exists)
        shot("first-sync-done")
        println("SYNC first sync held at the commitments file: $filesRead; at the ledger parameters: $parametersRead; then synced, no bar")
    }

    /**
     * A first sync whose shielded requests are all closed without an answer: its reason and Try again, no bar; once they
     * answer, Try again syncs and the balances show. The unshielded tokens, read from the first sync, count as something
     * synced (their rows show beside the failure), so their requests fail too.
     */
    @Test
    fun testFirstSyncFailsThenTryAgain() {
        launch(fixture = false)
        configureStandIn(persist = false, follow = false)
        control("mark", body = "first sync, the shielded and unshielded routes failing")
        control("fail", body = """{"prefix":"/shielded/"}""")
        control("fail", body = """{"prefix":"/unshielded/"}""")
        // The stand-in serves the whole suite: the failures end with this test, whatever happens (the iOS test's teardown
        // block; here the base class clears what `fail` set after each test).
        openPublicPhrase()

        val retry = el("first-sync-retry")
        assertTrue(retry.waitForExistence(syncTimeout))
        assertEquals("The first sync failed", el("first-sync-failed").label)
        val reason = el("first-sync-problem")
        assertTrue(reason.exists)
        assertFalse(reason.label.isEmpty())
        assertFalse("no bar stays", el("first-sync-bar").exists)
        assertFalse(el("first-sync-title").exists)
        assertFalse(el("dust-balance").exists)
        shot("first-sync-failed")
        val failed = reason.label
        record("first-sync.txt", "failed: $failed")

        control("mark", body = "the shielded routes answer again; Try again")
        control("clear")
        retry.tap()
        waitForSynced()
        assertTrue(publicPhraseToken().waitForExistence(10.0))
        assertFalse(retry.exists)
        assertFalse(el("first-sync-problem").exists)
        println("SYNC first sync failed: \"$failed\"; Try again synced once the shielded routes answered")
    }
}
