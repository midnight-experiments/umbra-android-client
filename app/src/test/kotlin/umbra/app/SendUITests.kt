// Sending from the app (plan 00068, phase 5), as screen tests on the JVM: the transfer fixture
// (`-UmbraUITestTransferFixture`, debug builds only: a made-up chain whose transactions a native ledger verifier accepts)
// against a stand-in node on 127.0.0.1 (`scripts/stand-in-node.mjs`; its address reaches the tests as `NODE_STAND_IN`,
// a path choosing how it answers, and its log as `NODE_LOG`) and the proving material's stand-in source
// (`scripts/stand-in-material.mjs`, `MATERIAL_STAND_IN`). No real node is reached: the stand-in keeps what it was sent
// in `OUT/node-kept/` and its log in `OUT/node.jsonl`, which the tests read.
//
// - `testSendAccepted`: the material missing, its download, the review's estimate; the coins' paths waiting
//   (`-UmbraUITestPathsWait`), synced at step Paths before the draft (Decision 8 of spec 00105); build, root, prove,
//   verdict and submit, each running and done; accepted and finalized; the coins pending on the Wallet screen; Transfers sent in
//   Details; a sync where the height arrives (the coins spent, the change); the record after a relaunch, gone after Full
//   Sync and after Logout.
// - `testSendRefused`: refused at the submission after the node took it (no coin stays marked; the record says
//   refused), and refused by the node's verdict (nothing submitted, no record).
// - `testSendNodeDoesNotAnswer`: a node that never answers, a port where nothing listens (`CLOSED_PORT`), a node that
//   does not answer the submission.
// - `testSendProofFails`: the room Android reports below what a proof needs (`-UmbraUITestProverRoom 400`).
// - `testSendNeedsTheMaterial`: a download that fails names the file; Send now waits for the material.
// - `testSendCancelDuringProof`: Cancel while the proofs run (one thread): nothing submitted, no coin marked; the next
//   transfer is accepted.
// - `testSendExpiredRoot`: the node's verdict names an unknown Merkle root once: the transfer is built and proved again
//   and accepted.
// - `testOpeningSendSyncs`: a live wallet (the public phrase) through the stand-in server (`STAND_IN`, in front of this
//   Mac's Preprod server): opening Send starts a sync, seen on the sheet, whose requests are a sync's at one height (the
//   manifest of that height); a sync that fails is said on the sheet. Needs only the stand-in server, not the node's.
// - Spec 00105: `testSendBlockLookupFails` (D4: the node fails the lookup of the block that holds the transaction, in
//   words that read like a refusal: not known, the coins kept marked); `testSendCancelWhileWaitingForTheWallet` (D5:
//   Cancel while the submission waits for the wallet's turn, held by `-UmbraUITestWalletTurnPause`: nothing submitted);
//   `testSendWritesRefused` (D6: each of a transfer's writes refused in turn, `-UmbraUITestRefuseWrite`);
//   `testSendPathsCannotBeSynced` (Decision 8: the coins' paths waiting and every sync for them failing,
//   `-UmbraUITestPathsSyncFails`: refused at step Paths after 3 syncs, naming what was not synced; nothing built or
//   submitted, no coin marked, no record); `testSendPathsSyncedByAHeldMessage` (those syncs failing, but a message held
//   during them making the paths read, `-UmbraUITestPathsHeldMessage`: the check after it passes, the transfer goes on);
//   `testSendPathsBoundCountsStepPathsSyncs` (step Paths' 3 syncs count against step Build's bound: the paths waiting
//   again before Build, `-UmbraUITestPathsWaitAgain`, refuse the draft with no sync). The app ended
//   while the node holds the transaction is `KillDuringSubmissionUITests`; the review's every decimal (E3) is
//   `UmbraWalletAppUITests.testReviewShowsEveryDecimal`, on the fixture wallet.
//
// Each test is skipped unless what it needs is set: `scripts/app-stand-in-tests.sh` starts the three stand-ins and runs
// them. `-UmbraUITestStepPause 1.5` holds each step a moment, so its running state can be read (and photographed, with
// `SHOTS` set); with `TEXT_SIZE` set (a content size category, `UICTContentSizeCategoryAccessibilityL`) the app runs at
// that text size. What each test read goes to `CHECKS/send.txt`, and a line of it to the output (`SEND …`).
//
// No test wallet's words are typed here: the transfer fixture's keys are made up and public, and the one phrase typed
// is public, the BIP-39 test phrase of zero entropy.
//
// Where the iOS tests lean on what Android does not have, they are adapted: Compose holds every step of the sheet in its
// tree whether drawn or not, so no swipe brings one into it; the stepper's label is its text, inside the row
// `prover-threads`; the room refusal names Android and the figure the app gives Android (`proofNeededMemory`), where the
// iOS app names iOS and an iPhone 13's 570 MiB; the stand-in server's routes are UmbraDB's new names (`/shielded/…`,
// where the iOS tests count `/mod-shielded/…`). The helpers the stand-in tests share (the fixture's launch, Config's
// addresses, the node's log, a coin's line, Transfers sent) are here, as extension functions of `WalletUITest`.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/SendUITests.swift.

