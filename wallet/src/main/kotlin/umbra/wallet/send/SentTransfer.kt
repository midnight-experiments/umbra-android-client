// The transfers a wallet sent, in public values, kept with its data, and what becomes of their coins afterwards: the web
// wallet's `SentTransfer` record, the marking in `submitSend` and `#settleSent` (`src/wallet.ts`, `umbra-web-client`
// 3ba6dfb), ported.
//
// - **The record** (`SentTransfer`): the transaction's hash, when it was sent, its kind (`unshielded`, or absent for a
//   shielded transfer: the records kept before unshielded transfers existed read as shielded), the token, the amount
//   and the recipient, the fee and the Dust chains that paid it, until when the chain takes it (`goodUntil`), the node's
//   verdict (`submitted`, `in block`, `finalized`, `refused`, or `unknown` when the node did not say), the blocks that
//   took it with the times from the submission, and the reason of a failure. A transaction built for a dApp and handed
//   back to its page unsubmitted (spec 00099, Part 4) is kept too, with the page's origin (`dapp`) and the verdict
//   `returned` until the page has the wallet submit it: a transfer the page asked for (`makeTransfer`), or the fee of
//   the page's own transaction (kind `fee`, which spends Dust chains and no coin). Beside the web wallet's fields it keeps
//   the coins it spends (their positions) or, for an unshielded transfer, its outputs (as the web wallet keeps them),
//   the change, which Details shows, and what settling found (`settled`). The records are JSON at
//   `<wallet prefix>/transfers.json` (the web wallet's `<prefix>/transfers`), so Logout, which deletes everything under
//   `wallet/<wallet identifier>/`, deletes them with the rest. A record kept when a fee took one chain (`feeChain`) is
//   read as a list of one (spec 00105, F1).
// - **Marking** (`markSent`): the coins, the unshielded outputs and the Dust chains a transfer spends carry its hash
//   (`sentIn`) from the moment the node takes it (its first status), so they are not offered again; a refusal or a
//   drop takes the mark off. The marks are saved with what they mark, so they survive a restart.
// - **Settling** (`settleSent`): a coin or an output a transfer marked is unmarked once it is seen spent (it then shows
//   spent; the change is a coin or an output of the wallet's that the same read found); when the transfer is past
//   `goodUntil`, every coin, output and chain it marked is unmarked, spent or not: a transfer that never reached a block
//   frees them, and its record says so. At the end of every sync that passed every mark is looked at; after a read of
//   the unshielded routes and after a frame of their topic, the outputs' alone (`SettleScope.unshielded`), as the web
//   wallet's `#settleSent("unshielded")`.
//
// Nothing here is secret: a hash, positions, outputs, amounts, an address; the transaction itself is not kept.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/SentTransfer.swift`.

