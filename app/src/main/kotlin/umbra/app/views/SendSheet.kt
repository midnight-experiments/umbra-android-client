// The Send sheet: the web wallet's form (`sendSheet` in `src/ui/main.ts`): the token with what can be sent now, the
// address to send to, the amount with Max, and Review, which checks them. The token chosen gives the transfer's kind:
// a shielded token's coins go to a shielded address; an unshielded token's outputs (NIGHT and others, marked
// "unshielded") go to an unshielded address, and are offered only while the Wallet screen's switch has the wallet read
// them: with it off the form says so, and Send never turns it on. Beside a shielded address, a button opens the app's
// fixed address book (`AddressBook` in the library), which holds shielded addresses only: the entries of the wallet's
// network but its own address, each its name and its address shortened; a choice puts the whole address in the field,
// in place of what it held. With no entry left, no button. Nothing is added to the book, changed or removed in the app.
// Opening the sheet starts a sync (specification 00072, FR-013): the form says so while it runs, Review waits for it,
// and a sync that failed is said with its reason (Send now then syncs first when the last sync that passed is over 3
// minutes old). The review shows the figures that need no proof (the amount, where it goes, the coins or outputs the
// transfer would spend and the change back to the wallet) and what sending will take on this device: the number of
// proofs and a time for them from the last proof made here, or that none was made yet. The prover's material must be
// held first: the review says so and downloads it (from Config's source) before Send now can be pressed; a node must be
// set in Config, where the transfer is submitted. With an external proof server set in Config, the review says the
// proofs are made there, which is given the coins' secret keys (a shielded transfer) and the Dust secret key, and asks
// for no material.
//
// Send now runs the transfer (`TransferModel`): each step (sync when needed, build, the root or, for an unshielded
// transfer, the chain against the node, prove, for an unshielded transfer the check before the node, the node's
// verdict, submit) with its state, its time and what it found; the transaction's hash once proved; then the outcome and
// the record kept. A proof cannot be stopped: Cancel during the proofs says the proof is still ending, and its result is
// discarded. While a transfer runs the sheet cannot be closed (Close is off, Back does nothing), so a second one cannot
// start.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/SendSheet.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import umbra.wallet.AddressBookEntry
import umbra.wallet.ProvingState
import umbra.wallet.WalletView
import umbra.wallet.addressBookEntries
import umbra.wallet.amountTyped

@Composable
fun SendSheet() {
    val model = LocalModel.current
    val transfer = LocalTransfer.current
    val scheme = LocalScheme.current
    // Whether the address book's list is open.
    var bookOpen by remember { mutableStateOf(false) }
    // The sheet's appearance, once an opening: the activity made again (a rotation) keeps the transfer shown.
    var appeared by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!appeared) {
            appeared = true
            transfer.reset()
        }
    }
    // Back closes the sheet as Close does, and does nothing while a transfer runs.
    BackHandler { if (!transfer.running) model.sheet = null }
    val title = if (transfer.running || transfer.outcome != null) "Sending" else if (model.send.reviewing) "Review" else "Send"
    SheetFrame(title, leading = { BarButton("Close", tag = "send-close", enabled = !transfer.running) { model.sheet = null } }) {
        val view = model.view
        if (view != null) {
            val review = model.send.review
            if (review != null && (transfer.running || transfer.outcome != null)) {
                sending(review)
            } else if (model.send.reviewing && review != null) {
                reviewForm(review)
            } else {
                form(view, onBook = { bookOpen = true })
            }
        }
    }
    if (bookOpen) {
        val view = model.view
        if (view != null) {
            Overlay {
                CompositionLocalProvider(LocalScheme provides scheme) {
                    AddressBookList(
                        entries = addressBookEntries(ownAddress = view.addresses.shielded, network = view.network),
                        choose = { model.send = model.send.copy(address = it.address) },
                        close = { bookOpen = false },
                    )
                }
            }
        }
    }
}

