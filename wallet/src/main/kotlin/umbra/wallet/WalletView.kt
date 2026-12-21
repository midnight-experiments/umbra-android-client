// The wallet as the screens draw it (`WalletView` of the web wallet's `src/wallet.ts`), and a sync's report, as JSON in
// the web wallet's shape: the keys in the order its objects are built, absent fields left out, values above 2^53 as
// decimal strings. `umbra-sync --out` writes `{ view, reports }` with these, as `scripts/headless-sync.ts --out` does.
// The Dust part is null for a wallet with no Dust half; `following` is null while the wallet does not follow new heights,
// and `socket` until a socket was opened (kept, as stopped, after a stop); `send.prepared` is null (a transfer under way
// is the app's, not the view's) and `send.sent` holds the transfers sent (`SentTransfer`). Each type has a public
// constructor, so the app's fixture wallet (its UI tests) can make a view without a sync. `served` says which of the two
// sync modules the server serves; `unshielded` is null for a wallet that does not read unshielded tokens (no unshielded
// key, or `WalletOptions.unshielded` off).
// Ported from the iOS wallet's Sources/UmbraWallet/WalletView.swift.

package umbra.wallet

import umbra.client.JSONNumber
import umbra.client.JSONValue

/** One coin as the screens show it. */
data class CoinView(
    val position: Long,
    val commitment: String,
    val nullifier: String,
    val type: String,
    val nonce: String,
    val value: String,
    val spent: Boolean,
    val spentHeight: Long?,
    val spentTransaction: Long?,
    val foundAt: Long,
    /** The height of the root its path was last assembled against; null while its group is unread. */
    val pathHeight: Long?,
    val sentIn: String?,
    val groupReadFull: Boolean,
)

/** A table the wallet calls, as the last manifest gives it, with the sizes of a request and an answer. */
data class TableView(
    val module: String,
    val name: String,
    /** Its records: the entries, or the tree's leaves for a group table. */
    val records: Long?,
    val tables: Long,
    val rows: Long,
    val cols: Long,
    val requestBytes: Long,
    val answerBytes: Long,
)

/**
 * One Dust chain as the screens show it: where it stands, its Night, its last coin (the ledger's `QualifiedDustOutput`
 * fields and its commitment), and what it is worth at the view's time.
 */
data class ChainView(
    val index: Long,
    val firstPosition: Long,
    val position: Long,
    val steps: Long,
    val status: String,
    /** Stars, decimal. */
    val nightValue: String,
    /** Seconds since 1970, decimal; null while the Night is unspent. */
    val nightSpentTime: String?,
    /** Specks, decimal. */
    val initialValue: String,
    /** As `toISOString` writes it. */
    val ctime: String,
    val seq: Long,
    /** A field element in decimal, as the web wallet writes a `bigint`. */
    val nonce: String,
    /** A field element in decimal. */
    val commitment: String,
    /** The Night output's initial nonce, hex. */
    val backingNight: String,
    /** What the chain's last coin is worth at the view's time, in specks. */
    val value: String,
    /**
     * What a coin of this chain below its cap gains in a second, in specks: the ledger's own figure; 0 once its Night is
     * spent.
     */
    val perSecond: String,
    val commitmentPathHeight: Long?,
    val generationPathHeight: Long?,
    val sentIn: String?,
)

/** The Dust half as the screens show it. */
data class DustView(
    val height: Long?,
    val blockTime: String?,
    val eraFirstHeight: Long?,
    val chains: List<ChainView>,
    /** Specks, decimal: the chains' values at `at`. */
    val balance: String,
    /**
     * Specks, decimal: what the chains whose NIGHT is unspent can hold at most (NIGHT × the Dust ratio), as the web
     * wallet's view gives it to a dApp's `getDustBalance`.
     */
    val cap: String = "0",
    /** The time the chains are valued at, as `toISOString` writes it. */
    val at: String,
    val pending: Long,
)

/** One unshielded output as the screens show it. */
data class UnshieldedOutputView(
    val intentHash: String,
    val outputNo: Long,
    val type: String,
    /** In the token's smallest unit, decimal. */
    val value: String,
    /** The block that created it and the transaction's index in it. */
    val height: Long,
    val txIndex: Long,
    /** The creating block's time; null for a row a topic's frame brought and no route's answer has given yet. */
    val blockTime: String?,
    val spent: Boolean,
    val spentHeight: Long?,
    val spentTransaction: Long?,
    /** The hash of a transfer this wallet sent that spends it, until a row shows it spent. */
    val sentIn: String?,
)

/** The last read of the unshielded routes that passed, and when it ended. */
data class UnshieldedReadView(val read: UnshieldedRead, val at: String)

