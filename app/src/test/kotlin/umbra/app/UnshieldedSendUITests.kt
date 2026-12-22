// Sending NIGHT and other unshielded tokens from the app (spec 00099, Part 3), as screen tests on the JVM:
//
// - `testUnshieldedSendForm`, on the fixture wallet (made-up outputs, no request sent): with the Wallet screen's switch
//   turned off, Send offers the shielded tokens only and says why; with it on, the unshielded tokens are offered as
//   such, the form asks for an unshielded address with no address book, checks it, leaves out the output a transfer
//   already sent spends, and reviews the outputs a transfer would spend, with one proof to make.
// - `testUnshieldedSendAccepted`, on the transfer fixture's made-up NIGHT outputs against the stand-in node: the Dust
//   chain's paths waiting (`-UmbraUITestPathsWait`), synced at step Paths (Decision 8 of spec 00105); build, the chain
//   against the node, one proof, the check before the node, the node's verdict and the submission; the output
//   pending on the Wallet screen; the record in Details; a sync where the height arrives (the output spent, the change a
//   new output, the record settled); the same after a relaunch.
// - `testUnshieldedSendRefused`: a NIGHT transfer of three outputs with change, refused by the draft before any proof
//   (it costs more to dismiss than the ledger allows: spec 00099, decision 3), with what one transfer can send: nothing
//   proved, nothing submitted, nothing marked, no record. Then one the node takes and then refuses: the mark off, the
//   record refused.
//
// The stand-in node keeps what it is sent and passes nothing on: no real node is reached. The two tests that send are
// skipped unless the stand-in node (`NODE_STAND_IN`, its log `NODE_LOG`) and the material's stand-in source
// (`MATERIAL_STAND_IN`) are set, where the iOS tests ask for `SEND=1`: `scripts/app-stand-in-tests.sh` starts them and runs
// these. The fixtures' launches, Config's addresses, the node's log, a step's line, Send now and Transfers sent are the
// Send tests' helpers (`SendUITests.kt`), the fixture read with the switch on is the unshielded tests'
// (`UnshieldedUITests.kt`). What each test read goes to `CHECKS/send.txt`, its screenshots to `SHOTS`.
//
// Where the iOS tests lean on what Android does not have, they are adapted: a picker's options are the rows of its menu
// (tagged `menu`), found by the start of their text; a field's placeholder is the text drawn inside it while it is
// empty (`placeholderOf`); and Compose holds every row of the sheet in its tree, so nothing is read before a scroll.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/UnshieldedSendUITests.swift.

package umbra.app

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * An unshielded address of the transfer fixture's network that is not its wallet's: the public test phrase's
 * (`abandon … about`) on `local-test`.
 */
const val fixtureUnshieldedRecipient = "mn_addr_local-test1dwv2rta0a2skyhrvukaw2q9r2sq6yc4jhj63rf7afxpkrrv6g35qua0hfz"

/** The same phrase's unshielded address on Preprod: not the fixture wallet's. */
const val preprodUnshieldedRecipient = "mn_addr_preprod1dwv2rta0a2skyhrvukaw2q9r2sq6yc4jhj63rf7afxpkrrv6g35q49ekgd"

/** The option of the open menu whose text starts with `prefix` (XCUITest's `label BEGINSWITH`). */
fun WalletUITest.menuOption(prefix: String): WalletUITest.Element =
    Element(
        "the menu's option \"$prefix…\"",
        listOf((SemanticsMatcher("a label that starts with \"$prefix\"") { label(it).startsWith(prefix) } and hasAnyAncestor(hasTestTag("menu"))) to false),
    )

/** The option of the open menu whose text contains `text` (XCUITest's `label CONTAINS`). */
fun WalletUITest.menuOptionContaining(text: String): WalletUITest.Element =
    Element(
        "the menu's option with \"$text\"",
        listOf((SemanticsMatcher("a label that contains \"$text\"") { label(it).contains(text) } and hasAnyAncestor(hasTestTag("menu"))) to false),
    )

/** Send's token chosen by the start of its option's text, as the menu lists it. */
fun WalletUITest.chooseSendToken(prefix: String) {
    el("send-token").tap()
    val option = menuOption(prefix)
    assertTrue(prefix, option.waitForExistence(5.0))
    option.tap()
}

