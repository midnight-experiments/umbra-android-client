// The prover on this device, in Details (`ProverSection`), and the proving material's source, in Config
// (`MaterialSourceField`).
//
// The Prover section, folded as every section of Details is (`FoldingSection`, key `prover`) and opened by a tap on its
// header: the proving material (how many of its 12 files are held, 29.9 MB, where they came from; Download, with its
// progress, and Delete), the number of threads a proof takes, and "Prove the test transactions", which proves the two
// synthetic transactions bundled with the app (made-up keys; a Zswap transfer of 3 proofs, then a Dust spend of 1) and
// shows, for each, its state, the time the proofs took, the threads, the app's peak memory during them (the whole
// process's: what an earlier proof left allocated counts too), the room Android reported for the app, and the proved
// transaction's hash. A proof under way can be cancelled: it cannot be stopped, so its result is discarded when it ends.
// Nothing is sent: a proved test transaction holds only made-up keys' coins and fits no network's ledger. Logout leaves
// the material on the device: it is public and not the wallet's. With an external proof server set in Config, the
// section says a transfer is proved there and not on this device (the test transactions still run here), and a
// transfer's request shows the server's figures in place of the device's.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/ProverSection.swift.

package umbra.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.Locale
import umbra.wallet.MaterialStore
import umbra.wallet.Prover
import umbra.wallet.ProvingRequest
import umbra.wallet.ProvingState

@Composable
fun ProverSection() {
    val prover = LocalProver.current
    val server = LocalModel.current.config.proofServerInUse
    FoldingSection(key = "prover", header = { Text("Prover") }, content = {
        Text(
            "The ledger's own prover runs on this device" +
                (if (server == null) ": a transfer's proofs are made here and its secrets never leave it." else ".") +
                " It needs the proving material, 12 public files (${bytes(prover.totalSize)}), downloaded once and checked against the " +
                "hashes the ledger expects.",
            style = Fonts.footnote,
            color = LocalScheme.current.secondary,
        )
        if (server != null) {
            Text(
                "Config sets a proof server, $server: a transfer is proved there, from the coins' secret keys, and not on this device. " +
                    "The test transactions below still run on this device.",
                Modifier.testTag("prover-at-server"),
                style = Fonts.footnote,
                color = Brand.warning,
            )
        }
        material()
        threads()
        tests()
    })
}

// The material.

@Composable
private fun material() {
    val model = LocalModel.current
    val prover = LocalProver.current
    val scheme = LocalScheme.current
    PairRow(
        name = "Proving material",
        value = if (prover.complete) "${prover.heldCount} of 12 files, ${bytes(prover.totalSize)}" else "${prover.heldCount} of ${prover.files.size} files held",
        valueID = "prover-material",
    )
    prover.origin?.let { PairRow(name = "Downloaded from", value = it, mono = true, long = true) }
    if (prover.downloading) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            LinearProgressIndicator(
                progress = { (prover.received.toDouble() / maxOf(prover.total, 1L).toDouble()).toFloat() },
                modifier = Modifier.fillMaxWidth().testTag("prover-download-bar"),
                color = scheme.tint,
            )
            Text(
                "Downloading from ${model.config.materialSource}: ${bytes(prover.received)} of ${bytes(prover.total)}",
                style = Fonts.caption.digits(),
                color = scheme.secondary,
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ActionButton(
            if (prover.complete) "Downloaded" else "Download",
            tag = "prover-download",
            look = ButtonLook.prominent,
            enabled = !(prover.downloading || prover.complete || prover.busy),
            wide = false,
        ) { model.launch { prover.download(config.materialSource) } }
        ActionButton(
            "Delete",
            tag = "prover-delete",
            look = ButtonLook.bordered,
            enabled = !(prover.downloading || prover.heldCount == 0 || prover.busy),
            wide = false,
            destructive = true,
        ) { prover.deleteMaterial() }
    }
    if (prover.downloadNote.isNotEmpty()) {
        Text(
            prover.downloadNote,
            Modifier.testTag("prover-download-note"),
            style = Fonts.footnote,
            color = if (prover.downloadFailed) Brand.danger else scheme.secondary,
        )
    }
    Text("From ${model.config.materialSource}, set in Config.", style = Fonts.caption, color = scheme.secondary)
}

// The threads.

@Composable
private fun threads() {
    val prover = LocalProver.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        StepperRow(
            value = prover.threads.toLong(),
            range = 1L..Prover.maxThreads.toLong(),
            onChange = { prover.setThreads(it.toInt()) },
            tag = "prover-threads",
            enabled = !prover.busy,
        ) {
            Text("Threads: ${prover.threads}", style = Fonts.callout.digits())
        }
        Text(
            "The default is this device's processor count, at most 8 (${Prover.defaultThreads} here). More threads prove faster; the memory " +
                "a proof takes stays about the same.",
            style = Fonts.caption,
            color = LocalScheme.current.secondary,
        )
    }
}

// The test transactions.