package umbra.wallet

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KeepGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer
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

    /** Built for a dApp and handed back to its page, not submitted by the wallet. */
    @SerialName("returned")
    returned("returned"),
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
@OptIn(ExperimentalSerializationApi::class)
@KeepGeneratedSerializer
@Serializable(with = SentTransferSerializer::class)
data class SentTransfer(
    /** The transaction's hash (`transactionHash`), hex. */
    val hash: String,
    /** When it was submitted, as `toISOString` writes it. */
    val at: String,
    /**
     * `unshielded` for a transfer of unshielded outputs; null for a shielded one, as the web wallet writes it (a record
     * kept before unshielded transfers existed has none, and reads as shielded); `fee` for the fee of a dApp's
     * transaction.
     */
    val kind: String? = null,
    /** The token type, hex. */
    val type: String,
    /** Base units, decimal. */
    val amount: String,
    val to: String,
    /** Specks, decimal. */
    val fee: String,
    /**
     * The Dust chains that paid the fee, by generation index, in the order the draft took them. A record stored when a
     * fee took one chain (`feeChain`) reads as a list of one (`SentTransferSerializer`).
     */
    val feeChains: List<Long>?,
    /**
     * Until when the chain takes it (its Dust spend's limit, and for an unshielded transfer its intent's time to live
     * if that is earlier): after that, the coins and outputs it did not spend are free again.
     */
    val goodUntil: String,
    val status: SentStatus,
    /** The positions of the coins it spends; none for an unshielded transfer. */
    val positions: List<Long>,
    /**
     * The unshielded outputs it spends, each "intent hash/output number" (`UnshieldedRow.key`); null for a shielded
     * transfer.
     */
    val outputs: List<String>? = null,
    /** Base units back to the wallet; null when the coins or outputs held the amount exactly. */
    val change: String?,
    val inBlock: SentBlock? = null,
    val finalized: SentBlock? = null,
    val toInBlockMs: Double? = null,
    val toFinalizedMs: Double? = null,
    val error: String? = null,
    /**
     * What settling found: `spent`, once every coin or output it marked was seen spent; `expired`, when the chain could
     * no longer take it and the coins or outputs it marked were freed. Null until then.
     */
    val settled: String? = null,
    /** The origin of the dApp's page it was built for; null for a transfer from the Send sheet. */
    val dapp: String? = null,
) {
    /** The height of the block that holds it, finalized or not. */
    val height: Long? get() = finalized?.height ?: inBlock?.height

    /** Whether it spends unshielded outputs: its token is an unshielded token. */
    val isUnshielded: Boolean get() = kind == "unshielded"

    /** Whether it is the fee of a dApp's transaction: it spends Dust chains alone. */
    val isFee: Boolean get() = kind == "fee"

    /** As the web wallet's view writes a record: its keys in the order the record is built, absent fields left out. */
    val json: JSONValue
        get() {
            fun block(b: SentBlock): JSONValue =
                JSONValue.`object`(listOf("hash" to JSONValue.string(b.hash), "height" to JSONValue.number(JSONNumber(b.height))))
            val m = mutableListOf("hash" to JSONValue.string(hash), "at" to JSONValue.string(at))
            kind?.let { m.add("kind" to JSONValue.string(it)) }
            m.add("type" to JSONValue.string(type))
            m.add("amount" to JSONValue.string(amount))
            m.add("to" to JSONValue.string(to))
            m.add("fee" to JSONValue.string(fee))
            feeChains?.let { c -> m.add("feeChains" to JSONValue.array(c.map { JSONValue.number(JSONNumber(it)) })) }
            m.add("goodUntil" to JSONValue.string(goodUntil))
            m.add("status" to JSONValue.string(status.rawValue))
            inBlock?.let { m.add("inBlock" to block(it)) }
            finalized?.let { m.add("finalized" to block(it)) }
            toInBlockMs?.let { m.add("toInBlockMs" to JSONValue.number(JSONNumber(it))) }
            toFinalizedMs?.let { m.add("toFinalizedMs" to JSONValue.number(JSONNumber(it))) }
            error?.let { m.add("error" to JSONValue.string(it)) }
            m.add("positions" to JSONValue.array(positions.map { JSONValue.number(JSONNumber(it)) }))
            outputs?.let { o -> m.add("outputs" to JSONValue.array(o.map { JSONValue.string(it) })) }
            m.add("change" to (change?.let { JSONValue.string(it) } ?: JSONValue.`null`))
            settled?.let { m.add("settled" to JSONValue.string(it)) }
            dapp?.let { m.add("dapp" to JSONValue.string(it)) }
            return JSONValue.`object`(m.toList())
        }
}

/**
 * A record as stored: its fee's chains in `feeChains`, or, kept when a fee took one chain, that one in `feeChain`, read
 * as a list of one (Swift's `init(from:)`). Written as the generated serializer writes it.
 */
@OptIn(ExperimentalSerializationApi::class)
internal object SentTransferSerializer : JsonTransformingSerializer<SentTransfer>(SentTransfer.generatedSerializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        if (element !is JsonObject || element.containsKey("feeChains")) return element
        val one = element["feeChain"] ?: return element
        return JsonObject(element - "feeChain" + ("feeChains" to if (one is JsonNull) one else JsonArray(listOf(one))))
    }
}

/**
 * The records' file, read and written as Swift's `Codable` does: a nil value left out, a key this build does not know
 * ignored, a missing optional read as nil.
 */
