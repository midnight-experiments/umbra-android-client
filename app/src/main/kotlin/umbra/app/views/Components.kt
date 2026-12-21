// The pieces the screens share, in native controls: the brand's colours and the Midnight mark, a badge, a pair of a
// name and a value, a folded row (the web wallet's accordion rows, here a row with a chevron whose open state the model
// keeps), a section that starts folded (its header alone, a tap opening it), a sync's phases, and a message. Each screen
// has the web wallet's context: the Wallet on the brand's blue, the Details light, the Config dark.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/Components.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import umbra.wallet.CostTotals
import umbra.wallet.PhaseCost

object Brand {
    /** Midnight's blue, `#0000FE`. */
    val blue = Color(0, 0, 254)
    val deepBlue = Color(0, 0, 60)
    val black = Color(10, 10, 10)
    val success = Color(47, 191, 113)
    val warning = Color(232, 163, 61)
    val danger = Color(229, 72, 77)
}

/** The Midnight mark's outline in `size`: a ring and three squares, from the web wallet's header (a 343.02 × 343.02 drawing), filled even-odd. */
fun midnightMarkPath(size: Size): Path {
    val s = min(size.width, size.height) / 343.02f
    val x = size.width / 2 - 171.51f * s
    val y = size.height / 2 - 171.51f * s
    return Path().apply {
        fillType = PathFillType.EvenOdd
        addOval(Rect(x, y, x + 343.02f * s, y + 343.02f * s))
        addOval(Rect(x + 31.63f * s, y + 31.63f * s, x + (31.63f + 279.76f) * s, y + (31.63f + 279.76f) * s))
        for (top in listOf(155.41f, 104.58f, 53.75f)) {
            addRect(Rect(x + 155.41f * s, y + top * s, x + (155.41f + 32.2f) * s, y + (top + 32.2f) * s))
        }
    }
}

/** The Midnight mark: a ring and three squares, in `color`. */
@Composable
fun MidnightMark(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) { drawPath(midnightMarkPath(size), color) }
}

enum class Tone {
    plain, success, warning, danger,
}

/** A small capsule of text: a coin's state, a chain's check, the network. */
@Composable
fun Badge(text: String, tone: Tone = Tone.plain, modifier: Modifier = Modifier) {
    val primary = LocalScheme.current.primary
    val fill = when (tone) {
        Tone.plain -> primary.copy(alpha = 0.08f)
        Tone.success -> Brand.success.copy(alpha = 0.18f)
        Tone.warning -> Brand.warning.copy(alpha = 0.18f)
        Tone.danger -> Brand.danger.copy(alpha = 0.18f)
    }
    val line = when (tone) {
        Tone.plain -> primary.copy(alpha = 0.2f)
        Tone.success -> Brand.success.copy(alpha = 0.5f)
        Tone.warning -> Brand.warning.copy(alpha = 0.5f)
        Tone.danger -> Brand.danger.copy(alpha = 0.5f)
    }
    Text(
        text,
        modifier.background(fill, CircleShape).border(1.dp, line, CircleShape).padding(horizontal = 8.dp, vertical = 3.dp),
        style = Fonts.caption.weight(FontWeight.Medium),
        maxLines = 1,
    )
}

/**
 * Text that wraps at any character, as the web wallet's `break` class: a hash, an address, a JSON value. Compose breaks
 * a word longer than its line at a character, with no hyphen the text does not hold, so the text is drawn as it is and
 * accessibility (and the screen tests) read it as it is. It is not selectable: an address has a Copy button.
 */
@Composable
fun BreakingText(text: String, modifier: Modifier = Modifier, style: TextStyle = Fonts.callout.mono()) {
    Text(text, modifier, style = style)
}

/**
 * A name and its value on one line; a long value (a hex string, an address) under its name instead. Swift's `Pair`:
 * named `PairRow` here, as a function `Pair` in this package would take the place of Kotlin's `Pair(a, b)`.
 */
@Composable
fun PairRow(
    name: String,
    value: String,
    mono: Boolean = false,
    long: Boolean = false,
    /** What the screen tests find the value by. */
    valueID: String = "",
    weight: FontWeight? = null,
) {
    val scheme = LocalScheme.current
    if (long) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = Fonts.caption, color = scheme.secondary)
            BreakingText(value, style = if (mono) Fonts.caption.mono() else Fonts.callout)
        }
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            Text(name, style = Fonts.callout.weight(weight), color = scheme.secondary)
            Text(
                value,
                Modifier.weight(1f).padding(start = 12.dp).tagged(valueID),
                style = (if (mono) Fonts.callout.mono() else Fonts.callout).weight(weight),
                textAlign = TextAlign.End,
            )
        }
    }
}