/** The subscription to `unshielded.changes` on the socket: not taken, taken, or refused by the server. */
enum class UnshieldedTopicState(val rawValue: String) {
    none("none"),
    subscribed("subscribed"),
    refused("refused"),
}

/** One token type of the unshielded outputs as the screens show it (Swift's tuple of `UnshieldedView.balances`). */
data class UnshieldedBalance(
    val type: String,
    /** The sum of the unspent rows. */
    val value: String,
    /** The sum of those no transfer sent by this wallet spends. */
    val spendable: String,
)

/** The unshielded outputs as the screens show them. */
data class UnshieldedView(
    /** The wallet's unshielded address, Bech32m text of its network: what the reads name. */
    val address: String,
    /** Whether the server serves `mod-unshielded`: null until a read was answered or refused. */
    val served: Boolean?,
    /** Why the last read failed; null when it passed. */
    val problem: String?,
    /** The height the rows are synced to; null before the first read. */
    val height: Long?,
    val outputs: List<UnshieldedOutputView>,
    /** Per token type: the sum of the unspent rows, and of those no transfer sent by this wallet spends. */
    val balances: List<UnshieldedBalance>,
    val topic: UnshieldedTopicState = UnshieldedTopicState.none,
    /** Whether the rows are at a height the topic's next frame follows: then nothing is read. */
    val inStep: Boolean = false,
    val lastRead: UnshieldedReadView? = null,
)

/** The wallet as the screens show it. */
data class WalletView(
    val walletId: String,
    val server: String,
    val network: String,
    val addresses: WalletAddressesView,
    val genesis: String?,
    val shieldedHeight: Long?,
    val shieldedBlockTime: String?,
    val entries: Long,
    val coins: List<CoinView>,
    val balances: List<TokenBalance>,
    val pending: Long,
    val dust: DustView?,
    val parameters: JSONValue?,
    val prover: String?,
    val node: String?,
    /** Whether a Dust coin can pay a fee now, from the last sync's paths. */
    val feeReady: Boolean,
    val tables: List<TableView>,
    val held: List<HeldBytes>,
    val padding: String,
    /** The following of new heights; null while the wallet does not follow. */
    val following: FollowingStatus? = null,
    /** The WebSocket to the topics and what it brought: null until one is opened; kept, as stopped, after a stop. */
    val socket: SocketView? = null,
    /**
     * The delay, in blocks, before an update reads privately what was found; and the blocks left before that read
     * (0: due), null when nothing waits.
     */
    val readDelay: Long = 0,
    val readIn: Long? = null,
    /** The transfers sent, oldest first. */
    val sent: List<SentTransfer> = emptyList(),
    /** Whether the server serves `mod-shielded` and `mod-dust`: null until asked, false when it answered `404`. */
    val served: Served = Served(),
    /** The unshielded outputs; null for a wallet that does not read them. */
    val unshielded: UnshieldedView? = null,
)

private fun n(value: Long): JSONValue = JSONValue.Number(JSONNumber(value))

private fun n(value: Int): JSONValue = JSONValue.Number(JSONNumber(value))

private fun n(value: Double): JSONValue = JSONValue.Number(JSONNumber(value))

private fun s(value: String): JSONValue = JSONValue.String(value)

private fun b(value: Boolean): JSONValue = JSONValue.Bool(value)

private fun orNull(value: String?): JSONValue = if (value != null) JSONValue.String(value) else JSONValue.Null

private fun orNull(value: Long?): JSONValue = if (value != null) n(value) else JSONValue.Null

private fun obj(vararg pairs: Pair<String, JSONValue>): JSONValue = JSONValue.Object(pairs.toList())

private fun boolOrNull(value: Boolean?): JSONValue = if (value != null) JSONValue.Bool(value) else JSONValue.Null

private fun arr(values: List<JSONValue>): JSONValue = JSONValue.Array(values)

val CoinView.json: JSONValue
    get() {
        val m = arrayListOf(
            "position" to n(position), "commitment" to s(commitment), "nullifier" to s(nullifier), "type" to s(type),
            "nonce" to s(nonce), "value" to s(value), "spent" to b(spent),
        )
        if (spentHeight != null && spentTransaction != null) {
            m.add("spentHeight" to n(spentHeight))
            m.add("spentTransaction" to n(spentTransaction))
        }
        m.add("foundAt" to n(foundAt))
        if (pathHeight != null) m.add("pathHeight" to n(pathHeight))
        if (sentIn != null) m.add("sentIn" to s(sentIn))
        m.add("groupReadFull" to b(groupReadFull))
        return JSONValue.Object(m.toList())
    }

