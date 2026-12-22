// Following new heights: the wallet's WebSocket to the server's topics `shielded.generations` and
// `dust.generations` (UmbraDB's `docs/private-sync/common/generations-topic.md`), the files kept current between
// syncs, and the socket's record. Ported from the class `Follow` of the web wallet's `src/wallet.ts` and its socket's
// record (`SocketView`, the last 50 frames).
//
// Every incremental update runs the wallet's one path (`Wallet.update`, specification FR-012, FR-013 and FR-018): every
// file's missing bytes as of one target height T, the scan for the wallet's own entries, and the private read of what it
// found (the manifest of T, the masks that changed, the calls at T: what a sync sends) once the wallet's delay
// (`Wallet.readDelay`, in blocks, 0 by default) has passed since it was found. The bytes come three ways:
//
// - A topic message whose height follows the height the files are at (`Wallet.filesAt`): its bytes are appended to the
//   files held (shielded: the commitments and nullifier files; Dust: the first-coins map, the change log's entries of
//   the wallet's own records, the spend entries) and compared with the wallet's keys on the device: a new output of the
//   wallet's is a candidate, shown as incoming; a spend of one of its coins shows at once. The files are then at the
//   message's height. Nothing is sent, unless something found is due for its private read, at that height.
// - A missed height with the socket up (a message past the next one, or one while out of step): an update at the
//   height of the latest such message, a height the modules published. The WebSocket connected again, or an
//   unreadable frame: an update at the server's height. Every file is then at that height, in step with the topic.
// - The socket down: an update at the server's height about every 10 seconds.
//
// In step with the socket up and nothing due, the wallet sends nothing at all. A message at or below the files' height
// is already held. The files a message grew are saved within 30 seconds, with the state. The delay is counted from the
// height a thing was found at, against the latest height the wallet knows (`Wallet.heightSeen`: the topic's frames
// applied, and the `X-Umbra-Height` of the answers to its range reads).
//
// Where the web wallet runs everything on one thread, here a `Follow` and its wallet are driven from one context, their
// owner's (the app's `WalletModel` on the main thread, or a test's), one call at a time. `run` reads the socket's events
// and its clock's ticks in the caller's coroutine, and tells the owner when the follower's work is due
// (`work`: an update). The owner runs it in its line of requests and tells the follower of every sync its user asked
// for: `syncStarted` before it, `synced` after it, passed or not. While the
// wallet works (a sync, the follower's work, the other operations that suspend: `holdFrames`, `releaseFrames`), the
// messages that arrive wait and are taken after it by the same rule, as the web wallet's. Applying a message appends
// the spend entries in place; the commitments, nullifiers and first-coins files are arrays that do not grow, so a
// message that brings entries of one replaces it with a longer copy (`ShieldedWallet` and `DustWallet` never change one
// in place).
//
// Where the Swift port is stricter than the web wallet: a frame whose messages do not follow the topic's schema (an
// entry that is not lower-case hex, whole entries of its file, a spend chunk that does not decode) is unreadable as a
// whole and counted as a gap, nothing of it applied; the web wallet would throw part way through such a frame. A spend
// matched from a message also clears the coin's "not spent after all" mark and its clean reads, as the sync's own
// spends phase does (the web wallet's message adds the entry alone).
//
// A wallet that reads unshielded tokens (`Wallet.unshielded`) also subscribes to `unshielded.changes`, in a message of
// its own, with its address as the topic's filter: a server without the module or without topic filters refuses that
// message and leaves the first subscription as it is. An acknowledgement names every topic the connection holds, so the
// two are told apart by the topics named. Once the unshielded topic is acknowledged the wallet reads `changes` since
// the height its rows are synced to (every output, for a wallet that holds none), then applies each frame of the next
// height with no request, placed by the frame's own height and hash: every subscriber gets a frame a committed height,
// so one with no message of the wallet's address is a height with no change. A missed height, an incomplete message, a
// spend of an output not held, or a refused topic is read through `changes`: at once for a missed height, about every
// `tailReadSeconds` while the topic is refused and the routes are served, or a read failed. While the socket is down the
// updates made then read `changes` too. A server that serves neither sync module is followed for the unshielded topic
// alone; a module the server does not serve (`Wallet.served`) is not subscribed to and does not hold the files out of
// step.
//
// Where the web wallet reads the unshielded routes on a line of its own, here that read is the follower's work as an
// update is: asked of the owner (`due`), run in its line of requests (`work`). Frames that arrive from the moment a
// read is asked for at once until a read ends wait for it, as do those that arrive during the wallet's other work.
// Ported from the iOS wallet's `Sources/UmbraWallet/Follow.swift`.

package umbra.wallet

import java.net.URI
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import umbra.client.Bytes
import umbra.client.GenerationsMessage
import umbra.client.JSON
import umbra.client.SpendChunk
import umbra.client.SyncModule
import umbra.client.commitmentEntryBytes
import umbra.client.commitmentPointBytes
import umbra.client.decodeSpendChunks
import umbra.client.firstCoinChangeBytes
import umbra.client.firstCoinChanges
import umbra.client.firstCoinChangesOf
import umbra.client.firstCoinMapEntryBytes
import umbra.client.firstCoinMatches
import umbra.client.nullifierEntryBytes
import umbra.client.nullifierMatches
import umbra.client.spendPrefixBytes
import umbra.client.withSpentTime

/** What became of a topic's message. */
enum class SocketOutcome(val rawValue: String) {
    applied("applied"),
    alreadyHeld("already held"),
    gap("gap"),

    /** The files are at no known height: the message cannot apply until a manifest puts them in step. */
    outOfStep("out of step"),
    waitingForTheWallet("waiting for the wallet"),
    notATopicOfThisWallet("not a topic of this wallet"),

    /** A message of `unshielded.changes` that says its rows are not in it: the routes are read. */
    incomplete("incomplete, read by the route"),
}

/** One message of a frame: its topic, its height, the bytes of each of its entries, and what became of it. */
data class SocketMessageView(
    val topic: String,
    val height: Long,
    /**
     * Per name, in the order the message gives them, the bytes it brought (Swift's `(name:, bytes:)` tuples); for a
     * message of `unshielded.changes`, `created` and `spent`, each with its number of rows.
     */
    val entries: List<Pair<String, Long>>,
    val outcome: SocketOutcome,
)

/**
 * One frame received: when, its type (`subscribed`, `height`, `unreadable`, or what the server named), its size and
 * its messages.
 */
data class SocketFrameView(
    val at: String,
    val type: String,
    /** Characters, as received (UTF-16 units, as Swift's `utf16.count`). */
    val bytes: Long,
    /** The height of its first message; null for a frame with none. */
    val height: Long?,
    val messages: List<SocketMessageView>,
)

/** Where the socket stands. */
enum class SocketState(val rawValue: String) {
    connecting("connecting"),
    connected("connected"),
    stopped("stopped"),
}

/**
 * The WebSocket to the topics: its state, its counts, and the last frames. Everything here is public data, the same
 * for every wallet.
 */
