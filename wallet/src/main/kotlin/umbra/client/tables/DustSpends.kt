// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The Dust spend file's format, as a wallet reads it: pure functions of bytes. Ported from UmbraDB's
// `src/private-sync/tables/dust-spends.ts`, the reader (the encoder is the server's).
//
// An entry is one Dust spend of the ledger era, in chain order: the first 4 bytes of the spent coin's nullifier (its
// 32-byte little-endian encoding), the time the spend declared (seconds since 1970-01-01), the fee it paid (specks,
// below 2^128) and the position of the new coin's commitment in the Dust commitment tree. Positions rise.
//
// A chunk holds up to 4,096 entries. Integers are unsigned LEB128 in their shortest form unless said otherwise:
//
// | Part | Holds |
// |---|---|
// | Magic | `PSSDUST1`, 8 bytes |
// | Header | the first entry's number in the file, the entry count, the prefix width (one byte, 4), the first entry's block height, declared time and position |
// | Prefixes | count × 4 bytes |
// | Fee list | its length, then the fees that occur more than once in the chunk, most frequent first, ties by the smaller fee |
// | Times | its byte length, then per entry the difference from the entry before, zigzag (0 for the first) |
// | Fees | its byte length, then per entry its place in the fee list plus one, or 0 followed by the fee in full |
// | Positions | its byte length, then per entry the difference from the entry before minus one (0 for the first) |
//
// A prefix match is a candidate: a wallet collects every entry that matches its coin's prefix, derives the next coin
// from each, and keeps the one whose chain the Dust commitment check confirms. The index `file/spends-chunks` is 8 bytes
// a chunk, the byte where it starts in `file/spends`, little-endian.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/DustSpends.swift`.

package umbra.client

/** The first 8 bytes of every chunk. */
const val spendMagic: String = "PSSDUST1"

/** Bytes of a nullifier an entry keeps: its first 4, little-endian. */
const val spendPrefixBytes: Int = 4

/** Bytes of a Dust nullifier: the field element, little-endian. */
const val dustNullifierBytes: Int = 32

/** The largest fee an entry holds: 2^128 − 1 specks. */
val spendMaxFee: Unsigned128 = Unsigned128.max

private val magicBytes: ByteArray = spendMagic.toByteArray(Charsets.UTF_8)

/** One entry of the spend file. Equal by value, its bytes compared. */
data class SpendFileEntry(
    /** The first 4 bytes of the spent coin's nullifier. */
    val prefix: ByteArray,
    /** The time the spend declared, whole seconds since 1970-01-01T00:00:00Z. */
    val declaredTime: Long,
    /** The fee it paid, in specks. */
    val fee: Unsigned128,
    /** The new coin's position in the Dust commitment tree. */
    val position: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is SpendFileEntry && prefix.contentEquals(other.prefix) && declaredTime == other.declaredTime && fee == other.fee &&
            position == other.position

    override fun hashCode(): Int = listOf(prefix.contentHashCode(), declaredTime.hashCode(), fee.hashCode(), position.hashCode()).hashCode()

    override fun toString(): String = "SpendFileEntry(prefix=${Bytes.hex(prefix)}, declaredTime=$declaredTime, fee=$fee, position=$position)"
}

/** A decoded chunk, one column per value. Equal by value, its bytes compared. */
data class SpendChunk(
    /** The number of its first entry in the file (0 for the file's first). */
    val first: Long,
    val count: Long,
    /** The block height of its first entry. */
    val firstHeight: Long,
    /** `count` × 4 bytes. */
    val prefixes: ByteArray,
    val declaredTimes: List<Long>,
    val fees: List<Unsigned128>,
    val positions: List<Long>,
) {
    override fun equals(other: Any?): Boolean =
        other is SpendChunk && first == other.first && count == other.count && firstHeight == other.firstHeight &&
            prefixes.contentEquals(other.prefixes) && declaredTimes == other.declaredTimes && fees == other.fees && positions == other.positions

    override fun hashCode(): Int =
        listOf(first.hashCode(), count.hashCode(), firstHeight.hashCode(), prefixes.contentHashCode(), declaredTimes.hashCode(), fees.hashCode(), positions.hashCode())
            .hashCode()

    override fun toString(): String = "SpendChunk(first=$first, count=$count, firstHeight=$firstHeight, …)"
}

/** How many bytes each part of an encoded chunk takes. */
data class SpendChunkLayout(
    val magicAndHeader: Long,
    val prefixes: Long,
    val feeList: Long,
    val times: Long,
    val fees: Long,
    val positions: Long,
    val total: Long,
    /** Fees the fee list holds. */
    val listedFees: Long,
    /** Entries whose fee is given by its place in the list. */
    val feesByPlace: Long,
)

