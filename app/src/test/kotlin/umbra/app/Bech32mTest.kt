// Reading a Midnight address (`Bech32m.kt`): bech32m's checksum, case, alphabet and padding rules, and the Send form's
// checks of a shielded and of an unshielded address of the wallet's network.

package umbra.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Bech32mTest {
    /** The decoded address, failing the test when there is none. */
    private fun some(d: Bech32m.Decoded?): Bech32m.Decoded {
        assertNotNull(d)
        return d!!
    }

    @Test
    fun decodesWhatItEncodes() {
        val key = ByteArray(64) { (it * 7).toByte() }
        val text = Bech32mText.encode("mn_shield-addr_preprod", key)
        val d = some(Bech32m.decode(text))
        assertEquals("mn_shield-addr_preprod", d.prefix)
        assertArrayEquals(key, d.bytes)
        // All upper case is the same string; spaces and line breaks around it are left out.
        val upper = some(Bech32m.decode(text.uppercase()))
        assertEquals("mn_shield-addr_preprod", upper.prefix)
        assertArrayEquals(key, some(Bech32m.decode(" $text\n")).bytes)
    }

    @Test
    fun readsTheBip350Vectors() {
        assertEquals("a", some(Bech32m.decode("A1LQFN3A")).prefix)
        assertEquals("a", some(Bech32m.decode("a1lqfn3a")).prefix)
        assertEquals("abcdef", some(Bech32m.decode("abcdef1l7aum6echk45nj3s0wdvt2fg8x9yrzpqzd3ryx")).prefix)
    }

    @Test
    fun refusesWhatIsNotBech32m() {
        val text = Bech32mText.encode("mn_shield-addr_preprod", ByteArray(64))
        // Mixed case.
        assertNull(Bech32m.decode(text.take(30) + text.drop(30).uppercase()))
        // A character changed: the checksum fails.
        val i = text.length - 10
        assertNull(Bech32m.decode(text.substring(0, i) + (if (text[i] == 'q') 'p' else 'q') + text.substring(i + 1)))
        // A bech32 (BIP-173) checksum is not bech32m's.
        assertNull(Bech32m.decode("A12UEL5L"))
        // No separator, no prefix, too short, a character outside the alphabet.
        assertNull(Bech32m.decode("qpzry9x8gf2tvdw0s3jn54khce6mua7l"))
        assertNull(Bech32m.decode("1qqqqqqqq"))
        assertNull(Bech32m.decode("a1qqqqq"))
        assertNull(Bech32m.decode("a1bqqqqqqq"))
        assertNull(Bech32m.decode(""))
    }

    @Test
    fun refusesPaddingBitsSetOrTooMany() {
        // One byte is two groups of five bits: the last two bits are padding and must be zero.
        some(Bech32m.decode(Bech32mText.encodeGroups("a", listOf(0b11111, 0b11100))))
        assertNull(Bech32m.decode(Bech32mText.encodeGroups("a", listOf(0b11111, 0b11101))))
        // Three groups leave seven bits over a byte: more than five.
        assertNull(Bech32m.decode(Bech32mText.encodeGroups("a", listOf(0, 0, 0))))
    }

    @Test
    fun checksAShieldedAddressOfTheNetwork() {
        val preprod = Bech32mText.encode("mn_shield-addr_preprod", ByteArray(64) { 1 })
        assertNull(shieldedAddressProblem(preprod, network = "preprod"))
        assertEquals(
            "The address is not a shielded address of Preview (it starts with mn_shield-addr_preprod).",
            shieldedAddressProblem(preprod, network = "preview"),
        )
        val mainnet = Bech32mText.encode("mn_shield-addr", ByteArray(64) { 2 })
        assertNull(shieldedAddressProblem(mainnet, network = "mainnet"))
        assertEquals(
            "The address is not a shielded address of Preprod (it starts with mn_shield-addr).",
            shieldedAddressProblem(mainnet, network = "preprod"),
        )
        val unshielded = Bech32mText.encode("mn_addr_preprod", ByteArray(32) { 3 })
        assertEquals(
            "The address is not a shielded address of Preprod (it starts with mn_addr_preprod).",
            shieldedAddressProblem(unshielded, network = "preprod"),
        )
        val oneKey = Bech32mText.encode("mn_shield-addr_preprod", ByteArray(32) { 4 })
        assertEquals("The address does not hold a shielded address's two keys.", shieldedAddressProblem(oneKey, network = "preprod"))
        assertEquals("The address is not a Midnight address.", shieldedAddressProblem("not an address", network = "preprod"))
        assertEquals("mn_shield-addr_undeployed", shieldedAddressPrefix("undeployed"))
    }

    @Test
    fun checksAnUnshieldedAddressOfTheNetwork() {
        val preprod = Bech32mText.encode("mn_addr_preprod", ByteArray(32) { 1 })
        assertNull(unshieldedAddressProblem(preprod, network = "preprod"))
        assertEquals(
            "The address is not an unshielded address of Preview (it starts with mn_addr_preprod).",
            unshieldedAddressProblem(preprod, network = "preview"),
        )
        val mainnet = Bech32mText.encode("mn_addr", ByteArray(32) { 2 })
        assertNull(unshieldedAddressProblem(mainnet, network = "mainnet"))
        assertEquals(
            "The address is not an unshielded address of Preprod (it starts with mn_addr).",
            unshieldedAddressProblem(mainnet, network = "preprod"),
        )
        val shielded = Bech32mText.encode("mn_shield-addr_preprod", ByteArray(64) { 3 })
        assertEquals(
            "The address is not an unshielded address of Preprod (it starts with mn_shield-addr_preprod).",
            unshieldedAddressProblem(shielded, network = "preprod"),
        )
        val long = Bech32mText.encode("mn_addr_preprod", ByteArray(64) { 4 })
        assertEquals("The address does not hold an unshielded address's 32 bytes.", unshieldedAddressProblem(long, network = "preprod"))
        assertEquals("The address is not a Midnight address.", unshieldedAddressProblem("not an address", network = "preprod"))
        assertEquals("mn_addr_undeployed", unshieldedAddressPrefix("undeployed"))
        assertEquals("mn_addr", unshieldedAddressPrefix("mainnet"))
        // The screen tests' recipients: the public test phrase's unshielded address on the transfer fixture's network and
        // on Preprod, the same 32 bytes.
        assertNull(unshieldedAddressProblem(fixtureUnshieldedRecipient, network = "local-test"))
        assertNull(unshieldedAddressProblem(preprodUnshieldedRecipient, network = "preprod"))
        assertArrayEquals(some(Bech32m.decode(fixtureUnshieldedRecipient)).bytes, some(Bech32m.decode(preprodUnshieldedRecipient)).bytes)
    }
}

