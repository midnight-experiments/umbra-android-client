// The wallet's requests to `mod-unshielded` of an UmbraDB server: the outputs of one address, by two routes. Ported from
// the web wallet's `src/net/unshielded.ts`.
//
// - `GET /unshielded/outputs?address=mn_addr_…&cursor=…&limit=…`: every output of the address, spent or not, in creation
//   order.
// - `GET /unshielded/changes?address=mn_addr_…&since=H&cursor=…&limit=…`: the address's outputs created or spent above
//   height `since`. An output created and spent above it comes twice in one pass, the same row both times.
//
// Both answer `{ height, hash, outputs, nextCursor }`: the committed height and block hash the answer was read at, a
// page of rows, and the cursor of the next page (null on the last).
//
// - An address is the unshielded address as the wallet writes it for the network: Bech32m text over the owner's 32
//   bytes, `mn_addr1…` on Mainnet and `mn_addr_<network>1…` elsewhere, in lower case. A request's `address`, the topic's
//   filter and a message's `address` are this text; the server refuses hex and another network's address.
// - Other bytes (an intent hash, a token type, a block hash) are `0x` lower-case hex; the wallet holds hex without the
//   `0x`. A height and a value are digits in a string (a number is taken too); a value is at most 2^128 − 1 and is held
//   as decimal text.
//
// Unlike the private-sync routes, these name the wallet's address: an unshielded address is public on chain, and the
// server sees which address a wallet asks for. A wallet reads them only when it was opened to
// (`WalletOptions.unshielded`). What the meter keeps of a request names neither the address nor a cursor.
// Ported from the iOS wallet's `Sources/UmbraWallet/Net/UnshieldedClient.swift`.

package umbra.wallet

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.RouteAnswerError
import umbra.client.Unsigned128
import umbra.client.prefixCharacters
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/** The module's name, as a server's configuration and its messages write it. */
const val unshieldedModule = "mod-unshielded"

/** The area the module's routes and topic are served under: `/unshielded/…`, `unshielded.changes`. */
const val unshieldedArea = "unshielded"

/**
 * The most rows the server gives in a page. A read of a whole list asks for it: a request with no limit gets a short
 * page.
 */
const val unshieldedPageLimit = 1_000L

/** The topic of each block's changes, filtered by address. */
const val unshieldedTopic = "unshielded.changes"

/** The NIGHT token type: 32 zero bytes. */
val nightTokenType: String = "0".repeat(64)

/** One unshielded output as the routes give it. */
@Serializable
data class UnshieldedRow(
    /** 32 bytes, hex. With `outputNo`, the output's identity: a row replaces the wallet's copy of the same two. */
    val intentHash: String,
    val outputNo: Long,
    /** 32 bytes, hex. */
    val tokenType: String,
    /** In the token's smallest unit, decimal, at most 2^128 − 1. */
    val value: String,
    /** The block that created it, and the transaction's index in it. */
    val height: Long,
    val txIndex: Long,
    /** The creating block's time, ISO 8601; null for a row a topic's frame brought, which carries none. */
    val blockTime: String?,
    /** The block that spent it and the transaction's index in it; both null while unspent. */
    val spentHeight: Long?,
    val spentTxIndex: Long?,
    /**
     * Whether its NIGHT already generates Dust (its nonce is in the ledger's generation index); null where the server
     * gives null (it does not run `core-dust-generations`) or nothing, and in a row stored before the wallet kept it.
     * A dApp's fee allowance counts NIGHT that generates as 0 (spec 00105, Decisions 10 and 11).
     */
    val registeredForDustGeneration: Boolean? = null,
) {
    /** An output's name in the wallet: its intent hash and output number. */
    val key: String get() = "$intentHash/$outputNo"
}

/**
 * A row of a topic's message: the output, and the index of the transaction that created or spent it in the frame's
 * block.
 */
data class UnshieldedChange(
    val intentHash: String,
    val outputNo: Long,
    val tokenType: String,
    val value: String,
    val txIndex: Long,
    /** Given only by a server whose messages carry whole rows. */
    val blockTime: String?,
    /** As a row's. */
    val registeredForDustGeneration: Boolean? = null,
) {
    val key: String get() = "$intentHash/$outputNo"
}

