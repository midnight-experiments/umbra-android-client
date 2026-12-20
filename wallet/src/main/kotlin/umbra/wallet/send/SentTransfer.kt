// The transfers a wallet sent, in public values, kept with its data, and what becomes of their coins afterwards: the web
// wallet's `SentTransfer` record, the marking in `submitSend` and `#settleSent` (`src/wallet.ts`, `umbra-web-client`
// 3ba6dfb), ported.
//
// - **The record** (`SentTransfer`): the transaction's hash, when it was sent, the token, the amount and the recipient,
//   the fee and the Dust chain that paid it, until when the chain takes its Dust spend (`goodUntil`), the node's verdict
//   (`submitted`, `in block`, `finalized`, `refused`, or `unknown` when the node did not say), the blocks that took it
//   with the times from the submission, and the reason of a failure. Beside the web wallet's fields it keeps the
//   coins it spends (their positions) and the change, which Details shows, and what settling found (`settled`). The
//   records are JSON at `<wallet prefix>/transfers.json` (the web wallet's `<prefix>/transfers`), so Logout, which
//   deletes everything under `wallet/<wallet identifier>/`, deletes them with the rest.
// - **Marking** (`markSent`): the coins and the Dust chain a transfer spends carry its hash (`sentIn`) from the moment the
//   node takes it (its first status), so they are not offered again; a refusal or a drop takes the mark off.
// - **Settling** (`settleSent`, at the end of every sync that passed): a coin a transfer marked is unmarked once a sync
//   sees it spent (it then shows spent; the change is a coin of the wallet's that the same sync found); when the
//   transfer's Dust spend is past `goodUntil`, every coin and the chain it marked are unmarked, spent or not: a transfer
//   that never reached a block frees them, and its record says so.
//
// Nothing here is secret: a hash, positions, amounts, an address; the transaction itself is not kept.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/SentTransfer.swift`.

package umbra.wallet

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import umbra.client.JSONNumber
import umbra.client.JSONValue

/** What the node said of a transfer: the web wallet's `SentTransfer.status`. */
@Serializable
enum class SentStatus(val rawValue: String) {
    @SerialName("submitted")
    submitted("submitted"),

    @SerialName("in block")
    inBlock("in block"),

    @SerialName("finalized")
    finalized("finalized"),

    @SerialName("refused")
    refused("refused"),

    @SerialName("unknown")
    unknown("unknown"),
    ;

