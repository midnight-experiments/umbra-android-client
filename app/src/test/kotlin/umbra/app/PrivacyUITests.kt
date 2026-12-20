// What the Android screens keep of a secret, as screen tests on the JVM (no iOS counterpart: the iOS app gets these from
// its secure text field and its scene): Restore's field masked at each opening, the window's secure flag set while the
// field holds words and cleared once it is emptied, its text gone when the activity is made again (it is never saved in
// the activity's state), Paste taking the words off the clipboard, and the cover over the screens whenever the activity
// is not resumed. No wallet is opened; the words typed are made up.

package umbra.app

import android.content.ClipData
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyUITests : WalletUITest() {
    /** Made-up words, not a wallet's. */
    private val madeUpWords = "maple river stone harbor lantern"

    /** Whether the window's secure flag is set. */
    private fun windowSecure(): Boolean {
        var secure = false
        activity.onActivity { secure = it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }
        return secure
    }

    @Test
    fun testRestoreFieldMaskedAndWindowSecure() {
        launch(fixture = false)
        assertTrue(el("restore-wallet").waitForExistence(20.0))
        assertFalse("no secure flag on the first screen", windowSecure())
        el("restore-wallet").tap()
        assertTrue(wordsField().waitForExistence(5.0))
        assertTrue("hidden at the opening", wordsHidden())
        assertFalse("no secure flag while the field is empty", windowSecure())
        wordsField().tap()
        wordsField().typeText(madeUpWords)
        assertTrue("the secure flag while the field holds words", windowSecure())
        val dots = checkDots()
        assertFalse(dots, dots.contains("maple") || dots.contains("river"))
        tapEye(expectHidden = false)
        assertEquals(madeUpWords, wordsField().value)
        assertTrue("the secure flag while the words show", windowSecure())
        el("back").tap()
        assertTrue(el("create-wallet").waitForExistence(5.0))
        assertFalse("the secure flag cleared once the field is emptied", windowSecure())
        el("restore-wallet").tap()
        assertTrue("hidden again at the next opening", wordsHidden())
        tapEye(expectHidden = false)
        assertEquals("Back emptied the field", "", wordsField().value ?: "")
    }

    @Test
    fun testWordsNotKeptWhenTheActivityIsMadeAgain() {
        launch(fixture = false)
        assertTrue(el("restore-wallet").waitForExistence(20.0))
        el("restore-wallet").tap()
        wordsField().tap()
        wordsField().typeText(madeUpWords)
        assertTrue(windowSecure())
        activity.recreate()
        compose.waitForIdle()
        assertTrue("still on Restore", wordsField().waitForExistence(5.0))
        tapEye(expectHidden = false)
        assertEquals("the words are not in the activity's saved state", "", wordsField().value ?: "")
        assertFalse(windowSecure())
    }

    @Test
    fun testPasteTakesTheClipboard() {
        launch(fixture = false)
        assertTrue(el("restore-wallet").waitForExistence(20.0))
        el("restore-wallet").tap()
        clipboard.setPrimaryClip(ClipData.newPlainText("", madeUpWords))
        pasteWords().tap()
        assertTrue("the paste reached the field", poll(5.0) { (hiddenWordsField().value ?: "").isNotEmpty() })
        assertTrue("still hidden after the paste", wordsHidden())
        assertFalse("the clipboard emptied", clipboardHasText())
        assertTrue(windowSecure())
        tapEye(expectHidden = false)
        assertEquals(madeUpWords, wordsField().value)
        el("back").tap()
        assertFalse(windowSecure())
    }

    /**
     * The tags of the activity's semantics tree as TalkBack reads it (the merged tree, where what a node clears is left
     * out), read from its compose view: Compose's test rule reads only the roots of resumed activities, and the cover
     * shows while the activity is not resumed.
     */
    private fun activityTags(): List<String> {
        var tags = emptyList<String>()
        activity.onActivity { a ->
            val root = composeRoot(a.window.decorView) ?: throw AssertionError("no compose view in the activity")
            tags = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true)
                .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        }
        return tags
    }

    private fun composeRoot(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) composeRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test
    fun testPrivacyCoverWhenNotResumed() {
        launch(fixture = false)
        assertTrue(el("create-wallet").waitForExistence(20.0))
        assertFalse(el("privacy-cover").exists)
        val resumed = activityTags()
        assertFalse("privacy-cover" in resumed)
        assertTrue("the screen read while resumed: $resumed", "create-wallet" in resumed)
        activity.moveToState(Lifecycle.State.STARTED)
        compose.waitForIdle()
        val paused = activityTags()
        assertTrue("the cover while the activity is not resumed: $paused", "privacy-cover" in paused)
        assertFalse("nothing of the screen under the cover is read: $paused", "create-wallet" in paused)
        activity.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertTrue(el("privacy-cover").waitForNonExistence(5.0))
        assertTrue(el("create-wallet").exists)
        assertFalse("privacy-cover" in activityTags())
    }
}
