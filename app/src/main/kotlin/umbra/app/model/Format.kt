// How the screens write numbers, amounts, sizes and times, as the web wallet's page writes them (`src/ui/main.ts`,
// "formatting"): thousands with commas, a token's amount from its base units with at most 8 decimals, bytes in B, kB
// or MB (and in kilobytes alone, for the status), milliseconds or seconds. Amounts are decimal strings, because a Dust
// balance in specks passes 2^64; the arithmetic on them (sum, compare, difference) is done on their digits.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/Format.swift.

package umbra.app

import umbra.wallet.amountUnits
import umbra.wallet.nightTokenType
import java.math.BigDecimal
import java.math.RoundingMode

/** A token's symbol and decimals. */
data class Token(val symbol: String, val decimals: Int)

/** The shielded test tokens of Preprod the screens name; any other token type is shown by its first bytes, in base units. */
val knownTokens: Map<String, Token> = mapOf(
    "087d1d5d35316e7e25a1b069ac302742547d784f46410deb4d20266fd3ea9f1f" to Token("twETH", 18),
    "a5c902be8fff1a0c3f10a926b24c3eaa8a93215535915b5af47d2c6a59febab5" to Token("twUSDC", 6),
    "ccfdc19774aea0e419bc53a6e65e0d13792e858dde64c7383ca4586aebb96975" to Token("pssUSD", 6),
)

/** A shielded token's symbol and decimals. */
fun tokenOf(type: String): Token = knownTokens[type] ?: Token("${type.take(8)}…", 0)

/**
 * The unshielded tokens the screens name: Night, the ledger's native token, whose type is 32 zero bytes. A shielded and
 * an unshielded type can have the same 64 digits and be two tokens, so each kind has its own list.
 */
val knownUnshieldedTokens: Map<String, Token> = mapOf(
    nightTokenType to Token("NIGHT", 6),
)

/** An unshielded token's symbol and decimals. */
fun unshieldedTokenOf(type: String): Token = knownUnshieldedTokens[type] ?: Token("${type.take(8)}…", 0)

/** Digits with a comma every three, from the right: `1234567` → `1,234,567`. */
fun grouped(digits: String): String {
    val out = StringBuilder()
    for ((i, c) in digits.reversed().withIndex()) {
        if (i > 0 && i % 3 == 0) out.append(',')
        out.append(c)
    }
    return out.reverse().toString()
}

/** An integer with commas. */
fun int(n: Long): String {
    val text = n.toString()
    return if (n < 0) "-" + grouped(text.substring(1)) else grouped(text)
}

/** An integer with commas. */
fun int(n: Int): String = int(n.toLong())

/** A decimal string without its leading zeros (`0` stays). */
fun trimmedDigits(value: String): String = value.dropWhile { it == '0' }.ifEmpty { "0" }

/**
 * A balance in base units as an amount: the whole part with commas, and the fraction without its trailing zeros, at
 * most 8 of its digits.
 */
fun units(value: String, decimals: Int): String {
    val digits = trimmedDigits(value)
    if (decimals == 0) return grouped(digits)
    val padded = "0".repeat(maxOf(0, decimals + 1 - digits.length)) + digits
    val whole = grouped(trimmedDigits(padded.dropLast(decimals)))
    val fraction = padded.takeLast(decimals).trimEnd('0')
    return if (fraction.isEmpty()) whole else "$whole.${fraction.take(8)}"
}

/** A balance in base units as a decimal amount, every digit kept and no separators: what a form field takes. */
fun exactUnits(value: String, decimals: Int): String {
    val digits = trimmedDigits(value)
    if (decimals == 0) return digits
    val padded = "0".repeat(maxOf(0, decimals + 1 - digits.length)) + digits
    val fraction = padded.takeLast(decimals).trimEnd('0')
    return trimmedDigits(padded.dropLast(decimals)) + (if (fraction.isEmpty()) "" else ".$fraction")
}

/**
 * A decimal amount as a token's base units; null for text that is no amount of that many decimals. A dot or a comma is
 * its decimal separator, and no separator of thousands is read (`amountUnits`).
 */
fun parseUnits(text: String, decimals: Int): String? = amountUnits(text, decimals)

/** Whether a character is one of the ASCII digits. */
val Char.isASCIIDigit: Boolean get() = this in '0'..'9'

/** The sum of two non-negative decimal integers. */
fun addDecimal(a: String, b: String): String {
    val x = a.reversed()
    val y = b.reversed()
    val out = StringBuilder()
    var carry = 0
    for (i in 0 until maxOf(x.length, y.length)) {
        val s = (if (i < x.length) x[i].digitToInt() else 0) + (if (i < y.length) y[i].digitToInt() else 0) + carry
        out.append(s % 10)
        carry = s / 10
    }
    if (carry > 0) out.append(carry)
    return trimmedDigits(out.reverse().toString())
}

