// Reading records by PIR: the masks a wallet downloads of a module's tables, the padding policies, the plan of a call
// (the wallet's rows first, then dummies), and a call to a name at the height of a manifest, decoded through the Rust
// library's `PsClient`. Ported from the web wallet's `src/pir/reader.ts`.
//
// Nothing in a request, in the route or in the list of masks downloaded depends on which records the wallet reads; a
// dummy is built as a request for a row is, so the server sees the count of each table's requests and never which are
// the wallet's.
// Ported from the iOS wallet's `Sources/UmbraWallet/Pir/Reader.swift`.

package umbra.wallet

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import umbra.client.Layout
import umbra.client.Manifest
import umbra.client.MaskPart
import umbra.client.MasksFile
import umbra.client.PlannedCall
import umbra.client.PlannedRequest
import umbra.client.RandomSource
import umbra.client.RecordPlace
import umbra.client.RowRead
import umbra.client.blocksToDownload
import umbra.client.callLayout
import umbra.client.cryptoRandom
import umbra.client.placeKey
import umbra.client.recordOfRow
import umbra.client.setupInputs
import umbra.client.splitAnswers
import umbra.client.tablesOf
import uniffi.ps_client.PsClient
import uniffi.ps_client.PsRequest
import java.util.concurrent.atomic.AtomicInteger

/**
 * How many requests a call sends to each table, for the n rows of it the wallet reads (R is the most a call sends to
 * one table, 32 with one table).
 *
 * - `full`: always R. Every call is the size of every other; the server learns nothing from sizes.
 * - `pad8`: 8 when n is 8 or fewer, R otherwise. The server learns only "8 or fewer".
 * - `pad4`: 4, 16 or R, the first that holds n. The server learns only which of the three.
 * - `pow2`: the next power of two, at least 1. The server learns n to within a power of two (1 for none or one row, 2
 *   for two, 4 for three or four, …), and cannot tell a table with nothing to read from one with a single row.
 * - `none`: n itself, and no call to a name with nothing to read. The server learns the exact counts, and which names
 *   had nothing.
 */
enum class Padding(val rawValue: String) {
    full("full"),
    pad8("pad8"),
    pad4("pad4"),
    pow2("pow2"),
    none("none"),
    ;

    companion object {
        /** Every policy, in order (Swift's `allCases`). */
        val allCases: List<Padding> get() = enumValues<Padding>().toList()

        /** The policy of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): Padding? = enumValues<Padding>().firstOrNull { it.rawValue == rawValue }
    }
}

/** The requests a call sends to a table of which the wallet reads `n` rows, under `padding`; never above `r`. */
fun paddedCount(padding: Padding, n: Long, r: Long): Long = when (padding) {
    Padding.full -> r
    Padding.pad8 -> if (n <= 8) minOf(8, r) else r
    Padding.pad4 -> if (n <= 4) minOf(4, r) else if (n <= 16) minOf(16, r) else r
    Padding.pow2 -> {
        var count = 1L
        while (count < n) count *= 2
        minOf(count, r)
    }
    Padding.none -> n
}

/**
 * The calls that read `reads` under `padding`: each table and row once, at most R rows of a table a call, each table's
 * share the wallet's rows first, then dummies up to the policy's count, each a row drawn uniformly by `random` (the
 * system's cryptographic source). Every policy but `none` sends at least one call, also with nothing to read.
 */
fun planPadded(manifest: Manifest, name: String, reads: List<RowRead>, padding: Padding, random: RandomSource = cryptoRandom): List<PlannedCall> {
    val full = manifest.callLayout(name)
    val tables = full.tables
    val r = full.requestsPerTable
    val rows = full.rows
    val wanted = List(tables.toInt()) { ArrayList<Long>() }
    val seen = HashSet<Long>()
    for (read in reads) {
        val key = read.table * rows + read.row
        if (seen.contains(key)) continue
        seen.add(key)
        wanted[read.table.toInt()].add(read.row)
    }
    val setups = (0 until tables).map { manifest.setupInputs(name, table = it) }
    val needed = maxOf(0L, wanted.maxOfOrNull { (it.size + r - 1) / r } ?: 0L)
    val calls = if (padding == Padding.none) needed else maxOf(1L, needed)
    val planned = ArrayList<PlannedCall>()
    for (c in 0 until calls) {
        val shares = wanted.map { it.drop((c * r).toInt()).take(r.toInt()) }
        val counts = shares.map { paddedCount(padding, it.size.toLong(), r) }
        if (counts.all { it == 0L }) continue
        val requests = ArrayList<PlannedRequest>()
        for ((k, own) in shares.withIndex()) {
            for (row in own) requests.add(PlannedRequest(table = k.toLong(), row = row, real = true))
            for (unused in own.size.toLong() until counts[k]) {
                requests.add(PlannedRequest(table = k.toLong(), row = random(rows), real = false))
            }
        }
        // R requests to every table is the full call, which the route takes without `counts`.
        val layout = if (counts.all { it == r }) full else manifest.callLayout(name, counts = counts)
        planned.add(PlannedCall(layout = layout, setups = setups, requests = requests.toList()))
    }
    return planned.toList()
}

/** Runs `tasks` with at most `limit` running at once, keeping their order: each starts in turn as one ends. */
internal suspend fun <T> pooled(tasks: List<suspend () -> T>, limit: Int = 6): List<T> {
    val out = arrayOfNulls<Any?>(tasks.size)
    val next = AtomicInteger(0)
    coroutineScope {
        repeat(minOf(limit, tasks.size)) {
            launch {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= tasks.size) break
                    out[i] = tasks[i]()
                }
            }
        }
    }
    @Suppress("UNCHECKED_CAST")
    return out.toList() as List<T>
}

