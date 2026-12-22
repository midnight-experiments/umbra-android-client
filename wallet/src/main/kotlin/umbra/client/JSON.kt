// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// JSON as the client library reads and writes it: a strict parser that keeps each object's keys in their order, keeps a
// number's text so an integer is read exactly, and names every key written twice in one object; and a compact writer
// that writes keys in the order given, as `JSON.stringify` does. Foundation's parser keeps neither the order nor the
// keys written twice, which the manifest's checks need.
// Ported from the iOS wallet's `Sources/UmbraClient/JSON.swift`.

package umbra.client

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** A JSON number: its text as written, read as an integer or a double. Equal when the texts are. */
data class JSONNumber(
    /** The number's text, as written in the document (or as the writer writes it). */
    val text: String,
) {
    constructor(value: Long) : this(value.toString())

    constructor(value: Int) : this(value.toString())

    constructor(value: Double) : this(write(value))

    /** The number as JavaScript reads it. */
    val double: Double get() = swiftDouble(text) ?: Double.NaN

    /** The number as an integer when JavaScript reads it as a safe integer (`Number.isSafeInteger`); null otherwise. */
    val safeInteger: Long?
        get() {
            if (text.none { it == '.' || it == 'e' || it == 'E' }) {
                val value = swiftInt(text) ?: return null
                return if (value >= -maxSafeInteger && value <= maxSafeInteger) value else null
            }
            val value = double
            if (!value.isFinite() || value != Math.floor(value) || Math.abs(value) > maxSafeInteger.toDouble()) return null
            return value.toLong()
        }

    override fun toString(): String = text

    companion object {
        /**
         * A double as JavaScript's `String(number)` writes it: a whole number below 10^21 with no fraction or exponent
         * (exact below 2^53; from there the shortest digits that read back the same, padded with zeros), anything else
         * in its shortest form (as Swift's `"\(value)"` writes it).
         */
        internal fun write(value: Double): String {
            val whole = value.isFinite() && value == Math.floor(value)
            if (whole && Math.abs(value) < 9007199254740992.0) return value.toLong().toString()
            if (whole && Math.abs(value) < 1e21) return (if (value < 0) "-" else "") + wholeDigits(Math.abs(value))
            var text = swiftDescription(value)
            val e = text.indexOf('e')
            if (e >= 0 && e + 1 < text.length && text[e + 1] != '-' && text[e + 1] != '+') {
                text = text.substring(0, e + 1) + "+" + text.substring(e + 1)
            }
            return text
        }
    }
}

/**
 * A JSON value. An object keeps its keys in the order written.
 *
 * Swift's cases are built as Swift writes them, `JSONValue.string("…")`, `JSONValue.number(…)`, `JSONValue.bool(…)`,
 * `JSONValue.array(…)`, `JSONValue.`object`(…)` and `JSONValue.`null``; the classes behind them are capitalized
 * (`JSONValue.String`, …), since Kotlin does not let a nested class share its name with the accessors (`string`, …).
 */
sealed class JSONValue {
    object Null : JSONValue()

    class Bool(val value: Boolean) : JSONValue()

    class Number(val value: JSONNumber) : JSONValue()

    class String(val value: kotlin.String) : JSONValue()

    class Array(val value: List<JSONValue>) : JSONValue()

    class Object(val value: List<Pair<kotlin.String, JSONValue>>) : JSONValue()

    /** Swift's `==`: numbers equal by their text or by their value, objects by their members in order. */
    final override fun equals(other: Any?): Boolean {
        if (other !is JSONValue) return false
        val a = this
        return when {
            a is Null && other is Null -> true
            a is Bool && other is Bool -> a.value == other.value
            a is Number && other is Number -> {
                val x = a.value.double
                val y = other.value.double
                a.value.text == other.value.text || (x == y && !x.isNaN())
            }
            a is String && other is String -> a.value == other.value
            a is Array && other is Array -> a.value == other.value
            a is Object && other is Object ->
                a.value.size == other.value.size && a.value.indices.all { a.value[it].first == other.value[it].first && a.value[it].second == other.value[it].second }
            else -> false
        }
    }

    final override fun hashCode(): Int = when (this) {
        is Null -> 0
        is Bool -> value.hashCode()
        is Number -> value.double.let { if (it.isNaN()) value.text.hashCode() else (it + 0.0).hashCode() }
        is String -> value.hashCode()
        is Array -> value.hashCode()
        is Object -> value.fold(1) { h, (k, v) -> 31 * (31 * h + k.hashCode()) + v.hashCode() }
    }

