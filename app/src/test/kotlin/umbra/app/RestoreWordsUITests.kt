// Restore's field for the words (plan 00067, tasks 7.0.14 and 7.0.21), as a screen test on the JVM: the words hidden at
// each opening of the screen (a password field, its value dots) in a box one line high, empty or holding the phrase;
// the eye showing them in a field that starts one line high, grows a line at a time with the words typed, stops at its
// cap (120 points at the default text size, scaled as the text's line is) and scrolls; the eye hiding them again with
// what was typed kept; Back emptying the field, the box one line again; a paste while hidden staying hidden and being
// the pasted text once shown; a paste while shown; OK from the hidden state opening the wallet with no alert or password
// offer after it. At every step the eye at the box's top trailing corner with the same frame and clear of the field,
// and OK, Back and Paste directly under the box, moving with it; at the default, a large and the largest accessibility
// text size (Android's font scales 1.8 and 2).
//
// The wallet is the fixture's (`-UmbraUITestFixture`: it sends no request), opened with the BIP-39 test phrase of zero
// entropy (public), the one phrase typed or pasted here; at the large sizes no wallet is opened. What the test reads is
// written to `CHECKS/words.txt`, the screenshots to `SHOTS`.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/RestoreWordsUITests.swift.

package umbra.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.test.core.app.ApplicationProvider
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The box's height at the default text size once the shown field holds more lines than it shows. */
const val wordsCap = 120f

/** The eye at the box's top trailing corner. */
fun WalletUITest.wordsEye(): WalletUITest.Element = el("words-eye")

/** The box around the field (its border): as high as the field. */
fun WalletUITest.wordsBox(): WalletUITest.Element = el("words-box")

/** The field while the words are hidden: a password field. */
fun WalletUITest.hiddenWordsField(): WalletUITest.Element =
    Element("mnemonic-field (hidden)", listOf((hasTestTag("mnemonic-field") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)) to false))

/** The field while the words are shown: the element with the field's identifier that is not a password field. */
fun WalletUITest.shownWordsField(): WalletUITest.Element =
    Element("mnemonic-field (shown)", listOf((hasTestTag("mnemonic-field") and SemanticsMatcher.keyNotDefined(SemanticsProperties.Password)) to false))

/** Paste, under its identifier or its label. */
fun WalletUITest.pasteWords(): WalletUITest.Element = if (el("paste-words").exists) el("paste-words") else el("Paste")

/** Whether the words are hidden: the password field there and the shown field not, or the other way round. */
fun WalletUITest.wordsHidden(): Boolean {
    val hidden = hiddenWordsField().exists
    assertNotEquals("one field at a time", hidden, shownWordsField().exists)
    return hidden
}

/** Taps the eye and checks the state it leaves, and the eye's label for the next tap. */
fun WalletUITest.tapEye(expectHidden: Boolean) {
    wordsEye().tap()
    val field = if (expectHidden) hiddenWordsField() else shownWordsField()
    assertTrue(if (expectHidden) "hidden" else "shown", field.waitForExistence(5.0))
    assertEquals(expectHidden, wordsHidden())
    assertEquals(if (expectHidden) "Show the words" else "Hide the words", wordsEye().label)
}

/** The hidden field's value: dots, never the words. */
fun WalletUITest.checkDots(): String {
    val value = hiddenWordsField().value ?: ""
    assertFalse("the hidden field holds something", value.isEmpty())
    assertFalse("no word in the hidden field's value", value.contains("abandon") || value.contains("art"))
    return value
}

/** Anything on the screen that offers to save, fill or suggest a password: an alert, or an element whose label names one. */
fun WalletUITest.passwordOffers(): List<String> {
    val found = ArrayList<String>()
    if (el("alert").exists) found.add("app alert: ${el("alert").label}")
    found += texts("a password's offer") { it.contains("password", ignoreCase = true) || it.contains("autofill", ignoreCase = true) }
        .map { "app: $it" }
    return found
}

