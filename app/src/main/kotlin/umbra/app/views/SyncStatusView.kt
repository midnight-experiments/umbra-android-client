// The sync's status at the top of every screen: a dot and the height the wallet's files are at. A tap shows its details
// in a popover, a list of rows a finger can read: Last sync (when it ended and how long it took, or the steps under way),
// KB up, KB down, WebSocket enabled, Files (in step with the WebSocket, put in step, read by their tails, or as the last
// sync left them), Files' last height, Incoming (the coins the scan found that a sync has not confirmed yet) and Last
// update (the last incremental update, apart from the syncs: when, its requests and calls, what it brought down); a
// problem's message; then
// Incremental Sync, Full Sync (which drops what was synced, keeps the key and reads everything again) and Details, each a
// row wide. It scrolls when a large text size makes it taller than the screen. Ported from `syncStatus` of the web
// wallet's page, whose details show under the pointer.
//
// The dot, as the web wallet's: the problem's colour; beating during a sync; filled green while new heights arrive and
// apply (in step); hollow and amber while following waits for its socket or puts its files in step; hollow while nothing
// follows new heights. The height is the one the files are at: the last height applied while following, else the last
// sync's.
//
// The popover is drawn in the layer over the screens (`Overlay`), under the bar's item, and a tap outside it or Back
// closes it. The beat is the dot's opacity, computed from the clock on each frame; nothing but its opacity changes. In
// debug builds, launch arguments set the dot's kind (`-UmbraUITestDot busy`), hold the beat at one opacity
// (`-UmbraUITestBeat 1`) and show another height (`-UmbraUITestHeight 12345678`), for the screenshots of each kind and
// size.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/SyncStatusView.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import umbra.wallet.SyncProgress
import umbra.wallet.SyncReport
import umbra.wallet.WalletView
import umbra.wallet.isoString
import umbra.wallet.millisecondsOf

private const val popoverWidth = 340

/**
 * The room before the dot and after the height, inside the bar's item: the dot fills its frame to the edge, and a
 * digit's glyph stops about 1.3 points short of its own, so 6 and 5 leave the dot and the last digit as far from the
 * item's edge.
 */
private const val leadingRoom = 6
private const val trailingRoom = 5

private enum class Kind(val rawValue: String) { danger("danger"), busy("busy"), live("live"), waiting("waiting"), off("off") }

@Composable
fun SyncStatusView(
    /** The tab whose bar holds it: each tab has its own, and the UI tests find the one in view. */
    tab: Tab,
) {
    val model = LocalModel.current
    val state = model.state ?: return
    var showing by remember { mutableStateOf(false) }
    var anchor by remember { mutableStateOf(Rect.Zero) }
    val height = height(state)
    val heightText = height?.let { int(it) }
    Row(
        Modifier
            .testTag(if (model.tab == tab) "sync-status" else "sync-status-${tab.rawValue}")
            .onGloballyPositioned { anchor = it.boundsInRoot() }
            .clip(CircleShape)
            .clickable(role = Role.Button) { showing = true }
            .clearAndSetSemantics { contentDescription = "Height ${heightText ?: "none"}, ${about(model)}" }
            .padding(start = leadingRoom.dp, end = trailingRoom.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Dot(dotKind(model))
        Text(heightText ?: "–", style = Fonts.subheadline.digits().weight(FontWeight.Medium), maxLines = 1, softWrap = false)
    }
    if (showing) {
        Overlay { Popover(anchor, onDismiss = { showing = false }) { details(state, close = { showing = false }) } }
    }
}

private fun height(state: WalletState): Long? {
    DebugStatus.height?.let { return it }
    // The shielded files' height; on a server that does not serve them, the Dust's, else the unshielded outputs'. A
    // module the server does not serve gives none, whatever an earlier sync left of it.
    val v = state.view
    val shielded = if (v.served.shielded == false) null else v.following?.shieldedHeight ?: v.shieldedHeight
    val dust = if (v.served.dust == false) null else v.following?.dustHeight ?: v.dust?.height
    return shielded ?: dust ?: v.unshielded?.height
}

private fun dotKind(model: AppModel): Kind {
    DebugStatus.kind?.let { return it }
    val follow = model.state?.view?.following
    return when {
        model.error.isNotEmpty() -> Kind.danger
        model.running -> Kind.busy
        follow?.let { it.connected && it.inStep } == true -> Kind.live
        follow != null -> Kind.waiting
        else -> Kind.off
    }
}

private fun about(model: AppModel): String {
    val follow = model.state?.view?.following
    if (model.error.isNotEmpty()) return "a problem"
    if (model.running) return "syncing"
    if (follow == null) return "not following"
    return if (follow.connected) (if (follow.inStep) "following new heights" else "putting the files in step") else "not connected, reading the files' tails"
}

/** A dot of 10 points: a ring of 2 points, filled or not; beating while a sync runs. */
@Composable
private fun Dot(kind: Kind) {
    val dark = LocalScheme.current.dark
    val color = when (kind) {
        Kind.danger -> Brand.danger
        Kind.busy -> if (dark) Color.White else Color.Black
        Kind.live -> Brand.success
        Kind.waiting -> Brand.warning
        Kind.off -> if (dark) Color.White else Color.Black
    }
    val filled = kind != Kind.off && kind != Kind.waiting
    val opacity = if (kind == Kind.busy) DebugStatus.beat?.toFloat() ?: beat() else 1f
    Canvas(Modifier.size(10.dp).alpha(opacity)) {
        val stroke = 2.dp.toPx()
        val radius = 4.dp.toPx()
        val centre = Offset(size.width / 2, size.height / 2)
        if (filled) drawCircle(color, radius + stroke / 2, centre)
        drawCircle(color, radius, centre, style = Stroke(width = stroke))
    }
}

/** The beat's opacity now: from 1 down to 0.35 and back every 1.2 seconds, eased at both ends. */
@Composable
private fun beat(): Float {
    val phase by rememberInfiniteTransition(label = "beat").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 1200, easing = LinearEasing), RepeatMode.Restart),
        label = "phase",
    )
    return (0.675 + 0.325 * cos(2 * PI * phase)).toFloat()
}

