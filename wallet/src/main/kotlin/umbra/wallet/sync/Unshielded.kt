// The wallet's unshielded part: the outputs of its unshielded address, as `mod-unshielded` serves them. Ported from the
// web wallet's `src/sync/unshielded.ts`.
//
// Unshielded tokens (NIGHT and others) are plain outputs: a value, an owner address, a token type, the hash of the
// intent that made it and its number among that intent's outputs. There is no commitment, nullifier or tree, so there
// is nothing to scan and nothing to read privately: the wallet asks for the rows of its address, which is public on
// chain, and the server sees which address it asks for.
//
// - First read: every page of `outputs`. The first page's height is the height the rows are of. Then `changes` since
//   that height, for what changed while the pages were read.
// - Later reads: `changes` since the height the wallet is synced to. Each row replaces the wallet's copy of the same
//   intent hash and output number, which also drops a row the server gives twice in one pass. A row may add a spend to
//   an output; one that changes what made the output, or takes back or moves a spend, refuses the whole pass.
// - The topic (`unshielded.changes`, filtered by the address): a frame of the next height applies with no request: its
//   created rows are added, its spent rows marked. A frame that is not the next height, one whose message is incomplete
//   (`incompleteResponse`), or one that does not fit the rows held (an output created twice, a spend of an output not
//   held or already spent), applies nothing: `changes` is read.
// - Balances are the sums, by token type, of the rows with no spent height. An output used in a transfer this wallet
//   sent is marked with that transfer's hash until a row shows it spent: it stays in the balance and is left out of
//   what can be spent.
// - A row keeps `registeredForDustGeneration` (whether its NIGHT already generates Dust), as the server gives it; a
//   route's row never takes it away, nor the block time. The unspent NIGHT rows go to the Rust library's draft of a
//   dApp's fee and its check before the hand-back (`nightOutputs`), which count a registration's fee allowance from
//   them (spec 00105, Decisions 10 and 11). A row a topic's frame brought has no block time, and one stored before the
//   wallet kept the flag has none: when the draft counts such a row, both are read from `changes` before it
//   (`readNightFields`, as the web wallet's `readBlockTimes`).
//
// A read is applied only when every page of it came, each was of the routes' shape and of the first page's height and
// hash, no row is above that height, and no row contradicts another; and it is saved before it counts:
// one that fails part way, or whose rows cannot be saved, leaves the rows, the height and the marks as they were, in
// memory and in storage. The state is the third member of the wallet's record (`WalletRecord.unshielded`), written with
// the same lock as the two halves' parts.
// Ported from the iOS wallet's `Sources/UmbraWallet/Sync/Unshielded.swift`.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import umbra.client.Bytes
import uniffi.ps_client.NightOutput
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** A row the wallet holds: the server's, and the wallet's own mark. */
@Serializable
data class UnshieldedOutput(
    val row: UnshieldedRow,
    /** The hash of a transfer this wallet sent that spends it, until a row shows it spent. */
    val sentIn: String? = null,
)

/** What the wallet stores of its unshielded outputs. */
@Serializable
data class UnshieldedStored(
    val format: Long = currentFormat,
    /** The address the rows are of, as the server takes it: Bech32m text of the wallet's network. */
    val address: String,
    /** The height the rows are synced to, and its block hash; null before the first read. */
    val height: Long? = null,
    val hash: String? = null,
    /** In creation order. */
    val outputs: List<UnshieldedOutput> = emptyList(),
) {
    companion object {
        const val currentFormat: Long = 1
    }
}

/** What one read of the routes did. */
@Serializable
data class UnshieldedRead(
    /** `outputs`: every row, then the changes since; `changes`: the changes since the synced height. */
    val kind: String,
    val pages: Long,
    /** Rows the answers held, and how many of them were new or differed from the wallet's copy. */
    val rows: Long,
    val changed: Long,
    val height: Long,
)

/** A sync's read of the unshielded outputs: what the server answered, or why there is nothing. */
@Serializable
data class UnshieldedSummary(
    /** Whether the server serves `mod-unshielded`; null when the read failed before that was known. */
    val served: Boolean?,
    val read: UnshieldedRead? = null,
    val error: String? = null,
)

/** What became of a frame's height for the unshielded rows (`UnshieldedWallet.applyFrame`). */
enum class UnshieldedFrameOutcome {
    applied,
    alreadyHeld,
    gap,
    incomplete,
    outOfStep,
}