/** The wallet reads no unshielded token while the Wallet screen's switch is off: the form says so, once. */
@Composable
private fun unshieldedOff(view: WalletView) {
    if (view.unshielded == null && view.addresses.unshielded != null) {
        Text(
            "Unshielded tokens (NIGHT and others) are not read, so they are not offered here: the switch of the Wallet screen's " +
                "Unshielded tokens section turns their reading on.",
            Modifier.testTag("send-unshielded-off"),
            style = Fonts.footnote,
            color = LocalScheme.current.secondary,
        )
    }
}

@Composable
private fun form(view: WalletView, onBook: () -> Unit) {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    val types = sendChoices(view)
    val chosen = if (model.send.type in types) model.send.type else types.firstOrNull() ?: ""
    val unshielded = choiceOf(chosen).kind == SendKind.unshielded
    // The address book's entries this wallet is offered: of its network (the one the address is checked against), not
    // its own address. The book holds shielded addresses: it is offered for a shielded token only.
    val book = if (unshielded) emptyList() else addressBookEntries(ownAddress = view.addresses.shielded, network = view.network)
    // The note on unshielded tokens not read, under the form: a footer only when there is one, so no empty room shows.
    val off: (@Composable () -> Unit)? = if (view.unshielded == null && view.addresses.unshielded != null) ({ unshieldedOff(view) }) else null
    if (types.isEmpty()) {
        FormList {
            syncState()
            // With the switch off the wallet does not know its unshielded tokens: the note under this says so.
            FormSection(footer = off) {
                Text(
                    if (view.unshielded == null) "This wallet holds no shielded token to send." else "This wallet holds no shielded or unshielded token to send.",
                    color = scheme.secondary,
                )
            }
        }
        return
    }
    LaunchedEffect(types) {
        if (model.send.type !in types) model.send = model.send.copy(type = types[0])
    }
    FormList {
        syncState()
        FormSection {
            PickerRow(
                title = "Token",
                options = types.map { choice ->
                    val t = choiceToken(choice)
                    val kind = if (choiceOf(choice).kind == SendKind.unshielded) " (unshielded)" else ""
                    choice to "${t.symbol}$kind: ${units(availableOf(view, choice = choice), t.decimals)} available"
                },
                selection = chosen,
                onSelect = { model.send = model.send.copy(type = it) },
                tag = "send-token",
            )
        }
        FormSection(
            header = { Text(if (unshielded) "To (an unshielded address)" else "To (a shielded address)", Modifier.testTag("send-address-label")) },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // One line that scrolls: a field that wraps an address breaks it where it wraps.
                FieldBox(
                    value = model.send.address,
                    onValueChange = { model.send = model.send.copy(address = it) },
                    placeholder = if (unshielded) "${unshieldedAddressPrefix(view.network)}1…" else "mn_shield-addr_${view.network}1…",
                    modifier = Modifier.weight(1f),
                    tag = "send-address",
                    style = Fonts.callout.mono(),
                    bordered = false,
                )
                if (book.isNotEmpty()) {
                    ActionButton(
                        "",
                        Modifier.semantics { contentDescription = "Address book" },
                        tag = "send-address-book",
                        look = ButtonLook.bordered,
                        wide = false,
                        hint = "Puts one of the app's named addresses in the field.",
                        icon = Icons.Outlined.Book,
                    ) { onBook() }
                }
            }
        }
        FormSection(header = { Text("Amount") }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // The decimal keyboard shows the region's separator, a comma in many: it is written as a dot.
                FieldBox(
                    value = model.send.amount,
                    onValueChange = { model.send = model.send.copy(amount = amountTyped(it)) },
                    placeholder = "0",
                    modifier = Modifier.weight(1f),
                    tag = "send-amount",
                    style = Fonts.title3.digits(),
                    keyboardType = KeyboardType.Decimal,
                    bordered = false,
                )
                ActionButton("Max", tag = "send-max", look = ButtonLook.bordered, wide = false) { model.sendMax() }
            }
        }
        // Under Review, so that the form above it keeps its place with the switch off.
        FormSection(footer = off) {
            ActionButton(
                if (model.reviewWaiting) "Review, after the sync…" else "Review",
                tag = "send-review",
                look = ButtonLook.prominent,
                enabled = !model.reviewWaiting,
                large = true,
                wide = true,
            ) { model.reviewSend() }
            Text(
                "Review checks the transfer and shows the ${if (unshielded) "outputs" else "coins"} it would spend. Nothing is sent.",
                style = Fonts.footnote,
                color = scheme.secondary,
            )
            if (model.send.problem.isNotEmpty()) {
                Text(model.send.problem, Modifier.testTag("send-problem"), style = Fonts.callout, color = Color(0.75f, 0.2f, 0.23f))
            }
        }
    }
}

