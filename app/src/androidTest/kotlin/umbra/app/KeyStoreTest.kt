// The key store on a device: a secret kept is read back, its file holds no byte of it in the clear, a second secret
// replaces the first, Logout's delete takes the file and the key, and a lost key or a damaged file is reported, never
// read as another secret. The secret here is made up for the test; no wallet's secret enters a test. The test keeps it
// in a place of its own (`test`: another alias and file), so that a wallet the installed app holds is never touched.

package umbra.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore as JavaKeyStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith


@RunWith(AndroidJUnit4::class)
class KeyStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val test = KeyStore.Place(alias = "umbra-wallet-secret-test", fileName = "wallet-secret-test.bin")
    private val file = File(context.noBackupFilesDir, test.fileName)
    private val madeUp = "made up words for a key store test only one two three four five six seven eight nine ten"

    private fun keyHeld(): Boolean = JavaKeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(test.alias)

    @After
    fun cleanUp() = KeyStore.delete(context, test)

    @Test
    fun aSecretKeptIsReadBackAndIsNotInTheFile() {
        KeyStore.save(context, madeUp, test)
        assertEquals(madeUp, KeyStore.load(context, test))
        assertTrue(keyHeld())
        val bytes = file.readBytes()
        val plain = madeUp.toByteArray()
        val found = (0..bytes.size - 8).any { i -> (0 until 8).all { bytes[i + it] == plain[it] } }
        assertFalse("the file holds the secret's first bytes in the clear", found)
    }

    @Test
    fun aSecondSecretReplacesTheFirst() {
        KeyStore.save(context, madeUp, test)
        KeyStore.save(context, "$madeUp eleven", test)
        assertEquals("$madeUp eleven", KeyStore.load(context, test))
    }

    @Test
    fun deleteTakesTheFileAndTheKey() {
        KeyStore.save(context, madeUp, test)
        KeyStore.delete(context, test)
        assertFalse(file.exists())
        assertFalse(keyHeld())
        assertNull(KeyStore.load(context, test))
        KeyStore.delete(context, test)
    }

    @Test
    fun aLostKeyIsReported() {
        KeyStore.save(context, madeUp, test)
        JavaKeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(test.alias)
        try {
            KeyStore.load(context, test)
            fail("a secret was read without its key")
        } catch (e: KeyStore.Failure) {
            assertEquals("the Keystore no longer holds the key the secret was kept with", e.description)
        }
    }

    @Test
    fun aDamagedFileIsReported() {
        KeyStore.save(context, madeUp, test)
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        try {
            KeyStore.load(context, test)
            fail("a damaged file was read")
        } catch (e: KeyStore.Failure) {
            assertTrue(e.description, e.description.startsWith("the kept key could not be decrypted"))
        }
        file.writeBytes(byteArrayOf(1))
        try {
            KeyStore.load(context, test)
            fail("a cut file was read")
        } catch (e: KeyStore.Failure) {
            assertEquals("the kept key is cut short", e.description)
        }
    }
}
