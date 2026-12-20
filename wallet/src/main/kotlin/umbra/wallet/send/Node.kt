// The chain's node, for a transfer: a second reading of the root a spend states, the node's verdict, and the
// submission. Ported from the web wallet's `src/send/node.ts` (`umbra-web-client` 3ba6dfb), function for function:
//
// - **JSON-RPC over one WebSocket** (`NodeConnection`), opened for the transfer and closed after it; the socket is the
//   follower's (`TopicSocket`: OkHttp's WebSocket, or a test's stand-in).
// - **The root** (`zswapRootAt`: `midnight_zswapStateRoot` of the block at a height): the node's own Zswap root after
//   that block, the field element in SCALE compact form. The wallet compares it with the root its paths lead to.
// - **The extrinsic** (`extrinsicFor`): a Midnight transaction travels as the unsigned extrinsic
//   `Midnight.send_mn_transaction(bytes)`, version 4; the pallet's and the call's indexes are read from the node's
//   metadata (`Metadata.kt`), not assumed.
// - **The node's verdict before submission** (`nodeVerdict`: `TaggedTransactionQueue_validate_transaction`, a read): the
//   node checks the extrinsic against its newest state as its pool would, and takes nothing.
// - **Submission** (`submitTransaction`: `author_submitAndWatchExtrinsic`), which follows the extrinsic into a block and
//   to finality. It spends the coins and cannot be undone: nothing in this phase calls it but the tests, against a
//   stand-in node on 127.0.0.1.
//
// What crosses here is the proved, bound transaction, which every node sees once it is submitted: not a secret.
//
// Every wait here (the opening, a call, a submission) ends when the coroutine waiting is cancelled; the iOS wallet's
// waits do not. A submission whose connection ends before a status said the transaction was in a block ends at once
// with that reason (the app reports the outcome as unknown); the iOS wallet's waits for statuses that cannot come.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/Node.swift`.

package umbra.wallet

import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONNumber
import umbra.client.JSONValue

/** A refusal of the node, with its own words: `<method>: <message> (<data>)`, as the web wallet's `NodeRefusal`. */
class NodeRefusal(
    val method: String,
    val code: Long?,
    override val message: String?,
    val data: JSONValue?,
) : Exception(message) {
    val description: String
        get() {
            val detail = data?.let { " (${it.string ?: it.compactText})" } ?: ""
            return "$method: ${message ?: "refused"}$detail"
        }

    override fun toString(): String = description
}

/**
 * One JSON-RPC connection to a node over a WebSocket. Calls are answered in any order; a subscription's notifications
 * that arrive before its identifier is known are kept for it.
 *
 * The socket's events are read by a coroutine of the connection's own, until they end (after `closed`): close the
 * connection when done with it.
 */
class NodeConnection private constructor(private val socket: TopicSocket, private val url: String) {
    /** A call waiting for its answer: its method (for a refusal's words) and the answer to come. */
    private class Waiting(val method: String, val answer: CompletableDeferred<JSONValue>)

    private sealed class Opening {
        data object connecting : Opening()

        data object open : Opening()

        class failed(val error: Exception) : Opening()
    }

    private val lock = ReentrantLock()
    private var next = 1L
    private val waiting = HashMap<Long, Waiting>()
    private val subscriptions = HashMap<String, (JSONValue) -> Unit>()

    /** Notifications that arrived before their subscription's identifier was known. */
    private val early = ArrayList<Pair<String, JSONValue>>()
    private var closed: Exception? = null
    private var opening: Opening = Opening.connecting

    /** Completed when the socket opens, or with the error when it fails to: `opening` decides which, once. */
    private val openWaiter = CompletableDeferred<Unit>()

    /** Completed, with the error its calls fail with, when the connection ends: its socket closed, or `close`. */
    private val endWaiter = CompletableDeferred<Exception>()

