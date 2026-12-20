// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The date map: `file/date-map` of a sync module, so a wallet that knows its date downloads each file from that date on
// instead of from the start. Ported from UmbraDB's `src/private-sync/tables/files/date-map.ts` (the reader, and the
// writer the server runs, which the vectors are written with).
//
// | Bytes | Hold |
// |---|---|
// | 0 to 7 | T0, u64 little-endian, seconds since 1970-01-01 UTC, rounded down: the time of the block holding the files' first entry |
// | Then, per day j = 0, 1, … | A pair of unsigned LEB128 integers, one per counter of the module: for day 0 the counters themselves, for each later day their growth since the day before |
//
// - Pointer j is the counters before the first block whose time is on or after T0 + 86,400 j: the sum of pairs 0 to j.
// - The counters are the module's two files: `mod-shielded` the commitments and the nullifiers, `mod-dust` the spends
//   and the first coins.
// - A wallet with date D reads the whole file and takes pointer j = ⌊(D − T0) / 86,400⌋, kept within 0 and the days − 1,
//   stepped back by a number of days it draws afresh at each first sync.
// Ported from the iOS wallet's `Sources/UmbraClient/Files/DateMap.swift`.

package umbra.client

/** The bytes of T0, at the start of the file. */
const val dateMapT0Bytes: Int = 8

/** A pointer, or a block's counters: one count per file of the module. */
data class DateMapCounters(val first: Long, val second: Long) {
    val pair: List<Long> get() = listOf(first, second)
}

/** A date map, decoded. */
data class DateMap(
    /** Seconds since 1970-01-01 UTC. */
    val t0: Long,
    /** Pointer j of each day j: the counters before the first block of the day. */
    val pointers: List<DateMapCounters>,
)

/** The date map `bytes`, decoded. Refuses a file shorter than T0 and one pair, a pair cut short, and a sum past 2^53. */
fun decodeDateMap(bytes: ByteArray): DateMap {
    if (bytes.size <= dateMapT0Bytes) throw RangeError("a date map holds T0 and at least one day, not ${bytes.size} bytes")
    val t0 = Bytes.readLittleEndian(bytes, at = 0, count = 8)
    if (t0 > maxSafeInteger.toULong()) throw RangeError("a date map's T0 is past 2^53 seconds")
    val pointers = mutableListOf<DateMapCounters>()
    var sums: Pair<ULong, ULong> = 0uL to 0uL
    var at = dateMapT0Bytes
    while (at < bytes.size) {
        val first = decodeLEB128(bytes, at = at)
        val second = decodeLEB128(bytes, at = first.next)
        val a = sums.first + first.value
        val b = sums.second + second.value
        val overA = a < sums.first
        val overB = b < sums.second
        if (overA || overB || a > maxSafeInteger.toULong() || b > maxSafeInteger.toULong()) {
            throw RangeError("a date map's pointer ${pointers.size} is past 2^53")
        }
        sums = a to b
        pointers.add(DateMapCounters(a.toLong(), b.toLong()))
        at = second.next
    }
    return DateMap(t0 = t0.toLong(), pointers = pointers.toList())
}

/** The day of `date` (seconds since 1970-01-01 UTC) in `map`: ⌊(date − T0) / 86,400⌋, kept within 0 and the last day. */
fun dateMapDay(map: DateMap, date: Long): Long {
    if (date < -maxSafeInteger || date > maxSafeInteger) throw RangeError("a date is whole seconds, not $date")
    return minOf(maxOf(floorDivide(date - map.t0, daySeconds), 0L), map.pointers.size.toLong() - 1)
}

/**
 * The pointer for `date`, stepped back `stepBackDays` days: where a wallet of that date starts each file. The day is
 * `dateMapDay`'s, less the step back, never below 0. The step back is a whole number from 0 (none by default), which a
 * wallet draws afresh at each first sync; this function draws nothing.
 */