package umbra.app

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** The transfer fixture's recipient: another made-up wallet of its chain. */
const val fixtureRecipient =
    "mn_shield-addr_local-test1amrwh808y6at8jr79sh2vm6lqjzs8shu77ctpl5cdk78ztymgxyc7l0mqlm4236xuzx7tu7gfrmr407ul92p566xpgux9a65a7prtps446w09"

/** The stand-in node on the fixture's chain (`ws://127.0.0.1:<port>`), its log, and the material's stand-in source. */
val nodeStandIn: String get() = System.getenv("NODE_STAND_IN") ?: ""
val nodeLog: String get() = System.getenv("NODE_LOG") ?: ""
val materialStandIn: String get() = System.getenv("MATERIAL_STAND_IN") ?: ""

/** Whether the sending tests' stand-ins are set: the node, its log and the material's source. */
private val sendingStandIns: Boolean get() = nodeStandIn.isNotEmpty() && nodeLog.isNotEmpty() && materialStandIn.isNotEmpty()

private const val sendingSkip = "NODE_STAND_IN, NODE_LOG and MATERIAL_STAND_IN: run scripts/app-stand-in-tests.sh"

/**
 * The app on the transfer fixture, from a clean start unless `reset` is false, with a node given 5 s to answer and each
 * step held 1.5 s; at `TEXT_SIZE` when it is set. Its coins show as the wallet opens, before the sync of the launch ends,
 * which keeps Save, Incremental Sync and Full Sync disabled while it runs: this waits for its end, as the iOS tests'
 * slower steps do (a tap on a disabled button does nothing, there as here).
 */
fun WalletUITest.launchTransferFixture(reset: Boolean = true, extra: List<String> = emptyList()) {
    launch(
        (if (reset) listOf("-UmbraUITestReset") else emptyList()) +
            listOf("-UmbraUITestTransferFixture", "-UmbraUITestNodeSeconds", "5", "-UmbraUITestStepPause", "1.5") + extra + textSizeArguments,
    )
    assertTrue("the transfer fixture's coins", el(fixtureToken).waitForExistence(30.0))
    val status = el("sync-status")
    val ended = poll(30.0) { status.exists && !status.label.contains("syncing") }
    assertTrue("the launch's sync ended: ${status.label}", ended)
}

/** Config: the node (the stand-in, answering as `path` says) and the proving material's source; saved and synced. */
fun WalletUITest.configureSending(path: String, material: String = "good") {
    assumeTrue("NODE_STAND_IN is not set: run scripts/app-stand-in-tests.sh", nodeStandIn.isNotEmpty())
    assumeTrue("MATERIAL_STAND_IN is not set: run scripts/app-stand-in-tests.sh", materialStandIn.isNotEmpty())
    setAddress("address-node", "$nodeStandIn$path")
    setAddress("address-material", "$materialStandIn/$material/")
    save(expect = "Saved and synced.")
    tab("Wallet")
}

/** A Config field emptied and typed. */
fun WalletUITest.setAddress(id: String, text: String) {
    tab("Config")
    val field = el(id)
    bring(field)
    centre(field)
    assertTrue(id, field.waitForExistence(10.0))
    field.tap()
    field.clearText()
    field.typeText(text)
    assertEquals(text, field.value)
}

/** The Send form filled with the fixture's recipient and `amount` of its token of type 0, then Review. */
fun WalletUITest.reviewTransfer(amount: String) {
    openSend()
    val review = el("send-review")
    assertTrue(review.waitForExistence(5.0))
    type("send-address", fixtureRecipient)
    type("send-amount", amount)
    review.tap()
    assertTrue("the review", el("review-amount").waitForExistence(5.0))
}

/** The material held, through the review's own download when it is missing. */
fun WalletUITest.materialFromTheReview() {
    // The review's "On this device" section, brought into view.
    val estimate = el("send-estimate")
    centre(estimate)
    val download = el("send-material-download")
    if (!download.exists) return
    centre(download)
    download.tap()
    val sendNow = el("send-now")
    assertTrue("the material downloaded from the review", poll(120.0) { !el("send-material-download").exists })
    centre(sendNow)
    assertTrue(sendNow.isEnabled)
}

/** A step's line: "Build: done; 120 ms; …". */
fun WalletUITest.stepLine(key: String): String {
    val step = el("transfer-step-$key")
    if (!step.exists) centre(step)
    return if (step.exists) step.label else "absent"
}