    init {
        val events = socket.events
        readers.launch {
            for (event in events) {
                when (event) {
                    TopicSocketEvent.opened -> didOpen()
                    is TopicSocketEvent.message -> receive(event.text)
                    TopicSocketEvent.closed -> end("closed")
                }
            }
        }
    }

    companion object {
        /** Where each connection reads its socket's events, one at a time, as the Swift's unstructured task. */
        private val readers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /**
         * Opens a connection to the node at `url` (`ws://` or `wss://`); throws when it does not answer within
         * `timeoutSeconds` or cannot be reached. `socket` makes the WebSocket (OkHttp's by default).
         */
        suspend fun open(
            url: String,
            timeoutSeconds: Double = 15.0,
            socket: (URI) -> TopicSocket = { OkHttpTopicSocket(url = it) },
        ): NodeConnection {
            val address = try {
                URI(url)
            } catch (e: URISyntaxException) {
                null
            }
            if (address == null || !(address.scheme == "ws" || address.scheme == "wss")) {
                throw WalletError("the node at $url is unreachable: not a WebSocket address (ws:// or wss://)")
            }
            val connection = NodeConnection(socket(address), url)
            coroutineScope {
                val timer = launch {
                    delay(timeoutSeconds.seconds)
                    connection.openFailed(WalletError("the node at $url did not answer in ${jsSeconds(timeoutSeconds)} s"), close = true)
                }
                try {
                    connection.waitOpen()
                } catch (e: CancellationException) {
                    // Given up while it opened: the socket is not left behind.
                    connection.close()
                    throw e
                } finally {
                    timer.cancel()
                }
            }
            return connection
        }
    }

    private suspend fun waitOpen() {
        openWaiter.await()
    }

    private fun didOpen() {
        val first = lock.withLock {
            if (opening != Opening.connecting) return@withLock false
            opening = Opening.open
            true
        }
        if (first) openWaiter.complete(Unit)
    }

    private fun openFailed(error: Exception, close: Boolean) {
        val first = lock.withLock {
            if (opening != Opening.connecting) return@withLock false
            opening = Opening.failed(error)
            closed = closed ?: error
            true
        }
        if (close) socket.close()
        if (first) openWaiter.completeExceptionally(error)
    }

    /** The socket ended: the opening fails if it had not opened, and every call waiting fails. */
    private fun end(why: String) {
        openFailed(WalletError("the node at $url is unreachable"), close = false)
        val failing: List<CompletableDeferred<JSONValue>> = lock.withLock {
            val error = closed ?: WalletError("the connection to the node at $url $why")
            closed = error
            val all = waiting.values.map { it.answer }
            waiting.clear()
            all
        }
        val error = lock.withLock { closed!! }
        for (answer in failing) answer.completeExceptionally(error)
        endWaiter.complete(error)
    }

    private fun receive(text: String) {
        val m = runCatching { JSON.value(text) }.getOrNull() ?: return
        val id = m["id"]?.int
        if (id != null) {
            val entry = lock.withLock { waiting.remove(id) } ?: return
            val error = m["error"]
            if (error != null && !error.isNull) {
                entry.answer.completeExceptionally(
                    NodeRefusal(method = entry.method, code = error["code"]?.int, message = error["message"]?.string, data = error["data"]),
                )
            } else {
                entry.answer.complete(m["result"] ?: JSONValue.`null`)
            }
            return
        }
        val params = m["params"] ?: return
        val subscription = params["subscription"]?.let { subscriptionKey(it) } ?: return
        val result = params["result"] ?: JSONValue.`null`
        val handler: ((JSONValue) -> Unit)? = lock.withLock {
            val handler = subscriptions[subscription]
            if (handler == null) early.add(subscription to result)
            handler
        }
        handler?.invoke(result)
    }

