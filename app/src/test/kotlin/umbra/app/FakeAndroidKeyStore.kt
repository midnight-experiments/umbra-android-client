// The Android Keystore's provider for the screen tests on the JVM, where Robolectric has none: the app's `KeyStore`
// generates its AES key under the provider's name and finds it again by its alias, as on a device. The keys are held in
// memory for as long as the test JVM runs; nothing is written. Test code only: the app ships no such provider.

package umbra.app

import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.security.InvalidAlgorithmParameterException
import java.security.Key
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey

object FakeAndroidKeyStore {
    private const val NAME = "AndroidKeyStore"
    private val keys = ConcurrentHashMap<String, SecretKey>()

    /** Adds the provider, once a JVM. */
    @Synchronized
    fun install() {
        if (Security.getProvider(NAME) == null) Security.addProvider(StandIn())
    }

    // The version as a number: Android's `Provider` has no constructor that takes it as text.
    @Suppress("DEPRECATION")
    private class StandIn : Provider(NAME, 1.0, "The Android Keystore's stand-in of the screen tests") {
        init {
            putService(object : Service(this, "KeyStore", NAME, Store::class.java.name, null, null) {
                override fun newInstance(constructorParameter: Any?): Any = Store()
            })
            putService(object : Service(this, "KeyGenerator", "AES", Generator::class.java.name, null, null) {
                override fun newInstance(constructorParameter: Any?): Any = Generator()
            })
        }
    }

    /** The keys by alias. */
    class Store : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? = alias?.let { keys[it] }

        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null

        override fun engineGetCertificate(alias: String?): Certificate? = null

        override fun engineGetCreationDate(alias: String?): Date? = if (alias != null && keys.containsKey(alias)) Date(0) else null

        override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) {
            keys[alias ?: throw KeyStoreException("no alias")] = key as? SecretKey ?: throw KeyStoreException("a secret key only")
        }

        override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?): Unit =
            throw KeyStoreException("not held by this stand-in")

        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?): Unit = throw KeyStoreException("not held by this stand-in")

        override fun engineDeleteEntry(alias: String?) {
            if (alias != null) keys.remove(alias)
        }

        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys.toList())

        override fun engineContainsAlias(alias: String?): Boolean = alias != null && keys.containsKey(alias)

        override fun engineSize(): Int = keys.size

        override fun engineIsKeyEntry(alias: String?): Boolean = engineContainsAlias(alias)

        override fun engineIsCertificateEntry(alias: String?): Boolean = false

        override fun engineGetCertificateAlias(cert: Certificate?): String? = null

        override fun engineStore(stream: OutputStream?, password: CharArray?) {}

        override fun engineLoad(stream: InputStream?, password: CharArray?) {}
    }

    /** An AES key of the size the spec asks, kept under the spec's alias as the Keystore keeps a key it generates. */
    class Generator : KeyGeneratorSpi() {
        private var alias: String? = null
        private var bits = 256

        override fun engineInit(random: SecureRandom?) {}

        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            val spec = params as? KeyGenParameterSpec ?: throw InvalidAlgorithmParameterException("a KeyGenParameterSpec only")
            alias = spec.keystoreAlias
            if (spec.keySize > 0) bits = spec.keySize
        }

        override fun engineInit(keysize: Int, random: SecureRandom?) {
            bits = keysize
        }

        override fun engineGenerateKey(): SecretKey {
            val key = KeyGenerator.getInstance("AES").run {
                init(bits)
                generateKey()
            }
            alias?.let { keys[it] = key }
            return key
        }
    }
}
