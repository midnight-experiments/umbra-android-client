// The stand-ins of the unshielded tests (`UnshieldedTests.kt`): a `mod-unshielded` for one address (the web wallet's
// `MockUnshielded` of `test/unshielded.test.ts`), the stand-in `mod-shielded` of `TopicTests` with the masks and the
// calls answered as zeros so that a sync's private read passes, and a store whose writes of one key fail on demand.
// Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/StandInUnshielded.swift`.

package umbra.wallet

import kotlinx.coroutines.delay
import umbra.client.Bytes
import umbra.client.MasksFile
import java.net.URLDecoder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** A value read and written under a lock: what a test sets while a request may be answered on another thread. */
class Guarded<Value>(initial: Value) : ReadWriteProperty<Any?, Value> {
    private val lock = ReentrantLock()
    private var value: Value = initial

    override fun getValue(thisRef: Any?, property: KProperty<*>): Value = lock.withLock { value }

    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Value) {
        lock.withLock { this.value = value }
    }
}

/** An output on the stand-in's chain. */
data class ChainRow(
    val intentHash: String,
    val outputNo: Long,
    val tokenType: String,
    /** Decimal. */
    val value: String,
    val height: Long,
    val txIndex: Long,
    val spentHeight: Long? = null,
    val spentTxIndex: Long? = null,
) {
    /** The output's name in a wallet: its intent hash, a slash and its output number. */
    val key: String get() = "$intentHash/$outputNo"
}

/**
 * A stand-in `mod-unshielded` for one address: the two routes over a chain of rows that a test moves, and the frame of
 * the topic each block makes.
 *
 * - The route of every output answers every row of the address as of a height, the route of the changes the rows
 *   created or spent above `since`, in pages of `pageSize`. A cursor carries the height of its first page: later pages
 *   are read at it.
 * - The address is Bech32m text of Preprod (`mn_addr_preprod1…`) in a request, a filter and a message; any other form
 *   is refused `400 invalid-request`. Other bytes are `0x` lower-case hex, heights and values decimal strings.
 * - Every row of a route and of a message carries `registeredForDustGeneration` false, as a server that runs
 *   `core-dust-generations` gives NIGHT that does not generate Dust; the wallet keeps it.
 * - `since` above the height is refused `400` with the code `since-above-height`; a stand-in that does not serve the
 *   module answers `404` in the core's envelope.
 * - A request that is not of the module goes to `inner`, or is answered `404` in the core's envelope.
 */
class StandInUnshielded(address: String, height: Long, private val inner: HTTPTransport? = null) : HTTPTransport {
    companion object {
        /** The NIGHT token type, and another. */
        val night: String = "00".repeat(32)
        val otherToken: String = "7c".repeat(32)

        /** The time of the block at `height`. */
        fun blockTime(height: Long): String = isoString(milliseconds = 1_796_083_200_000L + height * 6000)

        /** A row of a topic's message: the output, and the index of the transaction that created or spent it. */
        fun entry(row: ChainRow, txIndex: Long = 0): String =
            """{"intentHash":"0x${row.intentHash}","outputNo":${row.outputNo},"tokenType":"0x${row.tokenType}",""" +
                """"value":"${row.value}","txIndex":$txIndex,"registeredForDustGeneration":false}"""

        private fun json(status: Int, body: String): HTTPResponse =
            HTTPResponse(status = status, headers = mapOf("content-type" to "application/json"), body = body.toByteArray(Charsets.UTF_8))

        /** `404` as the core answers a path no module serves. */
        fun notFound(path: String): HTTPResponse = json(404, """{"error":{"code":"not-found","message":"$path"}}""")
    }

    private val lock = ReentrantLock()
    private val chain = ArrayList<ChainRow>()
    private val lines = ArrayList<String>()
    private val wireLines = ArrayList<String>()
    private val otherPaths = ArrayList<String>()
    private var answers = 0
    private var made = 0

    var address: String by Guarded(address)
    var height: Long by Guarded(height)
    var served: Boolean by Guarded(true)
    var pageSize: Int by Guarded(2)

    /** Answers the nth request of the module (from 1) with a `500`. */
    var failAt: Int? by Guarded<Int?>(null)

    /** Answers every request of the module with a `500`. */
    var failing: Boolean by Guarded(false)

