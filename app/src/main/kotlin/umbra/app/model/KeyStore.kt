// The wallet's secret (its mnemonic, or a Zswap seed in hex) on this device: the one place the app keeps it, encrypted
// with an AES-256 key that this device's Android Keystore holds and never gives out. Stored when a wallet is opened,
// decryptable only while the device is unlocked (Android 9 and later, `setUnlockedDeviceRequired`), never backed up or
// moved to another device (the file is in the app's no-backup folder, and the app allows no backup); read at launch, so
// the wallet opens with no words typed; deleted by Logout, its key with it. Nothing of the secret is logged or written
// elsewhere, and the plain bytes are overwritten once encrypted or decoded.
//
// A key the system no longer holds, or can no longer use (a device restored from a backup of another, a reset Keystore),
// cannot decrypt the file: the secret is then lost to this app, `load` says so, and the wallet is restored from its words.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/KeyStore.swift (the Keychain there).

package umbra.app

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore as JavaKeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object KeyStore {
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128

    /** The file's format: one byte of version, one of the IV's length, the IV, then the ciphertext and its tag. */
    private const val FORMAT: Byte = 1

    class Failure(val description: String) : Exception(description) {
        override fun toString(): String = description
    }

    /** Where a secret is kept: the Keystore key's alias, and the file of the encrypted secret in the no-backup folder. */
    data class Place(val alias: String, val fileName: String) {
        companion object {
            /** The app's. The device tests keep their made-up secrets in a place of their own, never in this one. */
            val app = Place(alias = "umbra-wallet-secret", fileName = "wallet-secret.bin")
        }
    }

    /** Keeps `secret`, in place of any secret kept before, under a new key. */
    fun save(context: Context, secret: String, place: Place = Place.app) {
        delete(context, place)
        val plain = secret.toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, newKey(place.alias))
            val sealed = cipher.doFinal(plain)
            val iv = cipher.iv
            val out = ByteArray(2 + iv.size + sealed.size)
            out[0] = FORMAT
            out[1] = iv.size.toByte()
            iv.copyInto(out, 2)
            sealed.copyInto(out, 2 + iv.size)
            write(file(context, place), out)
        } catch (e: GeneralSecurityException) {
            throw Failure("the Keystore did not keep the key (${e.javaClass.simpleName})")
        } finally {
            plain.fill(0)
        }
    }

    /** The secret kept; null when there is none. */
    fun load(context: Context, place: Place = Place.app): String? {
        val f = file(context, place)
        if (!f.exists()) return null
        val bytes = f.readBytes()
        if (bytes.isEmpty() || bytes[0] != FORMAT) throw Failure("the kept key is in a format this app does not read")
        val ivLength = if (bytes.size > 1) bytes[1].toInt() and 0xff else 0
        if (ivLength == 0 || bytes.size <= 2 + ivLength) throw Failure("the kept key is cut short")
        val key = try {
            keyStore().getKey(place.alias, null) as? SecretKey
        } catch (e: GeneralSecurityException) {
            throw Failure("the Keystore did not give the key (${e.javaClass.simpleName})")
        } ?: throw Failure("the Keystore no longer holds the key the secret was kept with")
        val plain = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 2, ivLength))
            cipher.doFinal(bytes, 2 + ivLength, bytes.size - 2 - ivLength)
        } catch (e: GeneralSecurityException) {
            throw Failure("the kept key could not be decrypted (${e.javaClass.simpleName})")
        }
        try {
            return String(plain, Charsets.UTF_8)
        } finally {
            plain.fill(0)
        }
    }

    /** Deletes the secret kept and its key, if any. */
    fun delete(context: Context, place: Place = Place.app) {
        val f = file(context, place)
        if (f.exists() && !f.delete()) throw Failure("the kept key's file was not deleted")
        try {
            val store = keyStore()
            if (store.containsAlias(place.alias)) store.deleteEntry(place.alias)
        } catch (e: GeneralSecurityException) {
            throw Failure("the Keystore did not delete the key (${e.javaClass.simpleName})")
        }
    }

    private fun file(context: Context, place: Place) = File(context.noBackupFilesDir, place.fileName)

    private fun keyStore(): JavaKeyStore = JavaKeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun newKey(alias: String): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .apply { if (Build.VERSION.SDK_INT >= 28) setUnlockedDeviceRequired(true) }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
            init(spec)
            generateKey()
        }
    }

    /** Writes `bytes` whole or not at all: to a temporary file beside it, then renamed over it. */
    private fun write(target: File, bytes: ByteArray) {
        val temporary = File(target.parentFile, "${target.name}.new")
        temporary.outputStream().use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw Failure("the kept key's file was not written")
        }
    }
}