/** The Wallet screen's switch on (as from the first sync), on the transfer fixture: its made-up NIGHT outputs show. */
fun WalletUITest.readUnshieldedOnTheTransferFixture() {
    tab("Wallet")
    setSwitch("unshielded-switch", true)
    val night = el("unshielded-token-NIGHT")
    assertTrue("the NIGHT row", night.waitForExistence(30.0))
    bring(night)
    assertTrue(night.label, night.label.contains("4 outputs") && night.label.contains("9"))
}

/** The Send form for `amount` NIGHT to the fixture's unshielded recipient, then Review. */
fun WalletUITest.reviewUnshieldedTransfer(amount: String) {
    openSend()
    val review = el("send-review")
    assertTrue(review.waitForExistence(5.0))
    chooseSendToken("NIGHT (unshielded)")
    type("send-address", fixtureUnshieldedRecipient)
    type("send-amount", amount)
    review.tap()
    assertTrue("the review", el("review-amount").waitForExistence(5.0))
}

/** The NIGHT output of `value` (as the screen writes it) on the Wallet screen, the NIGHT row opened. */
fun WalletUITest.nightOutput(value: String): WalletUITest.Element {
    tab("Wallet")
    val night = el("unshielded-token-NIGHT")
    assertTrue(night.waitForExistence(10.0))
    val output = Element(
        "the NIGHT output of $value",
        listOf(
            SemanticsMatcher("an identifier that starts with output- and a label that starts with \"$value,\"") { node ->
                (node.config.getOrNull(SemanticsProperties.TestTag) ?: "").startsWith("output-") && label(node).startsWith("$value,")
            } to false,
        ),
    )
    if (!output.exists) {
        bring(night)
        night.tap()
    }
    bring(output)
    return output
}

/** The line of that output. */
fun WalletUITest.nightOutputLine(value: String): String {
    val output = nightOutput(value)
    return if (output.exists) output.label else "absent"
}

class UnshieldedSendUITests : WalletUITest() {
    private val sendingSkip = "NODE_STAND_IN, NODE_LOG and MATERIAL_STAND_IN: run scripts/app-stand-in-tests.sh"

    private val sendingStandIns: Boolean get() = nodeStandIn.isNotEmpty() && nodeLog.isNotEmpty() && materialStandIn.isNotEmpty()