/** The sync opening the sheet started: running, or failed with its reason; nothing once it passed. */
@Composable
private fun syncState() {
    val model = LocalModel.current
    if (model.sendSyncing) {
        FormSection {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp), color = LocalScheme.current.secondary, strokeWidth = 2.dp)
                Text(
                    "Syncing: a transfer is built from what this sync reads, and Review waits for it.",
                    Modifier.testTag("send-sync"),
                    style = Fonts.callout,
                )
            }
        }
    } else {
        model.sendSyncFailure?.let { failure ->
            FormSection {
                Text(
                    "The sync on opening Send failed: ${clause(failure)}. Review uses what the last sync read; Send now syncs again first " +
                        "when that is more than 3 minutes old.",
                    Modifier.testTag("send-sync-failed"),
                    style = Fonts.callout,
                    color = Brand.danger,
                )
            }
        }
    }
}

// The review.

/** The amount and its token, large. */
@Composable
private fun amount(review: SendReview) {
    val t = review.token
    Row(
        Modifier.testTag("review-amount").semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Every digit, on as many lines as it takes.
        Text(
            reviewUnits(review.amount, t.decimals),
            Modifier.alignByBaseline().weight(1f, fill = false),
            style = TextStyle(fontSize = 34.sp, lineHeight = 41.sp, fontWeight = FontWeight.SemiBold).digits(),
        )
        Text(t.symbol, Modifier.alignByBaseline(), style = Fonts.title3)
    }
}

@Composable
private fun figures(review: SendReview, withAmount: Boolean = true) {
    val t = review.token
    if (review.kind == SendKind.unshielded) {
        FormSection {
            if (withAmount) amount(review)
            PairRow(name = "To", value = shortAddress(review.to), mono = true)
            PairRow(
                name = "Outputs spent",
                value = "${plural(review.outputs.size, "output")} of ${reviewUnits(review.outputs.fold("0") { sum, output -> addDecimal(sum, output.value) }, t.decimals)}",
                valueID = "review-outputs",
            )
            PairRow(name = "Change back to this wallet", value = review.change?.let { reviewUnits(it, t.decimals) } ?: "none", valueID = "review-change")
            PairRow(name = "Outputs synced to", value = "height ${int(review.rootHeight)}")
            PairRow(name = "Signed with", value = "this wallet's unshielded key")
        }
    } else {
        FormSection {
            if (withAmount) amount(review)
            PairRow(name = "To", value = shortAddress(review.to), mono = true)
            PairRow(
                name = "Coins spent",
                value = "${plural(review.inputs.size, "coin")} of ${reviewUnits(review.inputs.fold("0") { sum, input -> addDecimal(sum, input.value) }, t.decimals)}",
                valueID = "review-coins",
            )
            PairRow(name = "Change back to this wallet", value = review.change?.let { reviewUnits(it, t.decimals) } ?: "none", valueID = "review-change")
            PairRow(name = "Root stated", value = "of height ${int(review.rootHeight)}")
        }
    }
}