    /** Calls `method` with `params` and gives its result; throws the node's refusal, or when the connection ends. */
    suspend fun call(method: String, params: List<JSONValue> = emptyList()): JSONValue {
        val answer = CompletableDeferred<JSONValue>()
        val id: Long = lock.withLock {
            if (closed != null) return@withLock null
            val id = next
            next += 1
            waiting[id] = Waiting(method, answer)
            id
        } ?: throw lock.withLock { closed!! }
        try {
            val request = JSONValue.`object`(
                listOf(
                    "jsonrpc" to JSONValue.string("2.0"),
                    "id" to JSONValue.number(JSONNumber(id)),
                    "method" to JSONValue.string(method),
                    "params" to JSONValue.array(params),
                ),
            )
            socket.send(request.compactText)
            return answer.await()
        } finally {
            // Answered, failed or given up: nothing waits for this identifier any more.
            lock.withLock { waiting.remove(id) }
        }
    }

    /** Calls a subscribing method and hands each of its notifications to `onResult`, those that came early first. */
    suspend fun subscribe(method: String, params: List<JSONValue>, onResult: (JSONValue) -> Unit) {
        val answer = call(method, params)
        val subscription = subscriptionKey(answer) ?: throw WalletError("$method: the node gave no subscription")
        val kept: List<JSONValue> = lock.withLock {
            subscriptions[subscription] = onResult
            val mine = early.filter { it.first == subscription }.map { it.second }
            early.removeAll { it.first == subscription }
            mine
        }
        for (result in kept) onResult(result)
    }

    /** Closes the connection; calls still waiting fail. */
    fun close() {
        val error = lock.withLock {
            val error = closed ?: WalletError("the connection to the node was closed")
            closed = error
            error
        }
        endWaiter.complete(error)
        socket.close()
    }

    /** Waits until the connection ends (its socket closed, or `close`), and gives the error its calls fail with. */
    internal suspend fun ended(): Exception = endWaiter.await()
}

/** A subscription's identifier as text, whether the node gave a string or a number (as JavaScript's `String(x)`). */
private fun subscriptionKey(value: JSONValue): String? = when (value) {
    is JSONValue.String -> value.value
    is JSONValue.Number -> value.value.text
    else -> null
}

/** Seconds as JavaScript writes `ms / 1000` in a template: `15`, `0.2`. */
private fun jsSeconds(seconds: Double): String =
    if (seconds == Math.rint(seconds)) seconds.toLong().toString() else JSONNumber(seconds).text

/** A block by its hash and height. */
data class BlockRef(val hash: String, val height: Long)

private suspend fun blockRef(node: NodeConnection, hash: String): BlockRef {
    val header = node.call("chain_getHeader", listOf(JSONValue.string(hash)))
    val number = header["number"]?.string
    val height = number?.let { (if (it.startsWith("0x")) it.drop(2) else it).toLongOrNull(16) }
        ?: throw WalletError("the node's header of $hash has no height")
    return BlockRef(hash = hash, height = height)
}

/** The chain's genesis block hash, hex without `0x`. */
suspend fun genesisHash(node: NodeConnection): String {
    val hash = node.call("chain_getBlockHash", listOf(JSONValue.number(JSONNumber(0))))
    val text = hash.string ?: throw WalletError("the node gave no genesis hash")
    return if (text.startsWith("0x")) text.drop(2) else text
}

/** The node's Zswap root after the block at `height`, 32 bytes little-endian; null when it has no block there yet. */
suspend fun zswapRootAt(node: NodeConnection, height: Long): ByteArray? {
    val hash = node.call("chain_getBlockHash", listOf(JSONValue.number(JSONNumber(height))))
    val text = hash.string ?: return null
    if (text.startsWith("0x") && text.drop(2).all { it == '0' }) return null
    val raw = node.call("midnight_zswapStateRoot", listOf(JSONValue.string(text)))
    val numbers = raw.array
    if (numbers == null || !numbers.all { (it.int ?: -1) >= 0 && (it.int ?: 256) < 256 }) {
        throw WalletError("the node's Zswap root is not a list of bytes")
    }
    val value = decodeCompact(ByteArray(numbers.size) { numbers[it].int!!.toByte() })
    if (value.size > 32 && (32 until value.size).any { value[it] != 0.toByte() }) {
        throw WalletError("the node's Zswap root is wider than 32 bytes")
    }
    return value.copyOf(32)
}

