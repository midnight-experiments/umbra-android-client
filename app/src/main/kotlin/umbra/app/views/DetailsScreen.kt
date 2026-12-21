// The Details screen, light: what the syncs did and cost, as the web wallet's Details tab (`detailsTab` in
// `src/ui/main.ts`), as sections that start folded (`FoldingSection`): a tap on a section's header opens or closes it,
// and each stays as the person left it while the app runs; at every launch and after a wallet is opened they are folded
// again. At the top, always, the last full sync (a sync of kind `first`: the wallet's first, or the first after its data
// was dropped) and the last incremental sync, each phase by phase with its log and every request the server received, or
// "None yet"; the wallet keeps both apart from its 60 reports and saves them with its data, so they show at a launch
// before any sync ends. A sync that runs shows its phases in the section of its kind, under the header of the last
// one. Under them the last incremental update, its requests beside a sync's, held in memory only: the files' new bytes and
// the scan, and the private read of what it found once the delay passed. Then the WebSocket's card (`SocketCard.kt`); the
// unshielded outputs (what the wallet holds of `mod-unshielded`, its last read and its topic's state, or that they are
// not read); the sizes of the tables and of what is held on the device; the scan (which ran last) and its measurement;
// the ledger parameters of the last sync; and the earlier syncs, the read of where coins were spent among them: the last
// 4, and a sheet of all of them (`SyncsSheet`). Then the transfers sent (`TransfersSection.kt`), and the prover
// (`ProverSection.kt`).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/DetailsScreen.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.ceil
import umbra.client.JSONValue
import umbra.wallet.RequestLog
import umbra.wallet.SyncReport
import umbra.wallet.UnshieldedTopicState
import umbra.wallet.WalletView

/** How many earlier syncs the section lists; the rest are in the sheet its button opens. */
const val earlierShown = 4

@Composable
fun DetailsScreen() {
    val model = LocalModel.current
    FormList {
        val s = model.state
        if (s != null) {
            syncSection(s, full = true)
            syncSection(s, full = false)
            updateSection(s)
            SocketCard(socket = s.view.socket, readDelay = s.view.readDelay)
            unshieldedSection(s.view)
            sizes(s)
            scan(s)
            s.view.parameters?.let { parameters(it) }
            val earlier = earlierReports(s)
            if (earlier.isNotEmpty()) earlierSection(earlier)
            TransfersSection(sent = s.view.sent)
        } else {
            FormSection {
                Text("Open a wallet first: the details of each sync show here.", color = LocalScheme.current.secondary)
            }
        }
        ProverSection()
    }
}

/**
 * The last full sync, or the last incremental one: its time and duration in the header (or that it runs, or "None
 * yet" inside), then its summary, phases, log and requests, and the totals under it.
 */
