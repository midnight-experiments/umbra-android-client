// What the app's Logout deletes (`Wallet.deleteStored`): everything a store holds for one wallet, synced from any server,
// and nothing of another wallet's; in a store of files, the wallet's folder too. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/StoredDataTests.swift`.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class StoredDataTests {
    @Test
    fun testDeleteStoredOfOneWallet() {
        val root = temporaryFolder("umbra-wallet-tests")
        try {
            for (storage in listOf<Storage>(MemoryStorage(), FileStorage(root = root))) {
                // Wallet "a" synced from two servers; wallet "ab", whose identifier starts with the other's, from one.
                for (key in listOf(
                    "wallet/a/s1/wallet.json", "wallet/a/s1/shielded/commitments", "wallet/a/s1/dust/masks/paths/0/1",
                    "wallet/a/s2/wallet.json", "wallet/ab/s1/wallet.json", "wallet/ab/s1/shielded/commitments",
                )) {
                    storage.write(key, byteArrayOf(1))
                }
                Wallet.deleteStored(walletId = "a", storage = storage)
                val kind = storage.javaClass.simpleName
                assertEquals(kind, emptyList<String>(), storage.keys("wallet/a/"))
                assertEquals(kind, listOf("wallet/ab/s1/shielded/commitments", "wallet/ab/s1/wallet.json"), storage.keys("wallet/"))
                // Again, with nothing left of it: no error.
                Wallet.deleteStored(walletId = "a", storage = storage)
                try {
                    Wallet.deleteStored(walletId = "..", storage = storage)
                    fail(kind)
                } catch (expected: Exception) {
                    // Refused.
                }
            }
            // The file store: the wallet's folder itself is gone, the other wallet's stays.
            assertFalse(File(root, "wallet/a").exists())
            assertTrue(File(root, "wallet/ab/s1/wallet.json").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
