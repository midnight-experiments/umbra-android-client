// The checks of a secret the user typed (`Keys.kt`), before anything is derived. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/KeysTests.swift`.

package umbra.wallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeysTests {
    /**
     * A Zswap seed is 64 ASCII hexadecimal digits, as the Rust library takes: 64 full-width zeros are refused here, not
     * read by the library as the words of a phrase (spec 00105, C5).
     */
    @Test
    fun testASeedIsSixtyFourASCIIHexadecimalDigits() {
        val ascii = "0".repeat(64)
        val fullWidth = "０".repeat(64)
        assertTrue(isZswapSeedHex(ascii))
        assertTrue(isZswapSeedHex("0x" + "aF".repeat(32)))
        assertTrue(secretOpensWallet(ascii))
        assertFalse(isZswapSeedHex(fullWidth))
        assertFalse(secretOpensWallet(fullWidth))
        assertFalse("full-width a", isZswapSeedHex("0x" + "ａ".repeat(64)))
    }
}
