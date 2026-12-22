// The Wallet screen, on the brand's blue. With no wallet open, the first screen: Create new wallet and Restore wallet
// one over the other, Restore's field (its words one line of dots until its eye shows them, then as many lines as they
// take, up to its cap) with OK, Back and Paste under it, and the server's line at the foot. With a wallet open, as the
// web wallet's Wallet tab (`walletTab` in `src/ui/main.ts`), in its order: the coins seen and not fetched (with, while
// following with a sync every N heights, in how many blocks the fetch is due), a new wallet's 24 words (shown once),
// the Dust total with its chains on a tap (or, for a wallet opened from a Zswap seed, that it has no Dust key), a
// problem or a notice, one row a shielded token with its coins on a tap, a coin's details on a tap, and "Read where
// coins were spent"; then the unshielded tokens (`UnshieldedSection`): a switch, on from the first sync until it is
// turned off (a read names the wallet's unshielded address to the server), and with it on one row a token type with its
// outputs on a tap. A part the server does not serve says so in its place, and the others show. A wallet with nothing
// synced yet shows its first sync instead of balances of nothing: "Syncing", a bar of the sync's phases done and the
// phase under way, then the balances; or, when that sync failed, its reason and Try again.
//
// Restore's words are held by the screen alone (`remember`: never saved with the activity's state), and Paste clears
// the clipboard it read them from, as a paste from the field's own menu, Ctrl+V or a keyboard's paste does; Copy and
// Cut in the field copy the words as a secret (spec 00105, E1). While the field holds words, and while a new wallet's
// words show, the window's secure flag is set (`SecureWhile`).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/WalletScreen.swift.

package umbra.app

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import umbra.wallet.ChainView
import umbra.wallet.CoinView
import umbra.wallet.DustView
import umbra.wallet.SyncProgress
import umbra.wallet.UnshieldedOutputView
import umbra.wallet.UnshieldedTopicState
import umbra.wallet.UnshieldedView
import umbra.wallet.WalletView
import umbra.wallet.isoString

/** The rows that stand out on the blue: the incoming banner and a new wallet's words. */
private val highlighted = Color.White.copy(alpha = 0.16f)

/** The text under the bright text of the Wallet screen. */
private val dim = Color.White.copy(alpha = 0.75f)

@Composable
fun WalletScreen() {
    val model = LocalModel.current
    FormList {
        val state = model.state
        if (state != null) {
            if (model.nothingSynced && (model.running || model.syncFailure != null)) {
                if (model.newWords.isNotEmpty()) NewWordsSection()
                FirstSyncSection(server = state.view.server)
            } else {
                walletSections(state)
            }
        } else if (model.launched) {
            WelcomeSections()
        } else {
            // At launch, while the Keystore is read and a wallet it holds is opened; its first sync, if it has nothing
            // synced, shows as above once it is open.
            FormSection {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Color.White)
                }
            }
        }
    }
}

@Composable
private fun walletSections(s: WalletState) {
    val model = LocalModel.current
    val v = s.view
    PendingBanner(coins = v.pending, dust = v.dust?.pending ?: 0L, readIn = v.readIn, following = v.following != null)
    if (model.newWords.isNotEmpty()) NewWordsSection()
    val dust = v.dust
    if (dust != null && v.served.dust == false) {
        NotServedSection(title = "DUST", text = "This server does not serve mod-dust: no Dust is read, and no fee can be paid.", id = "dust-not-served")
    } else if (dust != null) {
        DustSection(dust)
    } else {
        NoDustSection()
    }
    if (model.error.isNotEmpty() || model.notice.isNotEmpty()) {
        FormSection {
            if (model.error.isNotEmpty()) Message(model.error, onBlue = true)
            if (model.notice.isNotEmpty()) Message(model.notice, bad = false, onBlue = true)
        }
    }
    TokensSection(v)
    UnshieldedSection(v)
}

/** In place of a part the server does not serve: its name and what follows from its absence. */
@Composable
fun NotServedSection(title: String, text: String, id: String) {
    FormSection {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Fonts.caption.weight(FontWeight.SemiBold), color = dim)
            Text("Unavailable", style = Fonts.title3.weight(FontWeight.SemiBold))
            Text(text, Modifier.testTag(id), style = Fonts.footnote)
        }
    }
}