@Composable
private fun syncSection(s: WalletState, full: Boolean) {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    val tag = if (full) "full" else "incremental"
    val name = if (full) "Last full sync" else "Last incremental sync"
    val report = if (full) s.lastFull else s.lastIncremental
    // The sync running is a full one while the wallet holds nothing synced.
    val live = model.running && model.phases.isNotEmpty() && s.synced != full
    val footer: (@Composable () -> Unit)? = if (report != null && !live) {
        {
            Text(
                "${plural(report.totals.requests, "request")}: ${bytes(report.totals.bytesUp)} up, ${bytes(report.totals.bytesDown)} down, of " +
                    "which ${plural(report.totals.calls, "PIR call")}. The files and masks are the same for every wallet, read by ranges that " +
                    "follow from the manifests alone. Each call carries encrypted requests the server cannot read, the wallet's own padded with " +
                    "dummies (${s.view.padding}): the server sees how many requests each table got, never which rows.",
            )
        }
    } else {
        null
    }
    FoldingSection(
        key = "last-$tag",
        header = {
            // The last sync of its kind, and while one runs, "Syncing…" under it: the header keeps naming the last one.
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(report?.let { "$name, ${ms(it.totals.ms)}" } ?: name)
                if (report != null) {
                    Text("${clockOf(report.startedAt)} UTC", style = Fonts.subheadline.digits(), color = scheme.secondary)
                    val error = report.error
                    if (error != null && !live) Text("failed: $error", style = Fonts.subheadline, color = Brand.danger)
                }
                if (live) Text("Syncing…", style = Fonts.subheadline, color = scheme.secondary)
            }
        },
        content = {
            if (live) {
                PhaseRows(phases = model.phases, totals = null, key = "phase:live")
            } else if (report != null) {
                Text("${report.startedAt}. ${reportSummary(report)}", style = Fonts.footnote, color = scheme.secondary)
                PhaseRows(phases = report.phases, totals = report.totals, key = "phase:$tag")
                if (report.log.isNotEmpty()) Text(report.log.joinToString("\n"), style = Fonts.footnote)
                Fold(key = "requests:$tag", tag = "requests-$tag", label = {
                    Text("The ${plural(report.requests.size, "request")} the server received", style = Fonts.callout)
                }) {
                    for (q in report.requests) requestRow(q)
                }
            } else {
                Text("None yet", Modifier.testTag("none-$tag"), color = scheme.secondary)
            }
        },
        footer = footer,
    )
}

/**
 * "Unshielded outputs" (the web wallet's `unshieldedSection`): what the wallet holds of `mod-unshielded`, how it was read
 * last, and the topic's state; or that the wallet does not read them, or has no unshielded key.
 */
@Composable
private fun unshieldedSection(v: WalletView) {
    val scheme = LocalScheme.current
    val u = v.unshielded
    val under = when {
        v.addresses.unshielded == null -> "No unshielded key"
        u == null -> "Not read: off on the Wallet screen"
        u.served == false -> "Not served by this server"
        else -> u.height?.let { "${plural(u.outputs.size, "output")} at height ${int(it)}" } ?: "Not read yet"
    }
    val footer: (@Composable () -> Unit)? = if (u != null) {
        {
            Text(
                "The server is asked for the outputs of this address in the clear: an unshielded address and its outputs are public on chain, " +
                    "and the server learns that this device asks about it. Nothing of the shielded tokens or the Dust is in these requests.",
            )
        }
    } else {
        null
    }
    FoldingSection(
        key = "unshielded",
        header = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Unshielded outputs")
                Text(under, Modifier.testTag("unshielded-under"), style = Fonts.subheadline, color = scheme.secondary)
            }
        },
        content = {
            if (v.addresses.unshielded == null) {
                Text("This wallet was opened from a Zswap seed: it has no unshielded address.", style = Fonts.footnote, color = scheme.secondary)
            } else if (u != null) {
                PairRow(name = "Address asked by", value = u.address, mono = true, long = true)
                PairRow(
                    name = "Served by this server",
                    value = u.served?.let { if (it) "yes" else "no: its routes answer not found" } ?: "not known yet",
                    valueID = "unshielded-served",
                )
                PairRow(name = "Synced to height", value = u.height?.let { int(it) } ?: "–", valueID = "unshielded-height")
                PairRow(name = "Outputs held", value = "${int(u.outputs.size)}, ${int(u.outputs.count { !it.spent })} unspent", valueID = "unshielded-held")
                PairRow(
                    name = "Last read",
                    value = u.lastRead?.let {
                        "${clockOf(it.at)} UTC: ${if (it.read.kind == "outputs") "every output, then the changes since" else "the changes since the synced height"}, " +
                            "${plural(it.read.rows, "row")} in ${plural(it.read.pages, "page")}"
                    } ?: "none in this session",
                    valueID = "unshielded-last-read",
                )
                PairRow(
                    name = "Topic",
                    value = when (u.topic) {
                        UnshieldedTopicState.subscribed -> if (u.inStep) "subscribed, in step" else "subscribed, being put in step"
                        UnshieldedTopicState.refused -> "refused by the server"
                        else -> "not subscribed"
                    },
                    valueID = "unshielded-topic",
                )
                u.problem?.let { Text(it, style = Fonts.footnote, color = Brand.danger) }
            } else {
                Text(
                    "The wallet does not read its unshielded outputs: the switch of the Wallet screen's Unshielded tokens section is off, and no " +
                        "request names the wallet's unshielded address.",
                    Modifier.testTag("unshielded-details-off"),
                    style = Fonts.footnote,
                    color = scheme.secondary,
                )
            }
        },
        footer = footer,
    )
}