/** `a - b` for non-negative decimal integers with `a >= b`. */
fun subtractDecimal(a: String, b: String): String {
    val x = a.reversed()
    val y = b.reversed()
    val out = StringBuilder()
    var borrow = 0
    for (i in x.indices) {
        var d = x[i].digitToInt() - borrow - (if (i < y.length) y[i].digitToInt() else 0)
        borrow = if (d < 0) 1 else 0
        if (d < 0) d += 10
        out.append(d)
    }
    return trimmedDigits(out.reverse().toString())
}

/** Compares two non-negative decimal integers: negative, zero or positive. */
fun compareDecimal(a: String, b: String): Int {
    val x = trimmedDigits(a)
    val y = trimmedDigits(b)
    if (x.length != y.length) return if (x.length < y.length) -1 else 1
    return if (x == y) 0 else if (x < y) -1 else 1
}

/**
 * `value` with `places` decimals, as C's `printf("%.Nf")` writes it (Swift's `String(format:)`): the exact value of the
 * double rounded, a tie to the even digit. Java's `String.format` rounds a tie up instead.
 */
internal fun fixed(value: Double, places: Int): String {
    if (!value.isFinite()) return value.toString()
    return BigDecimal(value).setScale(places, RoundingMode.HALF_EVEN).toPlainString()
}

/** Bytes in the unit that reads best: `512 B`, `44.5 kB`, `3.17 MB`. */
fun bytes(n: Long): String = when {
    n >= 1_000_000 -> "${fixed(n / 1e6, 2)} MB"
    n >= 1000 -> "${fixed(n / 1e3, 1)} kB"
    else -> "$n B"
}

/** Bytes in the unit that reads best: `512 B`, `44.5 kB`, `3.17 MB`. */
fun bytes(n: Int): String = bytes(n.toLong())

/**
 * Bytes in kilobytes of 1,000 bytes, with one decimal and commas: `482.7`, `3,218.7`; the status's "KB up" and "KB
 * down".
 */
fun kilobytes(n: Long): String {
    val tenths = (maxOf(0L, n) + 50) / 100
    return "${int(tenths / 10)}.${tenths % 10}"
}

/** Bytes sent and received as one figure in the unit of the larger: `0.42/1.34 MB U/D`. */
fun upDown(up: Long, down: Long): String {
    val most = maxOf(up, down)
    val (unit, per, places) = when {
        most >= 1_000_000 -> Triple("MB", 1e6, 2)
        most >= 1000 -> Triple("kB", 1e3, 1)
        else -> Triple("B", 1.0, 0)
    }
    fun figure(n: Long): String = if (n == 0L) "0" else fixed(n / per, places)
    return "${figure(up)}/${figure(down)} $unit U/D"
}

/** Milliseconds, or seconds from one second up. */
fun ms(n: Double): String = if (n >= 1000) "${fixed(n / 1000, 2)} s" else "${fixed(n, 0)} ms"

/** A count and its noun: `1 coin`, `3 coins`. */
fun plural(n: Long, one: String, many: String? = null): String = "${int(n)} ${if (n == 1L) one else many ?: (one + "s")}"

/** A count and its noun: `1 coin`, `3 coins`. */
fun plural(n: Int, one: String, many: String? = null): String = plural(n.toLong(), one, many)

/** An address cut for a line: its first 26 characters, an ellipsis and its last 8. */
fun shortAddress(address: String): String =
    if (address.length > 40) "${address.take(26)}…${address.takeLast(8)}" else address

/** The `HH:MM:SS` of a time as `toISOString` writes it. */
fun clockOf(iso: String): String = if (iso.length >= 19) iso.substring(11, 19) else iso

/** `text` without the spaces and tabs at its ends (Swift's `trimmingCharacters(in: .whitespaces)`). */
fun trimmingSpaces(text: String): String =
    text.trim { it == '\t' || Character.getType(it) == Character.SPACE_SEPARATOR.toInt() }

/**
 * `text` without the spaces, tabs and line breaks at its ends (Swift's `.whitespacesAndNewlines`: Unicode's space,
 * line and paragraph separators, U+0009 to U+000D, and U+0085).
 */
fun trimmingSpacesAndNewlines(text: String): String =
    text.trim {
        when (it.category) {
            CharCategory.SPACE_SEPARATOR, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> true
            else -> it in '\u0009'..'\u000D' || it == '\u0085'
        }
    }