/** A row that opens on a tap: `key` names it among the rows the model keeps open; `tag` is what the tests find it by. */
@Composable
fun Fold(key: String, tag: String = "", label: @Composable () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val model = LocalModel.current
    val open = key in model.open
    Row(
        Modifier
            .fillMaxWidth()
            .tagged(tag)
            .clickable { model.open = if (open) model.open - key else model.open + key }
            .semantics { stateDescription = if (open) "Expanded" else "Collapsed" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { label() }
        Chevron(open, LocalScheme.current.tint)
    }
    if (open) {
        Column(Modifier.fillMaxWidth().padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

/**
 * A section of a list that starts folded: its header alone shows, as the section's first row, with a chevron; a tap on
 * it opens or closes the section. `key` names it among what the model keeps open (`section:<key>`), and the screen
 * tests find its header as `section-<key>`. A section folds the same way with one call:
 * `FoldingSection(key = "prover", header = { Text("Prover") }, content = { … })`.
 */
@Composable
fun FoldingSection(
    key: String,
    header: @Composable () -> Unit,
    content: @Composable () -> Unit,
    footer: (@Composable () -> Unit)? = null,
) {
    val model = LocalModel.current
    val open = "section:$key" in model.open
    FormSection(footer = if (open) footer else null) {
        Row(
            Modifier
                .fillMaxWidth()
                .testTag("section-$key")
                .clickable(onClickLabel = if (open) "Folds the section." else "Opens the section.") {
                    model.open = if (open) model.open - "section:$key" else model.open + "section:$key"
                }
                .semantics { stateDescription = if (open) "Open" else "Folded" }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.weight(1f)) {
                CompositionLocalProvider(LocalContentColor provides LocalScheme.current.primary, LocalTextStyle provides Fonts.headline) {
                    header()
                }
            }
            Chevron(open, LocalScheme.current.secondary)
        }
        if (open) content()
    }
}

/**
 * A sync's phases, folded: each a phase with its ordinal, its time and the bytes it sent and received; its requests,
 * calls and note on a tap; the total under them.
 */
@Composable
fun PhaseRows(phases: List<PhaseCost>, totals: CostTotals?, key: String) {
    val scheme = LocalScheme.current
    phases.forEachIndexed { i, p ->
        Fold(key = "$key:$i", label = {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("%02d".format(i + 1), style = Fonts.caption.digits(), color = scheme.secondary)
                Text(p.phase, Modifier.weight(1f), style = Fonts.callout)
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(ms(p.ms), style = Fonts.callout.digits())
                    if (p.bytesUp + p.bytesDown > 0) {
                        Text(upDown(p.bytesUp, p.bytesDown), style = Fonts.caption2.digits(), color = scheme.secondary)
                    }
                }
            }
        }) {
            for ((name, value) in cells(p)) PairRow(name = name, value = value)
            p.note?.let { Text(it, style = Fonts.caption, color = scheme.secondary) }
        }
    }
    if (totals != null) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text("Total", Modifier.weight(1f), style = Fonts.callout.weight(FontWeight.SemiBold))
                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(ms(totals.ms), style = Fonts.callout.weight(FontWeight.SemiBold).digits())
                    Text(upDown(totals.bytesUp, totals.bytesDown), style = Fonts.caption2.digits(), color = scheme.secondary)
                }
            }
            Text(
                "${plural(totals.requests, "request")}, ${plural(totals.calls, "PIR call")}; ${ms(totals.networkMs)} of the time on the network",
                style = Fonts.caption,
                color = scheme.secondary,
            )
        }
    }
}

/** A phase's other figures; one that says nothing (0, 0 B, 0 ms) is left out. */
private fun cells(p: PhaseCost): List<Pair<String, String>> =
    listOf(
        "Requests" to p.requests.toString(), "PIR calls" to p.calls.toString(), "Up" to bytes(p.bytesUp), "Down" to bytes(p.bytesDown),
        "Of the time, network" to ms(p.networkMs),
    ).filter { it.second !in listOf("0", "0 B", "0 ms") }