/**
 * The last incremental update: its time and duration in the header, whether it read privately ("None yet" inside),
 * then its phases, log and requests, and its totals under it.
 */
@Composable
private fun updateSection(s: WalletState) {
    val scheme = LocalScheme.current
    val report = s.lastUpdate
    val footer: (@Composable () -> Unit)? = if (report != null) {
        {
            Text(
                "${plural(report.totals.requests, "request")}: ${bytes(report.totals.bytesUp)} up, ${bytes(report.totals.bytesDown)} down, of which " +
                    "${plural(report.totals.calls, "PIR call")}. An update runs on a return after a minute away, after a height the WebSocket " +
                    "missed, about every 10 seconds while it is down, and after a topic message that held something of this wallet's.",
            )
        }
    } else {
        null
    }
    FoldingSection(
        key = "last-update",
        header = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(report?.let { "Last update, ${ms(it.wallMs ?: it.totals.ms)}" } ?: "Last update")
                if (report != null) {
                    Text("${reportKind(report)}, ${clockOf(report.startedAt)} UTC", style = Fonts.subheadline.digits(), color = scheme.secondary)
                    report.error?.let { Text("failed: $it", style = Fonts.subheadline, color = Brand.danger) }
                }
            }
        },
        content = {
            if (report != null) {
                Text(
                    if (report.totals.calls > 0) {
                        "Every file's new bytes as of one height, the scan, then the private read of what it found once the delay passed, at that " +
                            "height: what a sync sends."
                    } else {
                        "Every file's new bytes as of one height (a topic message's, else the server's), and the scan: nothing found to read " +
                            "privately, no manifest, no mask, no call."
                    },
                    style = Fonts.footnote,
                    color = scheme.secondary,
                )
                PhaseRows(phases = report.phases, totals = report.totals, key = "phase:update")
                if (report.log.isNotEmpty()) Text(report.log.joinToString("\n"), style = Fonts.footnote)
                Fold(key = "requests:update", tag = "requests-update", label = {
                    Text("The ${plural(report.requests.size, "request")} the server received", style = Fonts.callout)
                }) {
                    for (q in report.requests) requestRow(q)
                }
            } else {
                Text("None yet", Modifier.testTag("none-update"), color = scheme.secondary)
            }
        },
        footer = footer,
    )
}

@Composable
private fun requestRow(q: RequestLog) {
    val scheme = LocalScheme.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BreakingText("${q.method} /${q.path}", style = Fonts.caption.mono())
        Row(verticalAlignment = Alignment.Top) {
            Text(q.phase, Modifier.weight(1f), style = Fonts.caption2, color = scheme.secondary)
            Text(
                "${q.status} · ${bytes(q.bytesUp)} up · ${bytes(q.bytesDown)} down · ${ms(q.ms)}",
                style = Fonts.caption2.digits(),
                color = scheme.secondary,
            )
        }
    }
}