    /** The body of every `200`, in place of the route's answer: an answer that is not of the routes' shape. */
    var body: String? by Guarded<String?>(null)

    /** The code of the refusal of a `since` above the height: the module's own, or the kind the specification names. */
    var aheadCode: String by Guarded("since-above-height")

    /** Gives every page the same cursor: pages that do not end. */
    var loop: Boolean by Guarded(false)

    /** A page read with a cursor states the committed height, not the one its cursor carries: a pass of two heights. */
    var cursorForgetsHeight: Boolean by Guarded(false)

    /** The text of a `500` names the request as it was sent, its address and its cursor with it. */
    var failureNamesTheRequest: Boolean by Guarded(false)

    /**
     * `changes` gives its rows in the module's two parts: those created above `since`, then those spent above it, so an
     * output created and spent above `since` comes twice.
     */
    var twoParts: Boolean by Guarded(false)

    /** Called after each answer of a page with how many so far: a test moves the chain there. */
    var afterAnswer: ((Int) -> Unit)? by Guarded<((Int) -> Unit)?>(null)

    /**
     * While set, the answer of each request of `changes` is made when the request comes (of the chain as it is then)
     * and held until the flag is cleared: a read under way, for a test to act meanwhile.
     */
    var holdingChanges: Boolean by Guarded(false)
    private var heldNow = 0

    /** The chain's rows, in the order they were created. */
    val rows: List<ChainRow> get() = lock.withLock { chain.toList() }

    /** Each request of the module as its route, its `since`, whether it had a cursor, and its status. */
    val requests: List<String> get() = lock.withLock { lines.toList() }

    /** Each request of the module as it was sent: `METHOD path?query`. */
    val wire: List<String> get() = lock.withLock { wireLines.toList() }

    /** The paths of the requests that were not of the module, in order. */
    val others: List<String> get() = lock.withLock { otherPaths.toList() }

    /** The answers of `changes` held now (`holdingChanges`). */
    val held: Int get() = lock.withLock { heldNow }

    /** The block hash at `height`, hex. */
    fun hash(height: Long): String = height.toString(16).padStart(64, '0')

    /** An output of the address created at `height` by the transaction at `txIndex`. */
    fun create(height: Long, txIndex: Long, value: String, tokenType: String = night): ChainRow = lock.withLock {
        made += 1
        val row = ChainRow(
            intentHash = Bytes.hex(drawnBytes(1000 + made, 32)), outputNo = (made % 3).toLong(), tokenType = tokenType, value = value,
            height = height, txIndex = txIndex, spentHeight = null, spentTxIndex = null,
        )
        chain.add(row)
        row
    }

    /** Marks `row` spent at `height` by the transaction at `txIndex`. */
    fun spend(row: ChainRow, height: Long, txIndex: Long) {
        lock.withLock {
            val i = chain.indexOfFirst { it.key == row.key }
            if (i < 0) return
            chain[i] = chain[i].copy(spentHeight = height, spentTxIndex = txIndex)
        }
    }

    /** The row of the chain with `row`'s name, as it is now. */
    fun now(row: ChainRow): ChainRow? = lock.withLock { chain.firstOrNull { it.key == row.key } }

    /**
     * A frame of the topic at `height`, with the message of the address when `spent` or `created` holds a row; `before`
     * are the messages of other topics the frame carries first, each as JSON.
     */
    fun frame(
        height: Long,
        spent: List<String> = emptyList(),
        created: List<String> = emptyList(),
        incomplete: Boolean = false,
        before: List<String> = emptyList(),
    ): String {
        val messages = ArrayList(before)
        if (incomplete) {
            messages.add("""{"topic":"unshielded.changes","value":{"address":"$address","incompleteResponse":true,"spent":[],"created":[]}}""")
        } else if (spent.isNotEmpty() || created.isNotEmpty()) {
            messages.add(
                """{"topic":"unshielded.changes","value":{"address":"$address","spent":[${spent.joinToString(",")}],""" +
                    """"created":[${created.joinToString(",")}]}}""",
            )
        }
        return """{"type":"height","height":"$height","hash":"0x${hash(height)}","messages":[${messages.joinToString(",")}]}"""
    }

