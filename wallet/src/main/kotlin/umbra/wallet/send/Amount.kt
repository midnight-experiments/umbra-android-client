// An amount as a person types it in the Send form, and its base units.
//
// A phone's decimal pad shows the decimal separator of the device's region: a comma in many of them, and no dot. The
// form therefore writes a typed comma as a dot (`amountTyped`), and an amount is read with either as its decimal
// separator (`amountUnits`). No separator of thousands is read: "1,5" is one and a half, never fifteen, and text with
// more than one separator is no amount.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/Amount.swift`.

package umbra.wallet

/** What the amount field shows for what was typed or pasted: every comma written as a dot. */
fun amountTyped(text: String): String = text.replace(",", ".")

/**
 * A decimal amount as a token's base units, a decimal integer with no leading zero; null for text that is no amount of
 * that many decimals. The decimal separator is one dot or one comma; digits stand on both sides of it; no other
 * character is read, a separator of thousands included.
 */
fun amountUnits(text: String, decimals: Int): String? {
    val t = text.trim(::isWhitespaceOrNewline)
    val isDigit = { c: Char -> c in '0'..'9' }
    val parts = t.split('.', ',')
    if (parts.size !in 1..2) return null
    val whole = parts.first()
    if (whole.isEmpty() || !whole.all(isDigit)) return null
    val fraction = if (parts.size == 2) parts[1] else ""
    if (parts.size == 2 && (fraction.isEmpty() || !fraction.all(isDigit))) return null
    if (fraction.length > decimals) return null
    val digits = (whole + fraction + "0".repeat(decimals - fraction.length)).dropWhile { it == '0' }
    return digits.ifEmpty { "0" }
}

/** Swift's `whitespacesAndNewlines`: Unicode's space, line and paragraph separators, U+0009 to U+000D, and U+0085. */
private fun isWhitespaceOrNewline(c: Char): Boolean = when (c.category) {
    CharCategory.SPACE_SEPARATOR, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> true
    else -> c in '\u0009'..'\u000D' || c == '\u0085'
}