/**
 * A wallet's first sync, while it has nothing to show: "Syncing", a bar of the phases done of those a first sync runs,
 * the phase under way in words and which of them it is; when the sync failed, its reason and Try again, and no bar.
 */
@Composable
fun FirstSyncSection(
    /** The server the wallet syncs from. */
    server: String,
) {
    val model = LocalModel.current
    FormSection {
        if (model.running) syncing(model.progress ?: SyncProgress.starting(dust = model.hasDust), server) else failed(server)
    }
}

@Composable
private fun syncing(p: SyncProgress, server: String) {
    val percent = (p.fraction * 100).roundToInt()
    val step = min(p.done + 1, p.total)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Syncing", Modifier.testTag("first-sync-title").semantics { heading() }, style = Fonts.title2.weight(FontWeight.SemiBold))
        LinearProgressIndicator(
            progress = { p.fraction.toFloat() },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("first-sync-bar")
                .semantics {
                    contentDescription = "The first sync"
                    stateDescription = "$percent percent: ${p.step}, step $step of ${p.total}"
                },
            color = Color.White,
            trackColor = Color.White.copy(alpha = 0.3f),
        )
        Text(p.step, Modifier.testTag("first-sync-step"), style = Fonts.callout)
        Text("Step $step of ${p.total}. The balances show when the sync ends.", style = Fonts.footnote, color = dim)
        Text("From $server", style = Fonts.footnote, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun failed(server: String) {
    val model = LocalModel.current
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "The first sync failed",
            Modifier.testTag("first-sync-failed").semantics { heading() },
            style = Fonts.title2.weight(FontWeight.SemiBold),
        )
        Message(model.syncFailure ?: "", onBlue = true, place = "first-sync")
        Text("Nothing of it was kept. The wallet syncs from $server.", style = Fonts.footnote, color = dim)
        ActionButton(
            "Try again",
            tag = "first-sync-retry",
            look = ButtonLook.prominent,
            large = true,
            tint = Color.White,
            label = Brand.blue,
        ) { model.launch { sync() } }
    }
}

/** The first screen: a new wallet or a restored one, and where it would sync from. */
@Composable
fun WelcomeSections() {
    val model = LocalModel.current
    // The words typed or pasted, held by the screen alone.
    var secret by remember { mutableStateOf("") }
    // Restore's words show as dots, as a password field's do, until the eye shows them: hidden at each opening of the
    // screen.
    var wordsHidden by remember { mutableStateOf(true) }
    val field = remember { FocusRequester() }
    var focusField by remember { mutableStateOf(false) }
    SecureWhile(active = secret.isNotEmpty())
    LaunchedEffect(model.restoring, focusField) {
        if (model.restoring && focusField) {
            focusField = false
            runCatching { field.requestFocus() }
        }
    }
    FormSection(footer = { serverLine() }) {
        if (model.restoring) {
            restore(
                secret = secret,
                onSecret = { secret = it },
                wordsHidden = wordsHidden,
                onWordsHidden = { wordsHidden = it },
                field = field,
            )
        } else {
            choice(onRestore = {
                model.choose(restoring = true)
                wordsHidden = true
                focusField = true
            })
        }
        if (model.running) Text(model.busy, style = Fonts.callout)
        if (model.error.isNotEmpty()) Message(model.error, onBlue = true)
    }
}

/** The server's line at the foot, with a link to Config. */
@Composable
private fun serverLine() {
    val model = LocalModel.current
    val line = buildAnnotatedString {
        append("Server ${model.config.serverTrimmed} on ${networkLabel(model.config.network)}. Change it in ")
        val link = LinkAnnotation.Clickable(
            tag = "config",
            styles = TextLinkStyles(SpanStyle(color = Color.White, textDecoration = TextDecoration.Underline)),
            linkInteractionListener = LinkInteractionListener { model.tab = Tab.config },
        )
        withLink(link) { append("Config") }
        append(".")
    }
    Text(line, Modifier.testTag("server-line"), style = Fonts.footnote, color = dim)
}

@Composable
private fun choice(onRestore: () -> Unit) {
    val model = LocalModel.current
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Your wallet", style = Fonts.title2.weight(FontWeight.SemiBold))
        ActionButton(
            "Create new wallet",
            tag = "create-wallet",
            look = ButtonLook.prominent,
            enabled = !model.running,
            large = true,
            wide = true,
            tint = Color.White,
            label = Brand.blue,
        ) { model.launch { createWallet() } }
        ActionButton("Restore wallet", tag = "restore-wallet", look = ButtonLook.bordered, enabled = !model.running, large = true, wide = true) {
            onRestore()
        }
    }
}

