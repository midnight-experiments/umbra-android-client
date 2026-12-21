// The WebSocket's card of the Details screen and the sheet of every frame its log keeps, as the web wallet's
// (`socketCard`, `frameRows` and `framesSheet` in `src/ui/main.ts`). The card is a section that starts folded, its
// header the socket's state (`FoldingSection`); inside, the socket's state and since when, its address and
// topics, the heights received, the characters received in all, the heights the files are at, whether they are in step,
// the gaps, the updates made while it was down and to put the files in step, the delay before a private read; the last 4
// frames, newest first, each folded with its messages' outcomes and their entries' sizes; a button that opens all of
// them; the last frame as received. Stop WebSocket closes it; Resync syncs what is missing by byte ranges, then opens it
// again. Everything here is public data, the same for every wallet.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/SocketCard.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import umbra.wallet.SocketFrameView
import umbra.wallet.SocketState
import umbra.wallet.SocketView
import umbra.wallet.UnshieldedTopicState
import umbra.wallet.unshieldedTopic

/** How many frames the card lists; the rest are in the sheet its button opens. */
const val framesShown = 4

@Composable
fun SocketCard(
    socket: SocketView?,
    /** The delay, in blocks, before what is found is read privately. */
    readDelay: Long,
) {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    val state = socket?.state ?: SocketState.stopped
    val label = if (socket == null) {
        "Not open"
    } else {
        when (state) {
            SocketState.connected -> "Connected"
            SocketState.connecting -> "Connecting…"
            SocketState.stopped -> "Stopped"
        }
    }
    val tone = when (state) {
        SocketState.connected -> Tone.success
        SocketState.connecting -> Tone.warning
        SocketState.stopped -> Tone.plain
    }
    val note = when {
        socket == null ->
            "Not open: no new height reaches the wallet on its own. Resync reads what is missing from the files by byte ranges, then opens the " +
                "WebSocket."
        state == SocketState.stopped ->
            "Stopped: no new height reaches the wallet. Resync reads what is missing from the files by byte ranges, then opens the WebSocket again."
        else ->
            "In step, each new height's public entries arrive here, are appended to the files held and scanned, and the wallet sends nothing " +
                "unless they hold something of its own. Out of step (a gap, a reconnect), an update reads every file's missing bytes as of one " +
                "height, the missed message's or else the server's, and the files are in step at it; while the socket is down, an update does so " +
                "about every 10 seconds, as of the server's height. What is found is read privately after the delay set in Config, at the height " +
                "the files are at."
    }
    FoldingSection(
        key = "socket",
        header = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("WebSocket")
                Badge(label, tone, Modifier.testTag("socket-state"))
            }
        },
        content = {
            if (socket != null) {
                val k = socket
                PairRow(name = "Address", value = k.url, mono = true, long = true)
                PairRow(name = "Topics", value = if (k.topics.isEmpty()) "–" else k.topics.joinToString("\n"), long = true)
                PairRow(name = "$label since", value = "${clockOf(k.since)} UTC")
                PairRow(name = "Heights received", value = int(k.frames), valueID = "socket-frames")
                PairRow(name = "Received in all", value = bytes(k.bytes))
                PairRow(
                    name = "Files at height",
                    value = "shielded ${k.shieldedHeight?.let { int(it) } ?: "–"}, Dust ${k.dustHeight?.let { int(it) } ?: "–"}",
                    valueID = "socket-heights",
                )
                PairRow(
                    name = "Files",
                    value = if (k.inStep) "in step: the next height applies" else "out of step: an update reads them as of one height",
                    valueID = "socket-files",
                )
                if (model.view?.unshielded != null) {
                    val topic = when (k.unshieldedTopic) {
                        UnshieldedTopicState.subscribed -> "topic subscribed"
                        UnshieldedTopicState.refused -> "topic refused"
                        else -> "topic not subscribed"
                    }
                    PairRow(
                        name = "Unshielded outputs",
                        value = "$topic, at height ${k.unshieldedHeight?.let { int(it) } ?: "–"}",
                        valueID = "socket-unshielded",
                    )
                }
                PairRow(name = "Gaps", value = int(k.gaps), valueID = "socket-gaps")
                PairRow(name = "Updates while down, to get in step", value = "${int(k.tailReads)}, ${int(k.steps)}", valueID = "socket-checks")
                PairRow(
                    name = "Reading what is found",
                    value = if (readDelay == 0L) "at once" else "after ${plural(readDelay, "block")}",
                    valueID = "socket-schedule",
                )
            }
            Text(note, style = Fonts.footnote, color = scheme.secondary)
            if (state == SocketState.stopped) {
                ActionButton("Resync", tag = "socket-resync", look = ButtonLook.prominent, enabled = !model.running, wide = false) {
                    model.launch { resync() }
                }
            } else {
                ActionButton("Stop WebSocket", tag = "socket-stop", look = ButtonLook.bordered, enabled = !model.running, wide = false) {
                    model.launch { stopSocket() }
                }
            }
            if (socket != null) {
                val frames = socket.log.reversed()
                if (frames.isEmpty()) {
                    Text("No frame received yet.", style = Fonts.footnote, color = scheme.secondary)
                } else {
                    Text(
                        "The last ${plural(minOf(frames.size, framesShown), "frame")}, newest first".uppercase(),
                        style = Fonts.caption.weight(FontWeight.SemiBold),
                        color = scheme.secondary,
                    )
                    for (f in frames.take(framesShown)) FrameRow(frame = f)
                }
                if (frames.size > framesShown) {
                    ActionButton("See all ${int(frames.size)} frames", tag = "socket-all-frames") { model.sheet = Sheet.frames }
                }
                if (socket.lastFrame.isNotEmpty()) {
                    Fold(key = "socket:last-frame", tag = "socket-last-frame", label = {
                        Text("The last frame as received", style = Fonts.callout)
                    }) {
                        BreakingText(socket.lastFrame, style = Fonts.caption2.mono())
                    }
                }
            }
        },
    )
}