/**
 * Downloads the masks of `parts` at the manifest's height into a copy of `into`, and returns it (the Swift's `inout`
 * store): the caller keeps the store returned, as `wallet.masks = downloadMasks(…, into = wallet.masks)`.
 */
suspend fun downloadMasks(client: ModuleClient, manifest: Manifest, parts: List<MaskPart>, into: MaskStore): MaskStore {
    val height = manifest.height
    val genesis = manifest.genesis
    val blocks = pooled(
        parts.map { p ->
            suspend { client.masks(height = height, name = p.name, table = p.table, block = p.block, genesis = genesis) }
        },
    )
    val store = LinkedHashMap(into)
    for ((i, p) in parts.withIndex()) {
        val bytes = blocks[i]
        if (bytes.size != blockMasksBytes) throw WalletError("the masks of ${p.name} ${p.table}/${p.block} are ${bytes.size} bytes")
        store[maskKey(p.name, p.table, p.block)] = bytes
    }
    return store
}

/** Records read: the cells of their rows decoded, and each record cut from them. */
class ReadResult(
    /** The records, by key. A key whose row was not read (left for a later call) is absent. */
    val records: Map<Long, ByteArray>,
    /** Calls sent. */
    val calls: Long,
    /** Requests sent in them, the dummies included. */
    val requests: Long,
    /** The wallet's own rows among the requests sent. */
    val rows: Long,
)

/** How a read pads its calls, and how many it sends. */
data class ReadOptions(
    val padding: Padding,
    /** The most calls to send; rows beyond them are left out. One call by default. */
    val maxCalls: Long = 1,
)

/** "1 call of 32 requests", for a phase's note. */
fun describeCalls(calls: Long, requests: Long): String =
    "$calls call${if (calls == 1L) "" else "s"} of $requests request${if (requests == 1L) "" else "s"}"

/** `value` as the bindings' `u32`; Swift's `UInt32(value)`, which traps outside 0 to 2^32 − 1. */
private fun uint32(value: Long): UInt {
    require(value in 0..0xFFFF_FFFFL) { "$value is not a 32-bit unsigned integer" }
    return value.toUInt()
}

/**
 * The PIR client of one table, as `readRecords` uses it: the Rust library's `PsClient`, or a test's stand-in. Closed when
 * the read ends.
 */
internal interface PirTable : AutoCloseable {
    /** A request for `row`: its bytes, and what `decode` takes back with the request's answer (closed once decoded). */
    fun request(row: Long): Pair<ByteArray, AutoCloseable>

    /** The row's cells, `u16` little-endian, from the answer to the request whose state is `state`. */
    fun decode(state: AutoCloseable, answer: ByteArray): ByteArray
}

/** Makes the client of a table of `rows` rows and `cols` columns from its masks file. */
internal typealias PirTables = (rows: Long, cols: Long, masks: ByteArray) -> PirTable