/** What `UnshieldedWallet.applyFrame` did: the outcome, and how many rows were new or differed (Swift's tuple). */
data class UnshieldedFrameResult(val outcome: UnshieldedFrameOutcome, val changed: Long)

class UnshieldedWallet internal constructor(
    /** The wallet's unshielded address as the server takes and gives it: Bech32m text of the wallet's network. */
    val address: String,
    internal val stateFile: WalletStateFile,
) {
    /** Settable, as the shielded and Dust halves' states are, for the app's transfer fixture in its UI tests. */
    var state: UnshieldedStored = UnshieldedStored(address = address)

    /** Whether the server serves the module: null until a read was answered or refused `404`. Not stored. */
    var served: Boolean? = null
        internal set

    /** Why the last read failed; null when it passed, and when the server does not serve the module. */
    var problem: String? = null
        internal set

    /** The last read that passed, and when it ended (`toISOString`). Not stored. */
    var lastRead: UnshieldedReadView? = null
        internal set

    /** Whether the state holds something the state file does not. */
    private var unsaved = false

    /** Takes what an earlier session stored: a value of another format or another address counts as none. */
    internal fun load() {
        val stored = stateFile.record.unshielded
        if (stored != null && stored.format == UnshieldedStored.currentFormat && stored.address == address) {
            state = stored
        }
    }

    internal fun save() {
        val next = state
        stateFile.update { it.copy(unshielded = next) }
        unsaved = false
    }

    /** Saves the height the frames moved the rows to, when there is one to save. */
    internal fun saveIfChanged() {
        if (unsaved && state.height != null) save()
    }

    /** Drops everything held in memory; the state file is the wallet's to delete. */
    internal fun reset() {
        state = UnshieldedStored(address = address)
        served = null
        lastRead = null
        problem = null
        unsaved = false
    }

    /** The sum of the rows with no spent height, by token type, in the order the types first appear. */
    fun balances(): List<TokenBalance> {
        val out = ArrayList<TokenBalance>()
        for (o in state.outputs) {
            if (o.row.spentHeight != null) continue
            val i = out.indexOfFirst { it.type == o.row.tokenType }
            if (i >= 0) {
                out[i] = out[i].copy(value = addDecimal(out[i].value, o.row.value))
            } else {
                out.add(TokenBalance(type = o.row.tokenType, value = o.row.value))
            }
        }
        return out.toList()
    }

    /** The outputs of `type` a transfer may spend: unspent, and not in a transfer this wallet already sent. */
    fun spendable(type: String): List<UnshieldedOutput> =
        state.outputs.filter { it.row.tokenType == type && it.row.spentHeight == null && it.sentIn == null }

    /**
     * This wallet's unspent NIGHT as the Rust library's draft of a dApp's fee and its check take it (`NightOutput`): each
     * unspent NIGHT row at its block time in milliseconds (the library takes whole seconds, rounded down, as the
     * ledger's creation time), with its `registeredForDustGeneration` as held (null: the server did not say). A row
     * without a block time that reads is given at `now` (seconds since 1970): the library sees it, so a counted row
     * without the flag is refused, and counts nothing it generated, as the node counts no more than it really did.
     */
    fun nightOutputs(now: ULong): List<NightOutput> = nightOutputs(now = now, probing = null)

    /** This wallet's NIGHT rows, spent or not: what a read of them compares with (`NightRowsRead.rows`). */
    fun nightRows(): List<UnshieldedRow> = state.outputs.map { it.row }.filter { it.tokenType == nightTokenType }

    /**
     * `nightOutputs`, or with `probing` (row keys) the rows of a probe of the library's draft (`countsNightOf`): the rows
     * of `probing` without their flag, every other row with its flag or false. The library refuses a counted row without
     * the flag before it counts what NIGHT generated, so such a probe is refused for the flag exactly when the draft
     * counts a row of `probing`.
     */
    internal fun nightOutputs(now: ULong, probing: Set<String>?): List<NightOutput> = state.outputs.mapNotNull { o ->
        val row = o.row
        if (row.tokenType != nightTokenType || row.spentHeight != null) return@mapNotNull null
        if (row.outputNo < 0 || row.outputNo > UInt.MAX_VALUE.toLong()) return@mapNotNull null
        val at = row.blockTime?.let(::blockTimeMilliseconds)?.toULong() ?: (now * 1000uL)
        val generates = when {
            probing == null -> row.registeredForDustGeneration
            row.key in probing -> null
            else -> row.registeredForDustGeneration ?: false
        }
        NightOutput(
            intentHash = Bytes.fromHex(row.intentHash), outputNo = row.outputNo.toUInt(), value = row.value, blockTimeMs = at,
            registeredForDustGeneration = generates,
        )
    }

    /** Whether the row `o` is unspent NIGHT that lacks its block time or its flag (`fillNightRows`). */
    internal fun lacksNightFields(o: UnshieldedOutput): Boolean =
        o.row.tokenType == nightTokenType && o.row.spentHeight == null && (o.row.blockTime == null || o.row.registeredForDustGeneration == null)

    /**
     * Each row replaces the wallet's copy of the same intent hash and output number, which keeps its mark; a row it did
     * not hold is added, in creation order. Returns how many rows were new or differed.
     */
    internal fun apply(rows: List<UnshieldedRow>): Long {
        val outputs = ArrayList(state.outputs)
        val at = HashMap<String, Int>()
        for ((i, o) in outputs.withIndex()) at[o.row.key] = i
        var changed = 0L
        var added = false
        for (row in rows) {
            val index = at[row.key]
            if (index == null) {
                at[row.key] = outputs.size
                outputs.add(UnshieldedOutput(row = row))
                changed += 1
                added = true
                continue
            }
            val held = outputs[index].row
            if (held == row) continue
            // A row a frame brought has no block time: a route's row never takes one away, nor whether its NIGHT
            // generates Dust.
            val next = row.copy(
                blockTime = row.blockTime ?: held.blockTime,
                registeredForDustGeneration = row.registeredForDustGeneration ?: held.registeredForDustGeneration,
            )
            if (next == held) continue
            outputs[index] = outputs[index].copy(row = next)
            changed += 1
        }
        // By the block and the transaction that created them; rows of one transaction stay in the order they came in.
        val ordered = if (added) {
            outputs.withIndex()
                .sortedWith(compareBy<IndexedValue<UnshieldedOutput>>({ it.value.row.height }, { it.value.row.txIndex }, { it.index }))
                .map { it.value }
        } else {
            outputs.toList()
        }
        state = state.copy(outputs = ordered)
        if (changed > 0) unsaved = true
        return changed
    }

    /**
     * A frame of the topic at `height`, with the message of this wallet's address when the block changed something of
     * it. Every subscriber gets one frame a committed height, so a frame with no message is a height with no change.
     *
     * - `applied`: the height follows the synced one; its created rows are added and its spent rows marked.
     * - `alreadyHeld`: a height at or below the synced one.
     * - `outOfStep`: nothing was read yet. `gap`: a height was missed, or the message does not fit the rows held: it
     *   creates an output the wallet holds, or spends one it does not hold, one of another type or value, or one already
     *   spent. `incomplete`: the message says its rows are not in it. For these three nothing is applied and the wallet
     *   reads `changes`.
     */
    internal fun applyFrame(height: Long, hash: String?, message: UnshieldedChanges?): UnshieldedFrameResult {
        val held = state.height ?: return UnshieldedFrameResult(UnshieldedFrameOutcome.outOfStep, 0)
        if (height <= held) return UnshieldedFrameResult(UnshieldedFrameOutcome.alreadyHeld, 0)
        if (height > held + 1) return UnshieldedFrameResult(UnshieldedFrameOutcome.gap, 0)
        if (message?.incompleteResponse == true) return UnshieldedFrameResult(UnshieldedFrameOutcome.incomplete, 0)
        var changed = 0L
        if (message != null) {
            val created = message.created.map { c ->
                UnshieldedRow(
                    intentHash = c.intentHash, outputNo = c.outputNo, tokenType = c.tokenType, value = c.value, height = height, txIndex = c.txIndex,
                    blockTime = c.blockTime, spentHeight = null, spentTxIndex = null, registeredForDustGeneration = c.registeredForDustGeneration,
                )
            }
            val known = HashMap<String, UnshieldedRow>()
            for (o in state.outputs) known[o.row.key] = o.row
            for (row in created) {
                // An output is created once: one the wallet holds, or one the message names twice, is not this block's.
                if (known[row.key] != null) return UnshieldedFrameResult(UnshieldedFrameOutcome.gap, 0)
                known[row.key] = row
            }
            val spent = ArrayList<UnshieldedRow>()
            for (s in message.spent) {
                // The ledger took the spend, so the output exists unspent: the wallet's rows are behind, or the message
                // is not of this block.
                val output = known[s.key]
                if (output == null || output.tokenType != s.tokenType || output.value != s.value || output.spentHeight != null) {
                    return UnshieldedFrameResult(UnshieldedFrameOutcome.gap, 0)
                }
                val marked = output.copy(spentHeight = height, spentTxIndex = s.txIndex)
                known[s.key] = marked
                spent.add(marked)
            }
            // The created rows first: an output created and spent in one block is added, then marked.
            changed = apply(created) + apply(spent.toList())
        }
        state = state.copy(height = height, hash = hash)
        unsaved = true
        return UnshieldedFrameResult(UnshieldedFrameOutcome.applied, changed)
    }
}