/**
 * One SCALE compact integer that is the whole of `bytes`, as its little-endian bytes (as the web wallet's
 * `decodeCompact`, which gives a bigint).
 */
fun decodeCompact(bytes: ByteArray): ByteArray {
    if (bytes.isEmpty()) throw WalletError("an empty SCALE integer")
    val first = bytes[0].toInt() and 0xff
    val mode = first and 3
    val length = if (mode == 0) 1 else if (mode == 1) 2 else if (mode == 2) 4 else 1 + (first ushr 2) + 4
    if (bytes.size != length) throw WalletError("a SCALE integer of $length bytes in ${bytes.size}")
    if (mode == 3) return bytes.copyOfRange(1, bytes.size)
    var value = 0u
    for ((i, b) in bytes.withIndex()) value = value or ((b.toUInt() and 0xffu) shl (8 * i))
    value = value shr 2
    return byteArrayOf(
        (value and 0xffu).toByte(),
        ((value shr 8) and 0xffu).toByte(),
        ((value shr 16) and 0xffu).toByte(),
        (value shr 24).toByte(),
    )
}

/** A non-negative integer of little-endian bytes in SCALE compact form, as the web wallet's `scaleCompact`. */
fun scaleCompact(littleEndian: ByteArray): ByteArray {
    var count = littleEndian.size
    while (count > 0 && littleEndian[count - 1] == 0.toByte()) count -= 1
    var le = littleEndian.copyOf(count)
    var small = 0uL
    if (le.size <= 4) for ((i, b) in le.withIndex()) small = small or ((b.toULong() and 0xffuL) shl (8 * i))
    if (le.size <= 4 && small < (1uL shl 30)) {
        if (small < (1uL shl 6)) return byteArrayOf((small shl 2).toByte())
        if (small < (1uL shl 14)) {
            val v = small shl 2 or 1uL
            return byteArrayOf((v and 0xffuL).toByte(), (v shr 8).toByte())
        }
        val v = small shl 2 or 2uL
        return byteArrayOf((v and 0xffuL).toByte(), ((v shr 8) and 0xffuL).toByte(), ((v shr 16) and 0xffuL).toByte(), (v shr 24).toByte())
    }
    if (le.size < 4) le = le.copyOf(4)
    // SCALE's compact form ends at 67 bytes; the Swift traps past it (its first byte would not fit in a byte).
    require(le.size - 4 < 64) { "a SCALE integer of ${le.size} bytes is past the compact form's 67" }
    return byteArrayOf(((le.size - 4) shl 2 or 3).toByte()) + le
}

/** `value` in SCALE compact form. */
fun scaleCompact(value: Long): ByteArray {
    // The Swift's `UInt64(value)` traps on a negative value.
    require(value >= 0) { "a negative SCALE integer: $value" }
    return scaleCompact(littleEndian = Bytes.littleEndian(value.toULong()))
}

/**
 * The unsigned extrinsic, version 4, of the call `pallet`.`call` with one byte-vector argument, `transaction`:
 * `compact(length) ‖ 4 ‖ pallet ‖ call ‖ compact(transaction's length) ‖ transaction`.
 */
fun unsignedExtrinsic(transaction: ByteArray, pallet: UByte, call: UByte): ByteArray {
    val body = byteArrayOf(4, pallet.toByte(), call.toByte()) + scaleCompact(transaction.size.toLong()) + transaction
    return scaleCompact(body.size.toLong()) + body
}

/** The unsigned extrinsic that carries `transaction`, with the indexes the node's metadata gives the call. */
suspend fun extrinsicFor(node: NodeConnection, transaction: ByteArray): ByteArray {
    val answer = node.call("state_getMetadata")
    val hex = answer.string ?: throw WalletError("the node gave no metadata")
    // The metadata (about 120 kB) decoded and the extrinsic's bytes made on the default dispatcher, not the caller's
    // thread (the app's main one), as the Swift runs them off the main actor.
    return withContext(Dispatchers.Default) {
        val metadata = decodeMetadata(Bytes.fromHex(if (hex.startsWith("0x")) hex.drop(2) else hex))
        val indexes = midnightTransactionCall(metadata)
        unsignedExtrinsic(transaction, pallet = indexes.pallet, call = indexes.call)
    }
}