/** The Rust library's `PsClient`. */
private class RustPirTable(private val client: PsClient) : PirTable {
    override fun request(row: Long): Pair<ByteArray, AutoCloseable> {
        val built = client.request(row = uint32(row))
        return Pair(built.bytes(), built)
    }

    override fun decode(state: AutoCloseable, answer: ByteArray): ByteArray {
        val request = state as? PsRequest ?: throw WalletError("not a request of this table")
        return client.decode(request = request, answer = answer)
    }

    override fun close() = client.close()
}

/** The clients every read uses but a test's. */
internal val rustPirTables: PirTables = { rows, cols, masks -> RustPirTable(PsClient(rows = uint32(rows), cols = uint32(cols), masks = masks)) }

/**
 * Reads the records of `keys` of `name` at the manifest's height. Each record is `recordBytes` long and lies where
 * `placeKey` puts its key. Every padding but `none` sends at least one call, also with nothing to read. The Rust
 * library's clients and requests are closed when the read ends, its requests' once their call is decoded.
 */
suspend fun readRecords(
    client: ModuleClient,
    manifest: Manifest,
    masks: MaskStore,
    name: String,
    keys: List<Long>,
    recordBytes: Long,
    options: ReadOptions,
): ReadResult {
    val t = manifest.tablesOf(name)
    val layout = Layout(rows = t.rows, tables = t.tables)
    val places = ArrayList<Pair<Long, RecordPlace>>()
    val placed = HashSet<Long>()
    for (key in keys) {
        if (placed.contains(key)) continue
        placed.add(key)
        places.add(key to manifest.placeKey(name, key = key))
    }
    val reads = places.map { RowRead(table = it.second.table, row = it.second.row) }
    val plans = planPadded(manifest, name, reads = reads, padding = options.padding).take(options.maxCalls.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    val records = HashMap<Long, ByteArray>()
    val clients = HashMap<Long, PirTable>()
    val served = t.cols / manifest.profile.ring
    val held = manifest.blocksToDownload(name)
    fun tableClient(table: Long): PirTable {
        clients[table]?.let { return it }
        // A name with no record lists no masks: its call is dummies alone, built against masks of zeros, never decoded.
        val blocks = (0 until served).map { b ->
            if (held == 0L) ByteArray(blockMasksBytes) else masks[maskKey(name, table, b)] ?: throw WalletError("no masks held of $name $table/$b")
        }
        val c = client.pirTables(t.rows, t.cols, MasksFile.file(rows = t.rows, blocks = blocks))
        clients[table] = c
        return c
    }
    try {
        var rows = 0L
        for (plan in plans) {
            val requestBytes = plan.layout.requestBytes
            val body = ByteArray(Math.toIntExact(plan.layout.bodyBytes))
            val states = ArrayList<AutoCloseable>()
            try {
                for ((i, request) in plan.requests.withIndex()) {
                    val (bytes, state) = tableClient(request.table).request(row = request.row)
                    states.add(state)
                    if (bytes.size.toLong() != requestBytes) {
                        throw WalletError("a request to $name is ${bytes.size} bytes, not $requestBytes")
                    }
                    System.arraycopy(bytes, 0, body, (i * requestBytes).toInt(), bytes.size)
                }
                val answer = client.query(
                    height = manifest.height, name = name, genesis = manifest.genesis, body = body, counts = plan.layout.countsParameter,
                )
                for ((i, a) in splitAnswers(plan, answer = answer).withIndex()) {
                    if (!a.real) continue
                    rows += 1
                    val decoded = tableClient(a.table).decode(states[i], answer = a.answer)
                    val cells = cellsOf(decoded)
                    for ((key, place) in places) {
                        if (place.table == a.table && place.row == a.row) {
                            records[key] = manifest.profile.recordOfRow(recordBytes = recordBytes, layout = layout, key = key, rowCells = cells)
                        }
                    }
                }
            } finally {
                for (s in states) s.close()
            }
        }
        return ReadResult(records = records.toMap(), calls = plans.size.toLong(), requests = plans.sumOf { it.requests.size.toLong() }, rows = rows)
    } finally {
        for (c in clients.values) c.close()
    }
}

/** A decoded row's cells from its bytes, `u16` little-endian. */
internal fun cellsOf(row: ByteArray): List<UShort> =
    List(row.size / 2) { j -> ((row[2 * j].toInt() and 0xff) or ((row[2 * j + 1].toInt() and 0xff) shl 8)).toUShort() }