/** Bech32m written, for the tests: bytes in groups of five bits, the last one padded with zeros, and the checksum. */
object Bech32mText {
    private const val charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"

    private fun polymod(values: List<Int>): Int {
        val generator = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if ((top ushr i) and 1 == 1) chk = chk xor generator[i]
        }
        return chk
    }

    fun encodeGroups(prefix: String, groups: List<Int>): String {
        val expanded = prefix.map { it.code shr 5 } + 0 + prefix.map { it.code and 31 }
        val poly = polymod(expanded + groups + List(6) { 0 }) xor 0x2bc830a3
        val checksum = (0 until 6).map { (poly ushr (5 * (5 - it))) and 31 }
        return prefix + "1" + (groups + checksum).map { charset[it] }.joinToString("")
    }

    fun encode(prefix: String, bytes: ByteArray): String {
        val groups = ArrayList<Int>()
        var accumulator = 0
        var bits = 0
        for (b in bytes) {
            accumulator = ((accumulator shl 8) or (b.toInt() and 0xff)) and 0xfff
            bits += 8
            while (bits >= 5) {
                bits -= 5
                groups.add((accumulator ushr bits) and 31)
            }
        }
        if (bits > 0) groups.add((accumulator shl (5 - bits)) and 31)
        return encodeGroups(prefix, groups)
    }
}