/** Where a chunk ends, with its header (Swift's `(first:count:firstHeight:end:)`). */
data class SpendChunkEnd(val first: Long, val count: Long, val firstHeight: Long, val end: Long)

/** The first 4 bytes of a Dust nullifier given as its 32-byte little-endian encoding. */
fun spendPrefixOf(nullifier: ByteArray): ByteArray {
    if (nullifier.size != dustNullifierBytes) throw RangeError("a Dust nullifier is $dustNullifierBytes bytes, got ${nullifier.size} bytes")
    return nullifier.copyOfRange(0, spendPrefixBytes)
}

/** Decodes one chunk. Throws for bytes that are not exactly one chunk. */
fun decodeSpendChunk(bytes: ByteArray): SpendChunk = parseSpendChunk(bytes).chunk

/** The bytes each part of an encoded chunk takes. */
fun spendChunkLayout(bytes: ByteArray): SpendChunkLayout = parseSpendChunk(bytes).layout

/** Where the chunk that starts at byte `at` of `bytes` ends, with its header, without decoding its columns. */
fun spendChunkEnd(bytes: ByteArray, at: Long): SpendChunkEnd {
    if (at < 0 || at > bytes.size) throw RangeError("a spend chunk ends before its last part")
    val r = SpendReader(bytes = bytes, at = at.toInt())
    val header = r.header()
    r.take(header.count * spendPrefixBytes)
    val listed = r.uint()
    for (i in 0 until listed) r.big()
    for (i in 0 until 3) r.take(r.uint())
    return SpendChunkEnd(first = header.first, count = header.count, firstHeight = header.firstHeight, end = r.at.toLong())
}

/**
 * Decodes chunks written one after another: each chunk's first entry follows the one before it, every chunk but the
 * last holds 4,096 entries, and the positions keep rising. With `chunk` k the bytes are a range of `file/spends` read
 * from chunk k's start, and the first chunk must begin at entry 4,096 k. Throws for bytes that are not whole chunks.
 */
fun decodeSpendChunks(bytes: ByteArray, chunk: Long? = null): List<SpendChunk> {
    if (chunk != null) whole(chunk, "the chunk a range begins at")
    val chunks = mutableListOf<SpendChunk>()
    var at = 0
    while (at < bytes.size) {
        val end = spendChunkEnd(bytes, at = at.toLong()).end.toInt()
        val decoded = decodeSpendChunk(bytes.copyOfRange(at, end))
        val before = chunks.lastOrNull()
        if (before != null) {
            if (before.count != spendChunkEntries) {
                throw RangeError("the spend chunk at entry ${before.first} holds ${before.count} entries, not $spendChunkEntries, and another follows it")
            }
            if (decoded.first != before.first + before.count) {
                throw RangeError("a spend chunk begins at entry ${decoded.first}, after a chunk that ends at ${before.first + before.count}")
            }
            if (decoded.positions[0] <= before.positions[(before.count - 1).toInt()]) {
                throw RangeError("the spend chunk at entry ${decoded.first} does not continue the positions")
            }
        } else if (chunk != null && decoded.first != Math.multiplyExact(chunk, spendChunkEntries)) {
            throw RangeError("the range read from chunk $chunk begins at entry ${decoded.first}, not ${Math.multiplyExact(chunk, spendChunkEntries)}")
        }
        chunks.add(decoded)
        at = end
    }
    return chunks.toList()
}

/** Entry `i` of a chunk (0 is its first). */
fun spendChunkEntry(chunk: SpendChunk, i: Long): SpendFileEntry {
    if (i < 0 || i >= chunk.count) throw RangeError("a spend chunk of ${chunk.count} entries has no entry $i")
    val n = i.toInt()
    return SpendFileEntry(
        prefix = chunk.prefixes.copyOfRange(n * spendPrefixBytes, (n + 1) * spendPrefixBytes), declaredTime = chunk.declaredTimes[n],
        fee = chunk.fees[n], position = chunk.positions[n],
    )
}

/**
 * Every entry of `chunk` at or after its entry `from` whose prefix is `prefix`, as indexes in the chunk (add
 * `chunk.first` for the entry's number in the file). Each is a candidate.
 */
