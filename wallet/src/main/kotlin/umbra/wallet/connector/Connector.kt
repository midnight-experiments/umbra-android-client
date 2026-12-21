// The DApp Connector API 4.1.0 as the app gives it to a dApp's page (spec 00099, Part 4), the parts with no web view in
// them: the web wallet's connector (`src/connector/`, `umbra-web-client`) ported where the app's bridge differs from its
// `postMessage` one.
//
// - **Errors** (`ConnectorError`): a code of the API and a reason, as the page receives them.
// - **Values** (`PageValue`): what crosses the bridge. A message of Android's bridge is JSON text, read with the client
//   library's `JSON` (`JSONValue`): strings, numbers, booleans, null, arrays and objects; the injected script writes a
//   byte array as `{"$bytes": base64}`, a big integer as `{"$bigint": decimal}` and `undefined` as
//   `{"$undefined": true}`, and reads the app's replies the same way.
// - **Calls** (`ConnectorCall`): a method of the API with its arguments, the refusals of the web wallet's bridge for one
//   that is malformed or names no method of the API.
// - **The gate** (`ConnectorGate`): every request belongs to one document of the page's main frame, its origin, the
//   wallet session and the network. The injected script says hello at document start and receives the document's
//   token; a call from a frame, from another origin, with an earlier document's token (a later hello, or a navigation
//   of the main frame, ended it) or after the session ended is refused.
// - **Approvals** (`ApprovalQueue`): one shown at a time, the others waiting in order; each is the user's choice alone.
//   Clearing the queue refuses every approval shown or waiting.
// - **Turns** (`TurnLock`, `DocumentLife`): the calls that build a transaction, and the asks for a page's key material,
//   one at a time; a holder still running from an ended document cannot free a later document's turn, and work queued
//   on the wallet reads whether its document ended.
// - **The dApps' addresses** (`dappAddressProblem`): `https`, or plain `http` for an address of this device or the local
//   network.
//
// The Swift's gate, approvals and turns live on the main actor; here each guards its state with a lock, so the app may
// call them from the WebView's thread or from a coroutine.
//
// Nothing here is secret: the page's values are the page's own, and nothing of the wallet's keys crosses.
// Ported from the iOS wallet's `Sources/UmbraWallet/Connector/Connector.swift`.

package umbra.wallet

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.client.swiftDescription
import java.net.URI
import java.net.URISyntaxException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A code of the DApp Connector API's errors. */
enum class ConnectorErrorCode(val rawValue: String) {
    internalError("InternalError"),
    rejected("Rejected"),
    invalidRequest("InvalidRequest"),
    permissionRejected("PermissionRejected"),
    disconnected("Disconnected"),
    insufficientFunds("InsufficientFunds"),
    ;