@Composable
private fun restore(
    secret: String,
    onSecret: (String) -> Unit,
    wordsHidden: Boolean,
    onWordsHidden: (Boolean) -> Unit,
    field: FocusRequester,
) {
    val model = LocalModel.current
    val focus = LocalFocusManager.current
    val enabled = !model.running
    val box = RoundedCornerShape(10.dp)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Restore wallet", style = Fonts.title2.weight(FontWeight.SemiBold))
        Text(
            "Type or paste your wallet's words. They are kept in this device's Keystore only: never in a file, a log or a request.",
            style = Fonts.footnote,
            color = dim,
        )
        Text("Mnemonic (12 to 24 words)", style = Fonts.subheadline.weight(FontWeight.Medium))
        // The box is as high as its text: one line while hidden; while shown, one line when empty and a line more for
        // each line of words, up to the cap, then the words scroll inside. The buttons under it move with it.
        Box(
            Modifier
                .fillMaxWidth()
                .testTag("words-box")
                .background(Brand.deepBlue.copy(alpha = 0.35f), box)
                .border(1.dp, Color.White.copy(alpha = 0.35f), box),
        ) {
            Box(Modifier.fillMaxWidth().padding(boxPadding).padding(end = eyeRoom())) {
                wordsField(secret, onSecret, wordsHidden, field, enabled)
            }
            eye(wordsHidden, onWordsHidden, enabled, Modifier.align(Alignment.TopEnd))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton(
                "OK",
                Modifier.widthIn(min = 64.dp),
                tag = "open-wallet",
                look = ButtonLook.prominent,
                enabled = enabled,
                large = true,
                tint = Color.White,
                label = Brand.blue,
            ) {
                // The field is emptied as soon as the words are handed to the model.
                val words = secret
                onSecret("")
                focus.clearFocus()
                model.launch { this.restore(words) }
            }
            ActionButton("Back", tag = "back", look = ButtonLook.bordered, enabled = enabled, large = true) {
                onSecret("")
                model.choose(restoring = false)
            }
            Spacer(Modifier.weight(1f))
            ActionButton("Paste", tag = "paste-words", look = ButtonLook.bordered, enabled = enabled, large = true, icon = Icons.Outlined.ContentPaste) {
                // Words pasted are not left on the clipboard: the model takes them off it.
                model.pasteWords()?.let { onSecret(it) }
            }
        }
    }
}

/** The text field's room around its text: 5 at each side of a line, 8 above the first line and below the last. */
private val editorInset = 5.dp to 8.dp

/** The box's room around the field, at each side. */
private val boxPadding = 6.dp

/** The room the eye takes at the field's trailing edge, so no word runs under it; it grows with the text size. */
@Composable
private fun eyeRoom(): Dp = bodyScaled(38.dp)

/** `size` at the default text size, scaled as the body text's size is (SwiftUI's `@ScaledMetric(relativeTo: .body)`). */
@Composable
private fun bodyScaled(size: Dp): Dp = size * (with(LocalDensity.current) { Fonts.body.fontSize.toDp() } / 17.dp)

/**
 * The words fields' clipboard (spec 00105, E1): a paste from the field's own menu or Ctrl+V takes the text off the
 * clipboard, as Restore's Paste button does (`Clipboard.take`); Copy and Cut in the shown field copy the selected words
 * as the app copies a secret (`Clipboard.copy`: marked sensitive, cleared after two minutes). Whether there is text to
 * paste is asked of the clipboard without reading it, for the menu. The fields reach the clipboard through these three
 * alone (Compose 1.7's text field with a value); a keyboard's own paste does not, and `wordsField` takes it.
 */
private class WordsClipboard(private val context: Context, private val base: ClipboardManager) : ClipboardManager {
    override fun getText(): AnnotatedString? = Clipboard.take(context)?.let { AnnotatedString(it) }

    override fun setText(annotatedString: AnnotatedString) {
        Clipboard.copy(context, annotatedString.text, secret = true)
    }

    override fun hasText(): Boolean = base.hasText()
}