val ChainView.json: JSONValue
    get() {
        val m = arrayListOf(
            "index" to n(index), "firstPosition" to n(firstPosition), "position" to n(position), "steps" to n(steps), "status" to s(status),
            "nightValue" to s(nightValue), "nightSpentTime" to orNull(nightSpentTime), "initialValue" to s(initialValue), "ctime" to s(ctime),
            "seq" to n(seq), "nonce" to s(nonce), "commitment" to s(commitment), "backingNight" to s(backingNight), "value" to s(value),
            "perSecond" to s(perSecond),
        )
        if (commitmentPathHeight != null) m.add("commitmentPathHeight" to n(commitmentPathHeight))
        if (generationPathHeight != null) m.add("generationPathHeight" to n(generationPathHeight))
        if (sentIn != null) m.add("sentIn" to s(sentIn))
        return JSONValue.Object(m.toList())
    }

val DustView.json: JSONValue
    get() = obj(
        "height" to orNull(height), "blockTime" to orNull(blockTime), "eraFirstHeight" to orNull(eraFirstHeight),
        "chains" to arr(chains.map { it.json }), "balance" to s(balance), "at" to s(at), "pending" to n(pending),
    )

val TableView.json: JSONValue
    get() = obj(
        "module" to s(module), "name" to s(name), "records" to orNull(records), "tables" to n(tables), "rows" to n(rows), "cols" to n(cols),
        "requestBytes" to n(requestBytes), "answerBytes" to n(answerBytes),
    )

val UnshieldedRead.json: JSONValue
    get() = obj("kind" to s(kind), "pages" to n(pages), "rows" to n(rows), "changed" to n(changed), "height" to n(height))

val UnshieldedSummary.json: JSONValue
    get() {
        val m = arrayListOf("served" to boolOrNull(served))
        val read = read
        if (read != null) m.add("read" to read.json)
        val error = error
        if (error != null) m.add("error" to s(error))
        return JSONValue.Object(m.toList())
    }

val UnshieldedOutputView.json: JSONValue
    get() {
        val m = arrayListOf(
            "intentHash" to s(intentHash), "outputNo" to n(outputNo), "type" to s(type), "value" to s(value),
            "height" to n(height), "txIndex" to n(txIndex), "blockTime" to orNull(blockTime), "spent" to b(spent),
        )
        val spentHeight = spentHeight
        val spentTransaction = spentTransaction
        if (spentHeight != null && spentTransaction != null) {
            m.add("spentHeight" to n(spentHeight))
            m.add("spentTransaction" to n(spentTransaction))
        }
        val sentIn = sentIn
        if (sentIn != null) m.add("sentIn" to s(sentIn))
        return JSONValue.Object(m.toList())
    }

/**
 * As the web wallet's `WalletView.unshielded`, but for `address`: the web wallet writes the owner's 32 bytes in hex,
 * this the Bech32m text the server takes.
 */
val UnshieldedView.json: JSONValue
    get() {
        var last: JSONValue = JSONValue.Null
        val lastRead = lastRead
        val members = lastRead?.read?.json?.members
        if (lastRead != null && members != null) last = JSONValue.Object(members + ("at" to s(lastRead.at)))
        val sums = balances.map { obj("type" to s(it.type), "value" to s(it.value), "spendable" to s(it.spendable)) }
        val m = arrayListOf("address" to s(address), "served" to boolOrNull(served), "problem" to orNull(problem), "height" to orNull(height))
        m.add("outputs" to arr(outputs.map { it.json }))
        m.add("balances" to arr(sums))
        m.add("topic" to s(topic.rawValue))
        m.add("inStep" to b(inStep))
        m.add("lastRead" to last)
        return JSONValue.Object(m.toList())
    }

val WalletView.json: JSONValue
    get() {
        val readInValue = readIn?.let { n(it) } ?: JSONValue.Null
        val servedValue = obj("shielded" to boolOrNull(served.shielded), "dust" to boolOrNull(served.dust))
        val unshieldedValue = unshielded?.json ?: JSONValue.Null
        return obj(
            "walletId" to s(walletId), "server" to s(server), "network" to s(network),
            "addresses" to obj("shielded" to s(addresses.shielded), "unshielded" to orNull(addresses.unshielded), "dust" to orNull(addresses.dust)),
            "genesis" to orNull(genesis),
            "served" to servedValue,
            "shielded" to obj(
                "height" to orNull(shieldedHeight), "blockTime" to orNull(shieldedBlockTime), "entries" to n(entries),
                "coins" to arr(coins.map { it.json }),
                "balances" to arr(balances.map { obj("type" to s(it.type), "value" to s(it.value)) }),
                "pending" to n(pending),
            ),
            "dust" to (dust?.json ?: JSONValue.Null),
            "unshielded" to unshieldedValue,
            "parameters" to (parameters ?: JSONValue.Null),
            "send" to obj(
                "prover" to orNull(prover), "node" to orNull(node), "prepared" to JSONValue.Null, "sent" to arr(sent.map { it.json }),
                "feeReady" to b(feeReady),
            ),
            "tables" to arr(tables.map { it.json }),
            "held" to arr(held.map { obj("what" to s(it.what), "bytes" to n(it.bytes)) }),
            "padding" to s(padding),
            "following" to (following?.json ?: JSONValue.Null),
            "socket" to (socket?.json ?: JSONValue.Null),
            "readDelay" to n(readDelay),
            "readIn" to readInValue,
        )
    }

