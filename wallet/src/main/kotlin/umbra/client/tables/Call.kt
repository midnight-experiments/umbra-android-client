// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// A call: the body a wallet sends to `POST …/<height>/query/<name>` and the answer it gets, as byte layouts fixed by the
// manifest of the height asked. Ported from UmbraDB's `src/private-sync/tables/call.ts`.
//
// - A call is full or short, the wallet's choice at each call. A full call is N × R requests, N being the name's
//   `tables` and R = ⌈`callRequests` / N⌉, padded with dummies. A short call holds only the requests the wallet needs,
//   from 0 to R to each table and one at least, and names them in the route's `counts` parameter (`2,0,1`).
// - The body is the requests and nothing else, table by table: table 0's, then table 1's, up to table N − 1's, each
//   `requestBytes(rows)` bytes.
// - The answer is one answer of `answerBytes(cols)` bytes for each request, in the order of the requests.
// - The wallet's half plans its reads into calls, each table and row once. In a full call each table's R requests are
//   the wallet's rows of that table, then dummies, each asking a row drawn uniformly from the table's rows by a
//   cryptographic source. A short call holds the wallet's rows alone.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Call.swift`.

package umbra.client

import java.io.ByteArrayOutputStream
import java.security.SecureRandom

/** The most tables of one name a query route's limits are declared for; a sync module publishes no more. */
const val maxCallTables: Long = 8

/** How a wallet calls a name: the full call, padded with dummies, or a short call of only the requests it needs. */
enum class CallChoice(val rawValue: String) {
    full("full"),
    short("short"),
}

/** The byte layout of a call to `name` at a manifest's height, full or short, and of its answer. */
data class CallLayout(
    val name: String,
    /** The manifest's height: the height the route names. */
    val height: Long,
    /** N: the name's tables. */
    val tables: Long,
    /** R: requests to each table in a full call; the most a short call sends to one. */
    val requestsPerTable: Long,
    /** The requests to each table k, in table order. */
    val counts: List<Long>,
    /** Whether this is the full call: R requests to every table. */
    val full: Boolean,
    /** The requests in all. */
    val requests: Long,
    /** The rows and the served columns of every table of the name. */
    val rows: Long,
    val cols: Long,
    /** Bytes of one request. */
    val requestBytes: Long,
    /** Bytes of one answer. */
    val answerBytes: Long,
    /** Bytes of the call's body. */
    val bodyBytes: Long,
    /** Bytes of the answer's body. */
    val answerBodyBytes: Long,
) {
    /** The requests before table k's in the call's order. */
    private fun before(table: Long): Long = counts.subList(0, table.toInt()).sum()

    private fun indexOf(table: Long, i: Long): Long {
        if (table < 0 || table >= tables) throw RangeError("$name has no table $table of $tables")
        val count = counts[table.toInt()]
        if (i < 0 || i >= count) {
            throw RangeError(
                if (full) {
                    "a call has $requestsPerTable requests to each table of $name, no request $i"
                } else {
                    "this call has $count requests to table $table of $name, no request $i"
                },
            )
        }
        return before(table) + i
    }

    /** The `counts` parameter a short call's route carries (`2,0,1`); null for the full call, which names none. */
    val countsParameter: String?
        get() = if (full) null else counts.joinToString(",")

    /** The bytes of request i of table k in the call's body. */
    fun requestRange(table: Long, i: Long): LongRange {
        val at = indexOf(table, i) * requestBytes
        return at until (at + requestBytes)
    }

    /** The bytes of answer i of table k in the answer's body. */
    fun answerRange(table: Long, i: Long): LongRange {
        val at = indexOf(table, i) * answerBytes
        return at until (at + answerBytes)
    }

    /** The server's half: each table's answers joined in table order, `counts[k]` answers of table k. */
    fun joinAnswers(answers: List<ByteArray>): ByteArray {
        if (answers.size.toLong() != tables) throw Failure("a call to $name is answered by $tables tables, got ${answers.size} answers")
        val out = ByteArrayOutputStream()
        for ((k, answer) in answers.withIndex()) {
            if (answer.size.toLong() != counts[k] * answerBytes) {
                throw Failure("table $k of $name answered ${answer.size} bytes, not ${counts[k]} answers of $answerBytes bytes")
            }
            out.write(answer)
        }
        return out.toByteArray()
    }
}