internal val transfersJson = Json {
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

/**
 * Keeps `transfer`: a new record is added at the end, one with the same hash replaced, keeping what `settleSent` found
 * for it (a record is kept before its submission ends, while a sync may settle it). Written at once; when the write
 * fails, the records in memory stay as they were.
 */
fun Wallet.record(transfer: SentTransfer) {
    val i = transfers.indexOfFirst { it.hash == transfer.hash }
    val kept = if (i >= 0 && transfer.settled == null) transfer.copy(settled = transfers[i].settled) else transfer
    val next = if (i >= 0) transfers.toMutableList().also { it[i] = kept }.toList() else transfers + kept
    saveTransfers(next)
    transfers = next
}

internal fun Wallet.saveTransfers(records: List<SentTransfer> = transfers) {
    val element = sortedKeys(transfersJson.encodeToJsonElement(ListSerializer(SentTransfer.serializer()), records))
    shielded.storage.write(transfersKey(storagePrefix), transfersJson.encodeToString(JsonElement.serializer(), element).encodeToByteArray())
}

/**
 * Writes both halves, and the unshielded rows once read, as they are held in memory, as a sync that passed leaves
 * them (the app's transfer fixture, in its UI tests, writes its made-up chain this way).
 */
fun Wallet.saveHalves() {
    shielded.save()
    dust?.save()
    val half = unshielded
    if (half != null && half.state.height != null) half.save()
}

/**
 * Marks the coins at `positions`, the unshielded outputs named in `outputs` ("intent hash/output number") and each Dust
 * chain in `chains` (by generation index) as spent by the transfer `hash`, or, with `hash` null, takes the marks off
 * them: the web wallet's `mark` in `submitSend`. Both halves are saved, and the unshielded rows when the transfer spends
 * some (`unshieldedChanged`). The marks are made in memory first, and stay there when a save fails.
 */
fun Wallet.markSent(hash: String?, positions: List<Long>, outputs: List<String> = emptyList(), chains: List<Long>) {
    val s = shielded
    s.state = s.state.copy(coins = s.state.coins.map { if (positions.contains(it.position)) it.copy(sentIn = hash) else it })
    val half = unshielded
    if (half != null && outputs.isNotEmpty()) {
        half.state = half.state.copy(outputs = half.state.outputs.map { if (outputs.contains(it.row.key)) it.copy(sentIn = hash) else it })
    }
    val d = dust
    if (d != null) {
        d.state = d.state.copy(chains = d.state.chains.map { if (chains.contains(it.index)) it.copy(sentIn = hash) else it })
    }
    s.save()
    d?.save()
    if (outputs.isNotEmpty()) unshieldedChanged()
}

/**
 * A coin or an output a transfer marked is unmarked once it is seen spent; once the chain can no longer take the
 * transfer (`now` past its `goodUntil`, milliseconds since 1970), every coin, output and Dust chain it marked is
 * unmarked. The web wallet's `#settleSent`; the records say what was found (`settled`). `scope`: the coins and the
 * chains, after a sync; the unshielded outputs, after a read of their routes or a frame of their topic (the coins
 * and the chains are a sync's, which may be running: this scope neither reads nor writes them). A sync settles before
 * it reads the unshielded routes, on rows that may be older than a transfer's limit: an unshielded transfer's outputs,
 * and what its record says, are settled after a read alone. Returns whether anything changed.
 */
fun Wallet.settleSent(now: Long = currentMilliseconds(), scope: SettleScope = SettleScope.all): Boolean {
    val all = scope == SettleScope.all
    var changed = false
    var outputsChanged = false
    var recordsChanged = false
    val records = transfers.toMutableList()
    val s = shielded
    val d = dust
    val half = unshielded
    for (r in records.indices) {
        val hash = records[r].hash
        val coins = if (all) s.state.coins.indices.filter { s.state.coins[it].sentIn == hash } else emptyList()
        val chains = if (all) d?.state?.chains?.indices?.filter { d.state.chains[it].sentIn == hash } ?: emptyList() else emptyList()
        val outputs = if (all) emptyList() else half?.state?.outputs?.indices?.filter { half.state.outputs[it].sentIn == hash } ?: emptyList()
        if (coins.isEmpty() && chains.isEmpty() && outputs.isEmpty()) continue
        val expired = runCatching { millisecondsOf(iso = records[r].goodUntil) }.getOrNull()?.let { now > it } ?: false
        var allSpent = true
        if (coins.isNotEmpty()) {
            val held = s.state.coins.toMutableList()
            for (i in coins) {
                if (held[i].isSpent || expired) {
                    held[i] = held[i].copy(sentIn = null)
                    changed = true
                }
                if (!held[i].isSpent) allSpent = false
            }
            s.state = s.state.copy(coins = held.toList())
        }
        if (half != null && outputs.isNotEmpty()) {
            val rows = half.state.outputs.toMutableList()
            for (i in outputs) {
                val spent = rows[i].row.spentHeight != null
                if (spent || expired) {
                    rows[i] = rows[i].copy(sentIn = null)
                    outputsChanged = true
                }
                if (!spent) allSpent = false
            }
            half.state = half.state.copy(outputs = rows.toList())
        }
        if (expired && all && d != null) {
            d.state = d.state.copy(chains = d.state.chains.mapIndexed { i, c -> if (i in chains) c.copy(sentIn = null) else c })
            changed = true
        }
        // The first finding stays: a chain still marked after its coins were seen spent expires later. A sync frees
        // an unshielded transfer's chain at its limit and leaves its record to the read of its outputs.
        val found = if (!(coins.isEmpty() && outputs.isEmpty()) && allSpent) "spent" else if (expired) "expired" else null
        if (found != null && records[r].settled == null && !(all && records[r].isUnshielded)) {
            records[r] = records[r].copy(settled = found)
            recordsChanged = true
        }
    }
    // The records are changed in memory before anything is written, as Swift's are: a write that fails leaves them
    // with what was found, and the next write keeps it.
    if (recordsChanged) transfers = records.toList()
    if (changed) {
        s.save()
        d?.save()
    }
    if (outputsChanged) unshieldedChanged()
    if (recordsChanged) saveTransfers()
    return changed || outputsChanged || recordsChanged
}

/** What `settleSent` looks at. */
enum class SettleScope {
    /** The coins and the Dust chains (after a sync); an unshielded transfer's record is left to `unshielded`. */
    all,

    /** The unshielded outputs' marks alone (after a read of the unshielded routes, or a frame of their topic). */
    unshielded,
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