    companion object {
        /** The code of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): ConnectorErrorCode? = entries.firstOrNull { it.rawValue == rawValue }
    }
}

/** A refusal or a failure as the page receives it: the API's error with its code and reason. */
class ConnectorError(val code: ConnectorErrorCode, val reason: String) : Exception("${code.rawValue}: $reason") {
    val description: String get() = "${code.rawValue}: $reason"

    override fun toString(): String = description

    override fun equals(other: Any?): Boolean = other is ConnectorError && other.code == code && other.reason == reason

    override fun hashCode(): Int = 31 * code.hashCode() + reason.hashCode()
}

/** The wallet as the page lists it, and the API's method names. */
object ConnectorAPI {
    /** The version of `@midnightntwrk/dapp-connector-api` the wallet implements. */
    const val version = "4.1.0"

    /**
     * The wallet's own key in `window.midnight`: the example dApp's bundled web-wallet shim writes another key and
     * leaves this one in place.
     */
    const val key = "5b1f0c1e-4c2a-4f6e-9a3d-7e2b8c9d0a14"

    /** The wallet's reverse domain name: this repository's, where the iOS wallet gives its own. */
    const val rdns = "io.github.midnight-experiments.umbra-android-client"
    const val name = "UmbraDB PIR Wallet"

    /** The methods of a connected API. */
    val connectedMethods: List<String> = listOf(
        "getShieldedBalances", "getUnshieldedBalances", "getDustBalance", "getShieldedAddresses", "getUnshieldedAddress", "getDustAddress",
        "getTxHistory", "balanceUnsealedTransaction", "balanceSealedTransaction", "makeTransfer", "makeIntent", "signData",
        "submitTransaction", "getProvingProvider", "getConfiguration", "getConnectionStatus", "hintUsage",
    )

    /** A proving provider's methods, called with its handle first. */
    val provingMethods: List<String> = listOf("check", "prove")

    /** Every method a call can name. */
    val methods: List<String> = listOf("connect") + connectedMethods + provingMethods

    /** What the wallet may ask a dApp's key material provider for. */
    val keyMaterialCalls: List<String> = listOf("getZKIR", "getProverKey", "getVerifierKey")

    /** The methods the web wallet refuses as not implemented, refused here the same way. */
    val notImplemented: Set<String> = setOf("getUnshieldedBalances", "getTxHistory", "signData", "balanceSealedTransaction", "makeIntent")

    /** The wallet's reason for something it does not implement. */
    fun notImplementedReason(what: String): String = "$what is not implemented by this wallet yet"

    /** A handle the page names its key material provider with: a short text, as the web wallet's bridge takes it. */
    fun isHandle(text: String): Boolean =
        text.isNotEmpty() && text.length <= 64 && text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_.:-" }
}

// Values.

/**
 * A value crossing the bridge. Swift's cases are built as Swift writes them, `PageValue.string("…")`,
 * `PageValue.bytes(…)`, `PageValue.undefined`, …; the classes behind them are capitalized (`PageValue.String`,
 * `PageValue.Bigint`, …), as the client library's `JSONValue` does, since Kotlin does not let a nested class share its
 * name with the accessors (`string`, `bytes`).
 */
sealed class PageValue {
    data object Undefined : PageValue()

    data object Null : PageValue()

    data class Bool(val value: Boolean) : PageValue()

    /** A number: equal as Swift's `Double` is (`0.0` and `-0.0` equal, NaN equal to nothing). */
    class Number(val value: Double) : PageValue() {
        override fun equals(other: Any?): Boolean = other is Number && other.value == value

        override fun hashCode(): Int = (value + 0.0).hashCode()

        override fun toString(): kotlin.String = "Number(value=$value)"
    }

    data class String(val value: kotlin.String) : PageValue()

    /** A byte array, equal by its contents. */
    class Bytes(val value: ByteArray) : PageValue() {
        override fun equals(other: Any?): Boolean = other is Bytes && other.value.contentEquals(value)

        override fun hashCode(): Int = value.contentHashCode()

        override fun toString(): kotlin.String = "Bytes(value=${umbra.client.Bytes.hex(value)})"
    }

    /** A big integer, decimal, `-` before a negative one. */
    data class Bigint(val value: kotlin.String) : PageValue()

    data class Array(val value: List<PageValue>) : PageValue()

    data class Object(val value: Map<kotlin.String, PageValue>) : PageValue()

    /** The value as a reply carries it (JSON, which the injected script reads). */
    val reply: JSONValue
        get() = when (this) {
            Undefined -> JSONValue.`object`(listOf("\$undefined" to JSONValue.bool(true)))
            Null -> JSONValue.`null`
            is Bool -> JSONValue.bool(value)
            // JSON has no NaN or infinity: such a number is null, as `JSON.stringify` writes it.
            is Number -> if (value.isFinite()) JSONValue.number(JSONNumber(value)) else JSONValue.`null`
            is String -> JSONValue.string(value)
            is Bytes -> JSONValue.`object`(listOf("\$bytes" to JSONValue.string(Base64.getEncoder().encodeToString(value))))
            is Bigint -> JSONValue.`object`(listOf("\$bigint" to JSONValue.string(value)))
            is Array -> JSONValue.array(value.map { it.reply })
            is Object -> JSONValue.`object`(value.map { (key, item) -> key to item.reply })
        }

    val string: kotlin.String? get() = (this as? String)?.value

    val bytes: ByteArray? get() = (this as? Bytes)?.value

    /** The value of `key` in an object; null when absent or not an object (Swift's subscript). */
    operator fun get(key: kotlin.String): PageValue? = (this as? Object)?.value?.get(key)

    /** What a refusal names a value as, as the web wallet's `String(value)` does for the common cases. */
    val text: kotlin.String
        get() = when (this) {
            Undefined -> "undefined"
            Null -> "null"
            is Bool -> if (value) "true" else "false"
            is Number -> {
                val n = value
                val integral = !n.isNaN() && (n.isInfinite() || n == Math.floor(n))
                if (integral && Math.abs(n) < 1e15) n.toLong().toString() else swiftDescription(n)
            }
            is String -> value
            is Bytes -> "a byte array"
            is Bigint -> value
            is Array -> "an array"
            is Object -> "[object Object]"
        }

    companion object {
        val undefined: PageValue get() = Undefined

        val `null`: PageValue get() = Null

        fun bool(value: Boolean): PageValue = Bool(value)

        fun number(value: Double): PageValue = Number(value)

        fun string(value: kotlin.String): PageValue = String(value)

        fun bytes(value: ByteArray): PageValue = Bytes(value)

        fun bigint(value: kotlin.String): PageValue = Bigint(value)

        fun array(value: List<PageValue>): PageValue = Array(value)

        fun `object`(value: Map<kotlin.String, PageValue>): PageValue = Object(value)

        /**
         * The value of a message's body (its JSON, read with `JSON`); null for a shape the bridge does not carry. No
         * value at all (Kotlin's `null`) is `undefined`, as a missing value is in Swift.
         */
        fun of(any: JSONValue?): PageValue? {
            if (any == null) return Undefined
            return when (any) {
                is JSONValue.Null -> Null
                is JSONValue.Bool -> Bool(any.value)
                is JSONValue.Number -> Number(any.value.double)
                is JSONValue.String -> String(any.value)
                is JSONValue.Array -> {
                    val out = ArrayList<PageValue>(any.value.size)
                    for (item in any.value) out.add(of(item) ?: return null)
                    Array(out.toList())
                }
                is JSONValue.Object -> {
                    // A key written twice holds its last value, as `JSON.parse` keeps it.
                    val d = LinkedHashMap<kotlin.String, JSONValue>()
                    for ((key, item) in any.value) d[key] = item
                    if (d.size == 1) {
                        (d["\$bytes"] as? JSONValue.String)?.let { text -> return base64(text.value)?.let { Bytes(it) } }
                        (d["\$bigint"] as? JSONValue.String)?.let { text -> return if (isInteger(text.value)) Bigint(text.value) else null }
                        if (d.containsKey("\$undefined")) return Undefined
                    }
                    val out = LinkedHashMap<kotlin.String, PageValue>()
                    for ((key, item) in d) out[key] = of(item) ?: return null
                    Object(out)
                }
            }
        }

        /** Base64 as Foundation's `Data(base64Encoded:)` reads it: padded, nothing else in it; null otherwise. */
        private fun base64(text: kotlin.String): ByteArray? {
            if (text.length % 4 != 0) return null
            return try {
                Base64.getDecoder().decode(text)
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        private fun isInteger(text: kotlin.String): Boolean {
            val digits = if (text.startsWith("-")) text.drop(1) else text
            return digits.isNotEmpty() && digits.length <= 100 && digits.all { it in '0'..'9' }
        }
    }
}

/**
 * The reply a call's promise settles with: `{"ok": true, "value": …}` or `{"ok": false, "error": {code, reason}}`. A
 * failure that is not a `ConnectorError` (Swift's `Result` holds no other) is answered as `connectorError` reads it.
 */
fun connectorReply(result: Result<PageValue>): JSONValue {
    val value = result.getOrNull()
    if (value != null) return JSONValue.`object`(listOf("ok" to JSONValue.bool(true), "value" to value.reply))
    val error = connectorError(result.exceptionOrNull() ?: ConnectorError(ConnectorErrorCode.internalError, "no result"))
    return JSONValue.`object`(
        listOf(
            "ok" to JSONValue.bool(false),
            "error" to JSONValue.`object`(listOf("code" to JSONValue.string(error.code.rawValue), "reason" to JSONValue.string(error.reason))),
        ),
    )
}

// Calls.

/** A call of the page: the document's token, a method of the API and its arguments. */
data class ConnectorCall(
    val token: String,
    val method: String,
    val args: List<PageValue>,
) {
    /** The argument at `i`, `undefined` past the end, as a function's missing argument is. */
    fun arg(i: Int): PageValue = if (i >= 0 && i < args.size) args[i] else PageValue.Undefined

    companion object {
        /**
         * Reads a message's body, refusing in the web wallet's bridge's words a call with no method name or no array of
         * arguments, and one naming no method of the API.
         */
        fun read(body: JSONValue): ConnectorCall {
            val o = (PageValue.of(body) as? PageValue.Object)?.value
            val token = o?.get("token")?.string
            val method = o?.get("method")?.string
            val args = (o?.get("args") as? PageValue.Array)?.value
            if (token == null || method == null || args == null) {
                throw ConnectorError(ConnectorErrorCode.invalidRequest, "a malformed call: it needs a method name and an array of arguments")
            }
            if (!ConnectorAPI.methods.contains(method)) {
                throw ConnectorError(ConnectorErrorCode.invalidRequest, "$method is not a method of the DApp Connector API")
            }
            return ConnectorCall(token = token, method = method, args = args)
        }
    }
}

// The gate.

/** The document a page's calls belong to: its token, its origin, and the connection it made, if any. */
data class ConnectorDocument(val token: String, val origin: String)

/**
 * Which document of the page's main frame the wallet answers (see the file's description). A document's script says
 * hello at its start, and the latest hello's document is the one answered: a hello ends the document before it. A
 * navigation of the main frame that commits ends the document it left, unless the new document said hello first (the
 * two reach the app in either order); one that fails leaves it. A navigation is any key the app names it by (Swift's
 * `AnyHashable`). Swift's main actor, where the web view's delegate calls reach it: here a lock, as the WebView's
 * callbacks and the app's coroutines reach it.
 */
class ConnectorGate(private val makeToken: () -> String = { UUID.randomUUID().toString() }) {
    /** A hello's answer: the document's token, and whether it ended the document answered before. */
    data class Hello(val token: String, val replaced: Boolean)

    private val lock = ReentrantLock()

    var document: ConnectorDocument? = null
        get() = lock.withLock { field }
        private set

    /** Why calls are refused once the session ended. */
    var ended: String? = null
        get() = lock.withLock { field }
        private set

    /**
     * The token of the document each navigation under way started from, by navigation (several can overlap: a new one
     * can start before the one it replaces is reported failed).
     */
    private val leaving = HashMap<Any, String>()

    /** A navigation of the main frame starts. */
    fun navigationStarted(navigation: Any) {
        lock.withLock {
            val token = document?.token
            if (token != null) leaving[navigation] = token
        }
    }

    /**
     * A navigation committed (a new document replaced the one it left) or failed. Returns whether the document answered
     * until now ended.
     */
    fun navigationEnded(navigation: Any, committed: Boolean): Boolean {
        lock.withLock {
            val from = leaving.remove(navigation)
            val d = document
            if (!committed || d == null || d.token != from) return false
            document = null
            return true
        }
    }

    /** Ends every document for good: the modal closed, the wallet logged out, or its network changed. */
    fun end(reason: String) {
        lock.withLock {
            ended = reason
            document = null
            leaving.clear()
        }
    }

    /**
     * A document's hello, from the main frame of an `http` or `https` origin: its token. Says whether it ended the
     * document answered before.
     */
    fun hello(origin: String, isMainFrame: Boolean): Hello = lock.withLock {
        ended?.let { throw ConnectorError(ConnectorErrorCode.disconnected, it) }
        if (!isMainFrame) throw ConnectorError(ConnectorErrorCode.invalidRequest, "the wallet answers the page's main frame only")
        if (!(origin.startsWith("https://") || origin.startsWith("http://"))) {
            throw ConnectorError(ConnectorErrorCode.invalidRequest, "the wallet answers http and https pages only, not $origin")
        }
        val replaced = document != null
        val d = ConnectorDocument(token = makeToken(), origin = origin)
        document = d
        Hello(token = d.token, replaced = replaced)
    }

    /**
     * The document a call belongs to; refused from a frame, from another origin, with another document's token, or once
     * the session ended.
     */
    fun admit(token: String, origin: String, isMainFrame: Boolean): ConnectorDocument = lock.withLock {
        ended?.let { throw ConnectorError(ConnectorErrorCode.disconnected, it) }
        if (!isMainFrame) throw ConnectorError(ConnectorErrorCode.invalidRequest, "the wallet answers the page's main frame only")
        val d = document
        if (d == null || d.token != token) {
            throw ConnectorError(ConnectorErrorCode.disconnected, "the page loaded again or moved since this call's connection was made: connect again")
        }
        if (d.origin != origin) {
            throw ConnectorError(ConnectorErrorCode.invalidRequest, "the call comes from $origin, not from ${d.origin}, the page the wallet answers")
        }
        d
    }
}

/**
 * The origin of a page as `window.origin` writes it: `scheme://host`, with the port when it is not the scheme's. A port
 * of 0 or below is none (WebKit gives 0, Android's `Uri.getPort()` gives −1).
 */
fun pageOrigin(scheme: String, host: String, port: Int): String {
    val defaultPort = if (scheme == "https") 443 else if (scheme == "http") 80 else 0
    val shownHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
    return if (port <= 0 || port == defaultPort) "$scheme://$shownHost" else "$scheme://$shownHost:$port"
}

// Approvals.

/** What a call asks the user to approve: the page's origin, and what the call does in a few lines. */
data class ApprovalRequest(
    val origin: String,
    val title: String,
    val lines: List<String>,
    /** Made with the request (Swift's `Identifiable`). */
    val id: UUID = UUID.randomUUID(),
)

/**
 * The approvals of a page's calls: queued, the first shown, each resolved by the user's choice alone. Swift's
 * `@Published` `head` and `behind` are `shown`, a flow the screen collects, and read as properties too.
 */
class ApprovalQueue {
    /** The approval on the screen and how many wait behind it, at one moment. */
    data class Shown(val head: ApprovalRequest? = null, val behind: Int = 0)

    private class Waiting(val request: ApprovalRequest, val continuation: CancellableContinuation<Boolean>)

    private val lock = ReentrantLock()
    private val waiting = ArrayList<Waiting>()
    private val state = MutableStateFlow(Shown())

    /** The approval on the screen and those behind it, changed with every approval asked, decided, dropped or cleared. */
    val shown: StateFlow<Shown> = state.asStateFlow()

    /** The approval on the screen. */
    val head: ApprovalRequest? get() = state.value.head

    /** Approvals waiting behind it. */
    val behind: Int get() = state.value.behind

    /**
     * The user's choice: true to approve. Throws the error given to `clear` when the approvals are cleared. A caller
     * cancelled while it waits takes its approval off the screen and ends with Kotlin's `CancellationException` (the
     * Swift's ends with `ConnectorError(.disconnected)`, as a Swift task's cancellation throws nothing by itself).
     */
    suspend fun ask(request: ApprovalRequest): Boolean = suspendCancellableCoroutine { continuation ->
        val entry = Waiting(request, continuation)
        lock.withLock {
            waiting.add(entry)
            show()
        }
        continuation.invokeOnCancellation { drop(entry) }
    }

    /** The user's choice on the approval shown; ignored when `id` is not the one shown. */
    fun decide(id: UUID, approve: Boolean) {
        val first = lock.withLock {
            val first = waiting.firstOrNull()
            if (first == null || first.request.id != id) return
            waiting.removeAt(0)
            show()
            first
        }
        first.continuation.resume(approve)
    }

    /** Refuses every approval shown or waiting with `error`, and shows nothing. */
    fun clear(error: ConnectorError) {
        val all = lock.withLock {
            val all = waiting.toList()
            waiting.clear()
            show()
            all
        }
        for (w in all) w.continuation.resumeWithException(error)
    }

    /** A caller cancelled while waiting: its approval leaves the queue (its continuation, cancelled, takes no answer). */
    private fun drop(entry: Waiting) {
        lock.withLock {
            if (!waiting.remove(entry)) return
            show()
        }
    }

    /** Called with the lock held. */
    private fun show() {
        state.value = Shown(head = waiting.firstOrNull()?.request, behind = maxOf(0, waiting.size - 1))
    }
}

// Turns.

/**
 * One holder at a time, in the order asked. `take` gives a ticket that `give` takes back. `reset` (the document ended)
 * refuses those waiting and frees the turn; a ticket of before it gives nothing back, so a holder still running from
 * an ended document cannot free the turn a later document took. A caller cancelled while it waits leaves the queue, and
 * a turn handed to it as it was cancelled goes on to the next (a Swift task waits on, cancelled or not).
 */
class TurnLock {
    private class Waiter {
        val handed = CompletableDeferred<Long>()

        /** The ticket handed to it, set with the lock held. */
        var ticket: Long? = null
    }

    private val lock = ReentrantLock()
    private var held = false
    private var generation = 0L
    private val waiting = ArrayDeque<Waiter>()

    /** Those waiting for the turn. */
    val queued: Int get() = lock.withLock { waiting.size }

    suspend fun take(): Long {
        val waiter = lock.withLock {
            if (!held) {
                held = true
                return generation
            }
            Waiter().also { waiting.addLast(it) }
        }
        try {
            return waiter.handed.await()
        } catch (e: CancellationException) {
            // Out of the queue, or, if the turn was handed to it meanwhile, the turn handed on.
            val ticket = lock.withLock { if (waiting.remove(waiter)) null else waiter.ticket }
            if (ticket != null) give(ticket)
            throw e
        }
    }

    /** Hands the turn of `ticket` to the next waiting, or frees it; nothing for a ticket of before a reset. */
    fun give(ticket: Long) {
        val (next, current) = lock.withLock {
            if (ticket != generation) return
            val next = waiting.removeFirstOrNull()
            if (next == null) {
                held = false
                return
            }
            next.ticket = generation
            next to generation
        }
        next.handed.complete(current)
    }

    /** The document ended: those waiting are refused with `error`, and the turn is free. */
    fun reset(error: ConnectorError) {
        val all = lock.withLock {
            generation += 1
            held = false
            val all = waiting.toList()
            waiting.clear()
            all
        }
        for (w in all) w.handed.completeExceptionally(error)
    }
}

/** Whether a document's calls may still act, as work queued on the wallet reads it: ended once, with its document. */
class DocumentLife {
    private val over = AtomicBoolean(false)

    val ended: Boolean get() = over.get()

    fun end() {
        over.set(true)
    }
}

// The dApps' addresses.

/**
 * Why `text` cannot be added to the list of dApps, or null: an `https` address, or plain `http` for a local one (this
 * device, a private network's address, a `.local` name), with a host and nothing else around it. Read as Foundation's
 * `URLComponents` reads it for these: a host as written (an IPv6 one in its brackets), a port of digits only.
 */
fun dappAddressProblem(text: String): String? {
    val t = trimmingWhitespacesAndNewlines(text)
    if (t.isEmpty()) return "an address is needed"
    val url = try {
        URI(t)
    } catch (e: URISyntaxException) {
        null
    }
    val scheme = url?.scheme?.lowercase()
    val authority = url?.rawAuthority?.let { authorityParts(it) }
    if (scheme == null || authority == null || authority.host.isEmpty()) return "not an address with a scheme and a host"
    if (authority.userInfo != null) return "an address with a user name or a password is not taken"
    return when (scheme) {
        "https" -> null
        "http" -> if (isLocalHost(authority.host)) null else "plain http is for a local address only (this device or the local network): use https"
        else -> "an address starts with https:// (or http:// for a local one), not $scheme://"
    }
}

/** An address's authority: what comes before its `@`, if anything, and its host; null when its port is not digits. */
private class AuthorityParts(val userInfo: String?, val host: String)

private fun authorityParts(raw: String): AuthorityParts? {
    val at = raw.lastIndexOf('@')
    val userInfo = if (at >= 0) raw.substring(0, at) else null
    val hostPort = raw.substring(at + 1)
    val host: String
    val rest: String
    if (hostPort.startsWith("[")) {
        val end = hostPort.indexOf(']')
        if (end < 0) return null
        host = hostPort.substring(0, end + 1)
        rest = hostPort.substring(end + 1)
    } else {
        val colon = hostPort.indexOf(':')
        host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
        rest = if (colon >= 0) hostPort.substring(colon) else ""
    }
    if (rest.isNotEmpty() && !(rest.startsWith(":") && rest.drop(1).all { it in '0'..'9' })) return null
    return AuthorityParts(userInfo, host)
}

/**
 * Whether `host` names this device or an address of a local network: `localhost`, a `.local` name, a loopback,
 * private or link-local IPv4 address, or a loopback, unique local or link-local IPv6 address.
 */
fun isLocalHost(host: String): Boolean {
    val h = host.lowercase().trim('[', ']')
    if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local")) return true
    val parts = h.split(".")
    if (parts.size == 4) {
        val b = parts.mapNotNull { asciiUnsigned(it, radix = 10, max = 255) }
        if (b.size == 4) {
            return when {
                b[0] == 127 || b[0] == 10 -> true
                b[0] == 192 && b[1] == 168 -> true
                b[0] == 169 && b[1] == 254 -> true
                b[0] == 172 && b[1] in 16..31 -> true
                else -> false
            }
        }
    }
    if (h.contains(":")) {
        if (h == "::1") return true
        val first = h.split(":").firstOrNull { it.isNotEmpty() }?.let { asciiUnsigned(it, radix = 16, max = 0xffff) } ?: 0
        return (first and 0xfe00) == 0xfc00 || (first and 0xffc0) == 0xfe80
    }
    return false
}

/**
 * An unsigned integer of ASCII digits in `radix` up to `max`, as Swift's `UInt8(_:)` reads one: a `+` before it
 * allowed, and a `-` before a zero.
 */
private fun asciiUnsigned(text: String, radix: Int, max: Int): Int? {
    val negative = text.startsWith("-")
    val digits = if (negative || text.startsWith("+")) text.drop(1) else text
    if (digits.isEmpty()) return null
    var value = 0
    for (c in digits) {
        val d = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'z' -> c - 'a' + 10
            in 'A'..'Z' -> c - 'A' + 10
            else -> return null
        }
        if (d >= radix) return null
        value = value * radix + d
        if (value > max) return null
    }
    return if (negative && value != 0) null else value
}

// Bech32m.

/** `bytes` in Bech32m (BIP-350) under `prefix`, with no length limit, as the web wallet's `@scure/base` writes a key. */
fun bech32mEncode(prefix: String, bytes: ByteArray): String {
    val charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    val values = ArrayList<Int>()
    var accumulator = 0
    var bits = 0
    for (b in bytes) {
        accumulator = ((accumulator shl 8) or (b.toInt() and 0xff)) and 0xfff
        bits += 8
        while (bits >= 5) {
            bits -= 5
            values.add((accumulator ushr bits) and 31)
        }
    }
    if (bits > 0) values.add((accumulator shl (5 - bits)) and 31)
    val p = prefix.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xff }
    val expanded = p.map { it ushr 5 } + listOf(0) + p.map { it and 31 }
    fun polymod(values: List<Int>): Int {
        val generator = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if (((top ushr i) and 1) == 1) chk = chk xor generator[i]
        }
        return chk
    }
    val mod = polymod(expanded + values + listOf(0, 0, 0, 0, 0, 0)) xor 0x2bc830a3
    val checksum = (0 until 6).map { (mod ushr (5 * (5 - it))) and 31 }
    return prefix + "1" + (values + checksum).map { charset[it] }.joinToString("")
}