    companion object {
        /** The status of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): SentStatus? = enumValues<SentStatus>().firstOrNull { it.rawValue == rawValue }
    }
}

/** A block that took a transfer. */
@Serializable
data class SentBlock(val hash: String, val height: Long)

/** A transfer this wallet sent, in public values: kept with the wallet's data. Swift's `var`s: change one with `copy(…)`. */
@Serializable
data class SentTransfer(
    /** The transaction's hash (`transactionHash`), hex. */
    val hash: String,
    /** When it was submitted, as `toISOString` writes it. */
    val at: String,
    /** The token type, hex. */
    val type: String,
    /** Base units, decimal. */
    val amount: String,
    val to: String,
    /** Specks, decimal. */
    val fee: String,
    /** The Dust chain that paid the fee, by its generation index. */
    val feeChain: Long?,
    /** Until when the chain takes its Dust spend: after that, the coins it did not spend are free again. */
    val goodUntil: String,
    val status: SentStatus,
    /** The positions of the coins it spends. */
    val positions: List<Long>,
    /** Base units back to the wallet; null when the coins held the amount exactly. */
    val change: String?,
    val inBlock: SentBlock? = null,
    val finalized: SentBlock? = null,
    val toInBlockMs: Double? = null,
    val toFinalizedMs: Double? = null,
    val error: String? = null,
    /**
     * What settling found: `spent`, once a sync saw every coin it marked spent; `expired`, when the chain could no
     * longer take it and the coins it marked were freed. Null until then.
     */
    val settled: String? = null,
) {
    /** The height of the block that holds it, finalized or not. */
    val height: Long? get() = finalized?.height ?: inBlock?.height

    /** As the web wallet's view writes a record: its keys in the order the record is built, absent fields left out. */
    val json: JSONValue
        get() {
            fun block(b: SentBlock): JSONValue =
                JSONValue.`object`(listOf("hash" to JSONValue.string(b.hash), "height" to JSONValue.number(JSONNumber(b.height))))
            val m = mutableListOf(
                "hash" to JSONValue.string(hash), "at" to JSONValue.string(at), "type" to JSONValue.string(type),
                "amount" to JSONValue.string(amount), "to" to JSONValue.string(to), "fee" to JSONValue.string(fee),
            )
            feeChain?.let { m.add("feeChain" to JSONValue.number(JSONNumber(it))) }
            m.add("goodUntil" to JSONValue.string(goodUntil))
            m.add("status" to JSONValue.string(status.rawValue))
            inBlock?.let { m.add("inBlock" to block(it)) }
            finalized?.let { m.add("finalized" to block(it)) }
            toInBlockMs?.let { m.add("toInBlockMs" to JSONValue.number(JSONNumber(it))) }
            toFinalizedMs?.let { m.add("toFinalizedMs" to JSONValue.number(JSONNumber(it))) }
            error?.let { m.add("error" to JSONValue.string(it)) }
            m.add("positions" to JSONValue.array(positions.map { JSONValue.number(JSONNumber(it)) }))
            m.add("change" to (change?.let { JSONValue.string(it) } ?: JSONValue.`null`))
            settled?.let { m.add("settled" to JSONValue.string(it)) }
            return JSONValue.`object`(m.toList())
        }
}

/**
 * The records' file, read and written as Swift's `Codable` does: a nil value left out, a key this build does not know
 * ignored, a missing optional read as nil.
 */
private val transfersJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/** The storage key of a wallet's records, under its prefix. */
internal fun transfersKey(prefix: String): String = "$prefix/transfers.json"

/** The records a wallet stored under `prefix`, oldest first; none when there is no file. */
internal fun loadTransfers(storage: Storage, prefix: String): List<SentTransfer> {
    val data = storage.read(transfersKey(prefix)) ?: return emptyList()
    return transfersJson.decodeFromString(ListSerializer(SentTransfer.serializer()), data.decodeToString())
}

/** `element` with every object's keys sorted (Swift's `JSONEncoder.OutputFormatting.sortedKeys`). */
private fun sortedKeys(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { sortedKeys(it.value) })
    is JsonArray -> JsonArray(element.map { sortedKeys(it) })
    else -> element
}

/** Keeps `transfer`: a new record is added at the end, one with the same hash replaced. Written at once. */
fun Wallet.record(transfer: SentTransfer) {
    val i = transfers.indexOfFirst { it.hash == transfer.hash }
    transfers = if (i >= 0) transfers.toMutableList().also { it[i] = transfer }.toList() else transfers + transfer
    saveTransfers()
}

internal fun Wallet.saveTransfers() {
    val element = sortedKeys(transfersJson.encodeToJsonElement(ListSerializer(SentTransfer.serializer()), transfers))
    shielded.storage.write(transfersKey(storagePrefix), transfersJson.encodeToString(JsonElement.serializer(), element).encodeToByteArray())
}

/**
 * Writes both halves as they are held in memory, as a sync that passed leaves them (the app's transfer fixture, in
 * its UI tests, writes its made-up chain this way).
 */
fun Wallet.saveHalves() {
    shielded.save()
    dust?.save()
}

/**
 * Marks the coins at `positions` and the Dust chain `chain` as spent by the transfer `hash`, or, with `hash` null,
 * takes the marks off them: the web wallet's `mark` in `submitSend`. Both halves are saved.
 */
fun Wallet.markSent(hash: String?, positions: List<Long>, chain: Long?) {
    val s = shielded
    s.state = s.state.copy(coins = s.state.coins.map { if (positions.contains(it.position)) it.copy(sentIn = hash) else it })
    val d = dust
    if (d != null && chain != null) {
        d.state = d.state.copy(chains = d.state.chains.map { if (it.index == chain) it.copy(sentIn = hash) else it })
    }
    s.save()
    d?.save()
}

/**
 * After a sync: a coin a transfer marked is unmarked once it is seen spent; once the chain can no longer take the
 * transfer (`now` past its `goodUntil`, milliseconds since 1970), every coin and the chain it marked are unmarked.
 * The web wallet's `#settleSent`; the records say what was found (`settled`). Returns whether anything changed.
 */
fun Wallet.settleSent(now: Long = currentMilliseconds()): Boolean {
    var changed = false
    var recordsChanged = false
    val records = transfers.toMutableList()
    val s = shielded
    val d = dust
    for (r in records.indices) {
        val hash = records[r].hash
        val coins = s.state.coins.indices.filter { s.state.coins[it].sentIn == hash }
        val chains = d?.state?.chains?.indices?.filter { d.state.chains[it].sentIn == hash } ?: emptyList()
        if (coins.isEmpty() && chains.isEmpty()) continue
        val expired = runCatching { millisecondsOf(iso = records[r].goodUntil) }.getOrNull()?.let { now > it } ?: false
        var allSpent = true
        val held = s.state.coins.toMutableList()
        for (i in coins) {
            if (held[i].isSpent || expired) {
                held[i] = held[i].copy(sentIn = null)
                changed = true
            }
            if (!held[i].isSpent) allSpent = false
        }
        s.state = s.state.copy(coins = held.toList())
        if (expired && d != null) {
            d.state = d.state.copy(chains = d.state.chains.mapIndexed { i, c -> if (i in chains) c.copy(sentIn = null) else c })
            changed = true
        }
        // The first finding stays: a chain still marked after its coins were seen spent expires later.
        val found = if (coins.isNotEmpty() && allSpent) "spent" else if (expired) "expired" else null
        if (found != null && records[r].settled == null) {
            records[r] = records[r].copy(settled = found)
            recordsChanged = true
        }
    }
    if (changed) {
        s.save()
        d?.save()
    }
    if (recordsChanged) {
        transfers = records.toList()
        saveTransfers()
    }
    return changed || recordsChanged
}

/**
 * Specks as DUST with 6 decimals, cut and not rounded, as the web wallet's draft note writes them (one DUST is 10^15
 * specks). Text that is not a whole number of specks gives "0.000000".
 */
fun dustText(specks: String): String {
    if (specks.isEmpty() || !specks.all { it in '0'..'9' }) return "0.000000"
    // The last 9 digits are below a millionth of a DUST; of what is left, the last 6 are the decimals.
    val padded = "0".repeat(maxOf(0, 16 - specks.length)) + specks
    val micro = padded.dropLast(9)
    val whole = micro.dropLast(6).dropWhile { it == '0' }
    return "${whole.ifEmpty { "0" }}.${micro.takeLast(6)}"
}