/** A short call's counts that do not fit the name at the height: the route's `bad-call`. */
class CallCountsError(override val message: String) : Exception(message) {
    val description: String get() = message

    override fun toString(): String = description

    override fun equals(other: Any?): Boolean = other is CallCountsError && message == other.message

    override fun hashCode(): Int = message.hashCode()
}

/** A body that is not the call its route names: the route's `bad-call`. */
class CallLengthError private constructor(
    override val message: String,
    /** The length that call has. */
    val expected: Long,
) : Exception(message) {
    internal constructor(layout: CallLayout) : this(
        "${if (layout.full) "a call" else "this short call"} to ${layout.name} at height ${layout.height} is ${layout.bodyBytes} bytes: ${layout.requests} requests of ${layout.requestBytes}",
        layout.bodyBytes,
    )

    val description: String get() = message

    override fun toString(): String = description

    override fun equals(other: Any?): Boolean = other is CallLengthError && message == other.message && expected == other.expected

    override fun hashCode(): Int = 31 * message.hashCode() + expected.hashCode()
}

/** The limits a query route declares once for every shape a profile admits. */
data class CallLimits(
    /** The most requests one call holds for up to `maxTables` tables. */
    val requests: Long,
    /** That many requests to a table of `maxRows` rows: the route's `maxRequestBytes`. */
    val maxRequestBytes: Long,
    /** That many answers from the widest table: the route's `maxAnswerBytes`. */
    val maxAnswerBytes: Long,
)

/**
 * The layout of a call to `name` at the manifest's height: the full call, or with `counts` (one a table, in table
 * order) the short call. Throws a `RangeError` for a name with no table, and a `CallCountsError` for counts that are
 * not one a table, each from 0 to R, one at least in all.
 */
fun Manifest.callLayout(name: String, counts: List<Long>? = null): CallLayout {
    val t = tablesOf(name)
    val perTable = profile.requestsPerTable(tables = t.tables)
    val each = counts?.toList() ?: List(t.tables.toInt()) { perTable }
    val fits = each.size.toLong() == t.tables && each.all { it >= 0 && it <= perTable } && each.any { it > 0 }
    if (!fits) {
        throw CallCountsError(
            message = "a short call to $name at height $height names the requests of its ${t.tables} tables, from 0 to $perTable each and one at least",
        )
    }
    val requests = each.sum()
    val request = profile.requestBytes(rows = t.rows)
    val answer = profile.answerBytes(cols = t.cols)
    return CallLayout(
        name = name, height = height, tables = t.tables, requestsPerTable = perTable, counts = each, full = each.all { it == perTable },
        requests = requests, rows = t.rows, cols = t.cols, requestBytes = request, answerBytes = answer, bodyBytes = requests * request,
        answerBodyBytes = requests * answer,
    )
}

/** The body and answer limits of a query route of this profile, for names of at most `maxTables` tables. */
fun Profile.callLimits(maxTables: Long = maxCallTables): CallLimits {
    checkCount(maxTables, "the most tables", min = 1)
    var requests = 0L
    for (n in 1..maxTables) requests = maxOf(requests, n * requestsPerTable(tables = n))
    val widest = maxCells / ring / ring * ring
    return CallLimits(
        requests = requests, maxRequestBytes = requests * requestBytes(rows = maxRows), maxAnswerBytes = requests * answerBytes(cols = widest),
    )
}

/** A call's body split by table: each table's requests laid end to end. Equal by value, its bytes compared. */
class SplitCall(val layout: CallLayout, val tables: List<ByteArray>) {
    override fun equals(other: Any?): Boolean =
        other is SplitCall && layout == other.layout && tables.size == other.tables.size &&
            tables.indices.all { tables[it].contentEquals(other.tables[it]) }