/**
 * The words, hidden or shown, one value for both: a password field while hidden (one line of dots, nothing to copy,
 * nothing read out by TalkBack), a field of several lines while shown, as high as its lines up to the cap. Neither
 * capitalises, corrects or suggests a word: both take the keyboard of a password, which learns nothing typed. A paste in
 * either takes the words off the clipboard, and Copy and Cut in the shown one copy them as a secret (`WordsClipboard`).
 */
@Composable
private fun wordsField(secret: String, onSecret: (String) -> Unit, hidden: Boolean, field: FocusRequester, enabled: Boolean) {
    val context = LocalContext.current
    val base = LocalClipboardManager.current
    val clipboard = remember(context, base) { WordsClipboard(context, base) }
    // A keyboard's paste (its clipboard key or suggestion) hands the field the clipboard's text as typed text, past the
    // clipboard above: text of more than one character put in at once that is the clipboard's is taken off it. A
    // password's keyboard suggests no word, so such text is a paste.
    val onChange: (String) -> Unit = { new ->
        val added = inserted(old = secret, new = new)
        if (added.length > 1) Clipboard.takeIfHolding(context, added)
        onSecret(new)
    }
    CompositionLocalProvider(LocalClipboardManager provides clipboard) {
        wordsFieldInput(secret, onChange, hidden, field, enabled)
    }
}

/** The text `new` puts in place of a part of `old`: what lies between their common start and their common end. */
private fun inserted(old: String, new: String): String {
    var start = 0
    while (start < old.length && start < new.length && old[start] == new[start]) start += 1
    var end = 0
    while (end < old.length - start && end < new.length - start && old[old.length - 1 - end] == new[new.length - 1 - end]) end += 1
    return new.substring(start, new.length - end)
}

@Composable
private fun wordsFieldInput(secret: String, onSecret: (String) -> Unit, hidden: Boolean, field: FocusRequester, enabled: Boolean) {
    // Each line as high as the next, the first and the last too: the field is the editor's room and its lines.
    val style = TextStyle(
        fontSize = 17.sp,
        lineHeight = 22.sp,
        lineHeightStyle = LineHeightStyle(alignment = LineHeightStyle.Alignment.Center, trim = LineHeightStyle.Trim.None),
    ).mono().copy(color = Color.White)
    val keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password)
    // The most the box grows to while the words are shown: 120 at the default text size; at another, the field's part
    // of it scaled as the text's line is. Compose keeps a line the font's size times 22/17 (Android 14 scales large text
    // by less than its font scale, 22 sp by less than 17 sp).
    val line = with(LocalDensity.current) { style.fontSize.toDp() } * (style.lineHeight.value / style.fontSize.value)
    val cap = (120.dp - boxPadding * 2) * (line / 22.dp)
    val (side, top) = editorInset
    // The editor's room inside the field, so the field's frame holds it, as a text view's does.
    val room: @Composable (@Composable () -> Unit) -> Unit = { inner ->
        Box(Modifier.padding(horizontal = side, vertical = top)) { inner() }
    }
    if (hidden) {
        BasicTextField(
            value = secret,
            onValueChange = onSecret,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("mnemonic-field")
                .focusRequester(field)
                .semantics { contentDescription = "Mnemonic" },
            enabled = enabled,
            textStyle = style,
            keyboardOptions = keyboard,
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            cursorBrush = SolidColor(Color.White),
            decorationBox = room,
        )
    } else {
        BasicTextField(
            value = secret,
            onValueChange = onSecret,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = cap)
                .testTag("mnemonic-field")
                .focusRequester(field),
            enabled = enabled,
            textStyle = style,
            keyboardOptions = keyboard,
            singleLine = false,
            cursorBrush = SolidColor(Color.White),
            decorationBox = room,
        )
    }
}

/**
 * The eye at the field's trailing edge: shows the words, or hides them again, keeping what was typed or pasted. The
 * field shown in place of the other does not take the keyboard; a tap on it does.
 */
@Composable
private fun eye(wordsHidden: Boolean, onWordsHidden: (Boolean) -> Unit, enabled: Boolean, modifier: Modifier) {
    // The symbol at the body text's size: the eye's frame the same in both states at every text size, at least 44.
    Box(
        modifier
            .sizeIn(minWidth = 44.dp, minHeight = 44.dp)
            .testTag("words-eye")
            .clickable(enabled = enabled, role = Role.Button) { onWordsHidden(!wordsHidden) }
            .semantics { contentDescription = if (wordsHidden) "Show the words" else "Hide the words" },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (wordsHidden) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
            contentDescription = null,
            modifier = Modifier.size(bodyScaled(24.dp)),
            tint = Color.White.copy(alpha = 0.85f),
        )
    }
}