fun dateMapPointer(map: DateMap, date: Long, stepBackDays: Long = 0): DateMapCounters {
    if (stepBackDays < 0 || stepBackDays > maxSafeInteger) throw RangeError("a step back in days is a whole number from 0, not $stepBackDays")
    return map.pointers[maxOf(0L, dateMapDay(map, date = date) - stepBackDays).toInt()]
}

/** A block's bytes for the date map, and the state that moves the writer past the block once committed. */
class DateMapStep internal constructor(
    /** The bytes to append for the block: none for most blocks. */
    val bytes: ByteArray,
    internal val next: DateMapWriter.State,
    internal val moves: Long,
)

/**
 * Writes a date map block by block: each block gives the bytes to append to the file, and moves the writer on only
 * when its step is committed, after the append. The server's; the client library has it to check the vectors' bytes.
 *
 * A value, as the Swift struct is: `commit` returns the writer moved past the block and leaves this one as it was
 * (Swift's `try writer.commit(step)` is `writer = writer.commit(step)`).
 */
class DateMapWriter private constructor(private val state: State?, private val moves: Long) {
    internal class State(val t0: Long, val days: Long, val pointer: DateMapCounters, val seen: DateMapCounters)

    constructor() : this(null, 0)

    /** T0; null before the first block. */
    val t0: Long? get() = state?.t0

    /** The days written: the manifest's `entries`. */
    val days: Long get() = state?.days ?: 0

    /**
     * The step of the next block in chain order: its time (whole seconds since 1970-01-01 UTC, rounded down) and the
     * counters before it.
     */
    fun block(time: Long, before: DateMapCounters): DateMapStep {
        if (time < 0 || time > maxSafeInteger) throw RangeError("a block's time is whole seconds since 1970-01-01 UTC, rounded down, not $time")
        for (counter in listOf(before.first, before.second)) {
            if (counter < 0 || counter > maxSafeInteger) throw RangeError("a counter is a whole number from 0, not $counter")
        }
        val seen = state?.seen ?: DateMapCounters(0, 0)
        if (before.first < seen.first || before.second < seen.second) {
            throw RangeError("a block's counters (${before.first}, ${before.second}) are below the last block's (${seen.first}, ${seen.second})")
        }
        var bytes = ByteArray(0)
        val next: State
        val state = this.state
        if (state != null) {
            var days = state.days
            var pointer = state.pointer
            while (time >= state.t0 + daySeconds * days) {
                bytes = Bytes.concat(
                    listOf(
                        bytes,
                        encodeLEB128((before.first - pointer.first).toULong()),
                        encodeLEB128((before.second - pointer.second).toULong()),
                    ),
                )
                pointer = before
                days += 1
            }
            next = State(t0 = state.t0, days = days, pointer = pointer, seen = before)
        } else {
            bytes = Bytes.concat(
                listOf(Bytes.littleEndian(time.toULong(), count = dateMapT0Bytes), encodeLEB128(before.first.toULong()), encodeLEB128(before.second.toULong())),
            )
            next = State(t0 = time, days = 1, pointer = before, seen = before)
        }
        return DateMapStep(bytes = bytes, next = next, moves = moves)
    }

    /**
     * The writer moved past the block of `step`, once its bytes are appended; this writer is left as it was. Refused for
     * a step made before the writer last moved.
     */
    fun commit(step: DateMapStep): DateMapWriter {
        if (step.moves != moves) throw Failure("this block's step was made before the writer moved: give the block again")
        return DateMapWriter(step.next, moves + 1)
    }

    companion object {
        /** A writer that continues the date map `bytes` (none for a new one). */
        fun resume(bytes: ByteArray): DateMapWriter {
            if (bytes.isEmpty()) return DateMapWriter()
            val map = decodeDateMap(bytes)
            val last = map.pointers[map.pointers.size - 1]
            return DateMapWriter(State(t0 = map.t0, days = map.pointers.size.toLong(), pointer = last, seen = last), 0)
        }
    }
}