@Composable
private fun tests() {
    val prover = LocalProver.current
    ActionButton(
        "Prove the test transactions",
        tag = "prover-prove-tests",
        look = ButtonLook.bordered,
        enabled = !(!prover.complete || prover.busy || prover.downloading),
        wide = false,
    ) { prover.proveTestTransactions() }
    Text(
        "Two synthetic transactions made from made-up keys, proved one after the other: a Zswap transfer (3 proofs) and a Dust spend " +
            "(1 proof). Nothing is sent.",
        style = Fonts.caption,
        color = LocalScheme.current.secondary,
    )
    for ((i, r) in prover.requests.withIndex().reversed()) {
        key(r.id) {
            row(r, i)
            if (r.state == ProvingState.proving && !r.cancelling) {
                ActionButton("Cancel this proof", tag = "prover-cancel-$i", style = Fonts.caption) { prover.cancel(r.id) }
            }
        }
    }
}

@Composable
private fun row(r: ProvingRequest, i: Int) {
    val scheme = LocalScheme.current
    // TalkBack and the UI tests read a request as one line: its state and figures.
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = summary(r)
                testTag = "prover-request-$i"
            },
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(r.label, Modifier.weight(1f), style = Fonts.callout)
            Badge(stateText(r), tone(r))
        }
        val seconds = r.seconds
        val server = r.server
        if (server != null) {
            val calls = r.serverCalls
            Text(
                "At the proof server $server" + (
                    if (seconds != null && calls.isNotEmpty()) {
                        ": ${plural(calls.size, "proof")} in ${ms(seconds * 1000)}, ${bytes(calls.sumOf { it.up })} sent, " +
                            "${bytes(calls.sumOf { it.down })} received"
                    } else {
                        ""
                    }
                    ),
                style = Fonts.caption.digits(),
                color = scheme.secondary,
            )
        } else if (seconds != null && (r.state != ProvingState.failed || r.proved != null)) {
            Text("${ms(seconds * 1000)} · ${plural(r.threads, "thread")} · the app's peak ${mebibytes(r.peakFootprint)}", style = Fonts.caption.digits())
        } else if (r.state == ProvingState.waiting || r.state == ProvingState.proving) {
            Text(plural(r.threads, "thread"), style = Fonts.caption.digits(), color = scheme.secondary)
        }
        if (r.state != ProvingState.waiting && server == null) {
            Text(
                "Room Android reported for the app: ${r.availableMemory?.let { mebibytes(it) } ?: "none"}",
                style = Fonts.caption2,
                color = scheme.secondary,
            )
        }
        r.hash?.let { BreakingText("Hash $it", style = Fonts.caption2.mono()) }
        r.error?.let { Text(it, style = Fonts.caption, color = Brand.danger) }
        if (r.cancelling && r.state == ProvingState.proving && server == null) {
            Text("A proof under way cannot be stopped: its result is discarded when it ends.", style = Fonts.caption, color = scheme.secondary)
        }
    }
}

private fun stateText(r: ProvingRequest): String = when (r.state) {
    ProvingState.waiting -> "waiting"
    ProvingState.proving -> if (r.cancelling) "cancelling" else "proving"
    ProvingState.done -> "done"
    ProvingState.failed -> "failed"
    ProvingState.cancelled -> "cancelled"
}

private fun tone(r: ProvingRequest): Tone = when (r.state) {
    ProvingState.done -> Tone.success
    ProvingState.failed -> Tone.danger
    ProvingState.cancelled -> Tone.warning
    ProvingState.waiting, ProvingState.proving -> Tone.plain
}

/** The request in one line: its state and figures. */
private fun summary(r: ProvingRequest): String {
    val parts = mutableListOf("${r.label}: ${stateText(r)}", r.server?.let { "at the proof server $it" } ?: plural(r.threads, "thread"))
    r.seconds?.let { parts.add("%.2f s".format(Locale.ROOT, it)) }
    r.peakFootprint?.let { parts.add("peak ${it shr 20} MiB") }
    if (r.server != null) {
        if (r.serverCalls.isNotEmpty()) parts.add("${r.serverCalls.size} requests answered")
    } else if (r.state != ProvingState.waiting) {
        parts.add("room ${r.availableMemory?.let { "${it shr 20} MiB" } ?: "none"}")
    }
    r.hash?.let { parts.add("hash $it") }
    r.error?.let { parts.add("error $it") }
    return parts.joinToString("; ")
}

private fun mebibytes(n: ULong?): String = n?.let { "${int((it shr 20).toLong())} MiB" } ?: "not read"

/** The proving material's source in Config: where the 12 files are downloaded from, applied by Save. */
@Composable
fun MaterialSourceField() {
    val model = LocalModel.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Proving material (base URL)", style = Fonts.subheadline.weight(FontWeight.Medium))
        FieldBox(
            value = model.draft.materialSource,
            onValueChange = { model.draft = model.draft.copy(materialSource = it) },
            placeholder = "https://…",
            modifier = Modifier.fillMaxWidth(),
            tag = "address-material",
            style = Fonts.callout.mono(),
            keyboardType = KeyboardType.Uri,
        )
        Text(
            "Where the prover's 12 public files (29.9 MB) are downloaded from, once, each checked against the hash the ledger expects " +
                "(Details, Prover). Default: Midnight's data provider, ${MaterialStore.defaultSource}. Nothing of the wallet is sent.",
            style = Fonts.caption,
            color = LocalScheme.current.secondary,
        )
    }
}
