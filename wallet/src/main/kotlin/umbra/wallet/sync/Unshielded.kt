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
//
// A read is applied only when every page of it came, each was of the routes' shape and of the first page's height and
// hash, no row is above that height, and no row contradicts another; and it is saved before it counts:
// one that fails part way, or whose rows cannot be saved, leaves the rows, the height and the marks as they were, in
// memory and in storage. The state is the third member of the wallet's record (`WalletRecord.unshielded`), written with
// the same lock as the two halves' parts.
// Ported from the iOS wallet's `Sources/UmbraWallet/Sync/Unshielded.swift`.

package umbra.wallet

import kotlinx.serialization.Serializable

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
            // A row a frame brought has no block time: a route's row never takes one away.
            val next = row.copy(blockTime = row.blockTime ?: held.blockTime)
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
                    blockTime = c.blockTime, spentHeight = null, spentTxIndex = null,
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
 * Every page of a pass, from the first to the one with no cursor: each of the first page's height and hash, with no row
 * created or spent above it.
 */
private suspend fun everyPage(page: suspend (String?) -> UnshieldedPage): EveryPage {
    val first = page(null)
    val rows = ArrayList(first.outputs)
    val seen = HashSet<String>()
    var pages = 1L
    var cursor = first.nextCursor
    while (cursor != null) {
        val next: String = cursor
        if (!seen.add(next)) throw UnshieldedPagesDoNotEnd()
        val answer = page(next)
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
        val got = everyPage { client.changes(address = address, since = since, cursor = it) }
        if (got.height < since) throw UnshieldedPassInvalid(reason = "changes since $since at height ${got.height}")
        val reason = unshieldedConflict(`in` = got.rows, after = wallet.state.outputs.map { it.row })
        if (reason != null) throw UnshieldedPassInvalid(reason = reason)
        val changed = wallet.apply(got.rows)
        if (got.height >= (wallet.state.height ?: 0L)) {
            wallet.state = wallet.state.copy(height = got.height, hash = got.hash)
        }
        read = UnshieldedRead(kind = "changes", pages = got.pages, rows = got.rows.size.toLong(), changed = changed, height = got.height)
    } else {
        val all = everyPage { client.outputs(address = address, cursor = it) }
        val after = everyPage { client.changes(address = address, since = all.height, cursor = it) }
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