data class SocketView(
    val url: String,
    val state: SocketState,
    /** When the state last changed. */
    val since: String,
    val topics: List<String>,
    /** Frames of type `height` received. */
    val frames: Long,
    /** Characters received in all, every frame counted. */
    val bytes: Long,
    val gaps: Long,
    val shieldedHeight: Long?,
    val dustHeight: Long?,
    /** Whether the files are at a known height that the topic's next message follows: then the wallet sends nothing. */
    val inStep: Boolean,
    /** Updates made while the socket was down (the files' tails), and to put the files in step while it was up. */
    val tailReads: Long,
    val steps: Long,
    /** The last frames, oldest first. */
    val log: List<SocketFrameView>,
    /** The last frame as received, cut after 2,000 characters. */
    val lastFrame: String,
    /** The subscription to `unshielded.changes` on this socket, and the height the unshielded rows are synced to. */
    val unshieldedTopic: UnshieldedTopicState = UnshieldedTopicState.none,
    val unshieldedHeight: Long? = null,
)

/** The following as the status shows it (the web wallet's `WalletView.following`). */
data class FollowingStatus(
    val connected: Boolean,
    /** Whether the files are at a known height that the topic's next message follows. */
    val inStep: Boolean,
    val shieldedHeight: Long?,
    val dustHeight: Long?,
    val frames: Long,
    val gaps: Long,
)

/** What a topics socket tells its follower, in order; `closed` is the last. */
sealed class TopicSocketEvent {
    data object opened : TopicSocketEvent()

    data class message(val text: String) : TopicSocketEvent()

    data object closed : TopicSocketEvent()
}

/** A WebSocket as the follower uses one: OkHttp's (`OkHttpTopicSocket`), or a test's stand-in. */
interface TopicSocket {
    /**
     * The socket's events, in the order they happened, ending after `closed`: a channel that buffers without bound (the
     * Swift's `AsyncStream`, unbounded), closed after `closed`, read by one reader.
     */
    val events: ReceiveChannel<TopicSocketEvent>

    fun send(text: String)

    /** Closes the socket; its events end with `closed`. */
    fun close()
}

/** A topic's message as a frame carries it. */
internal class TopicMessage(
    val topic: String,
    val value: GenerationsMessage,
    /** The spend chunks of a `mod-dust` message, decoded when the frame was read. */
    val spendChunks: List<SpendChunk>,
)

/** What an `error` frame refused (Swift's tuple of `FrameRead.error`). */
internal data class FrameError(val code: String, val message: String)

/** A frame as read whole, before anything of it is applied. */
internal data class FrameRead(
    val type: String,
    /** The messages of the `generations` topics. */
    val messages: List<TopicMessage> = emptyList(),
    /** The frame's own height: a `height` frame's, and the height a `subscribed` frame acknowledges at. */
    val height: Long? = null,
    /** A `height` frame's block hash, hex. */
    val hash: String? = null,
    /** Whether a `height` frame gave its messages as a list (empty for a height with none of the topics held). */
    val listed: Boolean = false,
    /** The topics a `subscribed` frame says the connection holds. */
    val topics: List<String>? = null,
    /** What an `error` frame refused. */
    val error: FrameError? = null,
    /** The messages of `unshielded.changes`: one an address the block touched. */
    val unshielded: List<UnshieldedChanges> = emptyList(),
)

/** A frame as read: unreadable, or what it holds. */
internal sealed class ReadFrame {
    data object unreadable : ReadFrame()

    class frame(val frame: FrameRead) : ReadFrame()
}

/**
 * A frame's height for the unshielded rows: its message of this wallet's address when it has one, and its line in the
 * log.
 */
private class UnshieldedHeight(
    val height: Long,
    val hash: String?,
    val message: UnshieldedChanges?,
    val serial: Long,
    val index: Int?,
)

/** How many frames the socket's log keeps. */
const val socketLogFrames: Int = 50

/**
 * What the follower's loop reads: a socket's event (of the socket it opened as the number given), its clock's tick,
 * the time to open another socket.
 */
private sealed class LoopEvent {
    class socket(val number: Int, val event: TopicSocketEvent) : LoopEvent()

    data object tick : LoopEvent()

    data object reconnect : LoopEvent()
}

/** A message that arrived while the wallet worked, with its line in the log. */
private class Waiting(val message: TopicMessage, val serial: Long, val index: Int)

/** The wallet's connection to the topics, and the files kept current between syncs. */
class Follow internal constructor(internal val wallet: Wallet) {
    companion object {
        /** How long after the socket closed the follower opens another. */
        const val reconnectSeconds: Double = 3.0

        /** How often the files' tails are read while the socket is down, and a manifest tried while they are out of step. */
        const val tailReadSeconds: Double = 10.0

        /** How long after a message applied the files it grew are saved, at most. */
        const val saveAfterSeconds: Double = 30.0

        /**
         * Reads a frame whole, before anything of it is applied: its JSON, its type, its own height and hash, the topics
         * a `subscribed` frame names, what an `error` frame refused, and for a `height` frame each message by its topic's
         * schema: the entries of the wallet's own `generations` topics checked to be whole entries of their files (and
         * the spend chunks decoded), a message of `unshielded.changes` to be `{ address, spent, created }`. One message
         * that is not of its topic's shape makes the frame unreadable.
         */
        @Suppress("UNUSED_PARAMETER")
        internal fun read(raw: String, wallet: Wallet): ReadFrame {
            val json = runCatching { JSON.value(raw) }.getOrNull() ?: return ReadFrame.unreadable
            if (json.members == null) return ReadFrame.unreadable
            val type = json["type"]?.string ?: "untyped"
            var topics: List<String>? = null
            val named = json["topics"]?.array
            if (type == "subscribed" && named != null) {
                val names = named.mapNotNull { it.string }
                if (names.size == named.size) topics = names
            }
            var error: FrameError? = null
            val refused = json["error"]
            if (type == "error" && refused != null && refused.members != null) {
                error = FrameError(code = refused["code"]?.string ?: "unknown", message = refused["message"]?.string ?: "")
            }
            val frame = FrameRead(type = type, height = unshieldedInteger(json["height"]), hash = unshieldedHex32(json["hash"]), topics = topics, error = error)
            if (type != "height") return ReadFrame.frame(frame)
            val given = json["messages"]
            if (given == null || given.isNull) return ReadFrame.frame(frame)
            val list = given.array ?: return ReadFrame.unreadable
            val messages = ArrayList<TopicMessage>()
            val unshielded = ArrayList<UnshieldedChanges>()
            for (item in list) {
                val topic = item["topic"]?.string
                val value = item["value"]
                if (topic == null || value == null) return ReadFrame.unreadable
                if (topic == unshieldedTopic) {
                    // Its value names no height: the frame's own is the block's.
                    unshielded.add(readUnshieldedChanges(value) ?: return ReadFrame.unreadable)
                    continue
                }
                val message = runCatching { GenerationsMessage.decode(value) }.getOrNull() ?: return ReadFrame.unreadable
                var chunks: List<SpendChunk> = emptyList()
                fun whole(name: String, size: Int): Boolean = (message.added(name)?.size ?: 0) % size == 0
                if (topic == GenerationsMessage.topic(SyncModule.shielded)) {
                    if (!whole("commitments", commitmentEntryBytes) || !whole("nullifiers", nullifierEntryBytes)) return ReadFrame.unreadable
                } else if (topic == GenerationsMessage.topic(SyncModule.dust)) {
                    if (!whole("first-coins", firstCoinMapEntryBytes) || !whole("first-coins-changes", firstCoinChangeBytes)) return ReadFrame.unreadable
                    if (runCatching { firstCoinChanges(message.added("first-coins-changes") ?: ByteArray(0)) }.isFailure) return ReadFrame.unreadable
                    val spends = message.added("spends") ?: ByteArray(0)
                    if (spends.isNotEmpty()) {
                        chunks = runCatching { decodeSpendChunks(spends) }.getOrNull() ?: return ReadFrame.unreadable
                    }
                }
                messages.add(TopicMessage(topic = topic, value = message, spendChunks = chunks))
            }
            return ReadFrame.frame(frame.copy(messages = messages.toList(), listed = true, unshielded = unshielded.toList()))
        }
    }