/** The ledger's refusals a pool validation names, by their number in `sp_runtime`'s `InvalidTransaction`. */
internal val invalidTransactionNames = listOf(
    "Call", "Payment", "Future", "Stale", "BadProof", "AncientBirthBlock", "ExhaustsResources", "Custom", "BadMandatory",
    "MandatoryValidation", "BadSigner",
)
internal val unknownTransactionNames = listOf("CannotLookup", "NoUnsignedValidator", "Custom")

/**
 * The verdict of `TaggedTransactionQueue_validate_transaction`'s answer: null when the node would take it, or the
 * refusal in the runtime's words, as the web wallet writes it (`invalid: Payment`, `unknown: Custom 7`).
 */
fun verdictOf(answer: ByteArray): String? {
    fun byte(i: Int): Int? = if (i < answer.size) answer[i].toInt() and 0xff else null
    if (byte(0) == 0) return null
    val invalid = byte(1) == 0
    val names = if (invalid) invalidTransactionNames else unknownTransactionNames
    val name = byte(2)?.let { if (it < names.size) names[it] else null } ?: "error ${byte(2)?.toString() ?: "undefined"}"
    return "${if (invalid) "invalid" else "unknown"}: $name${if (name == "Custom") " ${byte(3)?.toString() ?: "undefined"}" else ""}"
}

/**
 * Asks the node whether its pool would take `transaction` now, at its best block; nothing is submitted. Returns null
 * when it would, or the refusal in the runtime's words.
 */
suspend fun nodeVerdict(node: NodeConnection, transaction: ByteArray): String? {
    val extrinsic = extrinsicFor(node, transaction)
    val at = node.call("chain_getBlockHash").string ?: throw WalletError("the node gave no best block")
    // The source (2: external, as a submission from outside), the extrinsic, the block validated at; in hex off the
    // caller's thread.
    val input = withContext(Dispatchers.Default) {
        "0x" + Bytes.hex(byteArrayOf(2) + extrinsic + Bytes.fromHex(if (at.startsWith("0x")) at.drop(2) else at, length = 32))
    }
    val answer = node.call(
        "state_call",
        listOf(JSONValue.string("TaggedTransactionQueue_validate_transaction"), JSONValue.string(input), JSONValue.string(at)),
    )
    val hex = answer.string ?: throw WalletError("the node's validation gave no answer")
    return verdictOf(answer = Bytes.fromHex(if (hex.startsWith("0x")) hex.drop(2) else hex))
}

/**
 * A submission followed: the block that took it and the finalized block, and when, in milliseconds from the
 * submission.
 */
data class Submission(
    val inBlock: BlockRef?,
    val finalized: BlockRef?,
    val toInBlockMs: Double?,
    val toFinalizedMs: Double?,
)

/** The state of one submission while its notifications arrive. */
private class Following {
    val lock = ReentrantLock()
    var done = false
    var inBlock: BlockRef? = null
    var toInBlockMs: Double? = null
    var timer: Job? = null

    /** Whether a status said the transaction was in a block (`inBlock` or `finalized`), even if it was retracted since. */
    var reachedBlock = false

    /** The submission's end, given once (the Swift's continuation). */
    val outcome = CompletableDeferred<Submission>()
}

/**
 * Submits `transaction` and follows it to finality. Throws the node's refusal (an invalid transaction is refused at
 * once and nothing is spent), or when the node drops it from its pool. A transaction in a block whose finality does
 * not come within `finalitySeconds` is returned with `finalized` null. When the connection ends after the node took the
 * submission and before a status said the transaction was in a block, this throws at once that the connection closed
 * before the transaction was in a block: whether it reaches one is not known (the iOS wallet waits on instead).
 */