fun findSpendPrefix(chunk: SpendChunk, prefix: ByteArray, from: Long = 0): List<Long> {
    if (prefix.size != spendPrefixBytes) throw RangeError("a searched prefix is $spendPrefixBytes bytes, got ${prefix.size} bytes")
    val found = mutableListOf<Long>()
    val all = chunk.prefixes
    var i = maxOf(0L, from)
    while (i < chunk.count) {
        val at = (i * spendPrefixBytes).toInt()
        if (all[at] == prefix[0] && all[at + 1] == prefix[1] && all[at + 2] == prefix[2] && all[at + 3] == prefix[3]) found.add(i)
        i += 1
    }
    return found.toList()
}

/** An entry of `file/spends-chunks`: where a chunk starts in `file/spends`, a little-endian u64. */
fun spendIndexEntry(start: Long): ByteArray {
    whole(start, "a chunk's start")
    return Bytes.littleEndian(start.toULong(), count = spendIndexEntryBytes)
}

/**
 * The chunk starts `file/spends-chunks` holds, from its entry `firstChunk`: the whole index with 0, or the part a
 * returning wallet reads from entry k (bytes 8 k on) with k. Chunk 0 starts at 0 and every other chunk after the one
 * before it, so a part from k > 0 begins above 0. Throws for bytes that are not whole entries, or starts that do not
 * rise.
 */
fun spendIndexStarts(bytes: ByteArray, firstChunk: Long = 0): List<Long> {
    whole(firstChunk, "the chunk the index's bytes begin at")
    if (bytes.size % spendIndexEntryBytes != 0) {
        throw RangeError("file/spends-chunks holds whole entries of $spendIndexEntryBytes bytes, got ${bytes.size}")
    }
    val starts = mutableListOf<Long>()
    var at = 0
    while (at < bytes.size) {
        val start = Bytes.readLittleEndian(bytes, at = at, count = 8)
        if (start > maxSafeInteger.toULong()) throw RangeError("file/spends-chunks gives a start beyond 2^53: $start")
        val value = start.toLong()
        val chunk = firstChunk + starts.size
        val follows = if (starts.isNotEmpty()) value > starts.last() else if (chunk == 0L) value == 0L else value > 0
        if (!follows) {
            val before = if (starts.isNotEmpty()) starts.last().toString() else if (chunk == 0L) "the file's start" else "chunk ${chunk - 1}'s start"
            throw RangeError("file/spends-chunks gives chunk $chunk the start $value, which does not follow $before")
        }
        starts.add(value)
        at += spendIndexEntryBytes
    }
    return starts.toList()
}

// MARK: - The bytes

/** A whole number from 0 to 2^53 − 1. */
private fun whole(value: Long, what: String): Long {
    if (value < 0 || value > maxSafeInteger) throw RangeError("$what is a whole number from 0 to 2^53 − 1, got $value")
    return value
}

private class SpendHeader(val first: Long, val count: Long, val firstHeight: Long, val declaredTime: Long, val position: Long)

/** A reader of a chunk's bytes from `at` to `end`; each reader is its own (Swift's `struct` with mutating reads). */
private class SpendReader(val bytes: ByteArray, var at: Int, end: Int? = null) {
    val end: Int = end ?: bytes.size

    fun take(length: Long): IntRange {
        if (length < 0 || at.toLong() + length > end) throw RangeError("a spend chunk ends before its last part")
        val range = at until (at + length.toInt())
        at += length.toInt()
        return range
    }

    fun byte(): Int = bytes[take(1).first].toInt() and 0xff

    /** An unsigned LEB128 integer of at most 128 bits, in its shortest form. */
    fun big(): Unsigned128 {
        var value = Unsigned128.zero
        var shift = 0
        while (true) {
            if (shift > 126) throw RangeError("a spend chunk holds an integer wider than 128 bits")
            val byte = byte()
            val part = Unsigned128((byte and 0x7f).toULong())
            if (shift > 0 && part != Unsigned128.zero && part.shiftedLeft(by = shift).shiftedRight(by = shift) != part) {
                throw RangeError("a spend chunk holds an integer wider than 128 bits")
            }
            val shifted = part.shiftedLeft(by = shift)
            value = Unsigned128(high = value.high or shifted.high, low = value.low or shifted.low)
            if (byte and 0x80 == 0) {
                if (byte == 0 && shift > 0) throw RangeError("a spend chunk holds an integer with a padding byte")
                return value
            }
            shift += 7
        }
    }

    fun uint(): Long {
        val value = big()
        val small = value.uint64
        if (small == null || small > maxSafeInteger.toULong()) throw RangeError("a spend chunk holds a number beyond 2^53")
        return small.toLong()
    }

