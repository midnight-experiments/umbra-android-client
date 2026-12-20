// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// Byte helpers shared by the client library and the wallet: hex, concatenation, little-endian integers and SHA-256.
// Ported from the web wallet's `src/lib/bytes.ts`.
// Ported from the iOS wallet's `Sources/UmbraClient/Bytes.swift`.

package umbra.client

import java.security.MessageDigest

/**
 * Byte helpers: hex, comparison, concatenation, little-endian integers and SHA-256. A byte is read unsigned
 * (`b.toInt() and 0xff`); no function changes an array it is given.
 */
object Bytes {
    private val hexDigits = "0123456789abcdef".toCharArray()

    /** The bytes as lower-case hex. */
    fun hex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val byte = bytes[i].toInt() and 0xff
            out[2 * i] = hexDigits[byte ushr 4]
            out[2 * i + 1] = hexDigits[byte and 0x0f]
        }
        return String(out)
    }

    /** The bytes of `hex` (upper or lower case), `length` of them when given. Throws for text that is not hex. */
    fun fromHex(hex: String, length: Int? = null): ByteArray {
        val digits = hex.toByteArray(Charsets.UTF_8)
        if (digits.size % 2 != 0) throw RangeError("not hex: an odd number of digits")
        val out = ByteArray(digits.size / 2)
        for (i in out.indices) {
            val high = nibble(digits[2 * i])
            val low = nibble(digits[2 * i + 1])
            if (high < 0 || low < 0) throw RangeError("not hex")
            out[i] = (high shl 4 or low).toByte()
        }
        if (length != null && out.size != length) throw RangeError("expected $length bytes of hex, got ${out.size}")
        return out
    }

    /** The value of a hex digit, or −1 for any other byte. */
    private fun nibble(c: Byte): Int = when (val v = c.toInt() and 0xff) {
        in '0'.code..'9'.code -> v - '0'.code
        in 'a'.code..'f'.code -> v - 'a'.code + 10
        in 'A'.code..'F'.code -> v - 'A'.code + 10
        else -> -1
    }

    /** Whether `hex` is lower-case hex of `bytes` bytes (64 digits for 32 bytes). */
    fun isLowerHex(hex: String, bytes: Int): Boolean {
        val digits = hex.toByteArray(Charsets.UTF_8)
        return digits.size == 2 * bytes && digits.all { (it >= '0'.code.toByte() && it <= '9'.code.toByte()) || (it >= 'a'.code.toByte() && it <= 'f'.code.toByte()) }
    }

    /** The parts laid end to end. */
    fun concat(parts: List<ByteArray>): ByteArray {
        // Summed as a Long: a JVM array holds at most about 2 GiB, where Swift's 64-bit Int has no such bound.
        val size = parts.sumOf { it.size.toLong() }
        if (size > Int.MAX_VALUE - 8) throw RangeError("$size bytes are more than one array holds on this platform")
        val out = ByteArray(size.toInt())
        var at = 0
        for (part in parts) {
            part.copyInto(out, at)
            at += part.size
        }
        return out
    }

    /** `count` bytes of `value`, little-endian. */
    fun littleEndian(value: ULong, count: Int = 8): ByteArray =
        ByteArray(count) { i -> if (i < 8) (value shr (8 * i)).toByte() else 0 }

    /** The unsigned integer of `count` little-endian bytes from `at` (at most 8). */
    fun readLittleEndian(bytes: ByteArray, at: Int, count: Int): ULong {
        require(count <= 8) { "at most 8 bytes" }
        var value: ULong = 0u
        for (i in count - 1 downTo 0) value = (value shl 8) or (bytes[at + i].toInt() and 0xff).toULong()
        return value
    }

    /** The SHA-256 of the bytes. */
    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** The SHA-256 of the bytes, as lower-case hex. */
    fun sha256Hex(bytes: ByteArray): String = hex(sha256(bytes))

    /** Whether `hex` is 64 zero digits. */
    fun isZeroHex(hex: String): Boolean {
        val digits = hex.toByteArray(Charsets.UTF_8)
        return digits.size == 64 && digits.all { it == '0'.code.toByte() }
    }

    /** The bytes of an ASCII text. */
    fun ascii(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)
}

// Swift's `Range<Int>`: a range of positions is a `LongRange` made with `until` (Swift's `a..<b` is `a until b`), and
// of offsets in a small record an `IntRange`; these give it Swift's names.

/** Swift's `lowerBound`: the first position of the range. */
val LongRange.lowerBound: Long get() = first

/** Swift's `upperBound`: the first position past the range. */
val LongRange.upperBound: Long get() = last + 1

/** Swift's `count`: how many positions the range holds. */
val LongRange.count: Long get() = if (isEmpty()) 0 else last - first + 1

/** Swift's `lowerBound`: the first offset of the range. */
val IntRange.lowerBound: Int get() = first

/** Swift's `upperBound`: the first offset past the range. */
val IntRange.upperBound: Int get() = last + 1

/** Swift's `count`: how many offsets the range holds. */
val IntRange.count: Int get() = if (isEmpty()) 0 else last - first + 1