/** Launches the app with no wallet at a text size and opens Restore wallet. */
fun WalletUITest.openRestore(size: String) {
    launch(listOf("-UmbraUITestReset", "-UIPreferredContentSizeCategoryName", size))
    assertTrue(el("restore-wallet").waitForExistence(20.0))
    el("restore-wallet").tap()
    assertTrue(wordsField().waitForExistence(5.0))
}

/** An element's frame once it has stopped moving (a row of the list follows the box's height). */
fun WalletUITest.settledFrame(element: WalletUITest.Element): Rect {
    var last = element.frame
    repeat(12) {
        pause(0.25)
        val now = element.frame
        if (now == last) return now
        last = now
    }
    return last
}

/** Whether two frames share more than a sliver. */
fun overlap(a: Rect, b: Rect): Boolean {
    val i = a.intersect(b)
    return i.width > 0.5f && i.height > 0.5f
}

/** The first step's layout at one text size, which every later step is held to: the eye's size, and how far under the box OK, Back and Paste each are. */
data class RestoreLayout(val eye: Size, val under: Map<String, Float>)

/** The device's clipboard. */
val clipboard: ClipboardManager
    get() = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)

/** Whether the clipboard holds text (`UIPasteboard.hasStrings`). */
fun clipboardHasText(): Boolean = clipboard.hasPrimaryClip() && !(clipboard.primaryClip?.getItemAt(0)?.text.isNullOrEmpty())

/**
 * Reads the box, the field, the eye and the buttons once the box has stopped moving, and checks: the eye at the box's
 * top trailing corner, its size the first step's; the field inside the box and ending before the eye starts (no word
 * under it); OK, Back and Paste under the box, each as far under it as at the first step, none of them over the eye, the
 * row's tallest directly under it. Writes what it read and returns the box's height.
 */
fun WalletUITest.checkRestoreLayout(step: String, reference: Array<RestoreLayout?>): Float {
    val box = settledFrame(wordsBox())
    val field = wordsField().frame
    val eye = wordsEye().frame
    val buttons = mapOf("ok" to el("open-wallet").frame, "back" to el("back").frame, "paste" to pasteWords().frame)
    assertEquals("$step: the eye at the box's top", box.top, eye.top, 0.5f)
    assertEquals("$step: the eye at the box's trailing edge", box.right, eye.right, 0.5f)
    assertTrue(
        "$step: the field $field inside the box $box",
        field.left >= box.left - 0.5f && field.top >= box.top - 0.5f && field.bottom <= box.bottom + 0.5f,
    )
    assertTrue("$step: the field ends before the eye starts", field.right <= eye.left + 0.5f)
    val under = HashMap<String, Float>()
    for ((name, frame) in buttons) {
        under[name] = frame.top - box.bottom
        assertTrue("$step: $name under the box", frame.top >= box.bottom - 0.5f)
        assertFalse("$step: $name clear of the eye", overlap(frame, eye))
    }
    assertTrue("$step: the buttons directly under the box", (under.values.minOrNull() ?: Float.POSITIVE_INFINITY) <= 30f)
    val r = reference[0]
    if (r != null) {
        assertEquals("$step: the eye's frame unchanged", r.eye.width, eye.width, 0.5f)
        assertEquals("$step: the eye's frame unchanged", r.eye.height, eye.height, 0.5f)
        for ((name, gap) in under) assertEquals("$step: $name moved with the box", r.under[name] ?: Float.NaN, gap, 0.5f)
    } else {
        reference[0] = RestoreLayout(eye.size, under)
    }
    val gaps = under.entries.sortedBy { it.key }.joinToString(", ") { "${it.key} ${it.value}" }
    record("words.txt", "$step\tbox ${box.height} high $box; eye $eye; field $field; under the box: $gaps")
    return box.height
}