@Composable
private fun reviewForm(review: SendReview) {
    val model = LocalModel.current
    val prover = LocalProver.current
    val transfer = LocalTransfer.current
    val scheme = LocalScheme.current
    val t = review.token
    val node = trimmingSpaces(model.config.node)
    val server = model.config.proofServerInUse
    // At a proof server the proving material is not needed, nor its download waited for.
    val ready = (server != null || (prover.complete && !prover.downloading)) && node.isNotEmpty()
    FormList {
        figures(review)
        FormSection(header = { Text(if (review.kind == SendKind.unshielded) "The outputs it would spend" else "The coins it would spend") }) {
            if (review.kind == SendKind.unshielded) {
                review.outputs.forEachIndexed { i, output ->
                    key(i) { PairRow(name = "Output ${int(output.outputNo)} of ${output.intentHash.take(12)}…", value = reviewUnits(output.value, t.decimals)) }
                }
            } else {
                for (input in review.inputs) {
                    key(input.position) { PairRow(name = "Coin at position ${int(input.position)}", value = reviewUnits(input.value, t.decimals)) }
                }
            }
        }
        FormSection(header = { Text(if (server == null) "On this device" else "At the proof server") }) {
            Text(estimateText(review, prover, server), Modifier.testTag("send-estimate"), style = Fonts.callout)
            if (server == null && !prover.complete) material()
            if (node.isEmpty()) {
                Text(
                    "No node is set: a transfer is submitted to the node set in Config.",
                    Modifier.testTag("send-no-node"),
                    style = Fonts.callout,
                    color = Brand.danger,
                )
            }
        }
        FormSection {
            ActionButton("Send now", tag = "send-now", look = ButtonLook.prominent, enabled = ready, large = true, wide = true) {
                transfer.send(review, node = node)
            }
            Text(
                "Send now builds the transfer, proves it ${if (server == null) "on this device" else "at the proof server"} and submits it to " +
                    "${if (node.isEmpty()) "the node" else node}. Once the node takes it, it cannot be undone.",
                style = Fonts.footnote,
                color = scheme.secondary,
            )
            ActionButton("Back to the form", tag = "send-back") { model.cancelReview() }
        }
    }
}

/**
 * The proofs the transfer takes and their time on this device, from the last proof made here; or, with a proof server
 * set, where they are made.
 */
private fun estimateText(review: SendReview, prover: ProverModel, server: String?): String {
    // One proof a coin spent, one a new coin (the payment, the change), one for the Dust spend that pays the fee; an
    // unshielded transfer's outputs need none (they are signed), so it has the Dust spend's alone.
    val proofs = if (review.kind == SendKind.unshielded) 1 else review.inputs.size + (if (review.change == null) 1 else 2) + 1
    if (server != null) {
        // An unshielded transfer's one proof is its Dust spend's: its outputs are signed on this device, and the
        // unshielded key is not sent.
        return if (review.kind == SendKind.unshielded) {
            "Sending proves ${plural(proofs, "proof")} at the proof server $server, which is given the Dust secret key: it should be your own."
        } else {
            "Sending proves ${plural(proofs, "proof")} at the proof server $server, which is given the coins' secret keys and the " +
                "Dust secret key: it should be your own."
        }
    }
    val head = "Sending proves ${plural(proofs, "proof")} on this device"
    val e = prover.estimate(proofs = proofs)
        ?: return "$head: not measured on this device yet. Details, Prover, proves the test transactions and times them."
    return "$head: about ${ms(e.seconds * 1000)}, from the last proof made here (${e.from.label}: ${ms(e.from.seconds * 1000)} for " +
        "${plural(e.from.proofs, "proof")} with ${plural(e.from.threads, "thread")}). A proof cannot be stopped once started."
}

/** The material missing: what it is, and its download from Config's source. */
@Composable
private fun material() {
    val model = LocalModel.current
    val prover = LocalProver.current
    Text(
        "The prover needs its proving material before a transfer can be proved: 12 public files (29.9 MB), downloaded once from " +
            "${model.config.materialSource} and checked. ${prover.heldCount} of 12 are held.",
        Modifier.testTag("send-material"),
        style = Fonts.callout,
        color = Brand.danger,
    )
    if (prover.downloading) {
        LinearProgressIndicator(
            progress = { (prover.received.toDouble() / maxOf(prover.total, 1L).toDouble()).toFloat() },
            modifier = Modifier.fillMaxWidth(),
            color = LocalScheme.current.tint,
        )
    }
    ActionButton(
        if (prover.downloading) "Downloading…" else "Download the proving material",
        tag = "send-material-download",
        look = ButtonLook.bordered,
        enabled = !prover.downloading,
        wide = false,
    ) { model.launch { prover.download(config.materialSource) } }
    if (prover.downloadFailed) Text(prover.downloadNote, style = Fonts.footnote, color = Brand.danger)
}

