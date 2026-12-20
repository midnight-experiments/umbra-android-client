// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The formats of `mod-shielded`'s files and records that a wallet and the server both read: pure functions of bytes.
// Ported from UmbraDB's `src/private-sync/tables/shielded.ts`, and the nullifier entry and record of `derive.ts`.
//
// An entry of `file/commitments` is 36 bytes per shielded output, in tree order: the first 36 bytes of the output's
// 224-byte ciphertext, the sender's point (32 bytes) and the first 4 bytes of element 0, which equals the first pad
// `Poseidon(k, 0)`. A wallet computes the pad from the point with its encryption secret and compares 4 bytes: a match
// is a candidate, settled by the output's record. An output with no ciphertext has an entry of 36 zero bytes.
//
// A read record is 98 bytes per shielded output, record p for tree position p, read by PIR from the table of
// `commitments`: the commitment's first 16 bytes, then elements 1 to 5 of the ciphertext shortened to 82 bytes
// (element 1's low byte, element 2 whole, element 3's low byte, element 4 whole, element 5's low 16 bytes). A wallet
// rebuilds the five elements from its pads (`rebuildElements`), decrypts the coin, recomputes its commitment and
// compares the 16 bytes.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Shielded.swift`.

package umbra.client

/** Bytes of a shielded output's ciphertext: the point, then six elements of 32 bytes. */
const val outputCiphertextBytes: Int = 224

/** Bytes of the point at the start of a ciphertext and of an entry. */
const val commitmentPointBytes: Int = 32

/** Bytes of element 0 an entry keeps after the point. */
const val commitmentTagBytes: Int = 4

/** Bytes of one entry of `file/commitments`. */
const val commitmentEntryBytes: Int = commitmentPointBytes + commitmentTagBytes

/** Bytes of a shielded output's commitment. */
const val outputCommitmentBytes: Int = 32

/** Bytes of a ciphertext's element: a field element, little-endian. */
const val ciphertextElementBytes: Int = 32

private val scalarFieldPrimeBytes: ByteArray = Bytes.fromHex("01000000fffffffffe5bfeff02a4bd5305d8a10908d83933487d9d2953a7ed73")

/** The BLS12-381 scalar field's prime, as 32 little-endian bytes (a fresh copy each time). */
val scalarFieldPrime: ByteArray get() = scalarFieldPrimeBytes.copyOf()

/** Bytes of the commitment a read record keeps: its first 16. */
const val readRecordCommitmentBytes: Int = 16

/** An element a read record keeps and its low bytes kept (Swift's `(element:kept:)`). */
data class ReadRecordElement(val element: Int, val kept: Int)

/** Elements 1 to 5 as a read record keeps them, in order: the element and its low bytes kept. */
val readRecordElements: List<ReadRecordElement> =
    listOf(ReadRecordElement(1, 1), ReadRecordElement(2, 32), ReadRecordElement(3, 1), ReadRecordElement(4, 32), ReadRecordElement(5, 16))

/** Bytes of the shortened elements 1 to 5. */
val readRecordElementBytes: Int = readRecordElements.sumOf { it.kept }

/** Bytes of one read record. */
val readRecordBytes: Int = readRecordCommitmentBytes + readRecordElementBytes

/** The parts of an entry a wallet's scan takes. Equal by value, its bytes compared. */
class CommitmentEntryParts(
    /** The ciphertext's point, its 32-byte compressed encoding. */
    val point: ByteArray,
    /** The first 4 bytes of element 0 (little-endian, as the element is). */
    val tag: ByteArray,
) {
    override fun equals(other: Any?): Boolean = other is CommitmentEntryParts && point.contentEquals(other.point) && tag.contentEquals(other.tag)

    override fun hashCode(): Int = 31 * point.contentHashCode() + tag.contentHashCode()

    override fun toString(): String = "CommitmentEntryParts(point=${Bytes.hex(point)}, tag=${Bytes.hex(tag)})"
}

/** The parts of a read record a wallet takes. Equal by value, its bytes compared. */
class ReadRecordParts(
    /** The output's commitment's first 16 bytes. */
    val commitment: ByteArray,
    /** Elements 1 to 5 shortened, 82 bytes; null for an output with no ciphertext (82 zero bytes). */
    val elements: ByteArray?,
) {
    override fun equals(other: Any?): Boolean =
        other is ReadRecordParts && commitment.contentEquals(other.commitment) &&
            (if (elements == null) other.elements == null else other.elements != null && elements.contentEquals(other.elements))

    override fun hashCode(): Int = 31 * commitment.contentHashCode() + (elements?.contentHashCode() ?: 0)

    override fun toString(): String = "ReadRecordParts(commitment=${Bytes.hex(commitment)}, elements=${elements?.let { Bytes.hex(it) }})"
}