/** The text of a problem, or of a notice, in the tones of the screen's context: on the brand's blue, on dark, on light. */
@Composable
fun Message(
    text: String,
    bad: Boolean = true,
    onBlue: Boolean = false,
    /** What the screen tests find it by, beside `problem` or `notice`: each screen's own, as several screens show one. */
    place: String = "",
) {
    val dark = LocalScheme.current.dark
    val color = when {
        onBlue -> if (bad) Color(1f, 0.83f, 0.84f) else Color(0.79f, 0.97f, 0.86f)
        dark -> if (bad) Color(0.95f, 0.49f, 0.51f) else Color(0.37f, 0.84f, 0.6f)
        else -> if (bad) Color(0.75f, 0.2f, 0.23f) else Color(0.11f, 0.5f, 0.29f)
    }
    Text(
        text,
        Modifier.testTag((if (place.isEmpty()) "" else "$place-") + (if (bad) "problem" else "notice")),
        style = Fonts.callout,
        color = color,
    )
}

// What SwiftUI gives the iOS screens and Compose does not, drawn here once: the text styles, a screen's colours, the
// models the screens reach (SwiftUI's environment), the inset grouped list and its sections,
// buttons, switches, menus, steppers, text fields, a sheet's frame, and the layer over the screens that holds the
// status's popover, an alert and a menu. That layer is in the activity's one window, as the sheets are, so the privacy
// cover and the window's secure flag reach everything shown.

/** SwiftUI's text styles at the default text size. */
object Fonts {
    val title = TextStyle(fontSize = 28.sp, lineHeight = 34.sp)
    val title2 = TextStyle(fontSize = 22.sp, lineHeight = 28.sp)
    val title3 = TextStyle(fontSize = 20.sp, lineHeight = 25.sp)
    val headline = TextStyle(fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val body = TextStyle(fontSize = 17.sp, lineHeight = 22.sp)
    val callout = TextStyle(fontSize = 16.sp, lineHeight = 21.sp)
    val subheadline = TextStyle(fontSize = 15.sp, lineHeight = 20.sp)
    val footnote = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    val caption = TextStyle(fontSize = 12.sp, lineHeight = 16.sp)
    val caption2 = TextStyle(fontSize = 11.sp, lineHeight = 13.sp)
}

fun TextStyle.mono(): TextStyle = copy(fontFamily = FontFamily.Monospace)

/** Digits of one width (`monospacedDigit()`). */
fun TextStyle.digits(): TextStyle = copy(fontFeatureSettings = "tnum")

fun TextStyle.weight(weight: FontWeight?): TextStyle = if (weight == null) this else copy(fontWeight = weight)

/** A screen's colours: SwiftUI's colour scheme and the context of its tab (its background, its bars, its rows, its tint). */
data class Scheme(
    val dark: Boolean,
    val background: Color,
    val bar: Color,
    val row: Color,
    val tint: Color,
    /** SwiftUI's `.primary` and `.secondary`. */
    val primary: Color,
    val secondary: Color,
    val separator: Color,
) {
    companion object {
        /** iOS's light grouped list: `systemGroupedBackground`, white rows, the system's blue. */
        val light = Scheme(
            dark = false, background = Color(242, 242, 247), bar = Color(242, 242, 247), row = Color.White, tint = Color(0, 122, 255),
            primary = Color.Black, secondary = Color(60, 60, 67).copy(alpha = 0.6f), separator = Color(60, 60, 67).copy(alpha = 0.29f),
        )

        /** iOS's dark grouped list. */
        val dark = Scheme(
            dark = true, background = Color.Black, bar = Color.Black, row = Color(28, 28, 30), tint = Color(10, 132, 255),
            primary = Color.White, secondary = Color(235, 235, 245).copy(alpha = 0.6f), separator = Color(84, 84, 88).copy(alpha = 0.6f),
        )

        /** The Wallet's: dark on the brand's blue, white text, rows of white at 0.1, white as the tint. */
        val wallet = Scheme(
            dark = true, background = Brand.blue, bar = Brand.blue, row = Color.White.copy(alpha = 0.1f), tint = Color.White,
            primary = Color.White, secondary = Color.White.copy(alpha = 0.6f), separator = Color.White.copy(alpha = 0.2f),
        )

        /** The Config's: dark on the brand's black. */
        val config = dark.copy(background = Brand.black, bar = Brand.black)

        /** The status's popover: light on white, the brand's blue as the tint. */
        val popover = light.copy(background = Color.White, row = Color.White, tint = Brand.blue)
    }
}

val LocalScheme = staticCompositionLocalOf { Scheme.light }

/** The app's model, the prover's and the transfer's (SwiftUI's `@EnvironmentObject`s). */
val LocalModel = staticCompositionLocalOf<AppModel> { error("no AppModel") }
val LocalProver = staticCompositionLocalOf<ProverModel> { error("no ProverModel") }
val LocalTransfer = staticCompositionLocalOf<TransferModel> { error("no TransferModel") }

/** The test tag `tag` (the iOS view's accessibility identifier), when there is one. */
fun Modifier.tagged(tag: String): Modifier = if (tag.isEmpty()) this else testTag(tag)

/** Takes every touch, so none reaches what lies under a sheet or a layer. */
fun Modifier.blockTouches(): Modifier = pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }

@Composable
private fun Chevron(open: Boolean, tint: Color) {
    val angle by animateFloatAsState(if (open) 90f else 0f, label = "chevron")
    Icon(
        Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(20.dp).rotate(angle),
    )
}

/** SwiftUI's inset grouped `List` and `Form`: sections on the screen's background, scrolling. */
@Composable
fun FormList(modifier: Modifier = Modifier, scroll: ScrollState = rememberScrollState(), content: @Composable ColumnScope.() -> Unit) {
    val scheme = LocalScheme.current
    CompositionLocalProvider(LocalContentColor provides scheme.primary, LocalTextStyle provides Fonts.body) {
        Column(
            modifier
                .fillMaxSize()
                .background(scheme.background)
                .verticalScroll(scroll)
                .padding(horizontal = 16.dp)
                .padding(top = 16.dp, bottom = 24.dp),
        ) { content() }
    }
}

/** SwiftUI's `Section` of an inset grouped list: its header, its rows on the row colour and separated, its footer. */
@Composable
fun FormSection(
    rowBackground: Color = LocalScheme.current.row,
    header: (@Composable () -> Unit)? = null,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val scheme = LocalScheme.current
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        if (header != null) {
            Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp)) {
                CompositionLocalProvider(LocalContentColor provides scheme.secondary, LocalTextStyle provides Fonts.footnote) { header() }
            }
        }
        SectionRows(rowBackground, scheme.separator, content)
        if (footer != null) {
            Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)) {
                CompositionLocalProvider(LocalContentColor provides scheme.secondary, LocalTextStyle provides Fonts.footnote) { footer() }
            }
        }
    }
}

/** A section's rows: each child a row with the list's insets, at least 44 high, a separator between two. */
@Composable
private fun SectionRows(background: Color, separator: Color, content: @Composable () -> Unit) {
    var edges by remember { mutableStateOf(emptyList<Int>()) }
    Layout(
        content = content,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .drawWithContent {
                drawContent()
                val inset = 16.dp.toPx()
                for (y in edges) drawLine(separator, Offset(inset, y.toFloat()), Offset(size.width, y.toFloat()), 1.dp.toPx() / 2)
            },
    ) { measurables, constraints ->
        val side = 16.dp.roundToPx()
        val room = 10.dp.roundToPx()
        val least = 44.dp.roundToPx()
        val width = constraints.maxWidth
        val inner = Constraints(maxWidth = max(0, width - 2 * side))
        val placeables = measurables.map { it.measure(inner) }
        val heights = placeables.map { if (it.height == 0) 0 else max(it.height + 2 * room, least) }
        layout(width, heights.sum()) {
            var y = 0
            val found = ArrayList<Int>()
            placeables.forEachIndexed { i, p ->
                if (heights[i] > 0) {
                    if (y > 0) found += y
                    p.place(side, y + (heights[i] - p.height) / 2)
                    y += heights[i]
                }
            }
            if (found != edges) edges = found
        }
    }
}

/** A button's look: SwiftUI's `.borderedProminent`, `.bordered`, or a plain button (a list row's, in the tint). */
enum class ButtonLook { prominent, bordered, plain }

/**
 * A button as SwiftUI draws it: `look`, in `tint` (the label in `label` when given: a prominent white button's blue
 * text), `large` (`.controlSize(.large)`), `wide` (as wide as its row), `destructive` (in red); `hint` is what a screen
 * reader says a tap does.
 */