    /** Zigzag: 0, 1, 2, 3, 4 become 0, −1, 1, −2, 2. */
    fun signed(): Long {
        val value = big()
        val small = value.uint64 ?: throw RangeError("a spend chunk holds a difference beyond 2^53")
        val magnitude = if (small and 1uL == 0uL) small / 2uL else (small / 2uL) + 1uL
        if (magnitude > maxSafeInteger.toULong()) throw RangeError("a spend chunk holds a difference beyond 2^53")
        return if (small and 1uL == 0uL) magnitude.toLong() else -magnitude.toLong()
    }

    fun header(): SpendHeader {
        val magic = take(magicBytes.size.toLong())
        if (!bytes.copyOfRange(magic.first, magic.last + 1).contentEquals(magicBytes)) {
            throw RangeError("not a spend chunk: its first bytes are not $spendMagic")
        }
        val first = uint()
        val count = uint()
        val width = byte()
        if (width != spendPrefixBytes) throw RangeError("a spend chunk's prefixes are $spendPrefixBytes bytes, not $width")
        val firstHeight = uint()
        val declaredTime = uint()
        val position = uint()
        if (count < 1) throw RangeError("a spend chunk holds at least one entry")
        if (count > spendChunkEntries) throw RangeError("a spend chunk holds at most $spendChunkEntries entries, not $count")
        return SpendHeader(first = first, count = count, firstHeight = firstHeight, declaredTime = declaredTime, position = position)
    }
}

private class ParsedSpendChunk(val chunk: SpendChunk, val layout: SpendChunkLayout)

private class Column(val reader: SpendReader, val bytes: Long)

/** Decodes exactly one chunk: its magic, header, prefixes, fee list and three columns, nothing after them. */
private fun parseSpendChunk(bytes: ByteArray): ParsedSpendChunk {
    val r = SpendReader(bytes = bytes, at = 0)
    val h = r.header()
    val header = r.at
    val prefixRange = r.take(h.count * spendPrefixBytes)
    val prefixes = bytes.copyOfRange(prefixRange.first, prefixRange.last + 1)
    val afterPrefixes = r.at
    val listed = r.uint()
    if (listed.toDouble() > h.count.toDouble() / 2) throw RangeError("a spend chunk of ${h.count} entries lists $listed repeated fees")
    val list = mutableListOf<Unsigned128>()
    for (i in 0 until listed) list.add(r.big())
    val afterList = r.at
    fun column(): Column {
        val start = r.at
        val length = r.uint()
        val span = r.take(length)
        return Column(SpendReader(bytes = bytes, at = span.first, end = span.first + length.toInt()), (r.at - start).toLong())
    }
    val times = column()
    val fees = column()
    val positions = column()
    if (r.at != bytes.size) throw RangeError("a spend chunk has ${bytes.size - r.at} bytes after its last column")
    val declaredTimes = mutableListOf<Long>()
    val positionValues = mutableListOf<Long>()
    val feeValues = mutableListOf<Unsigned128>()
    var feesByPlace = 0L
    for (i in 0 until h.count.toInt()) {
        val step = times.reader.signed()
        val gap = positions.reader.uint()
        if (i == 0) {
            if (step != 0L || gap != 0L) throw RangeError("a spend chunk's first entry carries a difference")
            declaredTimes.add(h.declaredTime)
            positionValues.add(h.position)
        } else {
            declaredTimes.add(whole(declaredTimes[i - 1] + step, "a declared time"))
            positionValues.add(whole(positionValues[i - 1] + gap + 1, "a position"))
        }
        val code = fees.reader.uint()
        if (code == 0L) {
            feeValues.add(fees.reader.big())
        } else {
            if (code - 1 >= list.size) throw RangeError("a spend chunk names fee $code of a list of ${list.size}")
            feeValues.add(list[(code - 1).toInt()])
            feesByPlace += 1
        }
    }
    for ((name, c) in listOf("time" to times.reader, "fee" to fees.reader, "position" to positions.reader)) {
        if (c.at != c.end) throw RangeError("a spend chunk's $name column has bytes after its last entry")
    }
    val chunk = SpendChunk(
        first = h.first, count = h.count, firstHeight = h.firstHeight, prefixes = prefixes, declaredTimes = declaredTimes.toList(),
        fees = feeValues.toList(), positions = positionValues.toList(),
    )
    val layout = SpendChunkLayout(
        magicAndHeader = header.toLong(), prefixes = (afterPrefixes - header).toLong(), feeList = (afterList - afterPrefixes).toLong(),
        times = times.bytes, fees = fees.bytes, positions = positions.bytes, total = bytes.size.toLong(), listedFees = list.size.toLong(),
        feesByPlace = feesByPlace,
    )
    return ParsedSpendChunk(chunk, layout)
}