    final override fun toString(): kotlin.String = compactText

    /** The value of `key` in an object (the last one written, as `JSON.parse` keeps); null when absent or not an object. */
    operator fun get(key: kotlin.String): JSONValue? {
        if (this !is Object) return null
        return value.lastOrNull { it.first == key }?.second
    }

    /** The element `index` of an array. */
    operator fun get(index: Int): JSONValue? {
        if (this !is Array || index < 0 || index >= value.size) return null
        return value[index]
    }

    val string: kotlin.String? get() = (this as? String)?.value
    val bool: Boolean? get() = (this as? Bool)?.value
    val number: JSONNumber? get() = (this as? Number)?.value

    /** A safe integer, as `z.int()` takes it. */
    val int: Long? get() = number?.safeInteger
    val double: Double? get() = number?.double
    val array: List<JSONValue>? get() = (this as? Array)?.value
    val members: List<Pair<kotlin.String, JSONValue>>? get() = (this as? Object)?.value
    val isNull: Boolean get() = this is Null

    /** The object's keys in their order. */
    val keys: List<kotlin.String>? get() = members?.map { it.first }

    /** The value as compact JSON, keys in their order, as `JSON.stringify` writes it. */
    val compactText: kotlin.String
        get() {
            val out = StringBuilder()
            write(out, null, 0)
            return out.toString()
        }

    /** The value as JSON indented by `spaces`, as `JSON.stringify(value, null, spaces)` writes it. */
    fun indentedText(spaces: Int): kotlin.String {
        val out = StringBuilder()
        write(out, " ".repeat(spaces), 0)
        return out.toString()
    }