    var stopped: Boolean = false
        private set
    private var connected = false

    /** Subscriptions taken: a later one is the WebSocket connected again, a missed height. */
    private var subscriptions = 0L
    private var frames = 0L
    private var gaps = 0L
    private var tailReads = 0L
    private var steps = 0L

    /**
     * The height of the latest message that showed a missed height, or came while the files were out of step, with the
     * socket up: the next update reads every file as of it (a height the modules published) and asks the server for
     * none. Null after a reconnect or an unreadable frame: the update asks the server.
     */
    private var missedHeight: Long? = null
    private var url: String = ""
    private var state: SocketState = SocketState.connecting
    private var since: String = isoNow()
    private var topics: List<String> = emptyList()
    private var bytes = 0L

    /** The last frames, each with a number of its own, so a message that waits can set its outcome once taken. */
    private val log = ArrayList<Pair<Long, SocketFrameView>>()
    private var serial = 0L
    private var lastFrame = ""

    /** Messages that arrived while the wallet worked, each with its line in the log. */
    private var waiting: List<Waiting> = emptyList()

    /**
     * Whether the wallet works (a sync, the follower's work, another operation that suspends): messages wait for its
     * end.
     */
    var holding: Boolean = false
        private set

    /**
     * A catch-up asked for while the wallet works (a reconnect, an unreadable frame): made again once its frames are
     * taken, as the work's own write of the files' heights undoes it (spec 00105, C2).
     */
    private var catchUpHeld = false
    private var socket: TopicSocket? = null

    /** When the next step or tail read is due, in seconds of `clock`; null while none is (in step with the socket up). */
    var dueAt: Double? = null
        private set

    /** Whether the owner was asked for the follower's work and has not run it yet. */
    private var workAsked = false

    /** When the files the messages grew are to be saved, in seconds of `clock`; null while none waits. */
    private var saveAt: Double? = null

    /** Whether the time of the next step or tail read came and the owner has not run it yet. */
    private var filesDue = false

    /** Whether this socket's subscription to the `generations` topics was acknowledged. */
    private var filesAcked = false

    /** Whether this socket sent the subscription to `unshielded.changes`, and what the server answered. */
    private var unshieldedSent = false
    var unshieldedSubscription: UnshieldedTopicState = UnshieldedTopicState.none
        private set

    /** A read of `changes` is due: the subscription was just taken, or a height was missed. */
    private var unshieldedGap = true

    /** Frames that arrived while the wallet worked, or while a read of the unshielded routes was asked for at once. */
    private var unshieldedWaiting: List<UnshieldedHeight> = emptyList()

    /** When the next read of the unshielded routes is due, in seconds of `clock`; null while none is. */
    var unshieldedDueAt: Double? = null
        private set

    /** Whether a read of the unshielded routes was asked for at once and none ended since: the topic's frames wait. */
    private var unshieldedAsked = false

    /**
     * Rises at each event a read under way may not cover: a socket opened or closed, a read asked for at once, a frame
     * that could not be placed. A read that began before the last rise leaves what that event asked for standing.
     */
    private var unshieldedEpoch = 0L

    /**
     * When the wallet's current work began (a sync, the follower's work, another operation that suspends): the reads
     * of the unshielded routes ended until then, and the epoch.
     */
    private var heldReads = 0L
    private var heldEpoch = 0L

    /** The interval of the tail reads; `run` sets it. */
    internal var tailReadSeconds: Double = Follow.tailReadSeconds

    /** Seconds on a monotonic clock. */
    internal var clock: () -> Double = { monotonicMilliseconds() / 1000 }

    init {
        url = address
    }

    /** The WebSocket's address: the server's, `ws` for `http` and `wss` for `https`. */
    val address: String
        get() {
            val server = wallet.server
            return if (server.startsWith("http")) "ws" + server.drop(4) else server
        }

    /** Whether the files are at a known height that the topic's next message follows. A module not served has none. */
    val inStep: Boolean
        get() = (wallet.served.shielded == false || wallet.filesAt.shielded != null) &&
            (wallet.dust == null || wallet.served.dust == false || wallet.filesAt.dust != null)

    /** Whether the unshielded rows are at a height the topic's next frame follows. */
    val unshieldedInStep: Boolean
        get() = connected && unshieldedSubscription == UnshieldedTopicState.subscribed && !unshieldedGap && wallet.unshielded?.state?.height != null

    // The owner's syncs and the wallet's other work.

    /** Before a sync: the messages that arrive wait for its end. */
    fun syncStarted() {
        hold()
    }

    /**
     * After a sync, passed or not: the files are at the heights it left (`Wallet.filesAt`: a manifest's, unless a
     * manifest was behind the files, which are read before it); the messages that arrived while it ran are applied now,
     * those of heights the sync already read left out; and the follower's work is due at once when the files are out
     * of step with the socket up.
     */
    fun synced() {
        holding = false
        workAsked = false
        filesDue = false
        tookReads()
        drain()
        schedule(soon = true)
    }

    /**
     * Before another operation of the wallet that suspends (the read of where coins were spent, the scan's
     * measurement, the tail reads on a return): the messages that arrive wait for its end.
     */
    fun holdFrames() {
        hold()
    }

    /**
     * After such an operation: the messages that waited are taken by the rule, at the heights held. Returns whether a read
     * of the unshielded routes made during it, with the frames that waited, covers what the socket brought meanwhile:
     * false after an event that leaves another read due or lost frames that waited (`unshieldedEpoch`: a subscription
     * acknowledged, a frame that cannot be read or placed, the socket closed, Stop).
     */
    fun releaseFrames(): Boolean {
        holding = false
        tookReads()
        drain()
        schedule(soon = !inStep)
        return unshieldedEpoch == heldEpoch
    }