    override fun hashCode(): Int = 31 * layout.hashCode() + tables.map { it.contentHashCode() }.hashCode()

    override fun toString(): String = "SplitCall(layout=$layout, tables=${tables.map { it.size }} bytes)"
}

/**
 * The server's half: checks `body` is the call to `name` at the manifest's height, the full call or with `counts`
 * the short one (a `CallCountsError` or `CallLengthError` otherwise), and gives each table its requests.
 */
fun Manifest.splitCall(name: String, body: ByteArray, counts: List<Long>? = null): SplitCall {
    val layout = callLayout(name, counts = counts)
    if (body.size.toLong() != layout.bodyBytes) throw CallLengthError(layout)
    var at = 0
    val tables = mutableListOf<ByteArray>()
    for (count in layout.counts) {
        val length = (count * layout.requestBytes).toInt()
        tables.add(body.copyOfRange(at, at + length))
        at += length
    }
    return SplitCall(layout = layout, tables = tables.toList())
}

/** A row a wallet reads: its table k and its row. */
data class RowRead(val table: Long, val row: Long)

/** One request of a planned call: its table, the row it asks, and whether it is one of the wallet's reads. */
data class PlannedRequest(
    val table: Long,
    val row: Long,
    /** A row the wallet reads; a dummy otherwise. */
    val real: Boolean,
)

/** One call a wallet sends: its layout, each table's setup inputs, and its requests in the body's order. */
data class PlannedCall(
    val layout: CallLayout,
    /** Table k's setup inputs. */
    val setups: List<SetupInputs>,
    /** Table 0's requests, then table 1's, up to table N − 1's. */
    val requests: List<PlannedRequest>,
)

/** A uniform integer in [0, `bound`). */
typealias RandomSource = (Long) -> Long

private val secureRandom = SecureRandom()

/**
 * Uniform integers from the system's cryptographic source, by rejection: a draw at or above the largest multiple of
 * `bound` below 2^32 is drawn again.
 */
val cryptoRandom: RandomSource = { bound ->
    if (bound < 1 || bound > (1L shl 32)) throw RangeError("a bound is an integer from 1 to 2^32, got $bound")
    val limit = (1L shl 32) - (1L shl 32) % bound
    var drawn: Long
    while (true) {
        val word = secureRandom.nextInt().toLong() and 0xffff_ffffL
        if (word < limit) {
            drawn = word % bound
            break
        }
    }
    drawn
}

/**
 * The calls a wallet sends to `name` at the manifest's height to read `reads`, each table and row once and at most R
 * rows of a table a call: `full` calls (a wallet with nothing to read still sends one), each table's share its rows
 * first then dummies drawn by `random`; or `short` calls of its rows alone (none for nothing to read).
 */
fun Manifest.planCalls(name: String, reads: List<RowRead>, call: CallChoice, random: RandomSource = cryptoRandom): List<PlannedCall> {
    val layout = callLayout(name)
    val tables = layout.tables
    val r = layout.requestsPerTable
    val rows = layout.rows
    val wanted = List(tables.toInt()) { mutableListOf<Long>() }
    val seen = HashSet<Long>()
    for (read in reads) {
        if (read.table < 0 || read.table >= tables) throw RangeError("$name has $tables tables at height $height, no table ${read.table}")
        if (read.row < 0 || read.row >= rows) throw RangeError("$name's tables have $rows rows at height $height, no row ${read.row}")
        val key = read.table * rows + read.row
        if (seen.contains(key)) continue
        seen.add(key)
        wanted[read.table.toInt()].add(read.row)
    }
    val setups = (0 until tables).map { setupInputs(name, table = it) }
    val needed = wanted.maxOfOrNull { (it.size + r - 1) / r } ?: 0L
    val calls = if (call == CallChoice.full) maxOf(1L, needed) else needed
    val planned = mutableListOf<PlannedCall>()
    for (c in 0 until calls) {
        val requests = mutableListOf<PlannedRequest>()
        val shares = wanted.map { rowsOf -> rowsOf.drop((c * r).toInt()).take(r.toInt()) }
        for ((k, own) in shares.withIndex()) {
            for (row in own) requests.add(PlannedRequest(table = k.toLong(), row = row, real = true))
            if (call == CallChoice.short) continue
            for (unused in own.size.toLong() until r) {
                val row = random(rows)
                if (row < 0 || row >= rows) throw RangeError("the random source gave $row, not an integer in [0, $rows)")
                requests.add(PlannedRequest(table = k.toLong(), row = row, real = false))
            }
        }
        val shape = if (call == CallChoice.full) layout else callLayout(name, counts = shares.map { it.size.toLong() })
        planned.add(PlannedCall(layout = shape, setups = setups, requests = requests.toList()))
    }
    return planned.toList()
}