@Composable
fun ActionButton(
    text: String,
    modifier: Modifier = Modifier,
    tag: String = "",
    look: ButtonLook = ButtonLook.plain,
    enabled: Boolean = true,
    large: Boolean = false,
    wide: Boolean = look == ButtonLook.plain,
    tint: Color = LocalScheme.current.tint,
    label: Color? = null,
    destructive: Boolean = false,
    hint: String? = null,
    icon: ImageVector? = null,
    style: TextStyle = Fonts.body,
    onClick: () -> Unit,
) {
    val red = Color(255, 59, 48)
    val base = if (destructive) red else tint
    val fill = when (look) {
        ButtonLook.prominent -> base
        ButtonLook.bordered -> base.copy(alpha = 0.15f)
        ButtonLook.plain -> Color.Transparent
    }
    val content = label ?: if (look == ButtonLook.prominent) Color.White else base
    val shape = RoundedCornerShape(if (large) 12.dp else 8.dp)
    Row(
        modifier
            .tagged(tag)
            .then(if (wide) Modifier.fillMaxWidth() else Modifier)
            .alpha(if (enabled) 1f else 0.4f)
            .defaultMinSize(minHeight = if (look == ButtonLook.plain) 22.dp else if (large) 50.dp else 34.dp)
            .clip(shape)
            .background(fill)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = hint, onClick = onClick)
            .padding(horizontal = if (look == ButtonLook.plain) 0.dp else 14.dp, vertical = if (look == ButtonLook.plain) 0.dp else 7.dp),
        horizontalArrangement = if (look == ButtonLook.plain) Arrangement.Start else Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
            if (text.isNotEmpty()) Spacer(Modifier.width(6.dp))
        }
        if (text.isNotEmpty()) {
            Text(
                text,
                color = content,
                style = style.weight(if (look == ButtonLook.prominent) FontWeight.SemiBold else null),
                textAlign = if (look == ButtonLook.plain) TextAlign.Start else TextAlign.Center,
            )
        }
    }
}

/** SwiftUI's `Toggle` in a list: its label, and a switch at the row's end; the row is what a tap and the tests find. */
@Composable
fun ToggleRow(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String = "",
    enabled: Boolean = true,
    label: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .tagged(tag)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) { label() }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedTrackColor = Color(52, 199, 89),
                checkedThumbColor = Color.White,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = Color(120, 120, 128).copy(alpha = 0.32f),
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

/**
 * SwiftUI's `Picker` in a list, as a menu: its title, the choice shown at the row's end; a tap opens the menu over the
 * screen (`Overlay`), where a choice closes it. `options` are values and their labels.
 */
@Composable
fun PickerRow(
    title: String,
    options: List<Pair<String, String>>,
    selection: String,
    onSelect: (String) -> Unit,
    tag: String = "",
    enabled: Boolean = true,
) {
    val scheme = LocalScheme.current
    var open by remember { mutableStateOf(false) }
    var anchor by remember { mutableStateOf(Rect.Zero) }
    val shown = options.firstOrNull { it.first == selection }?.second ?: selection
    Row(
        Modifier
            .fillMaxWidth()
            .tagged(tag)
            .onGloballyPositioned { anchor = it.boundsInRoot() }
            .clickable(enabled = enabled, role = Role.DropdownList) { open = true }
            .semantics { stateDescription = shown },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, Modifier.weight(1f))
        Text(shown, Modifier.widthIn(max = 220.dp), color = scheme.secondary, maxLines = 2, textAlign = TextAlign.End)
        Icon(Icons.Filled.UnfoldMore, contentDescription = null, tint = scheme.secondary, modifier = Modifier.size(16.dp))
    }
    if (open) {
        Overlay {
            Menu(anchor, options, selection, onSelect = {
                open = false
                onSelect(it)
            }, onDismiss = { open = false })
        }
    }
}