/**
 * The entry of an output in `file/commitments`: its ciphertext's first 36 bytes, or 36 zero bytes for an output with
 * no ciphertext (null). Throws for a ciphertext of another length than 224 bytes.
 */
fun commitmentEntry(ciphertext: ByteArray?): ByteArray {
    if (ciphertext == null) return ByteArray(commitmentEntryBytes)
    if (ciphertext.size != outputCiphertextBytes) {
        throw RangeError("a shielded output's ciphertext is $outputCiphertextBytes bytes, got ${ciphertext.size}")
    }
    return ciphertext.copyOfRange(0, commitmentEntryBytes)
}

/**
 * The point and 4 bytes of an entry; null for an entry of 36 zero bytes (an output with no ciphertext, which a scan
 * skips). Throws for an entry of another length than 36 bytes.
 */
fun commitmentEntryParts(entry: ByteArray): CommitmentEntryParts? {
    if (entry.size != commitmentEntryBytes) throw RangeError("an entry of file/commitments is $commitmentEntryBytes bytes, got ${entry.size}")
    if (entry.all { it == 0.toByte() }) return null
    return CommitmentEntryParts(point = entry.copyOfRange(0, commitmentPointBytes), tag = entry.copyOfRange(commitmentPointBytes, entry.size))
}

/**
 * The read record of an output: its commitment's first 16 bytes, then elements 1 to 5 of its ciphertext shortened, or
 * 82 zero bytes for an output with no ciphertext (null).
 */
fun readRecord(commitment: ByteArray, ciphertext: ByteArray?): ByteArray {
    if (commitment.size != outputCommitmentBytes) {
        throw RangeError("a shielded output's commitment is $outputCommitmentBytes bytes, got ${commitment.size}")
    }
    val record = ByteArray(readRecordBytes)
    commitment.copyInto(record, 0, 0, readRecordCommitmentBytes)
    if (ciphertext == null) return record
    if (ciphertext.size != outputCiphertextBytes) {
        throw RangeError("a shielded output's ciphertext is $outputCiphertextBytes bytes, got ${ciphertext.size}")
    }
    var at = readRecordCommitmentBytes
    for ((element, kept) in readRecordElements) {
        val from = commitmentPointBytes + element * ciphertextElementBytes
        ciphertext.copyInto(record, at, from, from + kept)
        at += kept
    }
    return record
}

/**
 * The commitment's 16 bytes and the shortened elements of a read record; no elements when they are 82 zero bytes.
 * Throws for a record of another length than 98 bytes.
 */
fun readRecordParts(record: ByteArray): ReadRecordParts {
    if (record.size != readRecordBytes) throw RangeError("a read record is $readRecordBytes bytes, got ${record.size}")
    val commitment = record.copyOfRange(0, readRecordCommitmentBytes)
    val elements = record.copyOfRange(readRecordCommitmentBytes, record.size)
    return ReadRecordParts(commitment = commitment, elements = if (elements.all { it == 0.toByte() }) null else elements)
}

/**
 * Elements 1 to 5 whole, 5 × 32 bytes little-endian, from a read record's shortened elements and the ciphertext's six
 * pads (6 × 32 bytes, pad i = `Poseidon(k, i)` little-endian). An element kept whole is copied; one kept to its low b
 * bytes is `pad + m` in the field, where `m = (low − pad) mod 2^(8b)`. Pads that are not the ciphertext's give other
 * elements, not an error. Throws for inputs of other lengths.
 */
