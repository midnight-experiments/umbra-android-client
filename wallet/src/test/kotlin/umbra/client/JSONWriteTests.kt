// The JSON writer's numbers against JavaScript's `String(number)` (spec 00105, E4): whole numbers of 2^53 and more, where
// the exact integer is not JavaScript's text, and 2^63 and more, which a Long cannot hold.
// Ported from the iOS wallet's `Tests/UmbraClientTests/JSONWriteTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Test

class JSONWriteTests {
    @Test
    fun testWholeNumbersAsJavaScriptWritesThem() {
        // Each value with the text `String(value)` gives in JavaScript (Node 24).
        val cases: List<Pair<Double, String>> = listOf(
            9007199254740994.0 to "9007199254740994",
            -9007199254740994.0 to "-9007199254740994",
            9223372036854774784.0 to "9223372036854775000",
            9223372036854775808.0 to "9223372036854776000",
            -9223372036854775808.0 to "-9223372036854776000",
            18446744073709551616.0 to "18446744073709552000",
            1e20 to "100000000000000000000",
            1e21 to "1e+21",
            9007199254740991.0 to "9007199254740991",
            0.0 to "0",
            1.5 to "1.5",
        )
        for ((value, javaScript) in cases) {
            assertEquals("$value", javaScript, JSONNumber(value).text)
            assertEquals("$value reads back", value, JSONNumber(value).double, 0.0)
        }
    }
}