    /**
     * The wallet's work begins: the messages that arrive wait for its end. What the wallet reads of the follower during
     * it is set now, on the owner's thread: whether the topic keeps the unshielded rows current.
     */
    private fun hold() {
        holding = true
        heldReads = wallet.unshieldedReads
        heldEpoch = unshieldedEpoch
        wallet.unshieldedFollowed = unshieldedInStep
    }

    /** The wallet's work ended: the reads of the unshielded routes it made, if any, are taken (`afterUnshielded`). */
    private fun tookReads() {
        if (wallet.unshieldedReads != heldReads) afterUnshielded(epoch = heldEpoch)
    }

    /**
     * The follower's work, which the owner runs in its line of requests when told: an update (`Wallet.update`). In step
     * with the socket up, only the private read of what a message brought, when it is due, at the height the messages
     * left the files at; with the socket up and the files out of step, every file as of the missed message's height
     * (the server's, after a reconnect), which puts them in step; with the socket down, every file as of the server's
     * height. Each with the private read when it is due. Nothing when a sync ran since it was asked for (it schedules
     * the work again).
     *
     * And the read of the unshielded routes when it is due: an update makes it while the topic does not keep the rows
     * current; with no update, the read alone.
     *
     * It runs in the caller's coroutine, as `run` does: what it changes of the follower is changed there, between the
     * socket's events, and only the wallet's own work (`Wallet.update`, `Wallet.readUnshielded`) runs off it.
     */
    suspend fun work() {
        if (!workAsked || stopped) return
        workAsked = false
        val files = filesDue
        filesDue = false
        val unshielded = unshieldedDueAt?.let { clock() >= it } ?: false
        hold()
        if (!files) {
            // Asked for the unshielded rows alone.
        } else if (connected && inStep) {
            if (wallet.privateReadDue()) {
                val at = listOfNotNull(wallet.filesAt.shielded, wallet.filesAt.dust).maxOrNull()
                wallet.update(readFiles = false, height = at)
            }
        } else if (connected) {
            steps += 1
            val at = missedHeight
            missedHeight = null
            wallet.update(readFiles = true, height = at)
        } else {
            tailReads += 1
            missedHeight = null
            wallet.update(readFiles = true, height = null)
        }
        if (unshielded && wallet.unshieldedReads == heldReads && !stopped && currentCoroutineContext().isActive) wallet.readUnshielded()
        holding = false
        tookReads()
        drain()
        schedule()
    }

    /** The messages that waited, taken by the rule now; none once stopped. */
    private fun drain() {
        if (stopped) return
        val taken = waiting
        waiting = emptyList()
        var applied = false
        for (w in taken) {
            val outcome = apply(w.message)
            applied = applied || outcome == SocketOutcome.applied
            setOutcome(outcome, serial = w.serial, index = w.index)
        }
        if (applied) {
            saveSoon()
            wallet.noteChainsToCheck()
        }
        if (catchUpHeld) {
            catchUpHeld = false
            catchUp()
            schedule(soon = true)
        }
        // The unshielded frames that waited: after the read asked for, when one was.
        if (!unshieldedAsked) {
            val heights = unshieldedWaiting
            unshieldedWaiting = emptyList()
            for (item in heights) applyUnshielded(item)
        }
        scheduleUnshielded()
    }

    private fun setOutcome(outcome: SocketOutcome, serial: Long, index: Int) {
        val i = log.indexOfFirst { it.first == serial }
        if (i < 0 || index >= log[i].second.messages.size) return
        val frame = log[i].second
        val messages = frame.messages.toMutableList()
        messages[index] = messages[index].copy(outcome = outcome)
        log[i] = Pair(serial, frame.copy(messages = messages.toList()))
    }

    // The unshielded rows.

    /**
     * After the reads of the unshielded routes that the wallet's work made (a sync's, an update's, the read of `work`),
     * passed or not, on the owner's thread and before the frames that waited are taken (`drain`): one that passed put
     * the rows at the server's height; one that failed is tried again in about `tailReadSeconds`. Work that began before
     * an event its reads may not cover (`unshieldedEpoch`) leaves that event's read due.
     */
    private fun afterUnshielded(epoch: Long) {
        val half = wallet.unshielded ?: return
        if (stopped || epoch != unshieldedEpoch) return
        unshieldedAsked = false
        unshieldedDueAt = null
        if (half.served == true && half.problem == null) {
            unshieldedGap = false
        } else if (half.served != false && half.problem != null) {
            // A read that failed, a sync's included, is tried again whatever the frames keep current meanwhile: its
            // reason shows until a read passes.
            unshieldedGap = true
        }
        // A server found to serve the module after this socket opened without its subscription: it is sent now.
        if (half.served == true && connected && !unshieldedSent) subscribeUnshielded()
    }

    /**
     * A frame of the unshielded topic that the rows cannot follow (a missed height, a frame that cannot be read or
     * placed): the routes are read, at once unless the last read failed (then at its interval, so a server that keeps
     * failing is asked about every `tailReadSeconds`, not at every height); a read under way does not cover it.
     * `counted`: the frame's gap is counted already (the files').
     */
    private fun missedUnshielded(counted: Boolean = false) {
        val half = wallet.unshielded ?: return
        if (!counted) gaps += 1
        unshieldedGap = true
        unshieldedEpoch += 1
        scheduleUnshielded(soon = half.problem == null)
    }

    /** The subscription to `unshielded.changes`, with the wallet's address as its filter. */
    private fun unshieldedSubscriptionText(address: String): String =
        "{\"type\":\"subscribe\",\"topics\":{\"$unshieldedTopic\":{\"address\":[\"$address\"]}}}"

    private fun subscribeUnshielded() {
        val half = wallet.unshielded ?: return
        val socket = socket ?: return
        socket.send(unshieldedSubscriptionText(half.address))
        unshieldedSent = true
    }

    /**
     * The next read of the unshielded routes while the socket is up and the topic does not keep the rows current (a
     * missed height, a read that failed, a refused topic): at once (`soon`) for a missed height, else in about
     * `tailReadSeconds`. None while the server does not serve the module, and none while the socket is down: the updates
     * made then read the routes too.
     */
    private fun scheduleUnshielded(soon: Boolean = false) {
        val half = wallet.unshielded
        val needed = !stopped && half != null && connected && unshieldedSubscription != UnshieldedTopicState.none && half.served != false &&
            !unshieldedInStep
        if (!needed) {
            if (!unshieldedAsked) unshieldedDueAt = null
            return
        }
        if (soon) {
            askUnshielded()
        } else if (unshieldedDueAt == null) {
            unshieldedDueAt = clock() + tailReadSeconds
        }
    }

    /** A read of the unshielded routes at once: the frames that arrive wait for its end. */
    private fun askUnshielded() {
        if (stopped || wallet.unshielded == null) return
        unshieldedAsked = true
        unshieldedDueAt = clock()
        unshieldedEpoch += 1
    }

    /** A frame's height for the unshielded rows: applied now, or after the wallet's work or the read asked for. */
    private fun unshieldedHeight(item: UnshieldedHeight) {
        if (holding || unshieldedAsked) unshieldedWaiting = unshieldedWaiting + item else applyUnshielded(item)
    }