/**
 * The popover: as wide as an iPhone 13's screen less a margin each side, under the status (its right edge at the
 * status's, kept on screen); as tall as its list, up to most of the screen's height, scrolling beyond. Its own context,
 * whatever the screen under it: light, the brand's blue as the tint, opaque, black text.
 */
@Composable
private fun Popover(anchor: Rect, onDismiss: () -> Unit, content: @Composable () -> Unit) {
    BackHandler(onBack = onDismiss)
    val maxHeight = max(320, LocalConfiguration.current.screenHeightDp - 220)
    val margin = with(LocalDensity.current) { 8.dp.roundToPx() }
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onDismiss() } }) {
        CompositionLocalProvider(
            LocalScheme provides Scheme.popover,
            LocalContentColor provides Color.Black,
            LocalTextStyle provides Fonts.body,
        ) {
            Column(
                Modifier
                    .layout { measurable, constraints ->
                        val p = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            val x = (anchor.right.roundToInt() - p.width).coerceIn(margin, max(margin, constraints.maxWidth - p.width - margin))
                            val y = min(anchor.bottom.roundToInt() + margin, max(margin, constraints.maxHeight - p.height - margin))
                            p.place(x, y)
                        }
                    }
                    .widthIn(max = popoverWidth.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxHeight.dp)
                    .shadow(16.dp, RoundedCornerShape(14.dp))
                    .background(Color.White, RoundedCornerShape(14.dp))
                    .pointerInput(Unit) { detectTapGestures { } }
                    .testTag("status-popover")
                    .verticalScroll(rememberScrollState()),
            ) { content() }
        }
    }
}

@Composable
private fun details(state: WalletState, close: () -> Unit) {
    val model = LocalModel.current
    val v = state.view
    val last = model.lastSyncReport
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column {
            StatusRow(name = "Last sync", value = lastSyncText(model, last), id = "status-last-sync")
            HorizontalDivider()
            StatusRow(name = "KB up", value = last?.let { kilobytes(it.totals.bytesUp) } ?: "–", id = "status-up")
            HorizontalDivider()
            StatusRow(name = "KB down", value = last?.let { kilobytes(it.totals.bytesDown) } ?: "–", id = "status-down")
            HorizontalDivider()
            StatusRow(
                name = "WebSocket enabled",
                value = v.following?.let { if (it.connected) "Yes, connected" else "Yes, connecting" } ?: "No",
                id = "status-socket",
            )
            HorizontalDivider()
            StatusRow(name = "Files", value = filesText(v), id = "status-files")
            HorizontalDivider()
            StatusRow(name = "Files' last height", value = height(state)?.let { int(it) } ?: "–", id = "status-height")
            HorizontalDivider()
            StatusRow(name = "Incoming", value = incomingText(v), id = "status-incoming")
            HorizontalDivider()
            StatusRow(name = "Last update", value = updateText(state.lastUpdate), id = "status-update")
        }
        if (model.error.isNotEmpty()) Message(model.error, place = "status")
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            StatusButton("Incremental Sync", prominent = true, enabled = !model.running, tag = "sync-incremental") {
                close()
                model.launch { sync() }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusButton("Full Sync", prominent = false, enabled = !model.running, tag = "sync-full") {
                    close()
                    model.launch { fullSync() }
                }
                Text(
                    "Deletes what is synced on this device, keeps the key, and reads everything again",
                    style = Fonts.footnote,
                    color = Scheme.popover.secondary,
                )
            }
            StatusButton("Details", prominent = false, enabled = true, tag = "status-details") {
                close()
                model.tab = Tab.details
            }
        }
    }
}

/**
 * When the last sync ended and how long it took; the step under way while one runs. A figure and its unit are joined
 * by a space no line breaks at, so a large text size never leaves "s" or "UTC" alone on a line.
 */