/** How long the banner says the wallet is reading before it offers Sync now again, in seconds (`PendingBanner.readWait`). */
val readWait: Double get() = if (LaunchArguments.contains("-UmbraUITestShortReadWait")) 3.0 else 20.0

/**
 * The banner of incoming coins: the scan of a height's entries (a topic's message, or the files' tails) found an output
 * of this wallet's, or a sync left one unread. Its record, the amount with it, comes with the private read of an update,
 * after the delay set in Config, or with a sync the user asks for (this banner's Sync now). Nothing when no coin is
 * incoming.
 *
 * With that read due (the delay passed, or a delay of 0) and the wallet following new heights, the wallet makes it on
 * its own at once: the banner says it is reading and offers no button, for the moment the read takes. If the coin is
 * still unread `readWait` seconds later (a server that does not answer, a read that failed), the banner offers Sync now
 * again.
 */
@Composable
fun PendingBanner(
    coins: Long,
    dust: Long,
    /** Blocks left before the private read; null when not known. */
    readIn: Long?,
    /** Whether the wallet follows new heights, and so makes the private read on its own when it is due. */
    following: Boolean,
) {
    if (coins + dust == 0L) return
    val model = LocalModel.current
    val left = readIn
    // Whether a read that was due has not come within `readWait` seconds of the banner showing it as under way.
    var late by remember { mutableStateOf(false) }
    // Whether the wallet is making the private read on its own now.
    val reading = left == 0L && following && !late
    // A read that is due and under way: if the coin is still here after the wait, Sync now is offered again.
    LaunchedEffect("$coins $dust ${left == 0L && following}") {
        late = false
        if (left != 0L || !following) return@LaunchedEffect
        delay((readWait * 1000).toLong())
        late = true
    }
    // When its amount comes.
    val one = coins + dust == 1L
    val its = if (one) "its amount" else "their amounts"
    val whenText = when {
        reading -> "reading $its privately…"
        left == null -> "Sync now reads $its."
        left > 0 -> "an update reads $its privately in ${plural(left, "block")}, or Sync now at once."
        late -> "$its ${if (one) "is" else "are"} not read yet. Sync now reads ${if (one) "it" else "them"}."
        else -> "the next update reads $its privately, or Sync now."
    }
    FormSection(rowBackground = highlighted) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val what = listOf(
                if (coins > 0) plural(coins, "incoming coin") else "",
                if (dust > 0) plural(dust, "incoming Dust coin") else "",
            ).filter { it.isNotEmpty() }.joinToString(" and ")
            Text(what, Modifier.testTag("pending-what"), style = Fonts.headline)
            Text("Seen on the chain by this device's scan; $whenText", Modifier.testTag("pending-when"), style = Fonts.footnote)
            if (!reading) {
                ActionButton(
                    if (model.running) "Syncing…" else "Sync now",
                    tag = "pending-sync",
                    look = ButtonLook.prominent,
                    enabled = !model.running,
                    tint = Color.White,
                    label = Brand.blue,
                ) { model.launch { sync() } }
            }
        }
    }
}

/** A new wallet's 24 words, shown once, until "I saved them". */
@Composable
fun NewWordsSection() {
    val model = LocalModel.current
    var copied by remember { mutableStateOf(false) }
    SecureWhile(active = true)
    FormSection(rowBackground = highlighted) {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Your new wallet's 24 words", style = Fonts.headline)
            Text(
                "Write them down now. Only this device's Keystore keeps them: after Logout, or on another device, this wallet opens only from them.",
                style = Fonts.footnote,
            )
            Text(model.newWords, Modifier.testTag("new-words"), style = Fonts.callout.mono())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(if (copied) "Copied" else "Copy", tag = "copy-words", look = ButtonLook.bordered) {
                    model.copy(model.newWords, secret = true)
                    copied = true
                }
                ActionButton("I saved them", tag = "hide-words", look = ButtonLook.prominent, tint = Color.White, label = Brand.blue) {
                    model.hideWords()
                }
            }
        }
    }
}