fun rebuildElements(shortened: ByteArray, pads: ByteArray): ByteArray {
    if (shortened.size != readRecordElementBytes) throw RangeError("a read record's elements are $readRecordElementBytes bytes, got ${shortened.size}")
    if (pads.size != 6 * ciphertextElementBytes) throw RangeError("a ciphertext's pads are ${6 * ciphertextElementBytes} bytes, got ${pads.size}")
    val out = ByteArray(5 * ciphertextElementBytes)
    var at = 0
    for ((element, kept) in readRecordElements) {
        val low = shortened.copyOfRange(at, at + kept)
        at += kept
        val to = (element - 1) * ciphertextElementBytes
        if (kept == ciphertextElementBytes) {
            low.copyInto(out, to)
            continue
        }
        val pad = pads.copyOfRange(element * ciphertextElementBytes, (element + 1) * ciphertextElementBytes)
        // m = (low − pad) mod 2^(8 kept), byte by byte with a borrow.
        val message = ByteArray(ciphertextElementBytes)
        var borrow = 0
        for (i in 0 until kept) {
            val d = (low[i].toInt() and 0xff) - (pad[i].toInt() and 0xff) - borrow
            message[i] = ((d + 256) and 0xff).toByte()
            borrow = if (d < 0) 1 else 0
        }
        FieldElement.addModPrime(pad, message).copyInto(out, to)
    }
    return out
}

/** Arithmetic on 32-byte little-endian field elements of the BLS12-381 scalar field, as far as the record formats need. */
internal object FieldElement {
    /** (a + b) mod p, for a and b each below p (or b below 2^128): their sum is below 2p, so one subtraction at most. */
    fun addModPrime(a: ByteArray, b: ByteArray): ByteArray {
        val sum = ByteArray(33)
        var carry = 0
        for (i in 0 until 32) {
            val s = (a[i].toInt() and 0xff) + (b[i].toInt() and 0xff) + carry
            sum[i] = (s and 0xff).toByte()
            carry = s shr 8
        }
        sum[32] = carry.toByte()
        val prime = scalarFieldPrimeBytes + byteArrayOf(0)
        if (!less(sum, prime)) {
            var borrow = 0
            for (i in 0 until 33) {
                val d = (sum[i].toInt() and 0xff) - (prime[i].toInt() and 0xff) - borrow
                sum[i] = ((d + 256) and 0xff).toByte()
                borrow = if (d < 0) 1 else 0
            }
        }
        return sum.copyOfRange(0, 32)
    }

    /** Whether the little-endian number `a` is below `b`, both of one length. */
    fun less(a: ByteArray, b: ByteArray): Boolean {
        for (i in a.size - 1 downTo 0) {
            if (a[i] != b[i]) return (a[i].toInt() and 0xff) < (b[i].toInt() and 0xff)
        }
        return false
    }
}

// MARK: - The nullifier file and table

/** Bytes of a nullifier. */
const val nullifierBytes: Int = 32

/** Bytes of an entry of `file/nullifiers`: a nullifier's first 7. */
const val nullifierEntryBytes: Int = 7

/** Where a nullifier record's fields lie, as byte ranges of its 33 bytes. */
object NullifierRecordLayout {
    /** Bytes 7 to 31 of the nullifier: its first 7 are its entry of `file/nullifiers`. */
    val nullifier: IntRange = 0 until 25

    /** The height it was spent at, u32 little-endian. */
    val height: IntRange = 25 until 29

    /** The transaction's index in that block, u32 little-endian. */
    val transactionIndex: IntRange = 29 until 33

    const val bytes: Int = 33

    /** The bytes its cells hold under `ipir-sp-1`: 17 cells of 2 bytes, the 33 then a zero. */
    const val cellsBytes: Int = 34
}

/** Where a nullifier was spent, from its record. */
data class NullifierSpend(val height: UInt, val transactionIndex: UInt)

/** The record a wallet read at a position whose entry matched its nullifier: its 33 bytes, or the 34 of its cells. */
class NullifierRecordAt(val position: Long, val record: ByteArray) {
    override fun equals(other: Any?): Boolean = other is NullifierRecordAt && position == other.position && record.contentEquals(other.record)

    override fun hashCode(): Int = 31 * position.hashCode() + record.contentHashCode()

    override fun toString(): String = "NullifierRecordAt(position=$position, record=${Bytes.hex(record)})"
}

/** Where a coin was spent: the position of its nullifier's entry, and its record's height and transaction. */
data class NullifierSpendAt(val position: Long, val height: UInt, val transactionIndex: UInt)

private fun checkNullifier(nullifier: ByteArray) {
    if (nullifier.size != nullifierBytes) throw RangeError("a nullifier is $nullifierBytes bytes, got ${nullifier.size}")
}

/** The entry of `file/nullifiers` of a nullifier: its first 7 bytes, which a wallet compares with its coins'. */
fun nullifierEntry(nullifier: ByteArray): ByteArray {
    checkNullifier(nullifier)
    return nullifier.copyOfRange(0, nullifierEntryBytes)
}

