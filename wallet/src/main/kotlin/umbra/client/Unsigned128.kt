// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// A 128-bit unsigned integer for the values that pass 2^64: a Dust spend's fee (below 2^128 specks) and a first coin's
// initial value (below 2^96 specks). The TypeScript holds them as `bigint`. Swift's own `UInt128` needs iOS 18 and
// macOS 15; the package supports iOS 16, so the library has its own.
// Ported from the iOS wallet's `Sources/UmbraClient/Unsigned128.swift`.

package umbra.client

import java.math.BigInteger

/** An unsigned integer below 2^128, as two 64-bit halves. Ordered and equal by value; `toString` is its decimal. */
data class Unsigned128(val high: ULong, val low: ULong) : Comparable<Unsigned128> {
    constructor(value: ULong) : this(0u, value)

    /** The value of `count` little-endian bytes from `at` (at most 16). */
    constructor(littleEndian: ByteArray, at: Int = 0, count: Int) : this(
        if (requireAtMost16(count) > 8) Bytes.readLittleEndian(littleEndian, at + 8, count - 8) else 0u,
        Bytes.readLittleEndian(littleEndian, at, minOf(count, 8)),
    )

    /** The quotient and remainder of a division by a value below 2^64. */
    data class QuotientAndRemainder(val quotient: Unsigned128, val remainder: ULong)

    /** The value as `count` little-endian bytes; null when it does not fit. */
    fun littleEndianBytes(count: Int): ByteArray? {
        require(count <= 16) { "at most 16 bytes" }
        if (count < 16 && this >= Unsigned128(1u).shiftedLeft(8 * count)) return null
        return ByteArray(count) { i -> if (i < 8) (low shr (8 * i)).toByte() else (high shr (8 * (i - 8))).toByte() }
    }

    /** The value as a ULong, when it fits. */
    val uint64: ULong? get() = if (high == 0uL) low else null

    override fun compareTo(other: Unsigned128): Int = if (high != other.high) high.compareTo(other.high) else low.compareTo(other.low)

    /** `self << bits`, the bits past 128 dropped. */
    fun shiftedLeft(by: Int): Unsigned128 {
        require(by >= 0) { "a shift is a whole number of bits" }
        if (by == 0) return this
        if (by >= 128) return zero
        if (by >= 64) return Unsigned128(low shl (by - 64), 0u)
        return Unsigned128((high shl by) or (low shr (64 - by)), low shl by)
    }

    /** `self >> bits`. */
    fun shiftedRight(by: Int): Unsigned128 {
        require(by >= 0) { "a shift is a whole number of bits" }
        if (by == 0) return this
        if (by >= 128) return zero
        if (by >= 64) return Unsigned128(0u, high shr (by - 64))
        return Unsigned128(high shr by, (low shr by) or (high shl (64 - by)))
    }

    /** `self + other`, null past 2^128 − 1. */
    fun addingReportingNil(other: ULong): Unsigned128? {
        val low = this.low + other
        if (low >= this.low) return Unsigned128(high, low)
        if (high == ULong.MAX_VALUE) return null
        return Unsigned128(high + 1u, low)
    }

    /** `self × factor`, null past 2^128 − 1. */
    fun multipliedReportingNil(by: ULong): Unsigned128? {
        val lowProduct = multipliedFullWidth(low, by)
        val highProduct = multipliedFullWidth(high, by)
        if (highProduct.high != 0uL) return null
        val high = highProduct.low + lowProduct.high
        if (high < highProduct.low) return null
        return Unsigned128(high, lowProduct.low)
    }

    /** The quotient and remainder of a division by a value below 2^64. */
    fun quotientAndRemainder(dividingBy: ULong): QuotientAndRemainder {
        val highQuotient = high / dividingBy
        val highRemainder = high % dividingBy
        // (highRemainder × 2^64 + low) / divisor: highRemainder is below the divisor, so the quotient fits 64 bits.
        val dividend = big(highRemainder).shiftLeft(64).or(big(low))
        val (lowQuotient, remainder) = dividend.divideAndRemainder(big(dividingBy))
        return QuotientAndRemainder(Unsigned128(highQuotient, lowQuotient.toLong().toULong()), remainder.toLong().toULong())
    }

    /** The value in decimal. */
    val description: String get() = toString()

    override fun toString(): String {
        if (high == 0uL) return low.toString()
        val digits = StringBuilder()
        var value = this
        while (value != zero) {
            val (quotient, remainder) = value.quotientAndRemainder(10u)
            digits.append(('0'.code + remainder.toInt()).toChar())
            value = quotient
        }
        return digits.reverse().toString()
    }

    companion object {
        val zero = Unsigned128(0u, 0u)
        val max = Unsigned128(ULong.MAX_VALUE, ULong.MAX_VALUE)

        /** The value of a decimal text (digits only, no sign); null past 2^128 − 1 or for anything but digits (Swift's `init?(decimal:)`). */
        fun decimal(text: String): Unsigned128? {
            if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
            var value = zero
            for (digit in text) {
                value = value.multipliedReportingNil(10u)?.addingReportingNil((digit - '0').toULong()) ?: return null
            }
            return value
        }

        private fun requireAtMost16(count: Int): Int {
            require(count <= 16) { "at most 16 bytes" }
            return count
        }

        /** The 128-bit product of two 64-bit values. */
        private fun multipliedFullWidth(a: ULong, b: ULong): Unsigned128 {
            val mask = 0xffff_ffffuL
            val aLow = a and mask
            val aHigh = a shr 32
            val bLow = b and mask
            val bHigh = b shr 32
            val lowLow = aLow * bLow
            val lowHigh = aLow * bHigh
            val highLow = aHigh * bLow
            val highHigh = aHigh * bHigh
            val middle = (lowLow shr 32) + (lowHigh and mask) + (highLow and mask)
            return Unsigned128(highHigh + (lowHigh shr 32) + (highLow shr 32) + (middle shr 32), (lowLow and mask) or (middle shl 32))
        }

        private fun big(value: ULong): BigInteger = BigInteger(value.toString())
    }
}