    @Test
    fun testUnshieldedSendForm() {
        // The switch turned off: the shielded tokens alone, and why.
        launch(fixture = true)
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        setSwitch("unshielded-switch", false)
        assertTrue("turned off", el("unshielded-off").waitForExistence(30.0))
        waitForSynced()
        openSend()
        // Under Review, at the form's foot.
        assertTrue(el("send-review").waitForExistence(5.0))
        val note = el("send-unshielded-off")
        bring(note)
        assertTrue("the note on unshielded tokens", note.waitForExistence(5.0))
        assertTrue("below Review", note.frame.top > el("send-review").frame.bottom)
        assertTrue(note.label, note.label.contains("are not read, so they are not offered here"))
        el("send-token").tap()
        val usdc = menuOption("twUSDC")
        assertTrue(usdc.waitForExistence(5.0))
        assertFalse(menuOptionContaining("(unshielded)").exists)
        usdc.tap()
        record("send.txt", "unshielded off\t${note.label}")
        shot("send-unshielded-off")
        terminate()

        // On: NIGHT and the other token offered, as unshielded.
        launchFixtureReadingUnshielded()
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        waitForSynced()
        openReceive()
        assertTrue(el("address-shielded").waitForExistence(5.0))
        val ownShielded = el("address-shielded").label
        val ownUnshielded = el("address-unshielded").label
        el("Done").tap()

        openSend()
        val review = el("send-review")
        assertTrue(review.waitForExistence(5.0))
        assertFalse(el("send-unshielded-off").exists)
        val problem = el("send-problem")
        fun refused(text: String) {
            review.tap()
            assertTrue(problem.waitForExistence(15.0))
            assertEquals(text, problem.label)
        }
        // A shielded token first: the address book is offered.
        assertTrue("the book, for a shielded token", el("send-address-book").waitForExistence(5.0))
        // A section's header may be drawn in capitals: compared without case.
        assertTrue(el("send-address-label").label, el("send-address-label").label.lowercase().contains("a shielded address"))
        el("send-token").tap()
        val other = menuOptionContaining("(unshielded): 42 available")
        assertTrue("the other unshielded token", other.waitForExistence(5.0))
        val night = menuOption("NIGHT (unshielded): 4,000 available")
        assertTrue("NIGHT: the output a transfer already sent spends is not counted", night.exists)
        record("send.txt", "unshielded choices\t${night.label}\t${other.label}")
        shot("send-unshielded-choices")
        night.tap()

        assertTrue(el("send-address-label").label, el("send-address-label").label.lowercase().contains("an unshielded address"))
        assertEquals("mn_addr_preprod1…", placeholderOf("send-address"))
        assertFalse("no address book for an unshielded address", el("send-address-book").exists)
        refused("Give the address to send to.")
        type("send-address", "not an address")
        refused("The address is not a Midnight address.")
        type("send-address", ownShielded)
        refused("The address is not an unshielded address of Preprod (it starts with mn_shield-addr_preprod).")
        type("send-address", ownUnshielded)
        refused("That is this wallet's own address.")
        type("send-address", preprodUnshieldedRecipient)
        refused("Give an amount of NIGHT, with at most 6 decimals.")
        type("send-amount", "4500")
        refused("The wallet can send 4,000 NIGHT now (the rest is in a transfer sent and not seen yet).")
        el("send-max").tap()
        assertEquals("4000", field("send-amount").value)

        type("send-amount", "1000")
        review.tap()
        assertTrue(el("review-amount").waitForExistence(5.0))
        // The amount and its symbol are two texts of one identifier.
        assertTrue(el("review-amount").label, el("review-amount").label.contains("1,000"))
        assertTrue(
            "the review's symbol",
            Element("the review's symbol", listOf((hasText("NIGHT") and hasAnyAncestor(hasTestTag("review-amount"))) to true)).exists,
        )
        val outputs = el("review-outputs").label
        val change = el("review-change").label
        assertTrue(outputs, outputs.contains("1 output of 4,000"))
        assertTrue(change, change.contains("3,000"))
        assertFalse(el("review-coins").exists)
        val signed = el("this wallet's unshielded key")
        bring(signed)
        assertTrue("signed with", signed.exists)
        val estimate = el("send-estimate")
        centre(estimate)
        assertTrue(estimate.label, estimate.label.startsWith("Sending proves 1 proof on this device"))
        record("send.txt", "unshielded review\t$outputs\t$change\t${estimate.label}")
        shot("send-unshielded-review")
    }

    @Test
    fun testUnshieldedSendAccepted() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        // The Dust chain's paths wait (`-UmbraUITestPathsWait`): step Paths syncs them before the draft (Decision 8 of
        // spec 00105).
        launchTransferFixture(extra = listOf("-UmbraUITestPathsWait"))
        configureSending("/accept")
        readUnshieldedOnTheTransferFixture()
        val spent = nightOutput("1.5")
        assertTrue(spent.label, spent.label.contains("unspent"))
        val key = (spent.node?.config?.getOrNull(SemanticsProperties.TestTag) ?: "").removePrefix("output-")
        shot("unshielded-fixture-outputs")

        reviewUnshieldedTransfer(amount = "1.2")
        assertTrue(el("review-outputs").label, el("review-outputs").label.contains("1 output of 1.5"))
        assertTrue(el("review-change").label, el("review-change").label.contains("0.3"))
        materialFromTheReview()
        shot("unshielded-review-ready")

        val steps = listOf("paths", "build", "chain", "prove", "check", "verdict", "submit")
        // No step is photographed running: each step's line is read after the outcome, as the iOS test does.
        val outcome = sendNow(prefix = "unshielded-")
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001. Its outputs show as sent until the wallet sees them spent."))
        val hash = el("transfer-hash").label
        assertTrue(hash, Regex("^[0-9a-f]{64}$").matches(hash))
        shot("unshielded-accepted")
        // Step Paths first, while the sheet shows its top: the steps after it scroll it out of view.
        assertTrue(stepLine("paths"), stepLine("paths").contains("1 sync for the paths of the coins and Dust the transfer uses"))
        for (step in steps) {
            assertTrue(stepLine(step), stepLine(step).contains(": done"))
        }
        assertEquals("no Zswap root: no shielded path is involved", "absent", stepLine("root"))
        assertTrue(stepLine("prove"), stepLine("prove").contains("1 proof"))
        assertTrue(stepLine("check"), stepLine("check").contains("well formed"))
        assertTrue(stepLine("chain"), stepLine("chain").contains("genesis"))
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()