    /**
     * The next block: it creates an output for each value and type of `created` and spends `spent`, all in its
     * transaction 0. Returns the frame the topic sends a subscriber of the address: with no change of the address, a
     * frame with no message; with `incomplete`, a message with `incompleteResponse: true` and no rows. No other message
     * has that field. `before`: the messages of other topics the frame carries.
     */
    fun block(
        created: List<Pair<String, String>> = emptyList(),
        spent: List<ChainRow> = emptyList(),
        incomplete: Boolean = false,
        before: List<String> = emptyList(),
    ): String = lock.withLock {
        height += 1
        val at = height
        val rows = created.map { create(at, 0, it.first, it.second) }
        for (row in spent) spend(row, at, 0)
        if (created.isEmpty() && spent.isEmpty()) return@withLock frame(at, before = before)
        frame(at, spent = spent.map { entry(it) }, created = rows.map { entry(it) }, incomplete = incomplete, before = before)
    }

    override suspend fun send(request: HTTPRequest): HTTPResponse {
        val path = request.url.path
        if (path != "/unshielded/outputs" && path != "/unshielded/changes") {
            lock.withLock { otherPaths.add(path) }
            val inner = inner
            if (inner != null) return inner.send(request)
            return notFound(path)
        }
        val response = lock.withLock { answer(request) }
        if (path == "/unshielded/changes" && holdingChanges) {
            lock.withLock { heldNow += 1 }
            try {
                while (holdingChanges) delay(2)
            } finally {
                lock.withLock { heldNow -= 1 }
            }
        }
        return response
    }

    private fun answer(request: HTTPRequest): HTTPResponse {
        val path = request.url.path
        val route = path.removePrefix("/unshielded/")
        val items = queryItems(request.url.rawQuery)
        fun parameter(name: String): String? = items.firstOrNull { it.first == name }?.second
        val since = parameter("since")?.toLongOrNull()
        val cursor = parameter("cursor")
        wireLines.add("${request.method} $path${request.url.rawQuery?.let { "?$it" } ?: ""}")
        val line = "$route${since?.let { " since=$it" } ?: ""}${if (cursor == null) "" else " cursor"}"
        fun respond(status: Int, body: String): HTTPResponse {
            lines.add("$line $status")
            return json(status, body)
        }
        if (!served) return respond(404, """{"error":{"code":"not-found","message":"$path"}}""")
        if (failing || failAt == lines.size + 1) {
            val named = if (failureNamesTheRequest) " at ${request.url}" else ""
            return respond(500, """{"error":{"code":"internal","message":"a failure of the test$named"}}""")
        }
        val height = height
        if (since != null && since > height) {
            return respond(400, """{"error":{"code":"$aheadCode","message":"since: above the committed height"}}""")
        }
        var at = height
        var offset = 0
        if (cursor != null) {
            val parts = cursor.split(".").mapNotNull { it.toIntOrNull() }
            if (parts.size == 2) {
                at = if (cursorForgetsHeight) height else parts[0].toLong()
                offset = parts[1]
            }
        }
        // Hex, another network's address and an upper-case form are refused; another address of the network has no row.
        val asked = parameter("address") ?: ""
        if (!Regex("^mn_addr_preprod1[02-9ac-hj-np-z]+\$").containsMatchIn(asked)) {
            return respond(400, """{"error":{"code":"invalid-request","message":"input/address: expected an unshielded address of this network"}}""")
        }
        val body = body
        if (body != null) return respond(200, body)
        var visible = if (asked != address) {
            emptyList()
        } else {
            chain.filter { r ->
                r.height <= at && (since == null || r.height > since || (r.spentHeight?.let { it > since && it <= at } ?: false))
            }
        }
        if (twoParts && since != null) {
            visible = visible.filter { it.height > since } + visible.filter { r -> r.spentHeight?.let { it > since && it <= at } ?: false }
        }
        val outputs = visible.drop(offset).take(pageSize).map { r ->
            val spent = r.spentHeight?.let { it <= at } ?: false
            val spentHeight = if (spent) "\"${r.spentHeight}\"" else "null"
            val spentTxIndex = if (spent) "${r.spentTxIndex}" else "null"
            """{"intentHash":"0x${r.intentHash}","outputNo":${r.outputNo},"tokenType":"0x${r.tokenType}","value":"${r.value}",""" +
                """"height":"${r.height}","txIndex":${r.txIndex},"blockTime":"${blockTime(r.height)}",""" +
                """"spentHeight":$spentHeight,"spentTxIndex":$spentTxIndex,"registeredForDustGeneration":false}"""
        }
        val next = when {
            loop -> "\"$at.0\""
            offset + pageSize < visible.size -> "\"$at.${offset + pageSize}\""
            else -> "null"
        }
        val response = respond(200, """{"height":"$at","hash":"0x${hash(at)}","outputs":[${outputs.joinToString(",")}],"nextCursor":$next}""")
        answers += 1
        afterAnswer?.invoke(answers)
        return response
    }
}

