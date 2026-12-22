// The steps of a transfer after its draft that reach the node, as the web wallet's `finish` and `submitPrepared` take
// them (`src/send/transfer.ts`, `umbra-web-client` 3ba6dfb), over the node's client (`Node.kt`):
//
// 1. **The root against the node** (`checkRoot`): the node's chain is the wallet's (its genesis), and its own Zswap root
//    after the block of the wallet's last sync is the root the transfer's paths lead to. An unshielded transfer states no
//    root, since no shielded path is involved: only the genesis is compared (`checkGenesis`).
// 2. The proofs: the app's prover (`Prover`), where the web wallet posts to a proof server. The web wallet then checks
//    the finished transaction with the ledger package against a blank state (`checkWellFormed`). The app makes that
//    check, with the Rust library's `checkWellFormed`, for an unshielded transfer: it refuses with the ledger's reason,
//    before the node is asked, one that is unbalanced, wrongly signed or over a limit. A NIGHT transfer of several
//    outputs that costs more to dismiss than the ledger allows is refused earlier, by the draft, before any proof (spec
//    00099, decision 3); this check stays as the last guard. A shielded transfer goes to the node's verdict below
//    without it, as before: that verdict checks the same and more.
// 3. **The node's verdict** (`nodeVerdict`, a read: nothing is submitted).
// 4. **The submission** (`submitTransaction`), refused here when the transfer's Dust spend is already past the time the
//    chain takes it (`checkStillGood`), as `submitPrepared` refuses it.
//
// Two additions to the web wallet's steps, for a phone:
//
// - **A node that does not answer** (`withNode`): the web wallet waits as long as the node does. Here a connection is
//   closed when the node gives no answer within a time, and the step fails with that reason; for a submission the time
//   runs until its first status.
// - **A root that expired** (`expiredReason`): the node's verdict names, by the ledger's error codes, a transaction whose
//   Zswap root or Dust spend the chain no longer takes, or whose intent's time to live passed. The app then builds the
//   transfer again from a new sync instead of showing a refusal.
//
// What crosses here is the proved, bound transaction and public values; the unproved transaction never does.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/Sending.swift`.

package umbra.wallet

import java.net.URI
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The node's chain is the wallet's: its genesis is `genesis` (hex). Throws the web wallet's words otherwise. */
suspend fun checkGenesis(node: NodeConnection, genesis: String) {
    val theirs = genesisHash(node)
    if (theirs != genesis) {
        throw WalletError("the node's chain (genesis ${theirs.take(16)}…) is not the wallet's (${genesis.take(16)}…)")
    }
}

/**
 * The web wallet's "Root against the node": the node's genesis is `genesis` (hex), and its Zswap root after the block
 * at `height` is `root` (32 bytes, little-endian). Throws the web wallet's words otherwise.
 */
suspend fun checkRoot(node: NodeConnection, genesis: String, height: Long, root: ByteArray) {
    checkGenesis(node, genesis = genesis)
    val nodeRoot = zswapRootAt(node, height = height) ?: throw WalletError("the node has no block at height $height yet")
    if (!nodeRoot.contentEquals(root)) throw WalletError("the node's Zswap root after height $height is not the one the wallet's paths lead to")
}

/**
 * `submitPrepared`'s check before a submission: the transfer's Dust spend is not past `goodUntil` (seconds since 1970)
 * at `now` (milliseconds since 1970).
 */
fun checkStillGood(goodUntil: ULong, now: Long) {
    // A `goodUntil` past what milliseconds in a Long can hold is past any `now`: still good (the Swift would trap).
    if (goodUntil <= (Long.MAX_VALUE / 1000).toULong() && now > goodUntil.toLong() * 1000) {
        throw WalletError("the transfer's Dust spend is too old for the chain to take: prepare it again")
    }
}

/**
 * The ledger's refusals that mean the transfer was built against a state the chain has moved past, by the code the
 * node gives them as `Custom` (midnight-node `ledger/src/ledger_9/types.rs`, ledger 9): an unknown Zswap root, a Dust
 * spend out of its time window, an intent whose time to live passed (as invalid, and as malformed).
 */
val expiredCodes: Map<Long, String> = mapOf(
    241L to "the Zswap root its coins' paths lead to is not one the chain still takes",
    171L to "its Dust spend is outside the time the chain takes it",
    242L to "its intent's time to live has passed",
    228L to "its intent's time to live has passed",
)

/**
 * Why a verdict of the node (`invalid: Custom 241`, as `verdictOf` writes it) means the transfer must be built again,
 * or null for any other verdict.
 */
fun expiredReason(verdict: String): String? {
    val at = verdict.indexOf("Custom ")
    if (at < 0) return null
    val code = verdict.substring(at + "Custom ".length).takeWhile { it in '0'..'9' }.toLongOrNull() ?: return null
    return expiredCodes[code]
}

/**
 * Whether a submission that threw was refused: the node's refusal, or a status that drops the transaction (`invalid`,
 * `dropped`, `usurped`). Nothing was spent then, so what it marked is freed. A submission whose outcome is not known
 * (`SubmissionUnknown`: no block in time, a failed lookup of its block) is taken by its type first, whatever its words.
 */
fun submissionRefused(error: Throwable): Boolean {
    if (error is SubmissionUnknown) return false
    if (error is NodeRefusal) return true
    val words = (error as? WalletError)?.message ?: error.toString()
    return Regex("reports the transaction as (invalid|dropped|usurped)").containsMatchIn(words)
}

/** Whether the node did not answer in time (`withNode`). */
private class Silence {
    private val lock = ReentrantLock()
    private var fired = false
    private var answered = false

    /** The node answered: the time no longer runs. */
    fun answer() {
        lock.withLock { answered = true }
    }

    /** The time is up: true when nothing had answered. */
    fun fire(): Boolean = lock.withLock {
        if (answered) return@withLock false
        fired = true
        true
    }

    val silent: Boolean get() = lock.withLock { fired }
}

/**
 * Opens a connection to the node at `url`, runs `body` with it, and closes it. When the node gives no answer within
 * `answerWithin` seconds (the opening included), the connection is closed, which fails the call waiting, and this
 * throws "the node at … did not answer in N s". `body` is handed a function that stops the time (a submission's first
 * status), after which the node takes as long as it takes (a submission's own deadline then bounds it). `socket` makes
 * the WebSocket (OkHttp's by default; a test's stand-in).
 */
suspend fun <T> withNode(
    url: String,
    answerWithin: Double,
    socket: (URI) -> TopicSocket = { OkHttpTopicSocket(url = it) },
    body: suspend (node: NodeConnection, answered: () -> Unit) -> T,
): T {
    val seconds = answerWithin
    val silence = Silence()
    val words = "the node at $url did not answer in ${seconds.toInt()} s"
    val started = monotonicMilliseconds()
    // `open` says "did not answer" itself when its time is up.
    val node = NodeConnection.open(url, timeoutSeconds = seconds, socket = socket)
    val left = maxOf(0.5, seconds - (monotonicMilliseconds() - started) / 1000)
    return coroutineScope {
        val timer = launch {
            delay(left.seconds)
            if (silence.fire()) node.close()
        }
        try {
            body(node) { silence.answer() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (silence.silent) throw WalletError(words)
            throw e
        } finally {
            timer.cancel()
            node.close()
        }
    }
}