@Composable
private fun sizes(s: WalletState) {
    val scheme = LocalScheme.current
    val v = s.view
    FoldingSection(key = "sizes", header = { Text("Sizes") }, content = {
        if (v.tables.isEmpty()) Text("Known after the first sync.", style = Fonts.footnote, color = scheme.secondary)
        for (t in v.tables) {
            Fold(key = "size:${t.module}/${t.name}", label = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(t.module.replace("mod-", ""), style = Fonts.caption, color = scheme.secondary)
                    Text(t.name, Modifier.weight(1f), style = Fonts.callout)
                    Text(t.records?.let { "${int(it)} records" } ?: "–", style = Fonts.callout.digits())
                }
            }) {
                PairRow(name = "Rows × columns", value = "${if (t.tables > 1) "${t.tables} × " else ""}${int(t.rows)} × ${int(t.cols)}")
                PairRow(name = "One request", value = bytes(t.requestBytes))
                PairRow(name = "One answer", value = bytes(t.answerBytes))
                PairRow(name = "A full call of 32, up", value = bytes(t.requestBytes * ceil(32.0 / t.tables.toDouble()).toLong() * t.tables))
            }
        }
        Text("Held on this device", style = Fonts.subheadline.weight(FontWeight.SemiBold))
        for (h in v.held) PairRow(name = h.what, value = bytes(h.bytes))
        PairRow(name = "Total", value = bytes(v.held.sumOf { it.bytes }), weight = FontWeight.SemiBold)
    })
}

@Composable
private fun scan(s: WalletState) {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    FoldingSection(key = "scan", header = { Text("The scan on this device") }, content = {
        Text("Last scan: ${s.scanner}.", Modifier.testTag("last-scan"), style = Fonts.callout)
        Text(
            "Times the test of the commitments file held, repeated to 75,000, 250,000 and 1,000,000 entries, with this wallet's key, on " +
                "each scan this device has. Nothing is sent. The CPU's threads are timed up to 100,000 entries.",
            style = Fonts.footnote,
            color = scheme.secondary,
        )
        ActionButton("Measure the scan", tag = "measure-scan", enabled = !model.running) { model.launch { measureScan() } }
        s.scanMeasurements.forEachIndexed { i, m ->
            Column(
                Modifier.fillMaxWidth().testTag("scan-measure-$i").semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(m.scanner, style = Fonts.caption, color = scheme.secondary)
                Row {
                    Text("${int(m.entries)} entries", Modifier.weight(1f), style = Fonts.callout.digits())
                    Text(
                        "${ms(m.ms)} · ${"%.2f".format(Locale.US, m.microsecondsPerEntry)} µs an entry · ${m.matches} matches",
                        style = Fonts.callout.digits(),
                    )
                }
            }
        }
    })
}

@Composable
private fun parameters(p: JSONValue) {
    FoldingSection(key = "parameters", header = { Text("Ledger parameters of the last sync") }, content = {
        PairRow(name = "Height", value = p["height"]?.string ?: p["height"]?.compactText ?: "–")
        PairRow(name = "A shielded path's root stays accepted", value = "${p["shieldedRootTtl"]?.string ?: "–"} s")
        PairRow(name = "globalTtl", value = "${p["globalTtl"]?.string ?: "–"} s")
        PairRow(name = "Dust", value = p["dust"]?.compactText ?: "–", mono = true, long = true)
        PairRow(name = "Fee prices", value = p["feePrices"]?.compactText ?: "–", mono = true, long = true)
    })
}

/** The last 4 earlier syncs, newest first, and a button to the sheet of all of them when there are more. */
@Composable
private fun earlierSection(earlier: List<EarlierReport>) {
    val model = LocalModel.current
    FoldingSection(key = "earlier", header = { Text("Earlier syncs") }, content = {
        for (e in earlier.take(earlierShown)) key(e.index) { EarlierSyncRow(index = e.index, report = e.report) }
        if (earlier.size > earlierShown) {
            ActionButton("See all ${int(earlier.size)} syncs", tag = "earlier-all") { model.sheet = Sheet.syncs }
        }
    })
}

/** Whether a report is the read of where coins were spent, which is not a sync. */
fun isSpendRead(r: SyncReport): Boolean = r.phases.any { it.phase.startsWith("history") }

/**
 * Whether a report is a sync proper, full or incremental: not the read of where coins were spent, not an incremental
 * update (`update`).
 */