/** A request the scheme built: its bytes, and whatever the scheme keeps to decode its answer. */
interface BuiltRequest {
    val bytes: ByteArray
}

/**
 * The wallet's seam to the IPIR+SP scheme: one request for `row` of a table whose setup inputs are `setup`. The same
 * function builds a wallet's request and a dummy. (Swift's associated type `Request` is the type parameter.)
 */
interface RequestScheme<Request : BuiltRequest> {
    fun request(setup: SetupInputs, row: Long): Request
}

/** A call ready to send: its body, and the scheme's request for each planned request, in the same order. */
class AssembledCall<Request : BuiltRequest>(
    val plan: PlannedCall,
    val body: ByteArray,
    val requests: List<Request>,
)

/**
 * The body of `plan`: each planned request built by `scheme`, laid out in the body's order. A request of another length
 * than the layout's is a failure of the scheme.
 */
fun <Request : BuiltRequest> assembleCall(plan: PlannedCall, scheme: RequestScheme<Request>): AssembledCall<Request> {
    val layout = plan.layout
    val body = ByteArrayOutputStream()
    val built = mutableListOf<Request>()
    for (request in plan.requests) {
        val made = scheme.request(setup = plan.setups[request.table.toInt()], row = request.row)
        if (made.bytes.size.toLong() != layout.requestBytes) {
            throw Failure("the scheme built a request of ${made.bytes.size} bytes for ${layout.name}, not ${layout.requestBytes}")
        }
        body.write(made.bytes)
        built.add(made)
    }
    return AssembledCall(plan = plan, body = body.toByteArray(), requests = built.toList())
}

/** The answer to one planned request. Equal by value, its bytes compared. */
class PlannedAnswer(
    val table: Long,
    val row: Long,
    val real: Boolean,
    /** Its answer's bytes (a copy, indexed from 0; Swift's slice keeps the body's indices). */
    val answer: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is PlannedAnswer && table == other.table && row == other.row && real == other.real && answer.contentEquals(other.answer)

    override fun hashCode(): Int = listOf(table.hashCode(), row.hashCode(), real.hashCode(), answer.contentHashCode()).hashCode()

    override fun toString(): String = "PlannedAnswer(table=$table, row=$row, real=$real, answer=${answer.size} bytes)"
}

/**
 * The answer of each planned request of `plan`, in the plan's order, from the answer's body; a wallet keeps those
 * whose `real` is set. Throws a `RangeError` for an answer of another length than the layout's.
 */
fun splitAnswers(plan: PlannedCall, answer: ByteArray): List<PlannedAnswer> {
    val layout = plan.layout
    if (answer.size.toLong() != layout.answerBodyBytes) {
        throw RangeError("an answer to a call to ${layout.name} at height ${layout.height} is ${layout.answerBodyBytes} bytes, got ${answer.size}")
    }
    val size = layout.answerBytes.toInt()
    return plan.requests.mapIndexed { i, request ->
        PlannedAnswer(table = request.table, row = request.row, real = request.real, answer = answer.copyOfRange(i * size, (i + 1) * size))
    }
}
