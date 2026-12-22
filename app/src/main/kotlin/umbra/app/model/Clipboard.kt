// The clipboard: an address copied as it is; a wallet's words copied as sensitive (Android 13 and later show no preview
// of them, and keyboards offer them in no suggestion) and cleared after two minutes, as the iOS app's pasteboard item
// expires; words pasted into the Restore field taken off the clipboard at once (by its Paste button, its menu's Paste,
// Ctrl+V, or a keyboard's paste, which hands the field the clipboard's text as typed text). What the clipboard held is
// never logged or kept: to tell its own words from another app's copy at the end of the two minutes, the app keeps only
// their SHA-256.
//
// Android has no counterpart to the iOS pasteboard's "this device only": a clipboard that syncs to other devices
// (some vendors' cloud clipboards) may take what is copied, sensitive or not.
//
// Android's stand-in for the iOS app's `UIPasteboard` (`AppModel.copy`, and the Restore field's Paste).

package umbra.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import java.security.MessageDigest

object Clipboard {
    /** How long a wallet's words stay on the clipboard: two minutes, as on iOS. */
    const val secretSeconds = 120L

    /** `ClipDescription.EXTRA_IS_SENSITIVE`, which Android 13 names; earlier versions read the same key from some keyboards. */
    private const val sensitiveKey = "android.content.extra.IS_SENSITIVE"

    private val main = Handler(Looper.getMainLooper())

    /** The SHA-256 of the words copied last, while they may still be on the clipboard; null otherwise. */
    private var held: ByteArray? = null

    /** Whether another copy replaced the words since (seen while the app was in front). */
    private var replaced = false
    private var watching: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var expiry: Runnable? = null

    private fun manager(context: Context): ClipboardManager? = context.getSystemService(ClipboardManager::class.java)

    private fun digest(text: CharSequence): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toString().toByteArray(Charsets.UTF_8))

    /** Copies `text`; a secret is marked sensitive and cleared after `secretSeconds`. On the main thread. */
    fun copy(context: Context, text: String, secret: Boolean) {
        val manager = manager(context) ?: return
        stopWatching(manager)
        val clip = ClipData.newPlainText(if (secret) "Wallet words" else "UmbraDB PIR Wallet", text)
        if (secret) {
            val key = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ClipDescription.EXTRA_IS_SENSITIVE else sensitiveKey
            clip.description.extras = PersistableBundle().apply { putBoolean(key, true) }
        }
        manager.setPrimaryClip(clip)
        if (!secret) return
        held = digest(text)
        replaced = false
        val listener = ClipboardManager.OnPrimaryClipChangedListener {
            val now = try {
                manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)
            } catch (e: SecurityException) {
                null
            }
            if (now != null && !digest(now).contentEquals(held ?: ByteArray(0))) replaced = true
        }
        manager.addPrimaryClipChangedListener(listener)
        watching = listener
        val end = Runnable { expire(context) }
        expiry = end
        main.postDelayed(end, secretSeconds * 1000)
    }

    /**
     * The end of the two minutes: the clipboard is cleared, unless another copy replaced the words. Android lets an
     * app read the clipboard only while it is in front; from the background the words are cleared unless the app saw
     * them replaced.
     */
    private fun expire(context: Context) {
        val manager = manager(context) ?: return
        val words = held
        val wasReplaced = replaced // read before stopWatching, which resets it
        stopWatching(manager)
        if (words == null || wasReplaced) return
        val now = try {
            manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)
        } catch (e: SecurityException) {
            null
        }
        if (now == null || digest(now).contentEquals(words)) clear(manager)
    }

    private fun stopWatching(manager: ClipboardManager) {
        watching?.let { manager.removePrimaryClipChangedListener(it) }
        watching = null
        expiry?.let { main.removeCallbacks(it) }
        expiry = null
        held = null
        replaced = false
    }

    private fun clear(manager: ClipboardManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.clearPrimaryClip()
        } else {
            manager.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    /**
     * Takes the clipboard's text off it when it is `text` (spaces at the ends aside): a keyboard's paste, which hands the
     * field the clipboard's text as typed text. Says whether it did. Reads the clipboard only when it holds text.
     */
    fun takeIfHolding(context: Context, text: String): Boolean {
        val manager = manager(context) ?: return false
        if (manager.primaryClipDescription?.hasMimeType("text/*") != true) return false
        val now = try {
            manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        } catch (e: SecurityException) {
            null
        } ?: return false
        if (now.trim() != text.trim()) return false
        stopWatching(manager)
        clear(manager)
        return true
    }

    /** The clipboard's text, taken off it: what the Restore field's Paste puts in the field. Null when it holds none. */
    fun take(context: Context): String? {
        val manager = manager(context) ?: return null
        val text = try {
            manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        } catch (e: SecurityException) {
            null
        } ?: return null
        stopWatching(manager)
        clear(manager)
        return text
    }
}
