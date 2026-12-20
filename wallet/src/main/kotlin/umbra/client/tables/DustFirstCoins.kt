// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The formats of `mod-dust`'s first coins that a wallet and the server both read: pure functions of bytes. Ported from
// UmbraDB's `src/private-sync/tables/dust-first-coins.ts`.
//
// First coins. Each Night output registered for Dust gives one first coin and one generation record. Index i is the
// i-th first coin of the ledger era, which is also generation index i.
//
// An entry of `file/first-coins`, the map: 4 bytes per first coin, bytes 0 to 3 of its owner's Dust public key as 32
// bytes little-endian. A wallet compares each entry with each of its keys and collects every match: a match is a
// candidate, settled by the record's commitment, which the wallet computes with its own key.
//
// A first-coin record, 64 bytes, read by PIR from the table `first-coins`:
//
// | Bytes | Field |
// |---|---|
// | 0 to 31 | The Night output's initial nonce |
// | 32 to 43 | The coin's initial value, u96 specks |
// | 44 to 47 | The coin's creation time, u32 seconds since 2000-01-01 |
// | 48 to 51 | The coin's position in the Dust commitment tree, u32 |
// | 52 to 59 | The Night's value, u64 stars |
// | 60 to 63 | The time the Night was spent, u32 seconds since 2000-01-01; all ones while unspent |
//
// An entry of `file/first-coins-changes`, the change log: 8 bytes per record changed in place, in chain order: the
// record's index (u32) and its new spent time (u32 seconds since 2000-01-01), little-endian.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/DustFirstCoins.swift`.

package umbra.client

/** Bytes of a Dust public key: a field element, little-endian. */
const val dustKeyBytes: Int = 32

/** Bytes of an entry of `file/first-coins`: the low 4 bytes of the owner's key. */
const val firstCoinMapEntryBytes: Int = 4

/** Bytes of a first-coin record. */
const val firstCoinRecordBytes: Int = 64

/** Where a record's spent time lies: bytes 60 to 63, rewritten in place when the Night is spent. */
const val firstCoinSpentOffset: Int = 60

/** Bytes of an entry of `file/first-coins-changes`. */
const val firstCoinChangeBytes: Int = 8

/** 2000-01-01T00:00:00Z in seconds since 1970-01-01: the epoch of the record's and the change log's times. */
const val dustEpochUnixSeconds: ULong = 946_684_800uL

/** A record's spent time while its Night is unspent: all ones. */
const val unspentTime: UInt = 0xffff_ffffu

/** The largest time the record holds, in seconds since 2000-01-01. */
const val maxDustTime: UInt = 0xffff_fffeu

/** A first coin's values, as the stored rows hold them (times in seconds since 1970). Equal by value, its bytes compared. */
data class FirstCoinValues(
    /** The Night output's initial nonce, 32 bytes. */
    val initialNonce: ByteArray,
    /** The coin's initial value, in specks: below 2^96. */
    val initialValue: Unsigned128,
    /** The coin's creation time, seconds since 1970. */
    val creationTime: ULong,
    /** The coin's position in the Dust commitment tree: below 2^32. */
    val position: ULong,
    /** The Night's value, in stars. */
    val nightValue: ULong,
    /** The time the Night was spent, seconds since 1970; null while unspent. */
    val spentTime: ULong?,
) {
    override fun equals(other: Any?): Boolean =
        other is FirstCoinValues && initialNonce.contentEquals(other.initialNonce) && initialValue == other.initialValue &&
            creationTime == other.creationTime && position == other.position && nightValue == other.nightValue && spentTime == other.spentTime

    override fun hashCode(): Int =
        listOf(initialNonce.contentHashCode(), initialValue.hashCode(), creationTime.hashCode(), position.hashCode(), nightValue.hashCode(), spentTime.hashCode())
            .hashCode()

    override fun toString(): String =
        "FirstCoinValues(initialNonce=${Bytes.hex(initialNonce)}, initialValue=$initialValue, creationTime=$creationTime, position=$position, " +
            "nightValue=$nightValue, spentTime=$spentTime)"
}