    private fun applyUnshielded(item: UnshieldedHeight) {
        val half = wallet.unshielded ?: return
        val (outcome, changed) = half.applyFrame(height = item.height, hash = item.hash, message = item.message)
        val index = item.index
        if (index != null) {
            val shown = when (outcome) {
                UnshieldedFrameOutcome.applied -> SocketOutcome.applied
                UnshieldedFrameOutcome.alreadyHeld -> SocketOutcome.alreadyHeld
                UnshieldedFrameOutcome.gap -> SocketOutcome.gap
                UnshieldedFrameOutcome.incomplete -> SocketOutcome.incomplete
                UnshieldedFrameOutcome.outOfStep -> SocketOutcome.outOfStep
            }
            setOutcome(shown, serial = item.serial, index = index)
        }
        when (outcome) {
            UnshieldedFrameOutcome.applied -> {
                // Rows that changed are saved now; a height with no change of this address is saved with the files.
                if (changed > 0) {
                    try {
                        wallet.unshieldedChanged()
                        // A transfer sent whose outputs now show spent frees its marks (the web wallet's `unshieldedChanged`).
                        wallet.settleSent(scope = SettleScope.unshielded)
                    } catch (error: Exception) {
                        saveSoon()
                    }
                } else {
                    saveSoon()
                }
            }
            UnshieldedFrameOutcome.alreadyHeld -> {}
            // A missed height, an incomplete message, or nothing read yet.
            UnshieldedFrameOutcome.gap, UnshieldedFrameOutcome.incomplete, UnshieldedFrameOutcome.outOfStep -> missedUnshielded()
        }
    }

    /**
     * The next update: none while the socket is up, the files in step and nothing due for its private read; at once
     * (`soon`) for files out of step with the socket up, and when a private read is due with the socket up; else in about
     * `tailReadSeconds`. A time already set is kept: a socket that fails to open again every few seconds does not put the
     * tail reads off.
     */
    internal fun schedule(soon: Boolean = false) {
        val readDue = wallet.privateReadDue()
        if (stopped || (connected && inStep && !readDue)) {
            dueAt = null
            return
        }
        val now = connected && (soon || readDue)
        if (dueAt != null && !now) return
        dueAt = clock() + (if (now) 0.0 else tailReadSeconds)
    }

    /** The files the messages grew are saved within `saveAfterSeconds`. */
    private fun saveSoon() {
        if (saveAt == null && !stopped) saveAt = clock() + saveAfterSeconds
    }

    /**
     * At each tick of the loop: asks the owner for the follower's work when it is due, and saves the files the messages
     * grew when that is due and the wallet does not work. Returns whether anything changed.
     */
    internal fun tick(due: () -> Unit): Boolean {
        val now = clock()
        var changed = false
        val at = dueAt
        if (!workAsked && at != null && now >= at) {
            dueAt = null
            filesDue = true
        }
        val unshieldedAt = unshieldedDueAt
        if (!workAsked && (filesDue || (unshieldedAt != null && now >= unshieldedAt))) {
            workAsked = true
            due()
            changed = true
        }
        val saveDue = saveAt
        if (saveDue != null && now >= saveDue && !holding) {
            saveAt = null
            runCatching { wallet.saveFiles() }
        }
        return changed
    }

    // What it shows.

    val socketView: SocketView
        get() = SocketView(
            url = url, state = state, since = since, topics = topics, frames = frames, bytes = bytes, gaps = gaps,
            shieldedHeight = wallet.filesAt.shielded, dustHeight = wallet.filesAt.dust, inStep = inStep, tailReads = tailReads,
            steps = steps, log = log.map { it.second }, lastFrame = lastFrame, unshieldedTopic = unshieldedSubscription,
            unshieldedHeight = wallet.unshielded?.state?.height,
        )

    val status: FollowingStatus
        get() = FollowingStatus(
            connected = connected, inStep = inStep, shieldedHeight = wallet.filesAt.shielded, dustHeight = wallet.filesAt.dust,
            frames = frames, gaps = gaps,
        )

    private fun setState(next: SocketState) {
        if (state == next) return
        state = next
        since = isoNow()
    }

    private fun record(frame: SocketFrameView, raw: String): Long {
        val length = raw.length
        bytes += length
        lastFrame = if (length > 2000) {
            // Cut after 2,000 UTF-16 units; half a pair left at the cut is read as U+FFFD, as Swift decodes it.
            val cut = raw.substring(0, 2000).let { if (Character.isHighSurrogate(it.last())) it.dropLast(1) + "�" else it }
            "$cut… ($length characters in all)"
        } else {
            raw
        }
        serial += 1
        log.add(Pair(serial, frame))
        if (log.size > socketLogFrames) log.subList(0, log.size - socketLogFrames).clear()
        return serial
    }

    // The socket's events.

    /**
     * A socket is being opened: its address is recorded. A new connection holds no subscription: what the last one
     * acknowledged is not this one's.
     */
    fun connecting() {
        url = address
        filesAcked = false
        unshieldedSent = false
        unshieldedSubscription = UnshieldedTopicState.none
        unshieldedGap = true
        unshieldedWaiting = emptyList()
        unshieldedAsked = false
        unshieldedDueAt = null
        unshieldedEpoch += 1
    }