/**
 * A query's items as Foundation's `URLComponents.queryItems` reads them: split at `&` and at an item's first `=`, each
 * part percent-decoded (a `+` stays a `+`); an item with no `=` has no value.
 */
private fun queryItems(query: String?): List<Pair<String, String?>> {
    if (query == null) return emptyList()
    fun decoded(text: String): String = URLDecoder.decode(text.replace("+", "%2B"), Charsets.UTF_8)
    return query.split("&").map { item ->
        val equals = item.indexOf('=')
        if (equals < 0) Pair(decoded(item), null) else Pair(decoded(item.substring(0, equals)), decoded(item.substring(equals + 1)))
    }
}

/** `length` bytes drawn from `seed`, the same at every run. */
fun drawnBytes(seed: Int, length: Int): ByteArray {
    // The low 32 bits of the product, as the Swift's `UInt32(truncatingIfNeeded:)`; `ushr` is the unsigned shift.
    var x = (seed.toLong() * 2_654_435_761L).toInt()
    if (x == 0) x = 1
    val out = ByteArray(length)
    for (i in 0 until length) {
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        out[i] = x.toByte()
    }
    return out
}

/**
 * The stand-in `mod-shielded` of `TopicTests` with what a sync's private read asks beyond it: a block of masks
 * answered as zeros and a call as one answer of zeros a request, of the lengths the manifest's table gives (what a
 * wallet sends is real, what it decodes is no record). While `failing`, every path of the module is answered `500`;
 * a path of no module is answered `404` in the core's envelope.
 */
class ShieldedWithTables(val module: StandInShielded) : HTTPTransport {
    var failing: Boolean by Guarded(false)

    /** A path's ending that answers `404` while it is set (`/manifest`, say): a route a served module does not have. */
    var missing: String? by Guarded<String?>(null)

    override suspend fun send(request: HTTPRequest): HTTPResponse {
        val path = request.url.path
        if (!path.startsWith("/shielded/")) return StandInUnshielded.notFound(path)
        val missing = missing
        if (missing != null && path.endsWith(missing)) return StandInUnshielded.notFound(path)
        if (failing) {
            return HTTPResponse(
                status = 500, headers = mapOf("content-type" to "application/json"),
                body = """{"error":{"code":"internal","message":"a failure of the shielded stand-in"}}""".toByteArray(Charsets.UTF_8),
            )
        }
        val parts = path.split("/").filter { it.isNotEmpty() }
        val height = if (parts.size >= 4) parts[1].toLongOrNull() else null
        if (height != null && height <= module.height) {
            val named = mapOf("x-umbra-height" to module.height.toString())
            if (parts[2] == "masks") return HTTPResponse(status = 200, headers = named, body = ByteArray(MasksFile.blockMasksBytes))
            val entry = if (parts[2] == "query") module.manifest(at = height).names[parts[3]] else null
            val rows = entry?.rows
            val cols = entry?.cols
            if (rows != null && cols != null) {
                val profile = module.example.profile
                val count = (request.body?.size ?: 0).toLong() / profile.requestBytes(rows = rows)
                return HTTPResponse(status = 200, headers = named, body = ByteArray(Math.toIntExact(count * profile.answerBytes(cols = cols))))
            }
        }
        return module.transport.send(request)
    }
}

/** A store in memory whose writes of the keys that end in `failingSuffix` throw while it is set. */
class FailingStorage : Storage {
    val inner = MemoryStorage()
    var failingSuffix: String? by Guarded<String?>(null)

    override fun read(key: String): ByteArray? = inner.read(key)

    override fun write(key: String, value: ByteArray) {
        val suffix = failingSuffix
        if (suffix != null && key.endsWith(suffix)) throw WalletError("the store is full: $key was not written")
        inner.write(key, value)
    }

    override fun delete(key: String) {
        inner.delete(key)
    }

    override fun keys(prefix: String): List<String> = inner.keys(prefix)
}