/**
 * One frame of the log, folded: its time and height (or its type), its size, what became of its messages; on a tap,
 * each message's outcome and its entries' sizes.
 */
@Composable
fun FrameRow(frame: SocketFrameView) {
    val scheme = LocalScheme.current
    val outcomes = frame.messages.map { it.outcome.rawValue }.distinct()
    val cells = frame.messages.flatMap { m ->
        // The unshielded topic's entries are rows, not bytes of a file.
        val rows = m.topic == unshieldedTopic
        val topic = if (rows) "unshielded" else m.topic.removeSuffix(".generations")
        listOf("$topic: result" to m.outcome.rawValue) +
            m.entries.map { (name, size) -> "$topic: $name" to (if (rows) plural(size, "row") else if (size == 0L) "empty" else bytes(size)) }
    }
    Fold(key = "frame:${frame.at}", tag = "frame-row", label = {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(clockOf(frame.at), style = Fonts.caption.digits(), color = scheme.secondary)
                Spacer(Modifier.width(8.dp))
                Text(frame.height?.let { "height ${int(it)}" } ?: frame.type, Modifier.weight(1f), style = Fonts.callout)
                Spacer(Modifier.width(8.dp))
                Text(bytes(frame.bytes), style = Fonts.callout.digits())
            }
            if (outcomes.isNotEmpty()) Text(outcomes.joinToString(", "), style = Fonts.caption, color = scheme.secondary)
        }
    }) {
        for ((name, value) in cells) PairRow(name = name, value = value)
        if (frame.messages.isEmpty()) {
            Text(
                if (frame.type == "subscribed") {
                    "The server took the subscription. A height that follows the files' applies; after a reconnect an update reads every file as " +
                        "of the server's height, which puts them in step."
                } else {
                    "A frame with no topic message."
                },
                style = Fonts.footnote,
                color = scheme.secondary,
            )
        }
    }
}

/** Every frame the log holds, newest first, drawn again as frames arrive. */
@Composable
fun FramesSheet() {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    val frames = (model.view?.socket?.log ?: emptyList()).reversed()
    BackHandler { model.sheet = null }
    SheetFrame("WebSocket frames", trailing = { BarButton("Done", confirm = true) { model.sheet = null } }) {
        FormList {
            FormSection {
                Text(
                    if (frames.isEmpty()) "No frame received yet." else "The last ${plural(frames.size, "frame")}, newest first. The log keeps 50.",
                    Modifier.testTag("frames-count"),
                    style = Fonts.footnote,
                    color = scheme.secondary,
                )
            }
            FormSection {
                for (f in frames) FrameRow(frame = f)
            }
        }
    }
}
