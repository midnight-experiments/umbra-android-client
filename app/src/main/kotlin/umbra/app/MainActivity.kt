// The app's one activity: the screens (`RootView`), in Jetpack Compose, over the four models the application owns
// (`UmbraWalletApp`), which a rotation keeps. It gives the screens the window's secure flag (set while a new wallet's
// words show or Restore's field holds words: no screenshot, recording or recent apps' thumbnail of them), and turns the
// recent apps' screenshot off on Android 13 and later; the privacy cover (`RootView`) hides the screens whenever the
// activity is not resumed. It handles a turn, a new screen size or layout, a keyboard and night mode itself (the
// manifest's `configChanges`), so none of them makes it again, with the dApp modal's WebView and its session (spec
// 00104, Part 4).
//
// Android's counterpart of the iOS app's `WindowGroup` in App/UmbraWalletApp/UmbraWalletApp.swift.

package umbra.app

import android.os.Build
import android.os.Bundle
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // The application takes the UI tests' launch arguments from the first activity's intent as it is created, before
        // the models are made below.
        super.onCreate(savedInstanceState)
        val app = application as UmbraWalletApp
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        val secure = SecureWindow(window)
        setContent {
            CompositionLocalProvider(
                LocalModel provides app.model,
                LocalProver provides app.prover,
                LocalTransfer provides app.transfer,
                LocalConnector provides app.connector,
                LocalSecureWindow provides secure,
            ) {
                RootView()
            }
        }
    }
}

/**
 * The window's secure flag (`FLAG_SECURE`): set while any part of the screens holds it, cleared when none does. The
 * system then shows nothing of the window in a screenshot, a recording or the recent apps.
 */
class SecureWindow(private val window: Window) {
    private var holders = 0

    /** Whether the flag is set. */
    val secure: Boolean get() = holders > 0

    fun hold() {
        if (holders++ == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release() {
        if (holders > 0 && --holders == 0) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}

val LocalSecureWindow = staticCompositionLocalOf<SecureWindow?> { null }

/** Holds the window's secure flag while `active` and this is in the composition. */
@Composable
fun SecureWhile(active: Boolean) {
    val window = LocalSecureWindow.current ?: return
    DisposableEffect(window, active) {
        if (active) window.hold()
        onDispose { if (active) window.release() }
    }
}