        // The output it spends, pending; the record in Details.
        assertTrue(nightOutputLine("1.5"), nightOutputLine("1.5").contains("sent, not seen yet"))
        assertTrue(nightOutputLine("2"), nightOutputLine("2").contains("unspent"))
        shot("unshielded-wallet-pending")
        var rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].startsWith("1.2 NIGHT unshielded to $fixtureUnshieldedRecipient"))
        assertTrue(rows[0], rows[0].contains("finalized") && rows[0].contains("height 1001") && rows[0].contains("hash $hash"))
        assertTrue(rows[0], rows[0].contains("outputs $key") && rows[0].contains("change 300000"))
        record("send.txt", "unshielded details\t${rows[0]}")
        shot("unshielded-details")

        // The height that holds it arrives: the output spent, the change a new output, the record settled.
        fixtureSync()
        val after = nightOutputLine("1.5")
        assertTrue(after, after.contains("spent") && !after.contains("unspent") && !after.contains("sent, not seen yet"))
        val change = nightOutputLine("0.3")
        assertTrue(change, change.contains("unspent"))
        record("send.txt", "unshielded arrived\t$after\t$change")
        shot("unshielded-wallet-spent-change")
        rows = transfersSent()
        assertTrue(rows[0], rows[0].contains("settled spent"))

        // A new launch: the record and the outputs as they were.
        terminate()
        launchTransferFixture(reset = false)
        rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("hash $hash") && rows[0].contains("settled spent"))
        val kept = nightOutputLine("1.5")
        assertTrue(kept, kept.contains("spent") && !kept.contains("unspent"))
        assertTrue(nightOutputLine("0.3").contains("unspent"))
        record("send.txt", "unshielded relaunch\t${rows[0]}")
    }

    @Test
    fun testUnshieldedSendRefused() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        val validated = validations()
        launchTransferFixture()
        configureSending("/taken-then-invalid")
        readUnshieldedOnTheTransferFixture()

        // Three outputs with change: the draft refuses it before any proof, with what one transfer can send (decision 3).
        reviewUnshieldedTransfer(amount = "8.2")
        assertTrue(el("review-outputs").label, el("review-outputs").label.contains("3 outputs of 8.5"))
        assertTrue(el("review-change").label, el("review-change").label.contains("0.3"))
        materialFromTheReview()
        val outcome = sendNow(prefix = "unshielded-dismiss-")
        assertEquals(
            "The transfer could not be built: spending 3 outputs, this transfer would take 16.023ms to dismiss, more " +
                "than the 15.000ms the ledger allows for its size: one transfer can send any amount up to 7 NIGHT. Nothing was submitted.",
            outcome,
        )
        assertTrue(stepLine("build"), stepLine("build").contains(": failed"))
        assertEquals("nothing is proved", "absent", stepLine("prove"))
        assertEquals("absent", stepLine("check"))
        assertEquals("the node is not asked", "absent", stepLine("verdict"))
        shot("unshielded-refused-by-the-draft")
        assertEquals(0, submissions() - submitted)
        assertEquals(0, validations() - validated)
        el("send-close").tap()
        for (value in listOf("5", "2", "1.5")) {
            assertTrue(nightOutputLine(value), nightOutputLine(value).contains("unspent"))
        }
        assertEquals("no record for a transfer never submitted", 0, transfersSent().size)

        // Taken by the node, then refused: the mark off, the record refused.
        reviewUnshieldedTransfer(amount = "1.2")
        val refused = sendNow(prefix = "unshielded-refused-")
        assertTrue(refused, refused.startsWith("The node refused the transaction: the node reports the transaction as invalid. No output is marked spent."))
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()
        assertTrue(nightOutputLine("1.5"), nightOutputLine("1.5").contains("unspent"))
        val rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("refused") && rows[0].contains("reason the node reports the transaction as invalid"))
        assertTrue(rows[0], rows[0].contains("1.2 NIGHT unshielded"))
        record("send.txt", "unshielded refused\t${rows[0]}")
        shot("unshielded-details-refused")
    }
}