private fun lastSyncText(model: AppModel, last: SyncReport?): String {
    if (model.running) {
        // Every phase under way, the shielded half's first: the two halves run at once.
        return SyncProgress(phases = model.phases, dust = model.hasDust).step
    }
    if (last == null) return "Not synced yet"
    val ended = runCatching { millisecondsOf(last.startedAt) }.getOrNull()?.let { isoString(it + Math.round(last.totals.ms)) }
    val joined = " "
    return "${clockOf(ended ?: last.startedAt)}${joined}UTC, ${ms(last.totals.ms).replace(" ", joined)}"
}

/**
 * What keeps the files current now: the WebSocket in step (the next height applies, nothing is sent), an update reading
 * every file as of one height to put them in step, the tails read every 10 seconds while the socket is down, or nothing
 * (not following).
 */
private fun filesText(v: WalletView): String {
    val follow = v.following ?: return if (v.socket?.state == umbra.wallet.SocketState.stopped) "As the last sync left them" else "Read by syncs only"
    if (follow.connected) return if (follow.inStep) "In step with the WebSocket" else "Being put in step"
    return "Tails read every 10 s"
}

/** The coins the scan found that a sync has not confirmed yet. */
private fun incomingText(v: WalletView): String {
    val coins = v.pending
    val dust = v.dust?.pending ?: 0L
    if (coins + dust == 0L) return "None"
    return listOf(if (coins > 0) plural(coins, "coin") else "", if (dust > 0) plural(dust, "Dust coin") else "")
        .filter { it.isNotEmpty() }
        .joinToString(", ")
}

/**
 * The last incremental update: when it ended, its requests (its PIR calls when it read privately) and what it brought
 * down; "failed" when it failed.
 */
private fun updateText(r: SyncReport?): String {
    if (r == null) return "None yet"
    val joined = " "
    val ended = runCatching { millisecondsOf(r.startedAt) }.getOrNull()?.let { isoString(it + Math.round(r.wallMs ?: r.totals.ms)) } ?: r.startedAt
    val calls = if (r.totals.calls > 0) " (${plural(r.totals.calls, "call")})" else ""
    val what = if (r.error == null) "${plural(r.totals.requests, "request")}$calls, ${kilobytes(r.totals.bytesDown)}${joined}KB down" else "failed"
    return "${clockOf(ended)}${joined}UTC, $what"
}

/**
 * A name and its value in the status's popover, side by side with the value at the right; one under the other at the
 * largest text sizes, where a line holds a few words. TalkBack reads the name, then the value; the UI tests find the
 * value by `id`.
 */
@Composable
private fun StatusRow(name: String, value: String, id: String) {
    val secondary = Scheme.popover.secondary
    val large = LocalDensity.current.fontScale >= 1.6f
    val modifier = Modifier
        .fillMaxWidth()
        .clearAndSetSemantics {
            contentDescription = name
            stateDescription = value
            testTag = id
        }
        .padding(vertical = 12.dp)
    if (large) {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, color = secondary)
            Text(value, style = Fonts.body.weight(FontWeight.Medium))
        }
    } else {
        Row(modifier, verticalAlignment = Alignment.Top) {
            Text(name, color = secondary)
            Spacer(Modifier.width(12.dp))
            Text(value, Modifier.weight(1f), style = Fonts.body.weight(FontWeight.Medium), textAlign = TextAlign.End)
        }
    }
}

/**
 * The popover's buttons: a capsule a row wide and at least 50 points tall, the brand's blue filled (`prominent`) or
 * tinted; disabled, a dark grey label on a light grey capsule, drawn here because a tinted button's disabled look all
 * but vanishes on the popover's white.
 */
@Composable
private fun StatusButton(text: String, prominent: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val foreground = if (!enabled) Color.Black.copy(alpha = 0.55f) else if (prominent) Color.White else Brand.blue
    val fill = if (!enabled) Color.Black.copy(alpha = 0.1f) else if (prominent) Brand.blue else Brand.blue.copy(alpha = 0.16f)
    Box(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 50.dp)
            .testTag(tag)
            .alpha(if (pressed) 0.65f else 1f)
            .clip(CircleShape)
            .background(fill)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = foreground, textAlign = TextAlign.Center)
    }
}

/** The debug build's launch arguments for the status: the dot's kind, the beat held at one opacity, another height. */
private object DebugStatus {
    val kind: Kind? get() = if (BuildConfig.DEBUG) LaunchArguments.value("-UmbraUITestDot")?.let { v -> Kind.entries.firstOrNull { it.rawValue == v } } else null
    val beat: Double? get() = if (BuildConfig.DEBUG) LaunchArguments.value("-UmbraUITestBeat")?.toDoubleOrNull() else null
    val height: Long? get() = if (BuildConfig.DEBUG) LaunchArguments.value("-UmbraUITestHeight")?.toLongOrNull() else null
}