/** A record's fields, read back: the same values, the times in seconds since 1970. */
typealias FirstCoinRecordParts = FirstCoinValues

/** One entry of the change log. */
data class FirstCoinChange(
    /** The record's index. */
    val index: Long,
    /** Its new spent time, seconds since 1970. */
    val spentTime: ULong,
)

/** One entry of the map that matches a key. */
data class FirstCoinMatch(
    /** The entry's index: the first coin's and its record's. */
    val index: Long,
    /** Which of the keys it matches (its position in the list given). */
    val key: Int,
)

/** A value the record or a file entry cannot hold. */
class FirstCoinRangeError(override val message: String) : Exception(message) {
    val description: String get() = message

    override fun toString(): String = description

    override fun equals(other: Any?): Boolean = other is FirstCoinRangeError && message == other.message

    override fun hashCode(): Int = message.hashCode()
}

/**
 * A time in seconds since 1970 as the record's u32 since 2000-01-01. Throws for a time before 2000-01-01 or past
 * `maxDustTime` seconds after it.
 */
fun dustTime(unixSeconds: ULong, what: String = "a time"): UInt {
    if (unixSeconds < dustEpochUnixSeconds || unixSeconds - dustEpochUnixSeconds > maxDustTime.toULong()) {
        throw FirstCoinRangeError(message = "$what, $unixSeconds seconds since 1970, is outside 2000-01-01 to $maxDustTime seconds after it")
    }
    return (unixSeconds - dustEpochUnixSeconds).toUInt()
}

/** A record's u32 time since 2000-01-01 as seconds since 1970; null for `unspentTime`. */
fun unixTime(dust: UInt): ULong? = if (dust == unspentTime) null else dust.toULong() + dustEpochUnixSeconds

/** The 4 bytes a record's spent time takes: all ones for null (unspent). */
fun spentTimeBytes(spentTime: ULong?): ByteArray {
    val value = spentTime?.let { dustTime(unixSeconds = it, what = "the Night's spent time") } ?: unspentTime
    return Bytes.littleEndian(value.toULong(), count = 4)
}

/** A first coin's 64-byte record. Throws for a value the record cannot hold. */
fun firstCoinRecord(values: FirstCoinValues): ByteArray {
    if (values.initialNonce.size != 32) throw RangeError("the initial nonce is 32 bytes, got ${values.initialNonce.size}")
    val value = values.initialValue.littleEndianBytes(count = 12)
        ?: throw FirstCoinRangeError(message = "the initial value, ${values.initialValue}, is outside 0 to 79228162514264337593543950335")
    if (values.position >= (1uL shl 32)) throw FirstCoinRangeError(message = "the commitment position, ${values.position}, is outside 0 to 4294967295")
    return Bytes.concat(
        listOf(
            values.initialNonce, value,
            Bytes.littleEndian(dustTime(unixSeconds = values.creationTime, what = "the creation time").toULong(), count = 4),
            Bytes.littleEndian(values.position, count = 4), Bytes.littleEndian(values.nightValue, count = 8), spentTimeBytes(values.spentTime),
        ),
    )
}

/** A record's fields. Throws for a record of another length than 64 bytes. */
fun firstCoinRecordParts(record: ByteArray): FirstCoinRecordParts {
    if (record.size != firstCoinRecordBytes) throw RangeError("a first-coin record is $firstCoinRecordBytes bytes, got ${record.size}")
    return FirstCoinValues(
        initialNonce = record.copyOfRange(0, 32), initialValue = Unsigned128(littleEndian = record, at = 32, count = 12),
        creationTime = Bytes.readLittleEndian(record, at = 44, count = 4) + dustEpochUnixSeconds,
        position = Bytes.readLittleEndian(record, at = 48, count = 4), nightValue = Bytes.readLittleEndian(record, at = 52, count = 8),
        spentTime = unixTime(dust = Bytes.readLittleEndian(record, at = firstCoinSpentOffset, count = 4).toUInt()),
    )
}