/** The Dust total, and its chains on a tap. */
@Composable
fun DustSection(dust: DustView) {
    FormSection {
        Fold(key = "dust", label = {
            Column(Modifier.padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("DUST", style = Fonts.caption.weight(FontWeight.SemiBold), color = dim)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FittingText(
                        units(dust.balance, 15),
                        TextStyle(fontSize = 34.sp, lineHeight = 41.sp, fontWeight = FontWeight.SemiBold).digits(),
                        minScale = 0.5f,
                        modifier = Modifier.alignByBaseline().weight(1f, fill = false).testTag("dust-balance"),
                    )
                    Text("DUST", Modifier.alignByBaseline(), style = Fonts.callout.weight(FontWeight.Medium))
                }
                Text(plural(dust.chains.size, "chain"), style = Fonts.footnote, color = dim)
            }
        }) {
            if (dust.chains.isEmpty()) {
                Text("No Dust chain found. Dust comes from Night registered for it.", style = Fonts.footnote)
            } else {
                for (c in dust.chains) chainRow(c)
            }
            Text(
                "Valued at ${clockOf(dust.at)} UTC; synced to height ${dust.height?.let { int(it) } ?: "–"}, " +
                    "era from ${dust.eraFirstHeight?.let { int(it) } ?: "–"}.",
                style = Fonts.footnote,
                color = dim,
            )
        }
    }
}

@Composable
private fun chainRow(c: ChainView) {
    val scheme = LocalScheme.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("chain-${c.index}"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PairRow(name = "First coin", value = int(c.index))
        PairRow(name = "Night", value = units(c.nightValue, 6))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Night state", Modifier.weight(1f), style = Fonts.callout, color = scheme.secondary)
            val seconds = c.nightSpentTime?.toDoubleOrNull()
            if (seconds != null) {
                Badge("spent ${isoString(milliseconds = (seconds * 1000).toLong()).take(10)}")
            } else {
                Badge("unspent", Tone.success)
            }
        }
        PairRow(name = "Coin now at", value = int(c.position))
        PairRow(name = "Fees paid", value = c.steps.toString())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Check", Modifier.weight(1f), style = Fonts.callout, color = scheme.secondary)
            Badge(c.status, if (c.status == "checked") Tone.success else Tone.warning)
        }
        PairRow(name = "Worth, DUST", value = units(c.value, 15))
    }
}

/** In place of the Dust total, for a wallet with no Dust key (one opened from a Zswap seed): what it does not do. */
@Composable
fun NoDustSection() {
    FormSection {
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("DUST", style = Fonts.caption.weight(FontWeight.SemiBold), color = dim)
            Text(
                "This wallet has no Dust key: it was opened from a Zswap seed, which holds shielded keys only. Its Dust is not read, and it cannot pay a fee.",
                Modifier.testTag("no-dust"),
                style = Fonts.footnote,
            )
        }
    }
}

/** One row a shielded token: its unspent balance; its coins on a tap, one line each; a coin's details on a tap. */
@Composable
fun TokensSection(view: WalletView) {
    val model = LocalModel.current
    val types = view.coins.map { it.type }.distinct()
    val unreadSpends = view.coins.any { it.spent && it.spentHeight == null }
    FormSection(header = { Text("Shielded tokens", style = Fonts.headline, color = Color.White) }) {
        if (view.served.shielded == false) {
            Text("Unavailable", style = Fonts.title3.weight(FontWeight.SemiBold))
            Text(
                "This server does not serve mod-shielded.",
                Modifier.testTag("shielded-not-served"),
                style = Fonts.footnote,
                color = Color.White.copy(alpha = 0.8f),
            )
        } else if (types.isEmpty()) {
            Text(
                "No shielded coin found${if (view.shieldedHeight == null) " yet" else ""}.",
                Modifier.testTag("no-coins"),
                style = Fonts.callout,
                color = Color.White.copy(alpha = 0.8f),
            )
        }
        for (type in types) tokenRow(view, type)
        if (unreadSpends) {
            ActionButton(
                "Read where coins were spent",
                enabled = !model.running,
                hint = "Reads the nullifier table: it shows the server that this wallet holds a spent coin",
            ) { model.launch { readSpendPlaces() } }
        }
    }
}