/** A picker's menu over the screen, under its row (or over it, near the foot); a tap outside closes it. */
@Composable
private fun Menu(anchor: Rect, options: List<Pair<String, String>>, selection: String, onSelect: (String) -> Unit, onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    val scheme = Scheme.light
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onDismiss() } }) {
        Column(
            Modifier
                .layout { measurable, constraints ->
                    val p = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                    val margin = 8.dp.roundToPx()
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        val x = (anchor.right.roundToInt() - p.width).coerceIn(margin, max(margin, constraints.maxWidth - p.width - margin))
                        val below = anchor.bottom.roundToInt()
                        val y = if (below + p.height <= constraints.maxHeight - margin) below
                        else max(margin, anchor.top.roundToInt() - p.height)
                        p.place(x, y)
                    }
                }
                .width(260.dp)
                .shadow(12.dp, RoundedCornerShape(12.dp))
                .background(scheme.row, RoundedCornerShape(12.dp))
                .testTag("menu")
                .padding(vertical = 4.dp),
        ) {
            for ((value, text) in options) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { onSelect(value) }
                        .semantics { if (value == selection) stateDescription = "Selected" }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(26.dp)) {
                        if (value == selection) Icon(Icons.Filled.Check, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(18.dp))
                    }
                    Text(text, color = scheme.primary, style = Fonts.body)
                }
            }
        }
    }
}

/**
 * SwiftUI's `Stepper` in a list: its label, and − and + at the row's end, found by the tests as `<tag>-Decrement` and
 * `<tag>-Increment` (the names XCUITest gives a stepper's buttons).
 */
@Composable
fun StepperRow(
    value: Long,
    range: LongRange,
    onChange: (Long) -> Unit,
    tag: String = "",
    enabled: Boolean = true,
    label: @Composable () -> Unit,
) {
    val scheme = LocalScheme.current
    Row(Modifier.fillMaxWidth().tagged(tag), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { label() }
        Spacer(Modifier.width(12.dp))
        Row(Modifier.clip(RoundedCornerShape(8.dp)).background(scheme.primary.copy(alpha = 0.08f)), verticalAlignment = Alignment.CenterVertically) {
            StepButton(Icons.Filled.Remove, "Decrement", if (tag.isEmpty()) "" else "$tag-Decrement", enabled && value > range.first) {
                onChange(value - 1)
            }
            Box(Modifier.width(1.dp).height(18.dp).background(scheme.separator))
            StepButton(Icons.Filled.Add, "Increment", if (tag.isEmpty()) "" else "$tag-Increment", enabled && value < range.last) {
                onChange(value + 1)
            }
        }
    }
}

@Composable
private fun StepButton(icon: ImageVector, name: String, tag: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .tagged(tag)
            .alpha(if (enabled) 1f else 0.35f)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = name, onClick = onClick)
            .semantics { this.stateDescription = name }
            .size(width = 47.dp, height = 32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = name, tint = LocalScheme.current.primary, modifier = Modifier.size(18.dp))
    }
}

/**
 * SwiftUI's `TextField` with `.roundedBorder`, one line: `placeholder` while empty; no capitalisation, correction or
 * suggestion, as every field of the app is an address, a hash or an amount.
 */
@Composable
fun FieldBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    tag: String = "",
    style: TextStyle = Fonts.body,
    keyboardType: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
    bordered: Boolean = true,
    /** The keyboard's Done, when given (SwiftUI's `.submitLabel(.done)` and `.onSubmit`). */
    onDone: (() -> Unit)? = null,
) {
    val scheme = LocalScheme.current
    val shape = RoundedCornerShape(6.dp)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.tagged(tag),
        enabled = enabled,
        singleLine = true,
        textStyle = style.copy(color = scheme.primary),
        cursorBrush = SolidColor(scheme.tint),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = keyboardType,
            imeAction = if (onDone != null) ImeAction.Done else ImeAction.Default,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        decorationBox = { field ->
            Box(
                if (bordered) {
                    Modifier
                        .fillMaxWidth()
                        .background(if (scheme.dark) Color(28, 28, 30) else Color.White, shape)
                        .border(1.dp / 2, scheme.separator, shape)
                        .padding(horizontal = 8.dp, vertical = 7.dp)
                } else {
                    Modifier.fillMaxWidth().padding(vertical = 4.dp)
                },
            ) {
                if (value.isEmpty()) Text(placeholder, style = style, color = scheme.secondary.copy(alpha = 0.45f), maxLines = 1)
                field()
            }
        },
    )
}