/** A message of `unshielded.changes`: one address's changes of one block. */
data class UnshieldedChanges(
    /** The address as the server writes it: Bech32m text of the network. */
    val address: String,
    /**
     * The block held more changes of the address than a message carries (256): no rows, the wallet reads `changes`.
     * The server sends the field only when it is true.
     */
    val incompleteResponse: Boolean,
    val spent: List<UnshieldedChange>,
    val created: List<UnshieldedChange>,
)

/** One page of a route's answer. */
data class UnshieldedPage(
    val height: Long,
    /** The block hash at `height`, hex. */
    val hash: String,
    val outputs: List<UnshieldedRow>,
    val nextCursor: String?,
)

/** The server does not serve `mod-unshielded`: its routes answer `404`. */
class UnshieldedNotServed(val path: String) : Exception() {
    val description: String get() = "the server does not serve $unshieldedModule ($path answered 404)"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * `changes` refused (`400`, code `since-above-height`, of kind `out-of-range`): `since` is above the server's committed
 * height.
 */
class SinceAhead(val since: Long, override val message: String) : Exception(message) {
    val description: String
        get() = "the server has not reached height $since, the height the wallet's unshielded outputs are synced to" +
            (if (message.isEmpty()) "" else ": $message")

    override fun toString(): String = description
}

/** The largest integer a JSON number holds exactly, as the web wallet's reader bounds a height. */
private const val largestSafeInteger: Long = 9_007_199_254_740_991L

private fun isDigits(text: String): Boolean = text.isNotEmpty() && text.all { it in '0'..'9' }

/** `0x` lower-case hex of 32 bytes, as the wallet holds it: without the `0x`. Null for anything else. */
internal fun unshieldedHex32(value: JSONValue?): String? {
    val text = value?.string ?: return null
    if (!text.startsWith("0x")) return null
    val hex = text.substring(2)
    return if (Bytes.isLowerHex(hex, bytes = 32)) hex else null
}

/** A non-negative integer given as a decimal string or a number, within what a JSON number holds exactly. */
internal fun unshieldedInteger(value: JSONValue?): Long? {
    if (value == null) return null
    val n: Long? = when (value) {
        is JSONValue.Number -> value.value.safeInteger
        // Digits are one byte each in UTF-8: 16 of them are at most 16 bytes.
        is JSONValue.String -> if (isDigits(value.value) && value.value.length <= 16) value.value.toLong() else null
        else -> null
    }
    if (n == null || n < 0 || n > largestSafeInteger) return null
    return n
}

/**
 * A non-negative integer of at most 2^128 − 1, given as a decimal string or a number: as decimal text with no leading
 * zero.
 */
internal fun unshieldedAmount(value: JSONValue?): String? {
    if (value == null) return null
    return when (value) {
        is JSONValue.String -> Unsigned128.decimal(value.value)?.description
        is JSONValue.Number -> value.value.safeInteger?.let { if (it >= 0) it.toString() else null }
        else -> null
    }
}

/** A field read by `nullable`: its value, null when the field was absent or null. */
private class Taken<T>(val value: T?)

/** A field that may be absent or null: `Taken(null)` then, `Taken(value)` when `read` takes it, null when it does not. */
private fun <T> nullable(value: JSONValue?, read: (JSONValue?) -> T?): Taken<T>? {
    if (value == null || value.isNull) return Taken(null)
    val taken = read(value) ?: return null
    return Taken(taken)
}

/**
 * An unshielded address as text: `mn_addr`, the name of a network after `_` (none for Mainnet), `1`, and Bech32's
 * lower-case characters. Bech32's characters hold no `1`, so the last `1` of the text is the separator.
 */
internal fun isUnshieldedAddressText(text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xff }
    val split = bytes.lastIndexOf('1'.code)
    if (split < 0) return false
    val head = bytes.subList(0, split)
    val data = bytes.subList(split + 1, bytes.size)
    val prefix = "mn_addr".map { it.code }
    if (head.size < prefix.size || head.subList(0, prefix.size) != prefix) return false
    val network = head.subList(prefix.size, head.size)
    if (network.isNotEmpty()) {
        val name = network.subList(1, network.size)
        val allowed = { c: Int -> c in 'a'.code..'z'.code || c in '0'.code..'9'.code || c == '-'.code }
        if (network[0] != '_'.code || name.isEmpty() || !name.all(allowed)) return false
    }
    val bech32 = "qpzry9x8gf2tvdw0s3jn54khce6mua7l".map { it.code }.toSet()
    return data.isNotEmpty() && data.all { it in bech32 }
}