suspend fun submitTransaction(
    node: NodeConnection,
    transaction: ByteArray,
    now: () -> Double = ::monotonicMilliseconds,
    onStatus: ((String) -> Unit)? = null,
    finalitySeconds: Double = 180.0,
): Submission {
    val extrinsic = extrinsicFor(node, transaction)
    val started = now()
    val f = Following()
    // The work the notifications start (the subscription, a block's height, the wait for finality) runs on the default
    // dispatcher, as the Swift's unstructured tasks; a child of the caller's job, cancelled when the submission ends.
    val work = Job(currentCoroutineContext()[Job])
    val scope = CoroutineScope(work + Dispatchers.Default)

    fun finish(finalized: BlockRef?) {
        val submission = f.lock.withLock {
            if (f.done) return@withLock null
            f.done = true
            f.timer?.cancel()
            Submission(
                inBlock = f.inBlock,
                finalized = finalized,
                toInBlockMs = f.toInBlockMs,
                toFinalizedMs = if (finalized == null) null else now() - started,
            )
        } ?: return
        f.outcome.complete(submission)
    }

    fun fail(error: Exception) {
        val first = f.lock.withLock {
            if (f.done) return@withLock false
            f.done = true
            f.timer?.cancel()
            true
        }
        if (first) f.outcome.completeExceptionally(error)
    }

    fun status(result: JSONValue) {
        if (f.lock.withLock { f.done }) return
        val name: String
        val value: JSONValue?
        when (result) {
            is JSONValue.String -> {
                name = result.value
                value = null
            }
            is JSONValue.Object -> {
                val first = result.value.firstOrNull()
                name = first?.first ?: "unknown"
                value = first?.second
            }
            else -> {
                name = "unknown"
                value = null
            }
        }
        onStatus?.invoke(name)
        val hash = value?.string
        if (name == "inBlock" && hash != null) {
            f.lock.withLock {
                f.toInBlockMs = now() - started
                f.reachedBlock = true
            }
            scope.launch {
                try {
                    val ref = blockRef(node, hash)
                    f.lock.withLock { f.inBlock = ref }
                    onStatus?.invoke("in block ${ref.height}")
                    f.lock.withLock {
                        if (f.timer == null) {
                            f.timer = scope.launch {
                                delay(finalitySeconds.seconds)
                                finish(null)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(e)
                }
            }
        } else if (name == "finalized" && hash != null) {
            f.lock.withLock { f.reachedBlock = true }
            scope.launch {
                try {
                    val ref = blockRef(node, hash)
                    f.lock.withLock { if (f.inBlock == null) f.inBlock = ref }
                    finish(ref)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(e)
                }
            }
        } else if (name == "retracted") {
            // No longer in a block: a connection that ends now gives the unknown outcome at once, as before "in block".
            f.lock.withLock {
                f.inBlock = null
                f.reachedBlock = false
            }
        } else if (name in listOf("invalid", "dropped", "usurped", "finalityTimeout")) {
            fail(WalletError("the node reports the transaction as $name"))
        }
    }

    try {
        scope.launch {
            try {
                node.subscribe("author_submitAndWatchExtrinsic", listOf(JSONValue.string("0x" + Bytes.hex(extrinsic)))) { status(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
                return@launch
            }
            // The node took the submission. Its connection ending before a status said the transaction was in a block,
            // no status can come any more and whether it reaches a block is not known: the submission ends at once. Every
            // status that came before the end was handled by then (the connection reads its socket in order). After "in
            // block", the iOS wallet's behaviour is kept: the wait for finality runs on.
            val end = node.ended()
            if (!f.lock.withLock { f.reachedBlock }) {
                fail(WalletError("${end.message ?: "the connection to the node closed"} before the transaction was in a block"))
            }
        }
        return f.outcome.await()
    } finally {
        work.cancel()
    }
}