/** SwiftUI's `.minimumScaleFactor`: one line, its font made smaller, down to `minScale`, until it fits. */
@Composable
fun FittingText(text: String, style: TextStyle, minScale: Float, modifier: Modifier = Modifier) {
    var scale by remember(text) { mutableFloatStateOf(1f) }
    Text(
        text,
        modifier,
        style = style.copy(fontSize = style.fontSize * scale),
        maxLines = 1,
        softWrap = false,
        onTextLayout = { layout: TextLayoutResult ->
            if (layout.hasVisualOverflow && scale > minScale) scale = max(minScale, scale * 0.9f)
        },
    )
}

/**
 * A sheet's frame, as SwiftUI's `NavigationStack` with an inline title: the title at the centre of its bar, a button at
 * each end, the content under it. It takes every touch, so nothing under it is reached.
 */
@Composable
fun SheetFrame(
    title: String,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val scheme = LocalScheme.current
    CompositionLocalProvider(LocalContentColor provides scheme.primary, LocalTextStyle provides Fonts.body) {
        Column(Modifier.fillMaxSize().background(scheme.background).blockTouches()) {
            Box(Modifier.fillMaxWidth().statusBarsPadding().height(52.dp).padding(horizontal = 16.dp)) {
                if (leading != null) Box(Modifier.align(Alignment.CenterStart)) { leading() }
                Text(title, Modifier.align(Alignment.Center).semantics { heading() }, style = Fonts.headline, maxLines = 1)
                if (trailing != null) Box(Modifier.align(Alignment.CenterEnd)) { trailing() }
            }
            Box(Modifier.weight(1f).fillMaxWidth().navigationBarsPadding().imePadding()) { content() }
        }
    }
}

/** A sheet's toolbar button: its title in the tint, `semibold` for a confirmation (Done). */
@Composable
fun BarButton(text: String, tag: String = "", enabled: Boolean = true, confirm: Boolean = false, onClick: () -> Unit) {
    ActionButton(
        text,
        tag = tag,
        enabled = enabled,
        wide = false,
        style = Fonts.body.weight(if (confirm) FontWeight.SemiBold else null),
        onClick = onClick,
    )
}

/** The layer over the screens and their sheets: what `Overlay` puts there, in the order it came. */
class Overlays {
    internal val entries = mutableStateListOf<Pair<Any, @Composable () -> Unit>>()

    /** Whether anything is shown in the layer. */
    val shown: Boolean get() = entries.isNotEmpty()
}

val LocalOverlays = staticCompositionLocalOf { Overlays() }

/** Draws `content` in the layer over the screens while this is in the composition: a popover, an alert, a menu. */
@Composable
fun Overlay(content: @Composable () -> Unit) {
    val overlays = LocalOverlays.current
    val latest by rememberUpdatedState(content)
    val key = remember { Any() }
    DisposableEffect(overlays, key) {
        val body: @Composable () -> Unit = { latest() }
        overlays.entries.add(key to body)
        onDispose { overlays.entries.removeAll { it.first === key } }
    }
}

/** What the layer holds, drawn over everything but the privacy cover. */
@Composable
fun OverlayLayer(overlays: Overlays) {
    for ((key, content) in overlays.entries) {
        androidx.compose.runtime.key(key) { content() }
    }
}

/** SwiftUI's `.alert` with a destructive button and Cancel, over a dimmed screen. */
@Composable
fun Alert(title: String, message: String, confirm: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    BackHandler(onBack = onCancel)
    val scheme = Scheme.light
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).blockTouches(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .width(290.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.row)
                .testTag("alert"),
        ) {
            Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, Modifier.semantics { heading() }, style = Fonts.headline, color = scheme.primary, textAlign = TextAlign.Center)
                Text(message, style = Fonts.footnote, color = scheme.primary, textAlign = TextAlign.Center)
            }
            Box(Modifier.fillMaxWidth().height(1.dp / 2).background(scheme.separator))
            Row(Modifier.fillMaxWidth().height(44.dp)) {
                AlertButton("Cancel", Modifier.weight(1f), Color(0, 122, 255), FontWeight.SemiBold, onCancel)
                Box(Modifier.width(1.dp / 2).fillMaxHeight().background(scheme.separator))
                AlertButton(confirm, Modifier.weight(1f), Color(255, 59, 48), FontWeight.Normal, onConfirm)
            }
        }
    }
}

@Composable
private fun AlertButton(text: String, modifier: Modifier, color: Color, weight: FontWeight, onClick: () -> Unit) {
    Box(modifier.fillMaxSize().clickable(role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(text, color = color, style = Fonts.body.weight(weight))
    }
}