    /**
     * The socket opened: the topics of this wallet, and the subscriptions to send, in order. The `generations` topics
     * of the modules the server serves (or may serve: not asked yet), in one message; with none, the open socket is the
     * connection. Then, for a wallet that reads unshielded tokens, `unshielded.changes` in a message of its own, with
     * the wallet's address as its filter: a server that refuses it keeps the first subscription. Not to a server whose
     * routes answered that it does not serve the module: the address is not sent to it, and a later read that finds the
     * module served sends the subscription then (`afterUnshielded`).
     */
    fun opened(): List<String> {
        topics = (if (wallet.served.shielded == false) emptyList() else listOf(GenerationsMessage.topic(SyncModule.shielded))) +
            (if (wallet.dust == null || wallet.served.dust == false) emptyList() else listOf(GenerationsMessage.topic(SyncModule.dust)))
        val out = ArrayList<String>()
        if (topics.isEmpty()) {
            filesAcked = true
            connected = true
            setState(SocketState.connected)
            schedule()
        } else {
            out.add("{\"type\":\"subscribe\",\"topics\":[${topics.joinToString(",") { "\"$it\"" }}]}")
        }
        val half = wallet.unshielded
        if (half != null && half.served != false) {
            out.add(unshieldedSubscriptionText(half.address))
            unshieldedSent = true
        }
        return out.toList()
    }

    /**
     * A frame received. Returns whether the private read of what was found is due after it (the follower's work is then
     * asked for at once, with the socket up).
     */
    fun received(raw: String): Boolean {
        val now = isoNow()
        val read = read(raw, wallet = wallet)
        if (read !is ReadFrame.frame) {
            // A frame the wallet cannot read is a gap of no known height: the files are out of step until an update at
            // the server's height puts them back.
            gaps += 1
            catchUp()
            record(SocketFrameView(at = now, type = "unreadable", bytes = raw.length.toLong(), height = null, messages = emptyList()), raw)
            schedule(soon = true)
            if (unshieldedSubscription == UnshieldedTopicState.subscribed) missedUnshielded(counted = true)
            return false
        }
        val frame = read.frame
        val type = frame.type
        if (type == "subscribed") {
            record(SocketFrameView(at = now, type = type, bytes = raw.length.toLong(), height = null, messages = emptyList()), raw)
            // The acknowledgement names every topic the connection holds: the first one is the `generations` topics', and
            // one that names the unshielded topic is that subscription's. One that names no topic is taken as the first.
            val named = frame.topics
            val files = named == null || named.contains(GenerationsMessage.topic(SyncModule.shielded)) || named.contains(GenerationsMessage.topic(SyncModule.dust))
            if (files && !filesAcked) {
                filesAcked = true
                connected = true
                setState(SocketState.connected)
                // The WebSocket connected again: a missed height, whatever the files held (nothing is replayed); the update
                // asks the server its height. The first subscription of files in step: the next message applies, and
                // nothing is sent.
                if (subscriptions > 0) catchUp()
                subscriptions += 1
                schedule(soon = true)
            }
            if (named?.contains(unshieldedTopic) == true && unshieldedSubscription != UnshieldedTopicState.subscribed) {
                unshieldedSubscription = UnshieldedTopicState.subscribed
                topics = topics.filter { it != unshieldedTopic } + unshieldedTopic
                // The routes up to the acknowledgement's height, then the frames: `changes` since the height the rows are
                // synced to, or every output for a wallet that holds none. Frames that arrive meanwhile wait.
                unshieldedGap = true
                askUnshielded()
            }
            return wallet.privateReadDue()
        }
        if (type == "error") {
            record(SocketFrameView(at = now, type = type, bytes = raw.length.toLong(), height = null, messages = emptyList()), raw)
            // The refusal of the unshielded topic: the one that follows the first acknowledgement, or one that names it.
            // The routes say whether the module is served at all: where they are, the rows are read about every
            // `tailReadSeconds`.
            if (unshieldedSent && unshieldedSubscription == UnshieldedTopicState.none &&
                (filesAcked || frame.error?.message?.contains(unshieldedTopic) == true)
            ) {
                unshieldedSubscription = UnshieldedTopicState.refused
                // Not where a read already found the module not served.
                if (wallet.unshielded?.served != false) askUnshielded()
            }
            return false
        }
        if (type != "height") {
            record(SocketFrameView(at = now, type = type, bytes = raw.length.toLong(), height = null, messages = emptyList()), raw)
            return false
        }
        frames += 1
        val wasInStep = inStep
        val number = serial + 1
        val records = ArrayList<SocketMessageView>()
        var applied = false
        for ((index, message) in frame.messages.withIndex()) {
            var view = SocketMessageView(
                topic = message.topic, height = message.value.height,
                entries = message.value.entries.map { Pair(it.name, it.bytes.size.toLong()) }, outcome = SocketOutcome.waitingForTheWallet,
            )
            // The wallet's work changes the files: a message that arrives meanwhile waits for its end.
            if (holding) {
                waiting = waiting + Waiting(message = message, serial = number, index = index)
            } else {
                view = view.copy(outcome = apply(message))
                applied = applied || view.outcome == SocketOutcome.applied
            }
            records.add(view)
        }
        // The unshielded rows: the frame's own height, with the message of this wallet's address when the block changed
        // something of it. A frame with no such message is a height with no change.
        val half = wallet.unshielded
        var mine: UnshieldedChanges? = null
        var mineIndex: Int? = null
        var mineCount = 0
        for (changes in frame.unshielded) {
            val own = half != null && changes.address == half.address
            records.add(
                SocketMessageView(
                    topic = unshieldedTopic, height = frame.height ?: 0L,
                    entries = listOf(Pair("created", changes.created.size.toLong()), Pair("spent", changes.spent.size.toLong())),
                    outcome = if (own) SocketOutcome.waitingForTheWallet else SocketOutcome.notATopicOfThisWallet,
                ),
            )
            if (own) {
                mineCount += 1
                mine = mine ?: changes
                mineIndex = mineIndex ?: (records.size - 1)
            }
        }
        // A frame is placed by its own height and block hash and lists its messages, one at most for this wallet's
        // address (the server's frames always do): one that does not cannot be placed, and the routes are read.
        val following = half != null && unshieldedSubscription == UnshieldedTopicState.subscribed
        val unplaced = following && (frame.height == null || frame.hash == null || !frame.listed || mineCount > 1)
        if (unplaced) {
            for (index in records.indices) {
                val message = records[index]
                if (message.topic == unshieldedTopic && message.outcome == SocketOutcome.waitingForTheWallet) {
                    records[index] = message.copy(outcome = SocketOutcome.gap)
                }
            }
        }
        record(
            SocketFrameView(
                at = now, type = type, bytes = raw.length.toLong(), height = records.firstOrNull()?.height ?: frame.height, messages = records.toList(),
            ),
            raw,
        )
        if (following) {
            val height = frame.height
            if (unplaced) {
                missedUnshielded()
            } else if (height != null) {
                unshieldedHeight(UnshieldedHeight(height = height, hash = frame.hash, message = mine, serial = number, index = mineIndex))
            }
        }
        if (applied) {
            saveSoon()
            wallet.noteChainsToCheck()
        }
        // Out of step, or something found due for its private read: the follower's work at once.
        val due = wallet.privateReadDue()
        if ((wasInStep && !inStep) || due) schedule(soon = true)
        return due
    }

    /**
     * The socket closed. Returns whether to open another, `reconnectSeconds` later: unless stopped. Nothing is replayed
     * after a reconnect: until then the files' tails are read about every `tailReadSeconds`, and the unshielded rows
     * with them.
     */
    fun closed(): Boolean {
        connected = false
        socket = null
        unshieldedSubscription = UnshieldedTopicState.none
        unshieldedGap = true
        unshieldedWaiting = emptyList()
        unshieldedAsked = false
        unshieldedDueAt = null
        unshieldedEpoch += 1
        if (stopped) return false
        setState(SocketState.connecting)
        schedule()
        return true
    }

    /**
     * Stops following: the socket closes and no other opens; files the messages grew and not saved yet are saved now,
     * unless the wallet works (what it does saves them).
     */
    fun stop() {
        stopped = true
        setState(SocketState.stopped)
        dueAt = null
        unshieldedDueAt = null
        unshieldedAsked = false
        // The frames that wait are not applied after Stop (spec 00105, C3).
        waiting = emptyList()
        unshieldedWaiting = emptyList()
        unshieldedEpoch += 1
        if (saveAt != null && !holding) {
            saveAt = null
            runCatching { wallet.saveFiles() }
        }
        socket?.close()
        socket = null
    }

    /**
     * Opens the socket and follows until `stop`: reads its events and its clock's ticks in the caller's coroutine, sends
     * the subscription when the socket opens, opens another `reconnectSeconds` after it closes, and tells the owner when
     * the follower's work is due (`due`); `changed` after each event that changed what it shows. `tailReadSeconds` is
     * the interval of the tail reads (tests shorten it). The caller's coroutine cancelled, it ends with
     * `CancellationException`; the socket stays open until `stop`, as the Swift's.
     */
    suspend fun run(
        open: (URI) -> TopicSocket = { OkHttpTopicSocket(url = it) },
        reconnectSeconds: Double = Follow.reconnectSeconds,
        tailReadSeconds: Double = Follow.tailReadSeconds,
        due: () -> Unit,
        changed: () -> Unit,
    ): Unit = coroutineScope {
        this@Follow.tailReadSeconds = tailReadSeconds
        val feed = Channel<LoopEvent>(Channel.UNLIMITED)
        // The ticker, the relays of the sockets' events and the waits before a reconnect run beside the loop, in the
        // caller's context, and end with it.
        val helpers = Job(coroutineContext[Job])
        // The clock's ticks: a few between two tail reads, at most every quarter of a second.
        val every = minOf(0.25, tailReadSeconds / 4).seconds
        launch(helpers) {
            while (isActive) {
                delay(every)
                feed.trySend(LoopEvent.tick)
            }
        }
        var current = 0
        fun connect() {
            connecting()
            current += 1
            val number = current
            val target = runCatching { URI(url) }.getOrNull()
            if (target == null || target.scheme !in listOf("ws", "wss")) {
                // Not an address a socket opens: as a socket that closed at once.
                feed.trySend(LoopEvent.socket(number, TopicSocketEvent.closed))
                return
            }
            val socket = open(target)
            this@Follow.socket = socket
            val stream = socket.events
            launch(helpers) {
                for (event in stream) feed.trySend(LoopEvent.socket(number, event))
            }
        }
        try {
            connect()
            if (stopped) socket?.close()
            schedule()
            changed()
            loop@ for (event in feed) {
                if (stopped || !currentCoroutineContext().isActive) break
                when (event) {
                    is LoopEvent.socket -> {
                        // A socket the follower no longer uses: its last events are left.
                        if (event.number != current) continue@loop
                        when (val e = event.event) {
                            TopicSocketEvent.opened -> for (subscription in opened()) socket?.send(subscription)
                            is TopicSocketEvent.message -> received(e.text)
                            TopicSocketEvent.closed -> {
                                if (!closed()) break@loop
                                val wait = reconnectSeconds.seconds
                                launch(helpers) {
                                    delay(wait)
                                    feed.trySend(LoopEvent.reconnect)
                                }
                            }
                        }
                        changed()
                    }
                    LoopEvent.tick -> if (tick(due)) changed()
                    LoopEvent.reconnect -> {
                        connect()
                        changed()
                    }
                }
            }
        } finally {
            helpers.cancel()
            feed.close()
        }
    }

    // Applying a message to the files held.

    private fun apply(message: TopicMessage): SocketOutcome {
        if (message.topic == GenerationsMessage.topic(SyncModule.shielded)) return applyShielded(message.value)
        if (message.topic == GenerationsMessage.topic(SyncModule.dust)) return applyDust(message)
        return SocketOutcome.notATopicOfThisWallet
    }

    /**
     * Where a message's height stands against the files': null when it is the next one (it applies); already held; out
     * of step (no height known); or a gap, after which the files are out of step. A message not applied for either is
     * of a height the modules published: the update that puts the files back in step reads them as of the latest.
     */
    private fun place(shielded: Boolean, height: Long): SocketOutcome? {
        val held = (if (shielded) wallet.filesAt.shielded else wallet.filesAt.dust)
        if (held == null) {
            missed(height)
            return SocketOutcome.outOfStep
        }
        if (height <= held) return SocketOutcome.alreadyHeld
        if (height > held + 1) return outOfStep(shielded, height = height)
        return null
    }

    /**
     * The files out of step at no known height: the next update reads them as of the server's height. While the wallet
     * works, kept until the frames that wait are taken (`drain`), as the work's own write of the heights would undo it.
     */
    private fun catchUp() {
        if (holding) {
            catchUpHeld = true
            return
        }
        wallet.filesAt = FilesAt()
        missedHeight = null
    }

    /** A message of `height` not applied while the socket is up: the next update's target, when it is the latest. */
    private fun missed(height: Long?) {
        if (!connected || height == null) return
        missedHeight = maxOf(missedHeight ?: height, height)
    }

    /** A gap: the module's files are out of step until an update puts them back, as of the latest missed height. */
    private fun outOfStep(shielded: Boolean, height: Long? = null): SocketOutcome {
        gaps += 1
        wallet.filesAt = if (shielded) wallet.filesAt.copy(shielded = null) else wallet.filesAt.copy(dust = null)
        missed(height)
        return SocketOutcome.gap
    }

    private fun applyShielded(value: GenerationsMessage): SocketOutcome {
        val w = wallet.shielded
        place(true, value.height)?.let { return it }
        val commitments = value.added("commitments") ?: ByteArray(0)
        val nullifiers = value.added("nullifiers") ?: ByteArray(0)
        val first = w.commitmentsHeld
        val firstNullifier = w.nullifiersHeld
        // What the message brings, worked out before anything is changed: a failure leaves the files as they were.
        val candidates = ArrayList<ShieldedCandidate>()
        val spentAt = ArrayList<Pair<Int, List<Long>>>()
        try {
            // The new entries are scanned on the device at once; a match shows as incoming until a sync settles it.
            if (commitments.isNotEmpty() && w.state.scanned == first) {
                for (hit in RustLibrary.scan(commitments, wallet.keys)) {
                    val start = hit.toInt() * commitmentEntryBytes
                    val entry = commitments.copyOfRange(start, start + commitmentEntryBytes)
                    if (RustLibrary.pads(entry.copyOfRange(0, commitmentPointBytes), wallet.keys) != null) {
                        candidates.add(ShieldedCandidate(position = first + hit.toLong(), entry = entry, tries = 0, foundHeight = value.height))
                    }
                }
            }
            // A spend shows at once, with no request.
            if (nullifiers.isNotEmpty()) {
                for ((i, coin) in w.state.coins.withIndex()) {
                    val matches = nullifierMatches(nullifiers, nullifier = Bytes.fromHex(coin.nullifier, length = 32), first = firstNullifier)
                        .filter { !coin.spentEntries.contains(it) }
                    if (matches.isNotEmpty()) spentAt.add(Pair(i, matches))
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return outOfStep(true, height = value.height)
        }
        // A new array in place of each file that grew: the wallet's files are never changed in place.
        if (commitments.isNotEmpty()) w.commitments = w.commitments + commitments
        if (nullifiers.isNotEmpty()) w.nullifiers = w.nullifiers + nullifiers
        var state = w.state.copy(filesHeight = value.height)
        if (commitments.isNotEmpty() && state.scanned == first) {
            state = state.copy(candidates = state.candidates + candidates, scanned = state.scanned + commitments.size / commitmentEntryBytes)
        }
        if (spentAt.isNotEmpty()) {
            val coins = state.coins.toMutableList()
            for ((i, entries) in spentAt) {
                val coin = coins[i]
                // A new matching entry puts the question of where it was spent again, as at a sync.
                coins[i] = coin.copy(
                    spentEntries = coin.spentEntries + entries, spend = if (coin.spend == SpendPlace.notSpent) null else coin.spend,
                    cleanReads = emptyList(),
                )
            }
            state = state.copy(coins = coins.toList())
        }
        w.state = state
        wallet.filesAt = wallet.filesAt.copy(shielded = value.height)
        // A frame's height counts as seen once the frame is applied: a gap or a refused frame may name a height no server
        // reached (spec 00105, B1).
        wallet.see(value.height)
        return SocketOutcome.applied
    }

    private fun applyDust(message: TopicMessage): SocketOutcome {
        val w = wallet.dust ?: return SocketOutcome.notATopicOfThisWallet
        val owner = wallet.keys.dustPublicKey() ?: return SocketOutcome.notATopicOfThisWallet
        val value = message.value
        place(false, value.height)?.let { return it }
        // The height's spends, as chunks of the file's format holding them alone; each names its first entry, so entries
        // held already (a read of the file past the files' height) are skipped, and an entry past the next one is a gap.
        // Checked before anything is changed.
        var next = w.spendsHeld
        val parts = ArrayList<Pair<SpendChunk, Long>>()
        for (chunk in message.spendChunks) {
            val skip = maxOf(0L, next - chunk.first)
            if (skip >= chunk.count) continue
            if (chunk.first + skip != next) return outOfStep(false, height = value.height)
            parts.add(Pair(chunk, skip))
            next += chunk.count - skip
        }
        val map = value.added("first-coins") ?: ByteArray(0)
        val changes = value.added("first-coins-changes") ?: ByteArray(0)
        var candidates: List<DustCandidate> = emptyList()
        val records = ArrayList<Pair<Int, ByteArray>>()
        try {
            if (map.isNotEmpty() && w.state.scanned == w.mapHeld) {
                candidates = firstCoinMatches(map, keys = listOf(owner), first = w.mapHeld).map { DustCandidate(index = it.index, tries = 0, foundHeight = value.height) }
            }
            if (changes.isNotEmpty() && w.state.changesHeld != null) {
                val chains = w.state.chains
                for (change in firstCoinChangesOf(changes, indexes = chains.map { it.index }.toSet())) {
                    val i = chains.indexOfFirst { it.index == change.index }
                    val before = records.lastOrNull { it.first == i }?.second ?: chains[i].record
                    records.add(Pair(i, withSpentTime(before, spentTime = change.spentTime)))
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return outOfStep(false, height = value.height)
        }
        var state = w.state
        if (map.isNotEmpty() && state.scanned == w.mapHeld) {
            state = state.copy(candidates = state.candidates + candidates)
            w.map = w.map + map
            state = state.copy(scanned = w.mapHeld)
        } else if (map.isNotEmpty()) {
            w.map = w.map + map
        }
        val changesHeld = state.changesHeld
        if (changes.isNotEmpty() && changesHeld != null) {
            val chains = state.chains.toMutableList()
            // The chain's generation path is of the record before: it is dropped, and a spend syncs the chain first.
            for ((i, record) in records) chains[i] = changeRecord(chains[i], to = record)
            state = state.copy(chains = chains.toList(), changesHeld = changesHeld + changes.size / firstCoinChangeBytes)
        }
        // Kept as entries in memory only (the stored spend file changes only by a read of it), walked at the next sync.
        for ((chunk, skip) in parts) {
            val p = chunk.prefixes
            val words = ArrayList<UInt>((chunk.count - skip).toInt())
            for (i in skip.toInt() until chunk.count.toInt()) {
                val at = i * spendPrefixBytes
                words.add(
                    ((p[at].toInt() and 0xff) or ((p[at + 1].toInt() and 0xff) shl 8) or ((p[at + 2].toInt() and 0xff) shl 16) or
                        ((p[at + 3].toInt() and 0xff) shl 24)).toUInt(),
                )
            }
            if (skip == 0L) {
                w.spends.append(prefixes = words, declaredTimes = chunk.declaredTimes, positions = chunk.positions, fees = chunk.fees)
            } else {
                val from = skip.toInt()
                w.spends.append(
                    prefixes = words, declaredTimes = chunk.declaredTimes.drop(from), positions = chunk.positions.drop(from),
                    fees = chunk.fees.drop(from),
                )
            }
        }
        w.state = state.copy(filesHeight = value.height)
        wallet.filesAt = wallet.filesAt.copy(dust = value.height)
        // Seen once applied (spec 00105, B1).
        wallet.see(value.height)
        return SocketOutcome.applied
    }
}

/**
 * OkHttp's WebSocket as a topics socket. A message of any size is taken: OkHttp sets no limit on a message it receives
 * (the iOS wallet raises its system's default of 1 MiB to 16 MiB; the server disconnects a subscriber more than 1 MiB
 * behind, and several heights can come in one frame). A binary message is delivered as its UTF-8 text, as a text one.
 * `close` ends the events with `closed` at once, then sends a normal closure (1000) on a socket that opened, or drops
 * the connection still being made.
 */
class OkHttpTopicSocket(url: URI, client: OkHttpClient = sharedClient) : TopicSocket {
    private val channel = Channel<TopicSocketEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TopicSocketEvent> get() = channel
    private val lock = ReentrantLock()
    private var opened = false
    private var ended = false
    private val webSocket: WebSocket?

    init {
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                lock.withLock {
                    if (!ended) {
                        opened = true
                        channel.trySend(TopicSocketEvent.opened)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                deliver(TopicSocketEvent.message(text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                deliver(TopicSocketEvent.message(bytes.utf8()))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                end(webSocket)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                end(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                end(webSocket)
            }
        }
        webSocket = try {
            client.newWebSocket(Request.Builder().url(url.toString()).build(), listener)
        } catch (e: IllegalArgumentException) {
            // An address OkHttp does not take: as a socket that closed at once.
            null
        }
        if (webSocket == null) end(null)
    }

    /** An event before the end; none after it, so `closed` stays the last. */
    private fun deliver(event: TopicSocketEvent) {
        lock.withLock { if (!ended) channel.trySend(event) }
    }

    private fun end(socket: WebSocket?) {
        val wasOpen = lock.withLock {
            if (ended) return@withLock null
            ended = true
            channel.trySend(TopicSocketEvent.closed)
            channel.close()
            opened
        } ?: return
        if (wasOpen) socket?.close(1000, null) else socket?.cancel()
    }

    override fun send(text: String) {
        webSocket?.send(text)
    }

    override fun close() {
        end(webSocket)
    }

    companion object {
        /**
         * The client the sockets share unless given another: OkHttp's defaults, with no cookies and no cache, and no
         * redirect followed, so a socket opens only at the address the app checked.
         */
        val sharedClient: OkHttpClient by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }
    }
}
