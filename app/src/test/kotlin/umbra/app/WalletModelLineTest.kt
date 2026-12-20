// The wallet model's line of requests (`WalletModel.inLine`), with the fixture wallet (the public BIP-39 test phrase):
// a result its caller takes is not dropped; a result made while its caller was cancelled goes to `dropped` at once, so
// that what it holds (a transfer's draft) is cleared then, not when it is collected. Android's own: the iOS wallet's
// draft holder is cleared by its `deinit` as soon as it is let go, so the Swift has no such test.

package umbra.app

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import umbra.wallet.WalletOptions

@RunWith(AndroidJUnit4::class)
class WalletModelLineTest {
    private suspend fun opened(): WalletModel {
        AppFolders.use(ApplicationProvider.getApplicationContext())
        val model = WalletModel(fixture = true)
        model.handle(WalletRequest.open(server = "http://127.0.0.1:9", secret = FixtureWallet.mnemonic, options = WalletOptions(), persist = false))
        return model
    }

    @Test
    fun aResultTakenIsNotDropped(): Unit = runBlocking {
        val model = opened()
        var dropped = false
        assertEquals("made", model.inLine(dropped = { dropped = true }) { "made" })
        assertFalse(dropped)
    }

    @Test
    fun aResultMadeWhileItsCallerWasCancelledGoesToDropped(): Unit = runBlocking {
        val model = opened()
        val dropped = CompletableDeferred<String>()
        val caller = launch(Dispatchers.Default) {
            model.inLine<String>(dropped = { dropped.complete(it) }) {
                Thread.sleep(400)
                "made"
            }
        }
        // The body runs on the model's thread by now; the caller is cancelled before it ends.
        delay(150)
        caller.cancelAndJoin()
        assertEquals("made", withTimeout(5_000) { dropped.await() })
    }
}