/** The server gave the same cursor twice in one pass. */
class UnshieldedPagesDoNotEnd : Exception() {
    val description: String get() = "the server gave the same cursor twice: the pages do not end"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * A pass that cannot be applied: a page that states another height or hash than the first, a row created or spent
 * above the pass's height, changes at a height below the one they were asked since, or a row that contradicts another
 * of the same output (`unshieldedConflict`).
 */
class UnshieldedPassInvalid(val reason: String) : Exception() {
    val description: String get() = "the pass cannot be applied: $reason"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * Why `next` cannot follow `held`, a row of the same output: what made an output (its token type, value, block and
 * transaction) never changes, and a spend is never taken back or moved. Null when it can: the same row, or one that
 * adds the spend or the block time.
 */
internal fun unshieldedConflict(held: UnshieldedRow, next: UnshieldedRow): String? {
    val output = "output ${held.outputNo} of intent ${held.intentHash.take(12)}…"
    if (held.tokenType != next.tokenType || held.value != next.value || held.height != next.height || held.txIndex != next.txIndex) {
        return "$output is given with another type, value or creation than before"
    }
    val spent = held.spentHeight
    if (spent != null && (next.spentHeight != spent || next.spentTxIndex != held.spentTxIndex)) {
        return "$output, spent at $spent, is given ${next.spentHeight?.let { "spent at $it" } ?: "unspent"}"
    }
    return null
}

/**
 * The first contradiction among `in`, taken in order after `held` (the rows the wallet holds, or none); null when
 * every row fits those before it.
 */
internal fun unshieldedConflict(`in`: List<UnshieldedRow>, after: List<UnshieldedRow>): String? {
    val known = HashMap<String, UnshieldedRow>()
    for (row in after) known[row.key] = row
    for (row in `in`) {
        val before = known[row.key]
        if (before != null) {
            val reason = unshieldedConflict(before, row)
            if (reason != null) return reason
        }
        known[row.key] = row
    }
    return null
}

/** Every page of a pass (Swift's tuple): the first page's height and hash, the rows of all pages, and how many pages. */
private class EveryPage(val height: Long, val hash: String, val rows: List<UnshieldedRow>, val pages: Long)

/**
 * Every page of a pass, from the first to the one with no cursor, each asked for at the longest the server gives: each
 * of the first page's height and hash, with no row created or spent above it.
 */
private suspend fun everyPage(page: suspend (String?, Long) -> UnshieldedPage): EveryPage {
    val first = page(null, unshieldedPageLimit)
    val rows = ArrayList(first.outputs)
    val seen = HashSet<String>()
    var pages = 1L
    var cursor = first.nextCursor
    while (cursor != null) {
        val next: String = cursor
        if (!seen.add(next)) throw UnshieldedPagesDoNotEnd()
        val answer = page(next, unshieldedPageLimit)
        // The cursor carries the first page's height: every later page is read at it and states it.
        if (answer.height != first.height || answer.hash != first.hash) {
            throw UnshieldedPassInvalid(reason = "page ${pages + 1} is of height ${answer.height}, the first of height ${first.height}")
        }
        rows.addAll(answer.outputs)
        cursor = answer.nextCursor
        pages += 1
    }
    val above = rows.firstOrNull { it.height > first.height || (it.spentHeight ?: 0L) > first.height }
    if (above != null) {
        throw UnshieldedPassInvalid(
            reason = "a row created at height ${above.height}" + (above.spentHeight?.let { ", spent at $it" } ?: "") + " in a pass of height ${first.height}",
        )
    }
    return EveryPage(height = first.height, hash = first.hash, rows = rows.toList(), pages = pages)
}

/**
 * One read of the routes: every page of `outputs` and the changes since for a wallet that holds nothing, the changes
 * since the synced height otherwise. Nothing is kept of a read that fails part way, or whose rows cannot be saved. A
 * wallet synced above the server's committed height (`since-above-height`: another server behind the same address)
 * keeps its rows and throws `SinceAhead`.
 */
internal suspend fun readUnshielded(client: UnshieldedClient, wallet: UnshieldedWallet): UnshieldedRead {
    val address = wallet.address
    val read: UnshieldedRead
    val before = wallet.state
    val since = wallet.state.height
    if (since != null) {
        val got = everyPage { cursor, limit -> client.changes(address = address, since = since, cursor = cursor, limit = limit) }
        if (got.height < since) throw UnshieldedPassInvalid(reason = "changes since $since at height ${got.height}")
        val reason = unshieldedConflict(`in` = got.rows, after = wallet.state.outputs.map { it.row })
        if (reason != null) throw UnshieldedPassInvalid(reason = reason)
        val changed = wallet.apply(got.rows)
        if (got.height >= (wallet.state.height ?: 0L)) {
            wallet.state = wallet.state.copy(height = got.height, hash = got.hash)
        }
        read = UnshieldedRead(kind = "changes", pages = got.pages, rows = got.rows.size.toLong(), changed = changed, height = got.height)
    } else {
        val all = everyPage { cursor, limit -> client.outputs(address = address, cursor = cursor, limit = limit) }
        val after = everyPage { cursor, limit -> client.changes(address = address, since = all.height, cursor = cursor, limit = limit) }
        if (after.height < all.height) throw UnshieldedPassInvalid(reason = "changes since ${all.height} at height ${after.height}")
        val reason = unshieldedConflict(`in` = all.rows + after.rows, after = emptyList())
        if (reason != null) throw UnshieldedPassInvalid(reason = reason)
        // The rows of a first read are the wallet's rows: marks of an earlier state are kept by their key.
        val marks = HashMap<String, String>()
        for (o in wallet.state.outputs) {
            val mark = o.sentIn
            if (mark != null) marks[o.row.key] = mark
        }
        wallet.state = wallet.state.copy(outputs = emptyList())
        val changed = wallet.apply(all.rows) + wallet.apply(after.rows)
        wallet.state = wallet.state.copy(
            outputs = wallet.state.outputs.map { o -> marks[o.row.key]?.let { o.copy(sentIn = it) } ?: o },
            height = after.height,
            hash = after.hash,
        )
        read = UnshieldedRead(
            kind = "outputs", pages = all.pages + after.pages, rows = (all.rows.size + after.rows.size).toLong(), changed = changed,
            height = after.height,
        )
    }
    try {
        wallet.save()
    } catch (e: Exception) {
        wallet.state = before
        throw e
    }
    wallet.lastRead = UnshieldedReadView(read = read, at = isoNow())
    return read
}

/**
 * A row's block time (ISO 8601, as `Date.parse` reads it) in milliseconds since 1970, rounded down to the millisecond;
 * null for text that is not a time, or a time before 1970.
 */
internal fun blockTimeMilliseconds(iso: String): Long? {
    val time = runCatching { OffsetDateTime.parse(iso, DateTimeFormatter.ISO_OFFSET_DATE_TIME) }.getOrNull() ?: return null
    val instant = time.toInstant()
    val ms = runCatching { Math.addExact(Math.multiplyExact(instant.epochSecond, 1000L), (instant.nano / 1_000_000).toLong()) }.getOrNull()
    return if (ms == null || ms < 0) null else ms
}

/**
 * The block times of this wallet's unspent NIGHT rows that have none, and whether their NIGHT generates Dust where the
 * wallet does not know (the web wallet's `readBlockTimes`): a topic's message carries no block time, a row stored
 * before the wallet kept the flag has none, and the changes since the synced height do not give such rows again. Read
 * from `changes` above the height before `lowest` (by default the lowest of them; every output, by `outputs`, when it
 * is 0), every page; only those two fields are taken, of the rows that lack one. Saved when it filled any; nothing is
 * kept of a read that fails or cannot be saved. Returns how many rows it filled.
 */
internal suspend fun fillNightRows(client: UnshieldedClient, wallet: UnshieldedWallet, lowest: Long? = null): Int {
    val missing = wallet.state.outputs.filter(wallet::lacksNightFields)
    if (missing.isEmpty()) return 0
    val address = wallet.address
    val lowest = lowest ?: missing.minOf { it.row.height }
    val got = everyPage { cursor, limit ->
        if (lowest == 0L) {
            client.outputs(address = address, cursor = cursor, limit = limit)
        } else {
            client.changes(address = address, since = lowest - 1, cursor = cursor, limit = limit)
        }
    }
    val given = HashMap<String, UnshieldedRow>()
    for (row in got.rows) given[row.key] = row
    val before = wallet.state
    var filled = 0
    val outputs = before.outputs.map { o ->
        val row = if (wallet.lacksNightFields(o)) given[o.row.key] else null
        if (row == null) return@map o
        val blockTime = o.row.blockTime ?: row.blockTime
        val generates = o.row.registeredForDustGeneration ?: row.registeredForDustGeneration
        if (blockTime == o.row.blockTime && generates == o.row.registeredForDustGeneration) return@map o
        filled += 1
        o.copy(row = o.row.copy(blockTime = blockTime, registeredForDustGeneration = generates))
    }
    if (filled == 0) return 0
    wallet.state = before.copy(outputs = outputs)
    try {
        wallet.save()
    } catch (e: Exception) {
        wallet.state = before
        throw e
    }
    return filled
}

/**
 * What a read of the NIGHT rows a dApp's fee counts did (`Wallet.readNightRows`): whether the rows differ from those it
 * was asked against or, asked against none, whether it gave a row its block time or its flag; the refusal of a read that
 * failed, `InternalError` in the web wallet's words (null when it passed or read nothing); and this wallet's NIGHT rows
 * after it, spent or not, which a later read compares with.
 */
class NightRowsRead(val changed: Boolean, val refusal: ConnectorError?, val rows: List<UnshieldedRow>)

/**
 * The block time and the flag of the NIGHT rows a dApp's transaction counts toward a fee allowance, where the wallet
 * lacks them, read before the draft (spec 00105, Decisions 10 and 11; the web wallet's `draftBalance`, which reads
 * them for the inputs its transaction registers). `counted` tells whether the library's draft counts any row of a set
 * (their keys; `countsNightOf`): nothing is read when it counts none of the rows that lack one. Otherwise they are read
 * from `changes` above the height before the lowest row it counts (`fillNightRows`), found by halving the rows in
 * height order. A read that fails, or cannot be saved, keeps nothing and refuses `InternalError`, in the web wallet's
 * words: the creation time when a counted row lacks its block time, else whether its NIGHT generates Dust.
 */
suspend fun readNightFields(client: UnshieldedClient, wallet: UnshieldedWallet, counted: (Set<String>) -> Boolean): NightRowsRead {
    val lacking = wallet.state.outputs.filter(wallet::lacksNightFields).sortedBy { it.row.height }
    fun keys(rows: List<UnshieldedOutput>): Set<String> = rows.mapTo(HashSet()) { it.row.key }
    if (lacking.isEmpty() || !counted(keys(lacking))) return NightRowsRead(changed = false, refusal = null, rows = wallet.nightRows())
    // The shortest run from the lowest that holds a counted row ends at the lowest counted row.
    var low = 0
    var high = lacking.lastIndex
    while (low < high) {
        val middle = (low + high) / 2
        if (counted(keys(lacking.subList(0, middle + 1)))) high = middle else low = middle + 1
    }
    val failure: Exception = try {
        val filled = fillNightRows(client, wallet, lowest = lacking[low].row.height)
        return NightRowsRead(changed = filled > 0, refusal = null, rows = wallet.nightRows())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }
    // Whatever the failure's text holds, the page is never told the address. The web wallet names an error by its class.
    val described = when (failure) {
        is UnshieldedNotServed -> "NotServed: ${failure.description}"
        is SinceAhead -> "SinceAhead: ${failure.description}"
        else -> describeError(failure)
    }
    val reason = described.replace(wallet.address, "…")
    val timeless = lacking.filter { it.row.blockTime == null }
    val refusal = if (timeless.isNotEmpty() && counted(keys(timeless))) {
        ConnectorError(ConnectorErrorCode.internalError, "the creation time of this wallet's NIGHT the transaction registers could not be read: $reason")
    } else {
        ConnectorError(ConnectorErrorCode.internalError, "whether this wallet's NIGHT the transaction registers already generates Dust could not be read: $reason")
    }
    return NightRowsRead(changed = false, refusal = refusal, rows = wallet.nightRows())
}