@Composable
private fun tokenRow(view: WalletView, type: String) {
    val t = tokenOf(type)
    val coins = view.coins.filter { it.type == type }
    val unspent = coins.filter { !it.spent }
    val balance = unspent.fold("0") { sum, c -> addDecimal(sum, c.value) }
    Fold(key = type, tag = "token-${t.symbol}", label = {
        Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(t.symbol, style = Fonts.headline)
                Text(
                    "${plural(unspent.size, "coin")}${if (coins.size > unspent.size) ", ${int(coins.size - unspent.size)} spent" else ""}",
                    style = Fonts.caption,
                    color = dim,
                )
            }
            Spacer(Modifier.width(8.dp))
            FittingText(units(balance, t.decimals), Fonts.title3.weight(FontWeight.SemiBold).digits(), minScale = 0.6f)
        }
    }) {
        for (c in coins) coinRow(c, t.decimals)
        PairRow(name = "Token type", value = type, mono = true, long = true)
    }
}

@Composable
private fun coinRow(c: CoinView, decimals: Int) {
    Fold(key = "coin:${c.commitment}", tag = "coin-${c.position}", label = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(units(c.value, decimals), Modifier.weight(1f), style = Fonts.callout.digits())
            when {
                c.spent -> Badge("spent")
                c.sentIn != null -> Badge("sent, not seen yet", Tone.warning)
                else -> Badge("unspent", Tone.success)
            }
        }
    }) {
        PairRow(name = "Position", value = int(c.position))
        if (c.spent) PairRow(name = "Spent at", value = c.spentHeight?.let { "height ${int(it)}" } ?: "height not read yet")
        PairRow(
            name = "Path",
            value = if (c.spent) {
                "–"
            } else {
                c.pathHeight?.let { "to the root of ${int(it)}${if (c.groupReadFull) "" else " (group still filling)"}" } ?: "group not read yet"
            },
        )
        PairRow(name = "Commitment", value = c.commitment, mono = true, long = true)
    }
}

/**
 * The unshielded tokens (the web wallet's `unshieldedCard`), behind a switch the web wallet does not have: a read of them
 * names the wallet's unshielded address to the server. They are read from the first sync until the switch turns that
 * off, and the section says what the server learns. With it on: one row a token type with its balance (the sum of the
 * outputs with no spent height) and its outputs on a tap, an output's other figures on a tap; in place of the rows, that
 * the server does not serve them or that the last read failed. A wallet opened from a Zswap seed has no unshielded key,
 * and no switch.
 */
@Composable
fun UnshieldedSection(view: WalletView) {
    val model = LocalModel.current
    FormSection(header = { Text("Unshielded tokens", style = Fonts.headline, color = Color.White) }) {
        if (view.addresses.unshielded == null) {
            Text(
                "This wallet has no unshielded key: it was opened from a Zswap seed, which holds shielded keys only.",
                Modifier.testTag("no-unshielded-key"),
                style = Fonts.footnote,
            )
        } else {
            ToggleRow(
                checked = model.config.unshielded,
                onCheckedChange = { on -> model.launch { setUnshielded(on) } },
                tag = "unshielded-switch",
                enabled = !model.running,
            ) {
                Text("Read unshielded tokens")
            }
            val u = view.unshielded
            if (!model.config.unshielded) {
                Text(
                    "Off: nothing is asked about them. Turned on, each read names this wallet's unshielded address to the server " +
                        "${view.server}, in the clear: the server learns that this device holds that address. The address and its outputs are " +
                        "public on chain. Nothing of the shielded tokens or the Dust is in those requests.",
                    Modifier.testTag("unshielded-off"),
                    style = Fonts.footnote,
                    color = Color.White.copy(alpha = 0.8f),
                )
            } else if (u != null) {
                unshieldedRows(view, u)
            }
        }
    }
}