/**
 * Send now, a screenshot of each step while it runs (`shots`: the step keys to photograph), then the outcome. Every
 * step the sheet holds is in Compose's tree, drawn or not: where the iOS test swipes the sheet on until a step is
 * drawn, this only waits for it to run, then brings it into view for its screenshot.
 */
fun WalletUITest.sendNow(shots: List<String> = emptyList(), prefix: String = "", timeout: Double = 300.0): String {
    val sendNow = el("send-now")
    centre(sendNow)
    assertTrue("Send now", sendNow.isEnabled)
    sendNow.tap()
    for (key in shots) {
        val step = el("transfer-step-$key")
        if (poll(60.0) { step.exists && step.label.contains(": running") }) {
            bring(step)
            shot("${prefix}step-$key-running")
        } else {
            record("send.txt", "$prefix$key: not seen running (${if (step.exists) step.label else "absent"})")
        }
    }
    // The outcome shows at the top of the sheet, under the amount; the sheet scrolls back to it.
    val outcome = el("transfer-outcome")
    assertTrue("the outcome", outcome.waitForExistence(timeout))
    val steps = listOf("sync", "paths", "build", "root", "chain", "prove", "check", "verdict", "submit").map { el("transfer-step-$it") }.filter { it.exists }
        .map { it.label }
    record("send.txt", "${prefix}outcome\t${outcome.label}")
    for (s in steps) record("send.txt", "${prefix}step\t$s")
    // The hash the app showed, for a verifier outside it to compare with the transaction the stand-in received.
    val hash = el("transfer-hash")
    if (hash.exists) record("send.txt", "${prefix}shown\thash ${hash.label}")
    return outcome.label
}

/** The node's log as the stand-in wrote it: one request a line. */
fun WalletUITest.nodeRequests(): List<JsonObject> {
    val file = File(nodeLog)
    if (nodeLog.isEmpty() || !file.exists()) return emptyList()
    return file.readLines().mapNotNull { line -> runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() }
}

/** The submissions the stand-in received so far (its log runs over every test of a run: a test counts from its start). */
fun WalletUITest.submissions(): Int = nodeRequests().count { (it["method"] as? JsonPrimitive)?.content == "author_submitAndWatchExtrinsic" }

