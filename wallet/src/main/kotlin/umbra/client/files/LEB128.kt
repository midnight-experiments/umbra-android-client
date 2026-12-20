// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// Unsigned LEB128: seven bits a byte, low bits first, the high bit set on every byte but the last. Values up to
// 2^64 − 1, read only in their shortest form, so every value has one encoding. Ported from UmbraDB's
// `src/private-sync/tables/files/leb128.ts`.
// Ported from the iOS wallet's `Sources/UmbraClient/Files/LEB128.swift`.

package umbra.client

/** The most bytes a value up to 2^64 − 1 takes. */
private const val leb128MaxBytes = 10

/** A value read by `decodeLEB128` and where the next one starts (Swift's `(value:next:)`). */
data class DecodedLEB128(val value: ULong, val next: Int)

/** `value` as unsigned LEB128. */
fun encodeLEB128(value: ULong): ByteArray {
    val bytes = java.io.ByteArrayOutputStream()
    var rest = value
    do {
        val low = (rest and 0x7fu).toInt()
        rest = rest shr 7
        bytes.write(if (rest > 0u) low or 0x80 else low)
    } while (rest > 0u)
    return bytes.toByteArray()
}

/**
 * The value at `at` in `bytes` and where the next one starts. Refuses an encoding that ends with the bytes, one longer
 * than its value's shortest (a last byte of 0 after others), and a value past 2^64 − 1.
 */
fun decodeLEB128(bytes: ByteArray, at: Int): DecodedLEB128 {
    var value: ULong = 0u
    var index = 0
    while (true) {
        if (at + index >= bytes.size) throw RangeError("an unsigned LEB128 value at byte $at ends with the bytes")
        if (index == leb128MaxBytes) throw RangeError("an unsigned LEB128 value at byte $at is longer than $leb128MaxBytes bytes")
        val byte = bytes[at + index].toInt() and 0xff
        val part = (byte and 0x7f).toULong()
        val shift = 7 * index
        // Bits that would fall past bit 63 make a value past 2^64 − 1.
        val past = if (index == 9) part shr 1 != 0uL else false
        value = value or (part shl shift)
        if (byte and 0x80 == 0) {
            if (byte == 0 && index > 0) throw RangeError("an unsigned LEB128 value at byte $at is longer than its shortest form")
            if (past) throw RangeError("an unsigned LEB128 value at byte $at is past 2^64 − 1")
            return DecodedLEB128(value, at + index + 1)
        }
        if (past) value = ULong.MAX_VALUE
        index += 1
    }
}