@Composable
private fun unshieldedRows(view: WalletView, u: UnshieldedView) {
    val types = u.outputs.map { it.type }.distinct()
    val height = u.height
    val problem = u.problem
    if (u.served == false) {
        Text(
            "This server does not serve unshielded tokens (its module mod-unshielded answers not found). The shielded tokens and the Dust " +
                "are not affected.${if (u.outputs.isEmpty()) "" else " The outputs below are what an earlier read held."}",
            Modifier.testTag("unshielded-not-served"),
            style = Fonts.footnote,
        )
    } else if (problem != null) {
        Message(
            "The unshielded outputs could not be read: $problem${height?.let { ". The outputs below are of height ${int(it)}" } ?: ""}.",
            onBlue = true,
            place = "unshielded",
        )
    } else if (height == null) {
        Text("Not read yet: a sync reads them.", Modifier.testTag("unshielded-not-read"), style = Fonts.footnote, color = Color.White.copy(alpha = 0.8f))
    }
    if (height != null && types.isEmpty() && u.served != false) {
        Text(
            "No unshielded output of this wallet's address at height ${int(height)}.",
            Modifier.testTag("no-outputs"),
            style = Fonts.callout,
            color = Color.White.copy(alpha = 0.8f),
        )
    }
    for (type in types) unshieldedTokenRow(u, type)
    if (u.served != false && problem == null && height != null) {
        // The last read that passed, and the height the rows are at now (frames may have moved it since).
        Text(lastRead(u, height), Modifier.testTag("unshielded-wallet-read"), style = Fonts.caption, color = dim)
    }
    if (u.served == true && u.topic == UnshieldedTopicState.refused) {
        Text(
            "The server refused the topic of new outputs: they are read again about every 10 seconds, and at each sync.",
            Modifier.testTag("unshielded-topic-refused"),
            style = Fonts.footnote,
            color = Color.White.copy(alpha = 0.8f),
        )
    }
    Text(
        "On: the server ${view.server} is asked for this wallet's unshielded address, in the clear.",
        Modifier.testTag("unshielded-on"),
        style = Fonts.caption,
        color = dim,
    )
}

/**
 * "Read at 12:00:00 UTC, at height N", or that the rows came from an earlier session; and whether new heights keep them
 * current.
 */
private fun lastRead(u: UnshieldedView, height: Long): String {
    val read = u.lastRead
    var out = read?.let { "Read at ${clockOf(it.at)} UTC, at height ${int(it.read.height)}." }
        ?: "Held from an earlier session, at height ${int(height)}; not read yet in this one."
    if (read != null && height != read.read.height) out += " Now at height ${int(height)}."
    if (u.inStep) out += " New heights keep them current."
    return out
}

@Composable
private fun unshieldedTokenRow(u: UnshieldedView, type: String) {
    val t = unshieldedTokenOf(type)
    val outputs = u.outputs.filter { it.type == type }
    val unspent = outputs.filter { !it.spent }
    val pending = unspent.filter { it.sentIn != null }
    val balance = u.balances.firstOrNull { it.type == type }?.value ?: "0"
    Fold(key = "u:$type", tag = "unshielded-token-${t.symbol}", label = {
        Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(t.symbol, style = Fonts.headline)
                Text(
                    "${plural(unspent.size, "output")}${if (outputs.size > unspent.size) ", ${int(outputs.size - unspent.size)} spent" else ""}" +
                        (if (pending.isEmpty()) "" else ", ${int(pending.size)} sent and not seen yet"),
                    style = Fonts.caption,
                    color = dim,
                )
            }
            Spacer(Modifier.width(8.dp))
            FittingText(units(balance, t.decimals), Fonts.title3.weight(FontWeight.SemiBold).digits(), minScale = 0.6f)
        }
    }) {
        for (o in outputs) unshieldedOutputRow(o, t.decimals)
        PairRow(name = "Token type", value = type, mono = true, long = true)
    }
}

@Composable
private fun unshieldedOutputRow(o: UnshieldedOutputView, decimals: Int) {
    Fold(key = "output:${o.key}", tag = "output-${o.key}", label = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(units(o.value, decimals), Modifier.weight(1f), style = Fonts.callout.digits())
            when {
                o.spent -> Badge("spent")
                o.sentIn != null -> Badge("sent, not seen yet", Tone.warning)
                else -> Badge("unspent", Tone.success)
            }
        }
    }) {
        PairRow(name = "Created at", value = "height ${int(o.height)}, transaction ${int(o.txIndex)}")
        o.blockTime?.let { PairRow(name = "Block time", value = "${it.take(19).replace("T", " ")} UTC") }
        o.spentHeight?.let { PairRow(name = "Spent at", value = "height ${int(it)}, transaction ${o.spentTransaction?.let { n -> int(n) } ?: "0"}") }
        PairRow(name = "Output", value = "number ${int(o.outputNo)} of the intent")
        PairRow(name = "Intent hash", value = o.intentHash, mono = true, long = true)
    }
}

/** What names the output: its intent's hash and its number in it. */
val UnshieldedOutputView.key: String get() = "$intentHash/$outputNo"