    private fun write(out: StringBuilder, indent: kotlin.String?, depth: Int) {
        when (this) {
            is Null -> out.append("null")
            is Bool -> out.append(if (value) "true" else "false")
            is Number -> out.append(value.text)
            is String -> writeString(value, out)
            is Array -> {
                if (value.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append("[")
                for ((i, item) in value.withIndex()) {
                    if (i > 0) out.append(",")
                    if (indent != null) out.append("\n").append(indent.repeat(depth + 1))
                    item.write(out, indent, depth + 1)
                }
                if (indent != null) out.append("\n").append(indent.repeat(depth))
                out.append("]")
            }
            is Object -> {
                if (value.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{")
                for ((i, member) in value.withIndex()) {
                    if (i > 0) out.append(",")
                    if (indent != null) out.append("\n").append(indent.repeat(depth + 1))
                    writeString(member.first, out)
                    out.append(if (indent == null) ":" else ": ")
                    member.second.write(out, indent, depth + 1)
                }
                if (indent != null) out.append("\n").append(indent.repeat(depth))
                out.append("}")
            }
        }
    }

    companion object {
        /** Swift's `.null`. */
        val `null`: JSONValue get() = Null

        /** Swift's `.bool(…)`. */
        fun bool(value: Boolean): JSONValue = Bool(value)

        /** Swift's `.number(…)`. */
        fun number(value: JSONNumber): JSONValue = Number(value)

        /** Swift's `.string(…)`. */
        fun string(value: kotlin.String): JSONValue = String(value)

        /** Swift's `.array(…)`. */
        fun array(value: List<JSONValue>): JSONValue = Array(value)

        /** Swift's `.object(…)`. */
        fun `object`(value: List<Pair<kotlin.String, JSONValue>>): JSONValue = Object(value)

        private fun writeString(s: kotlin.String, out: StringBuilder) {
            out.append('"')
            var i = 0
            while (i < s.length) {
                val unit = s.codePointAt(i)
                i += Character.charCount(unit)
                when (unit) {
                    '"'.code -> out.append("\\\"")
                    '\\'.code -> out.append("\\\\")
                    '\n'.code -> out.append("\\n")
                    '\r'.code -> out.append("\\r")
                    '\t'.code -> out.append("\\t")
                    0x08 -> out.append("\\b")
                    0x0C -> out.append("\\f")
                    else -> if (unit < 0x20) {
                        val hex = unit.toString(16)
                        out.append("\\u").append("0".repeat(4 - hex.length)).append(hex)
                    } else {
                        out.appendCodePoint(unit)
                    }
                }
            }
            out.append('"')
        }
    }
}

/** A text that is not JSON. */
class JSONSyntaxError(override val message: String) : Exception(message) {
    val description: String get() = message
    override fun toString(): String = message
    override fun equals(other: Any?): Boolean = other is JSONSyntaxError && other.message == message
    override fun hashCode(): Int = message.hashCode()
}

/** What a parse found: the value, and every key written more than once in one object, by path (`commitments.entries`). */
data class ParsedJSON(
    val value: JSONValue,
    /**
     * The paths of the keys written twice, in the order met: a path is the keys from the top, joined by dots, an
     * array adding nothing (as the TypeScript's `keysWrittenTwice` names them).
     */
    val keysWrittenTwice: List<String>,
)

/** The strict JSON parser (RFC 8259, as `JSON.parse` takes it). */
object JSON {
    /** Parses `text`; throws a `JSONSyntaxError` for anything but one JSON value with white space around it. */
    fun parse(text: String): ParsedJSON {
        val parser = Parser(text.toByteArray(Charsets.UTF_8))
        parser.skipSpace()
        val value = parser.value("")
        parser.skipSpace()
        if (parser.at != parser.bytes.size) throw parser.error("unexpected text after the value")
        return ParsedJSON(value, parser.twice.toList())
    }

    /** Parses `text` and returns its value. */
    fun value(text: String): JSONValue = parse(text).value

    private class Parser(val bytes: ByteArray) {
        var at = 0
        val twice = mutableListOf<String>()

        fun error(what: String): JSONSyntaxError = JSONSyntaxError("$what at byte $at")

        private fun byte(i: Int): Int = bytes[i].toInt() and 0xff

        fun skipSpace() {
            while (at < bytes.size && byte(at).let { it == 0x20 || it == 0x09 || it == 0x0a || it == 0x0d }) at += 1
        }

        fun expect(literal: String) {
            val want = literal.toByteArray(Charsets.UTF_8)
            if (at + want.size > bytes.size || !bytes.copyOfRange(at, at + want.size).contentEquals(want)) throw error("expected $literal")
            at += want.size
        }

        fun value(path: String): JSONValue {
            if (at >= bytes.size) throw error("unexpected end")
            return when (byte(at)) {
                '{'.code -> obj(path)
                '['.code -> array(path)
                '"'.code -> JSONValue.string(string())
                't'.code -> {
                    expect("true")
                    JSONValue.bool(true)
                }
                'f'.code -> {
                    expect("false")
                    JSONValue.bool(false)
                }
                'n'.code -> {
                    expect("null")
                    JSONValue.`null`
                }
                else -> JSONValue.number(number())
            }
        }

        fun obj(path: String): JSONValue {
            at += 1
            val members = mutableListOf<Pair<String, JSONValue>>()
            val seen = HashSet<String>()
            skipSpace()
            if (at < bytes.size && byte(at) == '}'.code) {
                at += 1
                return JSONValue.`object`(members.toList())
            }
            while (true) {
                skipSpace()
                if (at >= bytes.size || byte(at) != '"'.code) throw error("expected a key")
                val key = string()
                val keyPath = if (path.isEmpty()) key else "$path.$key"
                if (seen.contains(key)) twice.add(keyPath)
                seen.add(key)
                skipSpace()
                if (at >= bytes.size || byte(at) != ':'.code) throw error("expected a colon")
                at += 1
                skipSpace()
                members.add(key to value(keyPath))
                skipSpace()
                if (at >= bytes.size) throw error("an object does not end")
                if (byte(at) == ','.code) {
                    at += 1
                    continue
                }
                if (byte(at) == '}'.code) {
                    at += 1
                    return JSONValue.`object`(members.toList())
                }
                throw error("expected a comma or the end of an object")
            }
        }

        fun array(path: String): JSONValue {
            at += 1
            val items = mutableListOf<JSONValue>()
            skipSpace()
            if (at < bytes.size && byte(at) == ']'.code) {
                at += 1
                return JSONValue.array(items.toList())
            }
            while (true) {
                skipSpace()
                items.add(value(path))
                skipSpace()
                if (at >= bytes.size) throw error("an array does not end")
                if (byte(at) == ','.code) {
                    at += 1
                    continue
                }
                if (byte(at) == ']'.code) {
                    at += 1
                    return JSONValue.array(items.toList())
                }
                throw error("expected a comma or the end of an array")
            }
        }

        fun hex4(): Int {
            if (at + 4 > bytes.size) throw error("a \\u escape is cut short")
            var value = 0
            repeat(4) {
                val c = byte(at)
                val digit = when (c) {
                    in '0'.code..'9'.code -> c - '0'.code
                    in 'a'.code..'f'.code -> c - 'a'.code + 10
                    in 'A'.code..'F'.code -> c - 'A'.code + 10
                    else -> throw error("not a hex digit in a \\u escape")
                }
                value = value shl 4 or digit
                at += 1
            }
            return value
        }

        fun string(): String {
            at += 1
            val out = java.io.ByteArrayOutputStream()
            val scalars = StringBuilder()
            fun flush() {
                if (out.size() > 0) {
                    scalars.append(String(out.toByteArray(), Charsets.UTF_8))
                    out.reset()
                }
            }
            while (true) {
                if (at >= bytes.size) throw error("a string does not end")
                val c = byte(at)
                if (c == '"'.code) {
                    at += 1
                    break
                }
                if (c < 0x20) throw error("a control character in a string")
                if (c != '\\'.code) {
                    out.write(c)
                    at += 1
                    continue
                }
                at += 1
                if (at >= bytes.size) throw error("an escape does not end")
                val e = byte(at)
                at += 1
                when (e) {
                    '"'.code, '\\'.code, '/'.code -> out.write(e)
                    'b'.code -> out.write(0x08)
                    'f'.code -> out.write(0x0c)
                    'n'.code -> out.write(0x0a)
                    'r'.code -> out.write(0x0d)
                    't'.code -> out.write(0x09)
                    'u'.code -> {
                        flush()
                        var code = hex4()
                        if (code in 0xd800 until 0xdc00 && at + 1 < bytes.size && byte(at) == '\\'.code && byte(at + 1) == 'u'.code) {
                            val save = at
                            at += 2
                            val low = hex4()
                            if (low in 0xdc00 until 0xe000) {
                                code = 0x10000 + ((code - 0xd800) shl 10) + (low - 0xdc00)
                            } else {
                                at = save
                            }
                        }
                        // A surrogate alone is no Unicode scalar: U+FFFD in its place, as Swift's `Unicode.Scalar` gives.
                        scalars.appendCodePoint(if (code in 0xd800..0xdfff) 0xFFFD else code)
                    }
                    else -> throw error("an unknown escape")
                }
            }
            flush()
            return scalars.toString()
        }

        fun number(): JSONNumber {
            val start = at
            if (at < bytes.size && byte(at) == '-'.code) at += 1
            fun digits(): Int {
                val from = at
                while (at < bytes.size && byte(at) in '0'.code..'9'.code) at += 1
                return at - from
            }
            if (at >= bytes.size) throw error("a number does not end")
            if (byte(at) == '0'.code) {
                at += 1
            } else if (digits() == 0) {
                throw error("unexpected character")
            }
            if (at < bytes.size && byte(at) == '.'.code) {
                at += 1
                if (digits() == 0) throw error("a fraction without digits")
            }
            if (at < bytes.size && (byte(at) == 'e'.code || byte(at) == 'E'.code)) {
                at += 1
                if (at < bytes.size && (byte(at) == '+'.code || byte(at) == '-'.code)) at += 1
                if (digits() == 0) throw error("an exponent without digits")
            }
            return JSONNumber(text = String(bytes, start, at - start, Charsets.UTF_8))
        }
    }
}

// MARK: - Swift's number texts

/** Swift's `Int(text)`: an optional sign and ASCII digits, nothing else; null past 64 bits. */
internal fun swiftInt(text: String): Long? {
    if (text.isEmpty()) return null
    val negative = text[0] == '-'
    val start = if (text[0] == '-' || text[0] == '+') 1 else 0
    if (start == text.length) return null
    var value = 0L
    for (i in start until text.length) {
        val c = text[i]
        if (c !in '0'..'9') return null
        val digit = (c - '0').toLong()
        // Accumulate negatively, so the most negative value is read too.
        if (value < (Long.MIN_VALUE + digit) / 10) return null
        value = value * 10 - digit
    }
    if (!negative) {
        if (value == Long.MIN_VALUE) return null
        return -value
    }
    return value
}

/** Swift's `UInt64(text)`: an optional `+` and ASCII digits, nothing else; null past 2^64 − 1. */
internal fun swiftUInt64(text: String): ULong? {
    val start = if (text.startsWith("+")) 1 else 0
    if (start == text.length) return null
    var value: ULong = 0u
    for (i in start until text.length) {
        val c = text[i]
        if (c !in '0'..'9') return null
        val digit = (c - '0').toULong()
        if (value > (ULong.MAX_VALUE - digit) / 10u) return null
        value = value * 10u + digit
    }
    return value
}

private val decimalDouble = Regex("[+-]?([0-9]+\\.?[0-9]*|\\.[0-9]+)([eE][+-]?[0-9]+)?")
private val hexDouble = Regex("([+-]?)0[xX]([0-9a-fA-F]+\\.?[0-9a-fA-F]*|\\.[0-9a-fA-F]+)([pP][+-]?[0-9]+)?")

/**
 * Swift's `Double(text)`: a decimal or hexadecimal number, or `inf`, `infinity` or `nan` in any case, with an optional
 * sign and nothing around it; out-of-range values rounded to an infinity or zero.
 */
internal fun swiftDouble(text: String): Double? {
    if (decimalDouble.matches(text)) return text.toDouble()
    hexDouble.matchEntire(text)?.let { m ->
        val exponent = if (m.groupValues[3].isEmpty()) "p0" else m.groupValues[3]
        return (m.groupValues[1] + "0x" + m.groupValues[2] + exponent).toDouble()
    }
    val unsigned = text.removePrefix("+").removePrefix("-").takeIf { text.length - it.length <= 1 } ?: return null
    return when (unsigned.lowercase()) {
        "inf", "infinity" -> if (text.startsWith("-")) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        "nan" -> Double.NaN
        else -> null
    }
}

/**
 * Swift's `"\(value)"` (`description`) of a double: the shortest digits that read back as the same double, closest to
 * it; decimal notation from 10^−4 up to 2^54, exponential (`1e-05`, `1.5e+21`) beyond.
 */
internal fun swiftDescription(value: Double): String {
    if (value.isNaN()) return "nan"
    if (value.isInfinite()) return if (value > 0) "inf" else "-inf"
    if (value == 0.0) return if (1.0 / value < 0) "-0.0" else "0.0"
    val negative = value < 0
    val (digits, exponent) = shortestDigits(Math.abs(value))
    val out = StringBuilder()
    if (negative) out.append('-')
    if (exponent < -3 || Math.abs(value) > 18014398509481984.0) {
        out.append(digits[0])
        if (digits.length > 1) out.append('.').append(digits, 1, digits.length)
        out.append('e')
        var e = exponent - 1
        if (e < 0) {
            out.append('-')
            e = -e
        } else {
            out.append('+')
        }
        out.append(if (e < 10) "0$e" else "$e")
    } else if (exponent <= 0) {
        out.append("0.").append("0".repeat(-exponent)).append(digits)
    } else if (exponent < digits.length) {
        out.append(digits, 0, exponent).append('.').append(digits, exponent, digits.length)
    } else {
        out.append(digits).append("0".repeat(exponent - digits.length)).append(".0")
    }
    return out.toString()
}

/**
 * A whole number from 2^53 to 10^21: the shortest digits that read back the same, padded with zeros to the decimal
 * point (a double's digits from 2^53 on are fewer than its integer digits).
 */
private fun wholeDigits(value: Double): String {
    val (digits, exponent) = shortestDigits(value)
    return if (digits.length >= exponent) digits.substring(0, exponent) else digits + "0".repeat(exponent - digits.length)
}

/**
 * The shortest decimal digits of a positive finite double that read back as it, the closest to it of those, and their
 * exponent: the double is close to 0.d₁d₂… × 10^exponent.
 */
private fun shortestDigits(value: Double): Pair<String, Int> {
    val exact = BigDecimal(value)
    for (precision in 1..17) {
        val down = exact.round(MathContext(precision, RoundingMode.DOWN))
        val up = exact.round(MathContext(precision, RoundingMode.UP))
        val candidates = listOf(down, up).filter { it.toDouble() == value }
        if (candidates.isEmpty()) continue
        val best = candidates.minWithOrNull(
            compareBy<BigDecimal> { it.subtract(exact).abs() }.thenBy { it.unscaledValue().testBit(0) },
        )!!.stripTrailingZeros()
        return best.unscaledValue().toString() to (best.precision() - best.scale())
    }
    val text = exact.round(MathContext(17, RoundingMode.HALF_EVEN)).stripTrailingZeros()
    return text.unscaledValue().toString() to (text.precision() - text.scale())
}

/**
 * Foundation's `trimmingCharacters(in: .whitespaces)`: the text without the spaces and tabs around it (Unicode's space
 * separators, category Zs, and U+0009), its line breaks kept.
 */
internal fun trimmingWhitespaces(text: String): String {
    fun isSpace(c: Char): Boolean = c == '\t' || Character.getType(c) == Character.SPACE_SEPARATOR.toInt()
    var start = 0
    var end = text.length
    while (start < end && isSpace(text[start])) start += 1
    while (end > start && isSpace(text[end - 1])) end -= 1
    return text.substring(start, end)
}