/** The map's entry of a first coin: bytes 0 to 3 of its owner's key, 32 bytes little-endian. */
fun firstCoinMapEntry(owner: ByteArray): ByteArray {
    if (owner.size != dustKeyBytes) throw RangeError("a Dust public key is 32 bytes, got ${owner.size}")
    return owner.copyOfRange(0, firstCoinMapEntryBytes)
}

/**
 * Every entry of `map` (a range of `file/first-coins` whose first entry is index `first`) equal to a key's entry, in
 * index order: never only the first. Each is a candidate the record settles.
 */
fun firstCoinMatches(map: ByteArray, keys: List<ByteArray>, first: Long = 0): List<FirstCoinMatch> {
    if (map.size % firstCoinMapEntryBytes != 0) {
        throw RangeError("a range of file/first-coins is whole entries of $firstCoinMapEntryBytes bytes, got ${map.size}")
    }
    val wanted = HashMap<Int, MutableList<Int>>()
    for ((k, key) in keys.withIndex()) {
        val entry = firstCoinMapEntry(owner = key)
        wanted.getOrPut(Bytes.readLittleEndian(entry, at = 0, count = 4).toInt()) { mutableListOf() }.add(k)
    }
    val matches = mutableListOf<FirstCoinMatch>()
    var at = 0
    while (at < map.size) {
        val word = (map[at].toInt() and 0xff) or ((map[at + 1].toInt() and 0xff) shl 8) or ((map[at + 2].toInt() and 0xff) shl 16) or
            ((map[at + 3].toInt() and 0xff) shl 24)
        val found = wanted[word]
        if (found != null) {
            for (key in found) matches.add(FirstCoinMatch(index = first + at / firstCoinMapEntryBytes, key = key))
        }
        at += firstCoinMapEntryBytes
    }
    return matches.toList()
}

/** The change log's entry of record `index` spent at `spentTime` (seconds since 1970). */
fun firstCoinChange(index: Long, spentTime: ULong): ByteArray {
    if (index < 0 || index >= (1L shl 32)) throw FirstCoinRangeError(message = "a record's index is a u32, got $index")
    return Bytes.littleEndian(index.toULong(), count = 4) +
        Bytes.littleEndian(dustTime(unixSeconds = spentTime, what = "the Night's spent time").toULong(), count = 4)
}

/** The entries of a range of the change log, in chain order. Throws for a range that is not whole entries. */
fun firstCoinChanges(range: ByteArray): List<FirstCoinChange> {
    if (range.size % firstCoinChangeBytes != 0) {
        throw RangeError("a range of file/first-coins-changes is whole entries of $firstCoinChangeBytes bytes, got ${range.size}")
    }
    val changes = mutableListOf<FirstCoinChange>()
    var at = 0
    while (at < range.size) {
        val time = unixTime(dust = Bytes.readLittleEndian(range, at = at + 4, count = 4).toUInt())
            ?: throw RangeError("the change log's entry ${at / firstCoinChangeBytes} of the range holds the unspent mark")
        changes.add(FirstCoinChange(index = Bytes.readLittleEndian(range, at = at, count = 4).toLong(), spentTime = time))
        at += firstCoinChangeBytes
    }
    return changes.toList()
}

/**
 * A wallet's reading of a range of the change log: the entries of its own `indexes`, in chain order. The last one of
 * an index is its current spent time.
 */
fun firstCoinChangesOf(range: ByteArray, indexes: Set<Long>): List<FirstCoinChange> = firstCoinChanges(range).filter { indexes.contains(it.index) }

/** `record` with its spent time set to `spentTime` (seconds since 1970; null for unspent): a copy. */
fun withSpentTime(record: ByteArray, spentTime: ULong?): ByteArray {
    firstCoinRecordParts(record)
    val out = record.copyOf()
    spentTimeBytes(spentTime).copyInto(out, destinationOffset = firstCoinSpentOffset)
    return out
}