/** The validations the stand-in received so far. */
fun WalletUITest.validations(): Int =
    nodeRequests().count { ((it["params"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.content == "TaggedTransactionQueue_validate_transaction" }

/** The coin at `position` on the Wallet screen, its token's row opened: its line. */
fun WalletUITest.coinLine(position: Int): String {
    tab("Wallet")
    val token = el(fixtureToken)
    assertTrue(token.waitForExistence(10.0))
    val coin = el("coin-$position")
    if (!coin.exists) token.tap()
    bring(coin)
    return if (coin.exists) coin.label else "absent"
}

/** Incremental Sync, from the status's popover: on the transfer fixture, the heights that hold its transfers arrive. */
fun WalletUITest.fixtureSync() {
    openStatus()
    el("sync-incremental").tap()
    pause(1.5)
    if (el("sync-incremental").exists) closeStatus()
}

/** Details' Transfers sent, opened: its rows' labels, newest first. */
fun WalletUITest.transfersSent(): List<String> {
    tab("Details")
    openSection("transfers")
    val row = SemanticsMatcher("a transfer sent's row") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("transfer-sent-") == true }
    return compose.onAllNodes(row, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).map { label(it) }
}

/**
 * The placeholder the field `tag` shows while it is empty (XCUITest's `placeholderValue`): the text drawn inside it; null
 * when it shows none, or there is no such field.
 */
fun WalletUITest.placeholderOf(tag: String): String? {
    val text = SemanticsMatcher("a text") { it.config.getOrNull(SemanticsProperties.Text) != null }
    return compose.onAllNodes(text and hasAnyAncestor(hasTestTag(tag)) and notCovered, useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).firstOrNull()?.let { label(it) }
}

/** The threads stepper's label, "Threads: 8": its text, in the row `prover-threads` (iOS's `app.steppers[…].label`). */
private fun WalletUITest.threadsLabel(): String =
    Element("prover-threads", listOf((hasText("Threads: ", substring = true) and hasAnyAncestor(hasTestTag("prover-threads"))) to true)).label

/** The first text that starts with `prefix` (XCUITest's `label BEGINSWITH`). */
private fun WalletUITest.textStarting(prefix: String): WalletUITest.Element =
    Element(
        "a text starting \"$prefix\"",
        listOf(SemanticsMatcher("a text starting \"$prefix\"") { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(prefix) } == true } to true),
    )

// The stand-in server (`STAND_IN`), for the one test of a live wallet: `control`, `received`, `receivedMatching`,
// `useStandIn`, `configureStandIn` and `restore` are OpenChecksUITests.kt's, `openProver` ProverUITests.kt's.

class SendUITests : WalletUITest() {
    @Test
    fun testSendAccepted() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestPathsWait"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        assertTrue(el("review-coins").label, el("review-coins").label.contains("2 coins of 1,700,000"))
        assertTrue(el("review-change").label, el("review-change").label.contains("200,000"))
        // The material missing: said, and Send now waits for it.
        val material = el("send-material")
        centre(material)
        assertTrue(material.label, material.label.startsWith("The prover needs its proving material"))
        assertFalse(el("send-now").isEnabled)
        val estimate = el("send-estimate")
        assertTrue(estimate.label, estimate.label.startsWith("Sending proves 5 proofs on this device: not measured on this device yet"))
        record("send.txt", "review\t${estimate.label}\t${material.label}")
        shot("review-material-missing")
        materialFromTheReview()
        shot("review-ready")

        val outcome = sendNow(shots = listOf("build", "root", "prove", "verdict", "submit"))
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001."))
        // The hash under the outcome, read while the sheet shows its top; then the steps.
        val hash = el("transfer-hash").label
        assertTrue(hash, Regex("^[0-9a-f]{64}$").matches(hash))
        record("send.txt", "accepted\thash $hash")
        shot("accepted")
        for (key in listOf("paths", "build", "root", "prove", "verdict", "submit")) {
            assertTrue(stepLine(key), stepLine(key).contains(": done"))
        }
        assertTrue(stepLine("paths"), stepLine("paths").contains("1 sync for the paths of the coins and Dust the transfer uses"))
        assertTrue(stepLine("prove"), stepLine("prove").contains("5 proofs"))
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()

        // The coins it spent, pending; the record in Details.
        assertTrue(coinLine(3), coinLine(3).contains("sent, not seen yet"))
        assertTrue(coinLine(6), coinLine(6).contains("sent, not seen yet"))
        assertTrue(coinLine(1), coinLine(1).contains("unspent"))
        shot("wallet-pending")
        var rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("finalized") && rows[0].contains("height 1001") && rows[0].contains("hash $hash"))
        assertTrue(rows[0], rows[0].contains("coins 3 6") && rows[0].contains("change 200000"))
        record("send.txt", "details\t${rows[0]}")
        shot("details-transfers-sent")

        // The height that holds it arrives: the coins spent, the change a new coin.
        fixtureSync()
        assertTrue(coinLine(3), coinLine(3).contains("spent") && !coinLine(3).contains("unspent"))
        assertTrue(coinLine(6), coinLine(6).contains("spent") && !coinLine(6).contains("unspent"))
        val change = coinLine(7)
        assertTrue(change, change.contains("200,000"))
        record("send.txt", "arrived\t${coinLine(3)}\t$change")
        shot("wallet-spent-change")
        rows = transfersSent()
        assertTrue(rows[0], rows[0].contains("settled spent"))

        // A new launch: the record and the coins as they were.
        terminate()
        launchTransferFixture(reset = false)
        rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("hash $hash"))
        assertTrue(coinLine(3), coinLine(3).contains("spent") && !coinLine(3).contains("unspent"))
        record("send.txt", "relaunch\t${rows[0]}")

        // Full Sync drops what was synced on this device, the records with it; the fixture's chain is read again.
        openStatus()
        val full = el("sync-full")
        full.tap()
        assertTrue("the popover closed", full.waitForNonExistence(5.0))
        pause(2.0)
        rows = transfersSent()
        assertEquals("Full Sync drops the records", 0, rows.size)
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        record("send.txt", "full sync\tno transfer sent")

        // Logout deletes them with the rest; the fixture opened again holds none.
        logout()
        terminate()
        launchTransferFixture(reset = false)
        rows = transfersSent()
        assertEquals(0, rows.size)
        assertTrue(el("transfers-none").exists)
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        record("send.txt", "after logout\tno transfer sent")
        println(
            "SEND accepted: ${outcome.substringBefore(" Its coins")} hash $hash; ${submissions() - submitted} submission; coins 3 and 6 " +
                "sent, then spent with change coin 7 of 200,000 at a sync; the record kept over a relaunch, dropped by Full Sync, none after Logout",
        )
    }

    @Test
    fun testSendRefused() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture()
        configureSending("/taken-then-invalid")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(shots = listOf("submit"), prefix = "refused-")
        assertTrue(
            outcome,
            outcome.startsWith("The node refused the transaction: the node reports the transaction as invalid. No coin is marked spent."),
        )
        shot("refused-at-submission")
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        assertTrue(coinLine(6), coinLine(6).contains("unspent"))
        var rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("refused") && rows[0].contains("reason the node reports the transaction as invalid"))
        shot("details-refused")

        // Refused by the node's verdict: nothing submitted, no record.
        configureSending("/refuse")
        reviewTransfer(amount = "300000")
        val verdict = sendNow(prefix = "verdict-")
        assertTrue(verdict, verdict.startsWith("The node would refuse the transaction (invalid: Payment). Nothing was submitted"))
        assertTrue(stepLine("verdict"), stepLine("verdict").contains(": failed"))
        shot("refused-by-verdict")
        assertEquals("nothing more submitted", 1, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(1), coinLine(1).contains("unspent"))
        rows = transfersSent()
        assertEquals("no record for a transfer never submitted", 1, rows.size)
        println("SEND refused at the submission: $outcome Refused by the verdict: $verdict; 1 submission, 1 record (refused)")
    }

    /**
     * Decision 8 of spec 00105: the coins and the Dust chain the transfer uses wait for their paths, and every sync for
     * them fails. Step Paths fails after the bound's 3 syncs, the refusal naming what was not synced and why; nothing is
     * built, proved or submitted, no coin is marked and no record kept.
     */
    @Test
    fun testSendPathsCannotBeSynced() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestPathsWait", "-UmbraUITestPathsSyncFails"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "paths-fail-")
        assertTrue(outcome, outcome.startsWith("The coins this transfer uses could not be synced: "))
        assertTrue(outcome, Regex("the coin at position \\d+: its group was not read yet; ").containsMatchIn(outcome))
        assertTrue(outcome, outcome.contains("Dust chain 0: its Night record has no generation path at the sync's height"))
        assertTrue(outcome, outcome.contains("(after 3 syncs for the paths; the last failed: the fixture's sync for the paths fails)"))
        assertTrue(outcome, outcome.endsWith("Nothing was submitted."))
        assertTrue(stepLine("paths"), stepLine("paths").contains(": failed"))
        assertEquals("absent", stepLine("build"))
        shot("paths-cannot-be-synced")
        assertEquals("nothing submitted", 0, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        assertTrue(coinLine(6), coinLine(6).contains("unspent"))
        assertEquals("no record for a transfer never built", emptyList<String>(), transfersSent())
        record("send.txt", "paths cannot be synced\t$outcome")
        println("SEND paths cannot be synced: $outcome; nothing submitted, no record")
    }

    /**
     * The syncs for the paths all fail, but a message held during them makes what the transfer uses synced once applied
     * (`-UmbraUITestPathsHeldMessage`): the check after it finds nothing missing, and the transfer goes on. Android's
     * own (spec 00105, Decision 8: the last check is made with the held messages applied).
     */
    @Test
    fun testSendPathsSyncedByAHeldMessage() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestPathsWait", "-UmbraUITestPathsSyncFails", "-UmbraUITestPathsHeldMessage"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "paths-held-")
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001."))
        assertTrue(stepLine("paths"), stepLine("paths").contains("3 syncs for the paths of the coins and Dust the transfer uses"))
        assertTrue(stepLine("build"), stepLine("build").contains(": done"))
        assertEquals(1, submissions() - submitted)
        println("SEND paths synced by a held message: ${stepLine("paths")}; $outcome")
    }

    /**
     * Step Paths passes on its third sync; a message applied before step Build makes the paths wait again
     * (`-UmbraUITestPathsWaitAgain`): Build's draft has no sync left of the bound (3 for the draft, step Paths' counted),
     * and refuses. Android's own (spec 00105, Decision 8: up to 3 syncs a draft).
     */
    @Test
    fun testSendPathsBoundCountsStepPathsSyncs() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestPathsWait", "-UmbraUITestPathsSyncs", "3", "-UmbraUITestPathsWaitAgain"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "paths-bound-")
        val paths = stepLine("paths")
        assertTrue(paths, paths.contains("3 syncs for the paths of the coins and Dust the transfer uses"))
        assertTrue(outcome, outcome.startsWith("The transfer could not be built: "))
        assertTrue(outcome, outcome.contains("Dust chain 0: its Night record has no generation path at the sync's height (after 3 syncs for the paths)"))
        assertTrue(outcome, outcome.endsWith("Nothing was submitted."))
        assertEquals("nothing submitted", 0, submissions() - submitted)
        el("send-close").tap()
        assertEquals("no record for a transfer never built", emptyList<String>(), transfersSent())
        println("SEND paths bound across the steps: $paths; $outcome")
    }

    @Test
    fun testSendNodeDoesNotAnswer() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture()
        configureSending("/silent")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        var outcome = sendNow(prefix = "silent-")
        assertTrue(
            outcome,
            outcome.startsWith("The root could not be checked against the node: the node at $nodeStandIn/silent did not answer in 5 s."),
        )
        shot("node-silent")
        el("send-close").tap()
        val silent = outcome

        // A port where nothing listens.
        val closed = System.getenv("CLOSED_PORT") ?: "1"
        setAddress("address-node", "ws://127.0.0.1:$closed")
        save(expect = "Saved and synced.")
        reviewTransfer(amount = "1500000")
        outcome = sendNow(prefix = "unreachable-")
        assertTrue(
            outcome,
            outcome.startsWith("The root could not be checked against the node: the node at ws://127.0.0.1:$closed is unreachable."),
        )
        shot("node-unreachable")
        el("send-close").tap()
        val unreachable = outcome

        // A node that reads and validates, and never answers the submission.
        configureSending("/silent-submit")
        reviewTransfer(amount = "1500000")
        outcome = sendNow(prefix = "silent-submit-")
        assertTrue(
            outcome,
            outcome.startsWith("The node did not answer the submission: the node at $nodeStandIn/silent-submit did not answer in 5 s."),
        )
        shot("node-silent-at-submission")
        assertEquals("the one submission received, and never answered", 1, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        val rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("no answer"))
        shot("details-no-answer")
        println("SEND node silent: $silent | port closed: $unreachable | silent at the submission: ${outcome.substringBefore(" It may")}; 1 record (no answer)")
    }

    @Test
    fun testSendProofFails() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestProverRoom", "400"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "proof-fails-")
        // Android's words and the figure the app gives Android (`proofNeededMemory`), where iOS names an iPhone 13's.
        val needed = proofNeededMemory shr 20
        assertTrue(
            outcome,
            outcome.startsWith("The proof failed: Android leaves this app 400 MiB of memory and a proof needs about $needed MiB: nothing was proved."),
        )
        assertTrue(stepLine("prove"), stepLine("prove").contains(": failed"))
        shot("proof-fails")
        assertEquals(0, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        assertEquals(0, transfersSent().size)
        println("SEND proof refused: $outcome; nothing submitted, no record")
    }

    @Test
    fun testSendNeedsTheMaterial() {
        assumeTrue(sendingSkip, sendingStandIns)
        launchTransferFixture()
        configureSending("/accept", material = "missing")
        reviewTransfer(amount = "1500000")
        val download = el("send-material-download")
        centre(download)
        download.tap()
        val failed = textStarting("The download stopped")
        assertTrue("the download's failure", failed.waitForExistence(60.0))
        assertTrue(failed.label, failed.label.contains("dust/10/spend.prover"))
        assertFalse(el("send-now").isEnabled)
        record("send.txt", "material missing\t${failed.label}\t${el("send-material").label}")
        shot("material-missing")
        val missing = failed.label
        el("send-close").tap()
        setAddress("address-material", "$materialStandIn/good/")
        save(expect = "Saved and synced.")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        assertTrue(el("send-now").isEnabled)
        println("SEND material missing: $missing; from the good source, Send now enabled")
    }

    @Test
    fun testSendCancelDuringProof() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture()
        configureSending("/accept")
        // One thread, so the proofs last long enough to be cancelled while they run.
        openProver()
        val stepper = el("prover-threads")
        centre(stepper)
        for (i in 0 until 16) {
            if (threadsLabel().contains("Threads: 1")) break
            el("prover-threads-Decrement").tap()
        }
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val sendButton = el("send-now")
        centre(sendButton)
        sendButton.tap()
        val prove = el("transfer-step-prove")
        assertTrue("the proofs running", poll(60.0) { prove.exists && prove.label.contains(": running") })
        pause(2.0)
        val cancel = el("transfer-cancel")
        centre(cancel)
        cancel.tap()
        val cancelling = el("transfer-cancelling")
        assertTrue(cancelling.waitForExistence(5.0))
        assertTrue(cancelling.label, cancelling.label.startsWith("Cancelling: a proof cannot be stopped, so it is still ending."))
        record("send.txt", "cancelling\t${cancelling.label}")
        shot("cancel-during-proof")
        val outcome = el("transfer-outcome")
        assertTrue(outcome.waitForExistence(300.0))
        assertTrue(outcome.label, outcome.label.startsWith("Cancelled: the proof's result was discarded when it ended. Nothing was submitted"))
        shot("cancelled")
        assertEquals("nothing submitted", 0, submissions() - submitted)
        record("send.txt", "cancelled\t${outcome.label}")
        val cancelled = outcome.label
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))

        // The next transfer works. A cancelled proof's time is not kept: the review still has no time for the proofs.
        reviewTransfer(amount = "1500000")
        val estimate = el("send-estimate")
        centre(estimate)
        assertTrue(estimate.label, estimate.label.contains("not measured on this device yet"))
        val next = sendNow(prefix = "after-cancel-")
        assertTrue(next, next.startsWith("Accepted: finalized in block 1,001."))
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()

        // Now a proof was made here: the review times the next transfer's from it (one coin, no change: 3 proofs).
        reviewTransfer(amount = "300000")
        centre(estimate)
        assertTrue(estimate.label, estimate.label.startsWith("Sending proves 3 proofs on this device: about "))
        assertTrue(estimate.label, estimate.label.contains("for 5 proofs with 1 thread"))
        record("send.txt", "estimate after a proof\t${estimate.label}")
        shot("review-estimate")
        println("SEND cancelled: $cancelled Then: ${next.substringBefore(" Its coins")} Estimate: ${estimate.label.substringBefore(". A proof")}")
    }

    @Test
    fun testOpeningSendSyncs() {
        assumeTrue("STAND_IN is not set: run scripts/app-stand-in-tests.sh", standInServer.isNotEmpty())
        launch(fixture = false)
        configureStandIn(persist = false, follow = false)
        restore(publicPhrase)
        // UmbraDB's new route names: the iOS test counts `/mod-shielded/…`.
        val manifestsByHeight = "^/shielded/[0-9]+/manifest"
        val manifests = receivedMatching(manifestsByHeight)
        val latest = received("/shielded/manifest")

        // The sync, its manifest of the height held 4 s so the sheet can be read while it runs.
        control("mark", body = "opening Send: a sync, the shielded manifest of its height held 4 s")
        control("hold", body = """{"match":"^/shielded/[0-9]+/manifest","ms":4000,"times":1}""")
        openSend()
        val syncing = el("send-sync")
        assertTrue("the sync opening Send started", syncing.waitForExistence(20.0))
        assertTrue(syncing.label, el("send-sync").label.startsWith("Syncing"))
        shot("send-sync-running")
        val running = syncing.label
        assertTrue("the sync ended", syncing.waitForNonExistence(syncTimeout))
        assertFalse(el("send-sync-failed").label, el("send-sync-failed").exists)
        assertEquals("the manifest of the sync's height, once", 1, receivedMatching(manifestsByHeight) - manifests)
        assertEquals("no latest manifest", 0, received("/shielded/manifest") - latest)
        // No shielded token to offer. Unshielded tokens are read from the first sync, so the phrase's NIGHT, when it holds
        // some, is offered: as the first choice, which a shielded token would come before.
        val placeholder = placeholderOf("send-address")
        assertTrue(
            "no shielded token offered: ${placeholder ?: "no form"}",
            el("This wallet holds no shielded or unshielded token to send.").exists || placeholder == "mn_addr_preprod1…",
        )
        record("send.txt", "opening Send\ta sync: 1 manifest of its height, 0 latest")
        el("send-close").tap()

        // A sync that fails: said on the sheet with its reason.
        control("mark", body = "opening Send: every shielded request fails")
        control("fail", body = """{"prefix":"/shielded/"}""")
        try {
            openSend()
            val failed = el("send-sync-failed")
            assertTrue("the failure said on the sheet", failed.waitForExistence(syncTimeout))
            assertTrue(failed.label, failed.label.startsWith("The sync on opening Send failed: "))
            assertTrue(
                failed.label,
                failed.label.endsWith("Review uses what the last sync read; Send now syncs again first when that is more than 3 minutes old."),
            )
            record("send.txt", "opening Send, failing\t${failed.label}")
            shot("send-sync-failed")
            println("SEND opening Send: \"$running\", then a sync of 1 manifest of its height and 0 latest; failing: ${failed.label}")
            el("send-close").tap()
        } finally {
            control("clear")
        }
    }

    @Test
    fun testSendExpiredRoot() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        val validated = validations()
        launchTransferFixture()
        configureSending("/expired-root")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "expired-")
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001."))
        val note = el("transfer-note-0")
        bring(note)
        assertTrue(note.label, note.label.contains("invalid: Custom 241") && note.label.contains("It is built and proved again from a new sync."))
        assertTrue(stepLine("sync"), stepLine("sync").contains("a new sync, for new paths"))
        record("send.txt", "expired\t${note.label}")
        shot("expired-root-built-again")
        assertEquals("a verdict for each build", 2, validations() - validated)
        assertEquals(1, submissions() - submitted)
        println("SEND expired root: ${note.label} Then: ${outcome.substringBefore(" Its coins")} 2 validations, 1 submission")
    }

    // Spec 00105.

    /**
     * D4: the node fails the lookup of the block that holds the transaction, in words that read like a refusal: the
     * outcome is not known, the record says so (no answer), the coins stay marked.
     */
    @Test
    fun testSendBlockLookupFails() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture()
        configureSending("/header-error")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val outcome = sendNow(prefix = "header-error-")
        assertTrue(
            outcome,
            outcome.startsWith("The node took the transaction; whether the chain holds it is not known: the node did not give the block "),
        )
        assertTrue(outcome, outcome.contains("chain_getHeader: the node reports the transaction as invalid"))
        shot("block-lookup-fails")
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("sent, not seen yet"))
        assertTrue(coinLine(6), coinLine(6).contains("sent, not seen yet"))
        val rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("; no answer; "))
        record("send.txt", "block lookup fails\t${rows[0]}")
    }

    /**
     * D5: Cancel while the submission waits for the wallet's turn (the wallet's line held 10 s, as a sync holding the
     * wallet would): nothing submitted, the outcome cancelled, no coin marked, no record.
     */
    @Test
    fun testSendCancelWhileWaitingForTheWallet() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestWalletTurnPause", "10"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        val sendButton = el("send-now")
        centre(sendButton)
        sendButton.tap()
        val verdict = el("transfer-step-verdict")
        assertTrue("the verdict, then the wait for the wallet", poll(300.0) { verdict.exists && verdict.label.contains(": done") })
        val cancel = el("transfer-cancel")
        assertTrue("Cancel while the wallet's turn is waited for", cancel.waitForExistence(5.0))
        centre(cancel)
        cancel.tap()
        val outcome = el("transfer-outcome")
        assertTrue(outcome.waitForExistence(60.0))
        assertTrue(outcome.label, outcome.label.startsWith("Cancelled"))
        shot("cancel-at-the-wallets-turn")
        assertEquals("nothing submitted", 0, submissions() - submitted)
        record("send.txt", "cancelled at the wallet's turn\t${outcome.label}")
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        assertEquals("no record", 0, transfersSent().size)
    }

    /**
     * D6: each of a transfer's writes refused in turn, one launch each (`-UmbraUITestRefuseWrite`): the record before the
     * submission (nothing submitted, no record); the marks at the node's first status (accepted, the failure said, the
     * coins kept from another transfer while the app runs); the record's "submitted" (accepted, the failure said, the
     * marks kept over a relaunch).
     */
    @Test
    fun testSendWritesRefused() {
        assumeTrue(sendingSkip, sendingStandIns)
        val submitted = submissions()
        launchTransferFixture(extra = listOf("-UmbraUITestRefuseWrite", "record"))
        configureSending("/accept")
        reviewTransfer(amount = "1500000")
        materialFromTheReview()
        var outcome = sendNow(prefix = "refuse-record-")
        assertTrue(outcome, outcome.startsWith("The transfer's record could not be kept: the store refused the write"))
        assertTrue(outcome, outcome.endsWith("Nothing was submitted, and no coin is marked spent."))
        assertTrue(stepLine("submit"), stepLine("submit").contains(": failed"))
        shot("record-refused")
        assertEquals("nothing submitted", 0, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("unspent"))
        assertEquals("no record", 0, transfersSent().size)
        record("send.txt", "record refused\t$outcome")

        // The marks' write refused: they hold in memory while the app runs.
        launchTransferFixture(reset = false, extra = listOf("-UmbraUITestRefuseWrite", "marks"))
        reviewTransfer(amount = "1500000")
        outcome = sendNow(prefix = "refuse-marks-")
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001."))
        assertTrue(outcome, outcome.contains("The marks on what it spends could not all be saved (the store refused the write"))
        shot("marks-refused")
        assertEquals(1, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(3), coinLine(3).contains("sent, not seen yet"))
        assertTrue(coinLine(6), coinLine(6).contains("sent, not seen yet"))
        // Not offered again while the app runs: the same amount is more than the form can send now.
        openSend()
        type("send-address", fixtureRecipient)
        type("send-amount", "1500000")
        el("send-review").tap()
        val problem = el("send-problem")
        assertTrue("the coins not offered", problem.waitForExistence(5.0))
        assertTrue(problem.label, problem.label.startsWith("The wallet can send "))
        record("send.txt", "marks refused, sending again\t${problem.label}")
        el("send-close").tap()
        var rows = transfersSent()
        assertEquals(rows.toString(), 1, rows.size)
        assertTrue(rows.firstOrNull() ?: "", rows[0].contains("; finalized; "))
        record("send.txt", "marks refused\t$outcome")

        // The record's "submitted" refused: the marks were written, and hold over a relaunch. (The last launch's marks
        // were never written: its coins are free again, and coin 1 pays this one.)
        launchTransferFixture(reset = false, extra = listOf("-UmbraUITestRefuseWrite", "status"))
        reviewTransfer(amount = "300000")
        outcome = sendNow(prefix = "refuse-status-")
        assertTrue(outcome, outcome.startsWith("Accepted: finalized in block 1,001."))
        assertTrue(outcome, outcome.contains("Its record could not be updated to submitted (the store refused the write"))
        shot("status-refused")
        assertEquals(2, submissions() - submitted)
        el("send-close").tap()
        assertTrue(coinLine(1), coinLine(1).contains("sent, not seen yet"))
        record("send.txt", "status refused\t$outcome")
        launchTransferFixture(reset = false)
        // Marked still, or spent by the launch's sync where the height that holds it arrives (which spends marked coins
        // only): not offered.
        val line = coinLine(1)
        assertTrue(line, line.contains("sent, not seen yet") || line.endsWith(", spent"))
        rows = transfersSent()
        assertEquals(rows.toString(), 2, rows.size)
        assertTrue(rows.joinToString(" | "), rows.all { it.contains("; finalized; ") })
    }
}