/** `registeredForDustGeneration` as a row keeps it: a boolean, or null for null or no field; null `Taken` for another value. */
private fun generates(value: JSONValue?): Taken<Boolean>? = nullable(value) { it?.bool }

/** A row of a route's answer; null for one that is not of the routes' shape. */
fun readUnshieldedRow(value: JSONValue): UnshieldedRow? {
    if (value.members == null) return null
    val intentHash = unshieldedHex32(value["intentHash"]) ?: return null
    val outputNo = unshieldedInteger(value["outputNo"]) ?: return null
    val tokenType = unshieldedHex32(value["tokenType"]) ?: return null
    val amount = unshieldedAmount(value["value"]) ?: return null
    val height = unshieldedInteger(value["height"]) ?: return null
    val txIndex = unshieldedInteger(value["txIndex"]) ?: return null
    val blockTime = nullable(value["blockTime"]) { it?.string } ?: return null
    val spentHeight = nullable(value["spentHeight"], ::unshieldedInteger) ?: return null
    val spentTxIndex = nullable(value["spentTxIndex"], ::unshieldedInteger) ?: return null
    val registered = generates(value["registeredForDustGeneration"]) ?: return null
    // Spent at a height and at an index, or at neither; never before it was created.
    if ((spentHeight.value == null) != (spentTxIndex.value == null)) return null
    val spent = spentHeight.value
    if (spent != null && spent < height) return null
    return UnshieldedRow(
        intentHash = intentHash, outputNo = outputNo, tokenType = tokenType, value = amount, height = height, txIndex = txIndex,
        blockTime = blockTime.value, spentHeight = spentHeight.value, spentTxIndex = spentTxIndex.value,
        registeredForDustGeneration = registered.value,
    )
}

private fun readUnshieldedChange(value: JSONValue): UnshieldedChange? {
    if (value.members == null) return null
    val intentHash = unshieldedHex32(value["intentHash"]) ?: return null
    val outputNo = unshieldedInteger(value["outputNo"]) ?: return null
    val tokenType = unshieldedHex32(value["tokenType"]) ?: return null
    val amount = unshieldedAmount(value["value"]) ?: return null
    val txIndex = unshieldedInteger(value["txIndex"]) ?: return null
    val blockTime = nullable(value["blockTime"]) { it?.string } ?: return null
    val registered = generates(value["registeredForDustGeneration"]) ?: return null
    return UnshieldedChange(
        intentHash = intentHash, outputNo = outputNo, tokenType = tokenType, value = amount, txIndex = txIndex, blockTime = blockTime.value,
        registeredForDustGeneration = registered.value,
    )
}

/** A message's value of `unshielded.changes`; null for one that is not of the topic's shape. */
fun readUnshieldedChanges(value: JSONValue): UnshieldedChanges? {
    if (value.members == null) return null
    val address = value["address"]?.string ?: return null
    if (!isUnshieldedAddressText(address)) return null
    // The field is in a message only when it is true.
    val given = value["incompleteResponse"]
    val incomplete = if (given != null) given.bool ?: return null else false
    val spentList = value["spent"]?.array ?: return null
    val createdList = value["created"]?.array ?: return null
    val spent = ArrayList<UnshieldedChange>()
    val created = ArrayList<UnshieldedChange>()
    for (item in spentList) spent.add(readUnshieldedChange(item) ?: return null)
    for (item in createdList) created.add(readUnshieldedChange(item) ?: return null)
    return UnshieldedChanges(address = address, incompleteResponse = incomplete, spent = spent.toList(), created = created.toList())
}

private const val hexDigits = "0123456789ABCDEF"

/** A query parameter's value, every byte outside the unreserved set written `%XX`. */
private fun queryValue(text: String): String {
    val out = StringBuilder()
    for (byte in text.toByteArray(Charsets.UTF_8)) {
        val v = byte.toInt() and 0xff
        val c = v.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '.' || c == '_' || c == '~') {
            out.append(c)
        } else {
            out.append('%').append(hexDigits[v shr 4]).append(hexDigits[v and 15])
        }
    }
    return out.toString()
}