/** The 33-byte record of a nullifier spent at `height`, in transaction `transactionIndex` of that block. */
fun nullifierRecord(nullifier: ByteArray, height: UInt, transactionIndex: UInt): ByteArray {
    checkNullifier(nullifier)
    return nullifier.copyOfRange(nullifierEntryBytes, nullifierBytes) + Bytes.littleEndian(height.toULong(), count = 4) +
        Bytes.littleEndian(transactionIndex.toULong(), count = 4)
}

/**
 * Where `nullifier` was spent, from `record` (its 33 bytes, or the 34 bytes its 17 cells decode to, whose last byte is
 * zero); null when the record's first 25 bytes are not bytes 7 to 31 of the nullifier. Throws for a record of another
 * length, or whose 34th byte is not zero.
 */
fun readNullifierRecord(record: ByteArray, nullifier: ByteArray): NullifierSpend? {
    checkNullifier(nullifier)
    val size = NullifierRecordLayout.bytes
    if (record.size != size && record.size != NullifierRecordLayout.cellsBytes) {
        throw RangeError("a nullifier record is $size bytes, or the ${NullifierRecordLayout.cellsBytes} of its cells, got ${record.size}")
    }
    if ((size until record.size).any { record[it] != 0.toByte() }) throw RangeError("the bytes of a nullifier record's last cell past its $size are zero")
    val kept = NullifierRecordLayout.nullifier
    if (!record.copyOfRange(kept.lowerBound, kept.upperBound).contentEquals(nullifier.copyOfRange(nullifierEntryBytes, nullifierBytes))) return null
    return NullifierSpend(
        height = Bytes.readLittleEndian(record, at = NullifierRecordLayout.height.lowerBound, count = 4).toUInt(),
        transactionIndex = Bytes.readLittleEndian(record, at = NullifierRecordLayout.transactionIndex.lowerBound, count = 4).toUInt(),
    )
}

/**
 * Every entry of a range of `file/nullifiers` equal to `nullifier`'s first 7 bytes: their positions, in order.
 * `entries` is the range's bytes, whole entries, its first being entry `first` of the file.
 */
fun nullifierMatches(entries: ByteArray, nullifier: ByteArray, first: Long = 0): List<Long> {
    checkNullifier(nullifier)
    checkCount(first, "an entry")
    if (entries.size % nullifierEntryBytes != 0) {
        throw RangeError("a range of file/nullifiers is whole entries of $nullifierEntryBytes bytes, got ${entries.size} bytes")
    }
    val matches = mutableListOf<Long>()
    var at = 0
    var i = first
    while (at < entries.size) {
        var equal = true
        var b = 0
        while (b < nullifierEntryBytes && equal) {
            equal = entries[at + b] == nullifier[b]
            b += 1
        }
        if (equal) matches.add(i)
        at += nullifierEntryBytes
        i += 1
    }
    return matches.toList()
}

/**
 * A coin settled from the records at every position its nullifier's 7 bytes matched: the one record whose 25 bytes
 * complete the nullifier gives where it was spent. null when none does: this read places no spend. Cells that are no
 * record (the 34th byte not zero) count as a record that does not complete the nullifier, and their position is given
 * to `unread`. A read in which nothing completes the nullifier and no position was given is clean; the wallet shows
 * the coin unspent only after two clean reads at different heights. Throws when two records complete the nullifier,
 * for a position given twice, and for a record of another length.
 */
fun settleNullifier(nullifier: ByteArray, records: List<NullifierRecordAt>, unread: ((Long) -> Unit)? = null): NullifierSpendAt? {
    checkNullifier(nullifier)
    val seen = HashSet<Long>()
    var spent: NullifierSpendAt? = null
    for (at in records) {
        checkCount(at.position, "a position")
        if (seen.contains(at.position)) throw RangeError("the record at position ${at.position} is given twice")
        seen.add(at.position)
        if (at.record.size == NullifierRecordLayout.cellsBytes && (NullifierRecordLayout.bytes until at.record.size).any { at.record[it] != 0.toByte() }) {
            unread?.invoke(at.position)
            continue
        }
        val spend = readNullifierRecord(at.record, nullifier = nullifier) ?: continue
        val already = spent
        if (already != null) {
            throw RangeError("the records at positions ${already.position} and ${at.position} both complete the nullifier, which is spent once")
        }
        spent = NullifierSpendAt(position = at.position, height = spend.height, transactionIndex = spend.transactionIndex)
    }
    return spent
}