// The transfer under way, and its outcome.

/**
 * The transfer under way: the amount, then what it stands at (Cancel while it runs, its outcome once ended), its steps,
 * what happened between them, and the rest of its figures. When it ends the sheet scrolls back to its outcome.
 */
@Composable
private fun sending(review: SendReview) {
    val transfer = LocalTransfer.current
    val scroll = rememberScrollState()
    LaunchedEffect(transfer.outcome) {
        if (transfer.outcome != null) scroll.animateScrollTo(0)
    }
    FormList(scroll = scroll) {
        FormSection {
            amount(review)
            status()
        }
        FormSection(header = { Text("Steps") }) {
            for (step in transfer.steps) key(step.id) { stepRow(step) }
        }
        if (transfer.notes.isNotEmpty()) {
            FormSection {
                transfer.notes.forEachIndexed { i, note ->
                    Text(note, Modifier.testTag("transfer-note-$i"), style = Fonts.callout, color = Brand.warning)
                }
            }
        }
        figures(review, withAmount = false)
    }
}

/** The proved transaction's hash, once the proofs are made: what the node and Transfers sent name it by. */
@Composable
private fun hashRow() {
    val hash = LocalTransfer.current.hash ?: return
    Column(
        Modifier.fillMaxWidth().clearAndSetSemantics {
            contentDescription = hash
            testTag = "transfer-hash"
        },
    ) {
        PairRow(name = "Transaction hash", value = hash, mono = true, long = true)
    }
}

/** Cancel while the transfer runs (not once it is submitted), or the outcome, the hash and the record once it ended. */
@Composable
private fun status() {
    val model = LocalModel.current
    val transfer = LocalTransfer.current
    val prover = LocalProver.current
    val scheme = LocalScheme.current
    if (transfer.running) {
        if (transfer.cancelling) {
            val proving = transfer.proving
            val atServer = proving != null && prover.requests.firstOrNull { it.id == proving }?.server != null
            Text(
                when {
                    atServer -> "Cancelling: the proof server's requests are cancelled, and nothing is submitted."
                    proving != null ->
                        "Cancelling: a proof cannot be stopped, so it is still ending. Its result is discarded when it ends, and nothing is submitted."
                    else -> "Cancelling: the transfer stops before its next step."
                },
                Modifier.testTag("transfer-cancelling"),
                style = Fonts.callout,
            )
        } else if (transfer.steps.lastOrNull()?.key != TransferStep.Key.submit) {
            ActionButton("Cancel", tag = "transfer-cancel", destructive = true) { transfer.cancel() }
        }
        Text("The sheet stays open while the transfer runs.", style = Fonts.footnote, color = scheme.secondary)
        hashRow()
    } else {
        val outcome = transfer.outcome ?: return
        outcomeText(outcome)
        hashRow()
        transfer.record?.let { record ->
            Text(
                "Kept in Details, Transfers sent: ${record.status.rawValue}${record.height?.let { ", height ${int(it)}" } ?: ""}.",
                Modifier.testTag("transfer-record"),
                style = Fonts.footnote,
                color = scheme.secondary,
            )
        }
        ActionButton("Back to the form", tag = "transfer-back") {
            transfer.reset()
            model.cancelReview()
        }
    }
}

@Composable
private fun outcomeText(outcome: TransferOutcome) {
    val tone = when (outcome) {
        is TransferOutcome.accepted -> Brand.success
        TransferOutcome.cancelled, is TransferOutcome.unknown -> Brand.warning
        is TransferOutcome.refused, is TransferOutcome.failed -> Brand.danger
    }
    Text(outcome.text, Modifier.testTag("transfer-outcome"), style = Fonts.callout.weight(FontWeight.Medium), color = tone)
}

