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
// height a thing was found at, against the latest height the wallet knows (`Wallet.heightSeen`: the topic's frames, and
// the `X-Umbra-Height` of the answers to its range reads).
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
}

/** One message of a frame: its topic, its height, the bytes of each of its entries, and what became of it. */
data class SocketMessageView(
    val topic: String,
    val height: Long,
    /** Per name, in the order the message gives them, the bytes it brought (Swift's `(name:, bytes:)` tuples). */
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

/** A frame as read: unreadable, or its type and messages. */
internal sealed class ReadFrame {
    data object unreadable : ReadFrame()

    class frame(val type: String, val messages: List<TopicMessage>) : ReadFrame()
}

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
         * Reads a frame: its JSON, its type, and for a `height` frame each message by the topic's schema, the entries of
         * the wallet's own topics checked to be whole entries of their files (and the spend chunks decoded).
         */
        @Suppress("UNUSED_PARAMETER")
        internal fun read(raw: String, wallet: Wallet): ReadFrame {
            val json = runCatching { JSON.value(raw) }.getOrNull() ?: return ReadFrame.unreadable
            val type = json["type"]?.string ?: "untyped"
            if (type != "height") return ReadFrame.frame(type = type, messages = emptyList())
            val given = json["messages"]
            if (given == null || given.isNull) return ReadFrame.frame(type = type, messages = emptyList())
            val list = given.array ?: return ReadFrame.unreadable
            val messages = ArrayList<TopicMessage>()
            for (item in list) {
                val topic = item["topic"]?.string
                val value = item["value"]
                val message = if (topic != null && value != null) runCatching { GenerationsMessage.decode(value) }.getOrNull() else null
                if (topic == null || message == null) return ReadFrame.unreadable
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
            return ReadFrame.frame(type = type, messages = messages.toList())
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
    private var socket: TopicSocket? = null

    /** When the next step or tail read is due, in seconds of `clock`; null while none is (in step with the socket up). */
    var dueAt: Double? = null
        private set

    /** Whether the owner was asked for the follower's work and has not run it yet. */
    private var workAsked = false

    /** When the files the messages grew are to be saved, in seconds of `clock`; null while none waits. */
    private var saveAt: Double? = null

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

    /** Whether the files are at a known height that the topic's next message follows. */
    val inStep: Boolean
        get() = wallet.filesAt.shielded != null && (wallet.dust == null || wallet.filesAt.dust != null)

    // The owner's syncs and the wallet's other work.

    /** Before a sync: the messages that arrive wait for its end. */
    fun syncStarted() {
        holding = true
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
        drain()
        schedule(soon = true)
    }

    /**
     * Before another operation of the wallet that suspends (the read of where coins were spent, the scan's
     * measurement, the tail reads on a return): the messages that arrive wait for its end.
     */
    fun holdFrames() {
        holding = true
    }

    /** After such an operation: the messages that waited are taken by the rule, at the heights held. */
    fun releaseFrames() {
        holding = false
        drain()
        schedule(soon = !inStep)
    }

    /**
     * The follower's work, which the owner runs in its line of requests when told: an update (`Wallet.update`). In step
     * with the socket up, only the private read of what a message brought, when it is due, at the height the messages
     * left the files at; with the socket up and the files out of step, every file as of the missed message's height
     * (the server's, after a reconnect), which puts them in step; with the socket down, every file as of the server's
     * height. Each with the private read when it is due. Nothing when a sync ran since it was asked for (it schedules
     * the work again).
     */
    suspend fun work() {
        if (!workAsked || stopped) return
        workAsked = false
        holding = true
        if (connected && inStep) {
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
        holding = false
        drain()
        schedule()
    }

    /** The messages that waited, taken by the rule now. */
    private fun drain() {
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
    }

    private fun setOutcome(outcome: SocketOutcome, serial: Long, index: Int) {
        val i = log.indexOfFirst { it.first == serial }
        if (i < 0) return
        val frame = log[i].second
        val messages = frame.messages.toMutableList()
        messages[index] = messages[index].copy(outcome = outcome)
        log[i] = Pair(serial, frame.copy(messages = messages.toList()))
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
            steps = steps, log = log.map { it.second }, lastFrame = lastFrame,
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

    /** A socket is being opened: its address is recorded. */
    fun connecting() {
        url = address
    }

    /** The socket opened: the topics of this wallet, and the subscription to send. */
    fun opened(): String {
        topics = listOf(GenerationsMessage.topic(SyncModule.shielded)) + (if (wallet.dust == null) emptyList() else listOf(GenerationsMessage.topic(SyncModule.dust)))
        return "{\"type\":\"subscribe\",\"topics\":[${topics.joinToString(",") { "\"$it\"" }}]}"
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
            wallet.filesAt = FilesAt()
            missedHeight = null
            record(SocketFrameView(at = now, type = "unreadable", bytes = raw.length.toLong(), height = null, messages = emptyList()), raw)
            schedule(soon = true)
            return false
        }
        val type = read.type
        if (type == "subscribed") {
            connected = true
            setState(SocketState.connected)
            record(SocketFrameView(at = now, type = type, bytes = raw.length.toLong(), height = null, messages = emptyList()), raw)
            // The WebSocket connected again: a missed height, whatever the files held (nothing is replayed); the update
            // asks the server its height. The first subscription of files in step: the next message applies, and nothing
            // is sent.
            if (subscriptions > 0) {
                wallet.filesAt = FilesAt()
                missedHeight = null
            }
            subscriptions += 1
            schedule(soon = true)
            return wallet.privateReadDue()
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
        for ((index, message) in read.messages.withIndex()) {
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
        record(SocketFrameView(at = now, type = type, bytes = raw.length.toLong(), height = records.firstOrNull()?.height, messages = records.toList()), raw)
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
     * after a reconnect: until then the files' tails are read about every `tailReadSeconds`.
     */
    fun closed(): Boolean {
        connected = false
        socket = null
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
                            TopicSocketEvent.opened -> socket?.send(opened())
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
        wallet.see(value.height)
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
        return SocketOutcome.applied
    }

    private fun applyDust(message: TopicMessage): SocketOutcome {
        val w = wallet.dust ?: return SocketOutcome.notATopicOfThisWallet
        val owner = wallet.keys.dustPublicKey() ?: return SocketOutcome.notATopicOfThisWallet
        val value = message.value
        wallet.see(value.height)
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
            for ((i, record) in records) chains[i] = chains[i].copy(record = record)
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
