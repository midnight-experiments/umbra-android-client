// The amount a person types in the Send form (`send/Amount.kt`): a comma or a dot as its decimal separator, never a
// separator of thousands, and the field's text with a typed comma written as a dot.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/AmountTests.swift`.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AmountTests {
    @Test
    fun testADotOrACommaIsTheDecimalSeparator() {
        assertEquals("1500000", amountUnits("1.5", decimals = 6))
        assertEquals("1500000", amountUnits("1,5", decimals = 6))
        assertEquals("2250000", amountUnits(" 2,25 ", decimals = 6))
        assertEquals("1", amountUnits("0,000001", decimals = 6))
        assertEquals("1", amountUnits("0.000001", decimals = 6))
        assertEquals("15000000", amountUnits("15", decimals = 6))
        assertEquals("7", amountUnits("007", decimals = 0))
        assertEquals("0", amountUnits("0", decimals = 6))
        assertEquals("0", amountUnits("0,0", decimals = 6))
    }

    /** "1,000" is one, as the field shows it ("1.000"): a comma is never dropped as a separator of thousands. */
    @Test
    fun testNoSeparatorOfThousands() {
        assertEquals("1000000", amountUnits("1,000", decimals = 6))
        assertNull(amountUnits("1,000.5", decimals = 6))
        assertNull(amountUnits("1.000,5", decimals = 6))
        assertNull(amountUnits("1,000,000", decimals = 6))
        assertNull(amountUnits("1 000", decimals = 6))
    }

    @Test
    fun testWhatIsNoAmount() {
        assertNull(amountUnits("", decimals = 6))
        assertNull(amountUnits(",5", decimals = 6))
        assertNull(amountUnits("1,", decimals = 6))
        assertNull(amountUnits("1,,5", decimals = 6))
        assertNull(amountUnits("1.5.0", decimals = 6))
        assertNull(amountUnits("-1", decimals = 6))
        assertNull(amountUnits("1e3", decimals = 6))
        assertNull(amountUnits("1,1234567", decimals = 6))
        assertNull(amountUnits("5,0", decimals = 0))
        assertNull(amountUnits("١,٥", decimals = 6))
    }

    @Test
    fun testATypedCommaShowsAsADot() {
        assertEquals("1.5", amountTyped("1,5"))
        assertEquals("1.5", amountTyped("1.5"))
        assertEquals("12", amountTyped("12"))
        assertEquals(".", amountTyped(","))
        assertEquals("", amountTyped(""))
    }
}