@Composable
private fun stepRow(step: TransferStep) {
    val transfer = LocalTransfer.current
    val prover = LocalProver.current
    val scheme = LocalScheme.current
    val state = stateText(step, transfer)
    // TalkBack and the UI tests read a step as one line: its name, state, time and note.
    Column(
        Modifier.fillMaxWidth().clearAndSetSemantics {
            contentDescription = "${step.name}: $state${step.ms?.let { "; ${ms(it)}" } ?: ""}; ${step.note}"
            testTag = "transfer-step-${step.key.rawValue}"
        },
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(step.name, Modifier.weight(1f), style = Fonts.callout)
            step.ms?.let {
                Text(ms(it), style = Fonts.caption.digits(), color = scheme.secondary)
                Spacer(Modifier.width(8.dp))
            }
            Badge(state, tone(step))
        }
        val id = transfer.proving
        val r = if (step.key == TransferStep.Key.prove && step.state == TransferStep.State.running && id != null) {
            prover.requests.firstOrNull { it.id == id }
        } else {
            null
        }
        if (r != null) {
            Text(
                if (r.server != null) {
                    if (r.state == ProvingState.waiting) "waiting for the prover" else if (r.cancelling) "cancelling the proof server's requests" else "proving at the proof server"
                } else {
                    "${if (r.state == ProvingState.waiting) "waiting for the prover" else if (r.cancelling) "still ending, its result to be discarded" else "proving"} · " +
                        plural(r.threads, "thread")
                },
                style = Fonts.caption,
                color = scheme.secondary,
            )
        }
        if (step.note.isNotEmpty()) {
            Text(step.note, style = Fonts.caption, color = if (step.state == TransferStep.State.failed) Brand.danger else scheme.secondary)
        }
    }
}

private fun stateText(step: TransferStep, transfer: TransferModel): String = when (step.state) {
    TransferStep.State.waiting -> "waiting"
    TransferStep.State.running -> if (step.key == TransferStep.Key.prove && transfer.cancelling) "cancelling" else "running"
    TransferStep.State.done -> "done"
    TransferStep.State.failed -> "failed"
    TransferStep.State.skipped -> "cancelled"
}

private fun tone(step: TransferStep): Tone = when (step.state) {
    TransferStep.State.done -> Tone.success
    TransferStep.State.failed -> Tone.danger
    TransferStep.State.skipped -> Tone.warning
    TransferStep.State.waiting, TransferStep.State.running -> Tone.plain
}

/**
 * The address book's list, over the Send sheet: each entry offered, its name and its address shortened; a tap gives the
 * entry to `choose` and closes the list. It only reads the book.
 */
@Composable
private fun AddressBookList(entries: List<AddressBookEntry>, choose: (AddressBookEntry) -> Unit, close: () -> Unit) {
    BackHandler(onBack = close)
    val scheme = LocalScheme.current
    SheetFrame("Address book", leading = { BarButton("Close", tag = "address-book-close") { close() } }) {
        FormList {
            FormSection(
                footer = {
                    Text(
                        "Named addresses that come with the app. A choice puts its whole address in the field To; none can be added or " +
                            "changed here.",
                    )
                },
            ) {
                for (entry in entries) {
                    key(entry.name) {
                        // TalkBack reads the name, then the address shortened.
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .testTag("address-book-" + entry.name.lowercase().split(" ").filter { it.isNotEmpty() }.joinToString("-"))
                                .clickable(role = Role.Button, onClickLabel = "Puts this address in the field To.") {
                                    choose(entry)
                                    close()
                                }
                                .clearAndSetSemantics {
                                    contentDescription = entry.name
                                    stateDescription = shortAddress(entry.address)
                                },
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(entry.name, color = scheme.primary)
                            Text(shortAddress(entry.address), style = Fonts.footnote.mono(), color = scheme.secondary)
                        }
                    }
                }
            }
        }
    }
}
