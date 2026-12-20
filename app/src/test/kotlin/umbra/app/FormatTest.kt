// How the screens write numbers, amounts, sizes and times (`Format.kt`), against what the iOS app's `Format.swift`
// writes for the same values.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatTest {
    private val usdc = "a5c902be8fff1a0c3f10a926b24c3eaa8a93215535915b5af47d2c6a59febab5"

    @Test
    fun tokensKnownAndUnknown() {
        assertEquals(Token("twUSDC", 6), tokenOf(usdc))
        assertEquals(Token("twETH", 18), tokenOf("087d1d5d35316e7e25a1b069ac302742547d784f46410deb4d20266fd3ea9f1f"))
        assertEquals(Token("0123abcd…", 0), tokenOf("0123abcdef"))
    }

    @Test
    fun groupsThousandsWithCommas() {
        assertEquals("1,234,567", grouped("1234567"))
        assertEquals("123", grouped("123"))
        assertEquals("1,000", grouped("1000"))
        assertEquals("", grouped(""))
        assertEquals("0", int(0))
        assertEquals("-1,234", int(-1234))
        assertEquals("9,223,372,036,854,775,807", int(Long.MAX_VALUE))
    }

    @Test
    fun trimsLeadingZeros() {
        assertEquals("0", trimmedDigits("000"))
        assertEquals("0", trimmedDigits(""))
        assertEquals("120", trimmedDigits("00120"))
    }

    @Test
    fun unitsAsAnAmount() {
        assertEquals("1,234.5", units("1234500000", 6))
        assertEquals("0", units("0", 6))
        assertEquals("0.000005", units("5", 6))
        assertEquals("1", units("1000000", 6))
        assertEquals("1,000,000", units("1000000", 0))
        // At most 8 decimals are shown.
        assertEquals("0.00000012", units("123456789012", 18))
        assertEquals("12,345,678,901,234.56789012", units("12345678901234567890123456789012", 18))
    }

    @Test
    fun exactUnitsKeepEveryDigit() {
        assertEquals("1234.5", exactUnits("1234500000", 6))
        assertEquals("0.000005", exactUnits("5", 6))
        assertEquals("1", exactUnits("1000000", 6))
        assertEquals("0", exactUnits("0", 6))
        assertEquals("42", exactUnits("042", 0))
        assertEquals("0.000000123456789012", exactUnits("123456789012", 18))
    }

    @Test
    fun parsesAmounts() {
        assertEquals("1500000", parseUnits("1.5", 6))
        assertEquals("1500000", parseUnits("1,5", 6))
        assertEquals("1500000", parseUnits(" 1.5\n", 6))
        assertEquals("0", parseUnits("0", 6))
        assertNull(parseUnits("1.1234567", 6))
        assertNull(parseUnits("1,000.5", 6))
        assertNull(parseUnits("", 6))
        assertNull(parseUnits("abc", 6))
        assertNull(parseUnits("1.", 6))
        assertNull(parseUnits("1.5", 0))
        assertEquals("15", parseUnits("15", 0))
    }

    @Test
    fun decimalArithmeticOnDigits() {
        assertEquals("1000", addDecimal("999", "1"))
        assertEquals("0", addDecimal("0", "0"))
        assertEquals("18446744073709551616", addDecimal("18446744073709551615", "1"))
        assertEquals("999", subtractDecimal("1000", "1"))
        assertEquals("0", subtractDecimal("5", "5"))
        assertEquals("18446744073709551615", subtractDecimal("18446744073709551616", "1"))
        assertEquals(1, compareDecimal("010", "9"))
        assertEquals(-1, compareDecimal("9", "10"))
        assertEquals(0, compareDecimal("7", "007"))
        assertEquals(-1, compareDecimal("123", "124"))
    }

    @Test
    fun bytesInTheirUnit() {
        assertEquals("512 B", bytes(512))
        assertEquals("999 B", bytes(999))
        assertEquals("1.0 kB", bytes(1000))
        assertEquals("44.5 kB", bytes(44_500))
        assertEquals("3.17 MB", bytes(3_170_000))
        assertEquals("1,234 files", plural(1234, "file"))
    }

    @Test
    fun kilobytesWithOneDecimal() {
        assertEquals("482.7", kilobytes(482_736))
        assertEquals("3,218.7", kilobytes(3_218_700))
        assertEquals("0.0", kilobytes(-5))
        assertEquals("0.1", kilobytes(50))
        assertEquals("0.0", kilobytes(49))
    }

    @Test
    fun upAndDownInTheLargerUnit() {
        assertEquals("0.42/1.34 MB U/D", upDown(420_000, 1_340_000))
        assertEquals("0/500 B U/D", upDown(0, 500))
        assertEquals("1.5/0 kB U/D", upDown(1500, 0))
    }

    @Test
    fun millisecondsAndSecondsRoundAsPrintf() {
        assertEquals("999 ms", ms(999.4))
        assertEquals("1.50 s", ms(1500.0))
        assertEquals("12.35 s", ms(12_345.6))
        // A tie goes to the even digit, as C's printf writes it.
        assertEquals("0 ms", ms(0.5))
        assertEquals("2 ms", ms(2.5))
        assertEquals("4 ms", ms(3.5))
    }

    @Test
    fun pluralsAndShortAddresses() {
        assertEquals("1 coin", plural(1, "coin"))
        assertEquals("3 coins", plural(3, "coin"))
        assertEquals("0 coins", plural(0, "coin"))
        assertEquals("2 proofs", plural(2L, "proof", "proofs"))
        val long = "mn_shield-addr_preprod1" + "q".repeat(30) + "abcdefgh"
        assertEquals(long.take(26) + "…" + "abcdefgh", shortAddress(long))
        assertEquals("short", shortAddress("short"))
        assertEquals("x".repeat(40), shortAddress("x".repeat(40)))
    }

    @Test
    fun clockOfAnIsoTime() {
        assertEquals("10:15:30", clockOf("2026-12-01T10:15:30.000Z"))
        assertEquals("short", clockOf("short"))
    }

    @Test
    fun trimsAsSwiftDoes() {
        assertEquals("a b", trimmingSpaces("\t a b  "))
        assertEquals("a\n", trimmingSpaces(" a\n"))
        assertEquals("a b", trimmingSpacesAndNewlines("\n\r\t a b  \u0085"))
        // U+001F is no space to Swift.
        assertEquals("\u001fa", trimmingSpacesAndNewlines("\u001fa "))
    }
}