class RestoreWordsUITests : WalletUITest() {
    @Test
    fun testRestoreWordsHidden() {
        launch(listOf("-UmbraUITestReset", "-UmbraUITestFixture"))
        assertTrue(el("token-twUSDC").waitForExistence(20.0))
        logout()

        // Hidden at the opening of the screen, the box one line high; the phrase typed shows as dots, the box still one
        // line high.
        el("restore-wallet").tap()
        val field = wordsField()
        assertTrue(field.waitForExistence(5.0))
        assertTrue("hidden at the opening", wordsHidden())
        assertEquals("Show the words", wordsEye().label)
        val layout = arrayOfNulls<RestoreLayout>(1)
        val oneLine = checkRestoreLayout("hidden, empty", layout)
        field.tap()
        field.typeText(publicPhrase)
        val dots = checkDots()
        record("words.txt", "typed while hidden\t${dots.length} characters of dots for ${publicPhrase.length} typed")
        assertEquals("no password offer while the hidden field is being typed in", emptyList<String>(), passwordOffers())
        assertEquals("one line while hidden, holding the phrase", oneLine, checkRestoreLayout("hidden, the phrase typed", layout), 0.5f)
        shot("restore-hidden")

        // The eye shows them: the same text, the box taller and at its cap; then hides them again: one line.
        tapEye(expectHidden = false)
        assertEquals(publicPhrase, wordsField().value)
        record("words.txt", "shown\tthe phrase typed")
        val capped = checkRestoreLayout("shown, the phrase", layout)
        assertTrue("taller with the phrase", capped > oneLine + 0.5f)
        assertTrue("never above the cap", capped <= wordsCap + 0.5f)
        shot("restore-shown")
        tapEye(expectHidden = true)
        assertEquals(dots, checkDots())
        assertEquals(oneLine, checkRestoreLayout("hidden again, the phrase", layout), 0.5f)
        tapEye(expectHidden = false)
        assertEquals("the text kept through both taps", publicPhrase, wordsField().value)
        assertEquals(capped, checkRestoreLayout("shown again, the phrase", layout), 0.5f)

        // Read, not asserted: what typing does in the hidden field once it holds words and takes the keyboard again.
        tapEye(expectHidden = true)
        wordsField().tap()
        wordsField().typeText(" x")
        tapEye(expectHidden = false)
        val after = wordsField().value ?: ""
        record(
            "words.txt",
            "typed \" x\" in the hidden field again\t" +
                if (after == "$publicPhrase x") "kept: the phrase and \" x\"" else "the field holds ${after.length} characters, the phrase " +
                    if (after.startsWith(publicPhrase)) "kept" else "gone",
        )

        // Back from the shown state empties the field; the screen opens again hidden and empty, one line high, and one
        // line high shown.
        el("back").tap()
        assertTrue(el("create-wallet").waitForExistence(5.0))
        el("restore-wallet").tap()
        assertTrue(field.waitForExistence(5.0))
        assertTrue("hidden again at the next opening", wordsHidden())
        assertEquals(oneLine, checkRestoreLayout("hidden, empty after Back", layout), 0.5f)
        tapEye(expectHidden = false)
        assertEquals("Back emptied the field", "", wordsField().value ?: "")
        assertEquals("one line shown when empty", oneLine, checkRestoreLayout("shown, empty", layout), 0.5f)

        // The words typed one at a time while shown: the box grows a line at a time, never shrinks, stops at its cap.
        val words = publicPhrase.split(" ")
        shownWordsField().tap()
        val heights = arrayListOf(oneLine)
        for ((i, word) in words.withIndex()) {
            shownWordsField().typeText(if (i == 0) word else " $word")
            val height = settledFrame(wordsBox()).height
            if (abs(height - heights.last()) > 0.5f) {
                assertEquals(height, checkRestoreLayout("shown, ${i + 1} words typed", layout), 0.5f)
            }
            heights.add(height)
        }
        assertEquals("the phrase typed while shown", publicPhrase, wordsField().value)
        assertEquals("no password offer while the shown field is being typed in", emptyList<String>(), passwordOffers())
        val rises = heights.zip(heights.drop(1)).map { (a, b) -> b - a }
        val lines = rises.filter { it > 0.5f }
        record("words.txt", "heights, a word at a time while shown\t${heights.joinToString(" ")}; rises $lines")
        assertTrue("the box never shrinks while words are typed", rises.all { it > -0.5f })
        assertTrue("a line at a time", lines.size >= 3)
        val fullLines = lines.dropLast(1)
        val line = fullLines.sum() / maxOf(fullLines.size, 1)
        for (rise in fullLines) assertEquals("each rise one line", line, rise, 1f)
        assertTrue("the last rise no more than a line, to the cap", (lines.lastOrNull() ?: 0f) <= line + 1)
        assertTrue("never above the cap", (heights.maxOrNull() ?: 0f) <= wordsCap + 0.5f)
        assertEquals("the cap reached, the rest scrolls", wordsCap, heights.last(), 0.5f)
        assertEquals("the phrase at the cap", wordsCap, capped, 0.5f)
        // The box's room around the field, above and below: what of the cap does not scale with the text.
        val padding = capped - wordsField().frame.height
        assertEquals(capped, checkRestoreLayout("shown, the phrase typed", layout), 0.5f)
        tapEye(expectHidden = true)
        assertEquals(oneLine, checkRestoreLayout("hidden, the phrase typed while shown", layout), 0.5f)

        // Back from the hidden state; the screen opens again empty. A paste while shown fills the field, the box at its
        // cap; the clipboard is emptied.
        el("back").tap()
        assertTrue(el("create-wallet").waitForExistence(5.0))
        el("restore-wallet").tap()
        assertTrue(field.waitForExistence(5.0))
        assertTrue(wordsHidden())
        tapEye(expectHidden = false)
        assertEquals("Back emptied the field", "", wordsField().value ?: "")
        assertEquals("one line again after Back", oneLine, checkRestoreLayout("shown, empty after Back", layout), 0.5f)
        clipboard.setPrimaryClip(ClipData.newPlainText("", publicPhrase))
        assertTrue(pasteWords().waitForExistence(5.0))
        pasteWords().tap()
        assertTrue("the paste reached the shown field", poll(5.0) { shownWordsField().value == publicPhrase })
        assertFalse("the app emptied the clipboard", clipboardHasText())
        assertEquals(capped, checkRestoreLayout("shown, the phrase pasted", layout), 0.5f)
        record("words.txt", "pasted while shown\tthe phrase, the box at its cap, the clipboard empty")

        // Back again, and the screen opens hidden and empty.
        el("back").tap()
        assertTrue(el("create-wallet").waitForExistence(5.0))
        el("restore-wallet").tap()
        assertTrue(field.waitForExistence(5.0))
        assertTrue(wordsHidden())
        tapEye(expectHidden = false)
        assertEquals("Back emptied the field", "", wordsField().value ?: "")
        tapEye(expectHidden = true)

        // A paste while hidden stays hidden, one line high, and is the pasted text once shown; the clipboard is emptied.
        clipboard.setPrimaryClip(ClipData.newPlainText("", publicPhrase))
        val paste = pasteWords()
        assertTrue(paste.waitForExistence(5.0))
        paste.tap()
        assertTrue("the paste reached the field", poll(5.0) { (hiddenWordsField().value ?: "").isNotEmpty() })
        assertTrue("still hidden after the paste", wordsHidden())
        checkDots()
        assertFalse("the app emptied the clipboard", clipboardHasText())
        assertEquals(oneLine, checkRestoreLayout("hidden, the phrase pasted", layout), 0.5f)
        tapEye(expectHidden = false)
        assertEquals("the pasted text, once shown", publicPhrase, wordsField().value)
        assertEquals(capped, checkRestoreLayout("shown, the phrase pasted while hidden", layout), 0.5f)
        record("words.txt", "pasted while hidden\tstill hidden, the pasted phrase once shown, the clipboard empty")
        tapEye(expectHidden = true)

        // OK from the hidden state opens the wallet; nothing offers to save the words.
        el("open-wallet").tap()
        assertTrue("the wallet opened from the hidden field", el("token-twUSDC").waitForExistence(20.0))
        assertFalse(wordsField().exists)
        pause(4.0)
        val offers = passwordOffers()
        record("words.txt", "after OK\t${if (offers.isEmpty()) "no alert, sheet or password offer" else offers.joinToString(" | ")}")
        assertEquals("no offer to save the words after OK", emptyList<String>(), offers)
        shot("restore-after-ok")
        terminate()

        // A large and the largest accessibility text size, no wallet opened: one line hidden and shown empty, a line more
        // once the words wrap, the cap with the phrase and no higher with more; the eye and the buttons held to the box as
        // at the default size.
        for ((name, size) in listOf("large" to "UICTContentSizeCategoryAccessibilityL", "largest" to largestText)) {
            openRestore(size)
            assertTrue(wordsHidden())
            val largeLayout = arrayOfNulls<RestoreLayout>(1)
            val largeLine = checkRestoreLayout("$name size, hidden, empty", largeLayout)

            // Shown and empty: one line; words typed until the first rise, which is one line's height.
            tapEye(expectHidden = false)
            assertEquals("one line shown when empty at the $name size", largeLine, checkRestoreLayout("$name size, shown, empty", largeLayout), 0.5f)
            shownWordsField().tap()
            var rise = 0f
            for (i in 0 until 6) {
                if (rise != 0f) break
                shownWordsField().typeText(if (i == 0) "abandon" else " abandon")
                val height = settledFrame(wordsBox()).height
                if (height > largeLine + 0.5f) rise = height - largeLine
            }
            assertTrue("a line more once the words wrap at the $name size", rise > 0)
            record("words.txt", "$name size, one line\t$rise points")
            terminate()

            // Hidden, the phrase typed: one line.
            openRestore(size)
            val largeField = wordsField()
            assertTrue(wordsHidden())
            largeField.tap()
            largeField.typeText(publicPhrase)
            checkDots()
            assertTrue("the eye can be tapped at the $name size", wordsEye().isHittable)
            assertEquals(
                "one line while hidden at the $name size", largeLine, checkRestoreLayout("$name size, hidden, the phrase", largeLayout), 0.5f,
            )
            val screen = this.screen
            val outside = mapOf("eye" to wordsEye().frame, "ok" to el("open-wallet").frame, "back" to el("back").frame, "paste" to pasteWords().frame)
                .filter { (_, f) -> !(f.left >= screen.left && f.top >= screen.top && f.right <= screen.right && f.bottom <= screen.bottom) }
                .keys.sorted()
            record("words.txt", "$name size\tscreen ${screen.width} wide; outside the screen: ${outside.joinToString(", ")}")
            shot("restore-hidden-$name")

            // Shown: at the cap; more words typed scroll inside, the box no higher.
            tapEye(expectHidden = false)
            assertEquals(publicPhrase, wordsField().value)
            val largeCap = checkRestoreLayout("$name size, shown, the phrase", largeLayout)
            // The cap scales as the text does: its height over the default size's is a line's height over the default line's.
            val scaled = padding + (wordsCap - padding) * rise / line
            record("words.txt", "$name size, the cap\t$largeCap points; scaled as the line $scaled")
            assertTrue("taller than three lines at the $name size", largeCap > largeLine + 2 * rise - 1)
            assertEquals("the cap scaled as the line at the $name size", scaled, largeCap, scaled * 0.03f)
            shot("restore-shown-$name")
            shownWordsField().tap()
            shownWordsField().typeText(" abandon abandon")
            assertEquals(
                "no higher than the cap at the $name size", largeCap, checkRestoreLayout("$name size, shown, more words", largeLayout), 0.5f,
            )
            terminate()
        }
    }
}