fun isSyncProper(r: SyncReport): Boolean = (r.kind == "first" || r.kind == "incremental") && !isSpendRead(r)

/** Whether a report is an incremental sync proper: not a full one, not the read of where coins were spent. */
fun isIncrementalSync(r: SyncReport): Boolean = r.kind == "incremental" && !isSpendRead(r)

/**
 * What a report is of: a sync of its kind, the read of where coins were spent, or an incremental update (one that read
 * privately named so).
 */
fun reportKind(r: SyncReport): String {
    if (isSpendRead(r)) return "read of where coins were spent"
    if (r.kind == "update") return if (r.totals.calls > 0) "update, read privately" else "update"
    return "${r.kind} sync"
}

/** A report's summary: the scan, and what each half found. */
fun reportSummary(r: SyncReport): String {
    var text = "Scan on ${r.scanner}."
    r.shielded?.let { s ->
        text += " Shielded height ${int(s.height)}: ${int(s.entries)} outputs, ${int(s.newEntries)} new; ${plural(s.settled, "coin")} settled."
    }
    r.dust?.let { d ->
        text += " Dust height ${int(d.height)}: ${int(d.firstCoins)} first coins, ${int(d.spends)} spends, ${int(d.leaves)} leaves;" +
            " ${plural(d.newChains, "new chain")}, ${int(d.moved)} moved."
    }
    return text
}

/** An earlier report and its place among the 60 (Swift's `(index:, report:)`). */
data class EarlierReport(val index: Int, val report: SyncReport)

/**
 * The reports of the 60 that Details does not show at its top (the last full sync, the last incremental one, the last
 * update), newest first, each with its place among the 60.
 */
fun earlierReports(s: WalletState): List<EarlierReport> {
    val full = s.reports.indexOfLast { it.kind == "first" }
    val incremental = s.reports.indexOfLast { isIncrementalSync(it) }
    val check = s.reports.indexOfLast { it.kind == "update" }
    return s.reports.withIndex()
        .filter { it.index != full && it.index != incremental && it.index != check }
        .reversed()
        .map { EarlierReport(it.index, it.value) }
}

/**
 * An earlier sync, folded: its kind and time, its duration, calls and bytes, whether it failed; on a tap, its summary
 * and its phases.
 */
@Composable
fun EarlierSyncRow(index: Int, report: SyncReport) {
    val scheme = LocalScheme.current
    val r = report
    Fold(key = "earlier:$index", label = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("${reportKind(r)}, ${clockOf(r.startedAt)} UTC", style = Fonts.callout)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "${ms(r.totals.ms)}, ${plural(r.totals.calls, "call")}, ${bytes(r.totals.bytesUp)} up, ${bytes(r.totals.bytesDown)} down",
                    style = Fonts.caption.digits(),
                    color = scheme.secondary,
                )
                if (r.error != null) Text("failed", style = Fonts.caption, color = Brand.danger)
            }
        }
    }) {
        Text(reportSummary(r) + (r.error?.let { " $it" } ?: ""), style = Fonts.footnote, color = scheme.secondary)
        PhaseRows(phases = r.phases, totals = r.totals, key = "phase:$index")
    }
}

/** Every earlier sync, newest first, as the section lists its last 4: drawn again as syncs end. */
@Composable
fun SyncsSheet() {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    val earlier = model.state?.let { earlierReports(it) } ?: emptyList()
    BackHandler { model.sheet = null }
    SheetFrame("Earlier syncs", trailing = { BarButton("Done", confirm = true) { model.sheet = null } }) {
        FormList {
            FormSection {
                Text(
                    "${plural(earlier.size, "earlier sync")}, newest first. The wallet keeps its last 60 reports, and its last full sync " +
                        "apart from them.",
                    Modifier.testTag("syncs-count"),
                    style = Fonts.footnote,
                    color = scheme.secondary,
                )
            }
            FormSection {
                for (e in earlier) key(e.index) { EarlierSyncRow(index = e.index, report = e.report) }
            }
        }
    }
}
