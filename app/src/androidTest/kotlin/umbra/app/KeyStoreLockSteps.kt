// Steps of a manual check of the key store across screen-lock changes, run one at a time by scripts/keystore-lock.sh
// between `adb shell locksettings` commands; skipped in an ordinary run (no `keystoreStep` argument). Each step prints
// one `KEYSTORE-STEP` line: the step and what the key store did. The secret is made up, and kept in a place of its own
// (another alias and file), never in the app's.

package umbra.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith


@RunWith(AndroidJUnit4::class)
class KeyStoreLockSteps {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val step = InstrumentationRegistry.getArguments().getString("keystoreStep")
    private val madeUp = "made up words for a screen lock check only"
    private val test = KeyStore.Place(alias = "umbra-wallet-secret-lock-check", fileName = "wallet-secret-lock-check.bin")

    private fun report(what: String) = println("KEYSTORE-STEP $step $what")

    @Test
    fun save() {
        assumeTrue(step != null && step.startsWith("save"))
        KeyStore.save(context, madeUp, test)
        report("saved")
    }

    @Test
    fun load() {
        assumeTrue(step != null && step.startsWith("load"))
        try {
            val read = KeyStore.load(context, test)
            report(if (read == madeUp) "read back" else if (read == null) "none kept" else "read another secret")
        } catch (e: KeyStore.Failure) {
            report("failed: ${e.description}")
        }
    }

    @Test
    fun delete() {
        assumeTrue(step != null && step.startsWith("delete"))
        KeyStore.delete(context, test)
        report("deleted")
    }
}