/** The requests to `mod-unshielded`. */
class UnshieldedClient(
    base: String,
    private val transport: HTTPTransport,
    private val meter: Meter? = null,
) {
    private val base: String = base.trimEnd('/')

    /** A page of every output of `address` (Bech32m text of the server's network), in creation order. */
    suspend fun outputs(address: String, cursor: String? = null, limit: Long? = null): UnshieldedPage =
        page("outputs", address = address, since = null, cursor = cursor, limit = limit)

    /** A page of the outputs of `address` created or spent above height `since`. */
    suspend fun changes(address: String, since: Long, cursor: String? = null, limit: Long? = null): UnshieldedPage =
        page("changes", address = address, since = since, cursor = cursor, limit = limit)

    /** Sends the request, again after a failure to reach the server: twice at most. */
    private suspend fun send(url: URI): HTTPResponse {
        var attempt = 0
        while (true) {
            try {
                return transport.send(HTTPRequest(method = "GET", url = url, headers = emptyMap(), body = null))
            } catch (e: IOException) {
                // A request of a cancelled coroutine is not sent again.
                currentCoroutineContext().ensureActive()
                // A connection the server closed while it sat idle fails the first request sent on it: sent again, twice
                // at most.
                if (attempt >= 2) throw e
                attempt += 1
                delay(150L * attempt)
            }
        }
    }

    private suspend fun page(route: String, address: String, since: Long?, cursor: String?, limit: Long?): UnshieldedPage {
        val path = "$unshieldedArea/$route"
        val query = ArrayList<String>()
        query.add("address=${queryValue(address)}")
        if (since != null) query.add("since=$since")
        if (cursor != null) query.add("cursor=${queryValue(cursor)}")
        if (limit != null) query.add("limit=$limit")
        val url = try {
            URI("$base/$path?${query.joinToString("&")}")
        } catch (e: URISyntaxException) {
            throw WalletError("not a URL: $base/$path")
        }
        // What the meter keeps of the request: the route and its parameters' names, never the address or a cursor.
        val shown = "$path?address=…" + (since?.let { "&since=$it" } ?: "") + (if (cursor == null) "" else "&cursor=…")
        val started = monotonicMilliseconds()
        val response = send(url)
        meter?.record(
            method = "GET", path = shown, status = response.status, bytesUp = 0, bytesDown = response.body.size.toLong(),
            ms = monotonicMilliseconds() - started,
        )
        val text = String(response.body, Charsets.UTF_8)
        val json = runCatching { JSON.value(text) }.getOrNull()
        if (response.status != 200) {
            val code = json?.get("error")?.get("code")?.string ?: json?.get("code")?.string ?: "unknown"
            // The server's text is kept for the report with the address and the cursor of this request taken out of it.
            var message = json?.get("error")?.get("message")?.string ?: json?.get("message")?.string ?: prefixCharacters(text, 200)
            for (secret in listOf(address, queryValue(address), cursor ?: "", cursor?.let { queryValue(it) } ?: "")) {
                if (secret.isNotEmpty()) message = message.replace(secret, "…")
            }
            // The module's own code, or the kind the specification names it by.
            if (since != null && (code == "since-above-height" || code == "out-of-range")) throw SinceAhead(since = since, message = message)
            if (response.status == 404) throw UnshieldedNotServed(path = path)
            throw RouteAnswerError.server(status = response.status, code = code, message = "$path: $message")
        }
        val height = unshieldedInteger(json?.get("height"))
        val hash = unshieldedHex32(json?.get("hash"))
        val cursorGiven = json?.get("nextCursor")
        val list = json?.get("outputs")?.array
        if (json?.members == null || height == null || hash == null || cursorGiven == null || !(cursorGiven.isNull || cursorGiven.string != null) ||
            list == null
        ) {
            throw RouteAnswerError.server(status = 200, code = "unreadable", message = "$path: the answer is not { height, hash, outputs, nextCursor }")
        }
        val rows = ArrayList<UnshieldedRow>(list.size)
        for (item in list) {
            val row = readUnshieldedRow(item)
                ?: throw RouteAnswerError.server(status = 200, code = "unreadable", message = "$path: a row is not of the route's shape")
            rows.add(row)
        }
        return UnshieldedPage(height = height, hash = hash, outputs = rows.toList(), nextCursor = cursorGiven.string)
    }
}