val FollowingStatus.json: JSONValue
    get() = obj(
        "connected" to b(connected), "inStep" to b(inStep), "shieldedHeight" to orNull(shieldedHeight), "dustHeight" to orNull(dustHeight),
        "frames" to n(frames), "gaps" to n(gaps),
    )

val SocketMessageView.json: JSONValue
    get() = obj(
        "topic" to s(topic), "height" to n(height), "entries" to JSONValue.Object(entries.map { (name, bytes) -> name to n(bytes) }),
        "outcome" to s(outcome.rawValue),
    )

val SocketFrameView.json: JSONValue
    get() = obj("at" to s(at), "type" to s(type), "bytes" to n(bytes), "height" to orNull(height), "messages" to arr(messages.map { it.json }))

val SocketView.json: JSONValue
    get() = obj(
        "url" to s(url), "state" to s(state.rawValue), "since" to s(since), "topics" to arr(topics.map { s(it) }), "frames" to n(frames),
        "bytes" to n(bytes), "gaps" to n(gaps), "shieldedHeight" to orNull(shieldedHeight), "dustHeight" to orNull(dustHeight),
        "inStep" to b(inStep), "tailReads" to n(tailReads), "steps" to n(steps),
        "unshieldedTopic" to s(unshieldedTopic.rawValue), "unshieldedHeight" to orNull(unshieldedHeight),
        "log" to arr(log.map { it.json }), "lastFrame" to s(lastFrame),
    )

val PhaseCost.json: JSONValue
    get() {
        val m = arrayListOf(
            "phase" to s(phase), "requests" to n(requests), "calls" to n(calls), "bytesUp" to n(bytesUp),
            "bytesDown" to n(bytesDown), "ms" to n(ms), "networkMs" to n(networkMs),
        )
        val note = note
        if (note != null) m.add("note" to s(note))
        return JSONValue.Object(m.toList())
    }

val CostTotals.json: JSONValue
    get() = obj(
        "requests" to n(requests), "calls" to n(calls), "bytesUp" to n(bytesUp), "bytesDown" to n(bytesDown), "ms" to n(ms),
        "networkMs" to n(networkMs),
    )

val RequestLog.json: JSONValue
    get() = obj(
        "phase" to s(phase), "method" to s(method), "path" to s(path), "status" to n(status), "bytesUp" to n(bytesUp),
        "bytesDown" to n(bytesDown), "ms" to n(ms),
    )

val ShieldedSummary.json: JSONValue
    get() = obj(
        "height" to n(height), "blockTime" to s(blockTime), "entries" to n(entries), "nullifiers" to n(nullifiers),
        "newEntries" to n(newEntries), "newCandidates" to n(newCandidates), "settled" to n(settled), "dropped" to n(dropped),
        "pending" to n(pending), "first" to b(first),
    )

val DustSummary.json: JSONValue
    get() = obj(
        "height" to n(height), "blockTime" to s(blockTime), "eraFirstHeight" to n(eraFirstHeight), "firstCoins" to n(firstCoins),
        "spends" to n(spends), "leaves" to n(leaves), "newCandidates" to n(newCandidates), "newChains" to n(newChains), "moved" to n(moved),
        "pending" to n(pending), "first" to b(first),
    )

val SyncReport.json: JSONValue
    get() {
        val m = arrayListOf(
            "startedAt" to s(startedAt), "kind" to s(kind), "scanner" to s(scanner), "phases" to arr(phases.map { it.json }),
            "totals" to totals.json, "requests" to arr(requests.map { it.json }),
        )
        val shielded = shielded
        if (shielded != null) m.add("shielded" to shielded.json)
        val dust = dust
        if (dust != null) m.add("dust" to dust.json)
        val unshielded = unshielded
        if (unshielded != null) m.add("unshielded" to unshielded.json)
        m.add("log" to arr(log.map { s(it) }))
        val error = error
        if (error != null) m.add("error" to s(error))
        return JSONValue.Object(m.toList())
    }
