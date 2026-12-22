// The tests of the following of new heights (`Follow.kt`), with no server: frames held during the wallet's other
// operations, the frames read strictly, the files appended to, the record kept after Stop, the height seen and the
// catch-up a sync must not undo, a spend found at the next launch, and the socket's loop with a stand-in socket (the
// subscription, the frames, a sync due only with the setting on, the reconnect after its delay, Stop).
//
// The wallet is the BIP-39 test phrase of 32 zero bytes of entropy (public, `FollowPhrase.kt`), its storage in memory;
// what its files hold is set by each case. The loop's tests run the follower and its owner on one thread
// (`runBlocking`), as the app's model runs them on the main thread.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/FollowTests.swift`.

package umbra.wallet

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.JSONValue
import umbra.client.Vectors
import umbra.client.unwrap

class FollowTests {
    // What the Swift port adds.

    private fun wallet(height: Long = 100): Pair<Wallet, Follow> {
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())
        val follow = wallet.follow()
        wallet.filesAt = FilesAt(height, height)
        return Pair(wallet, follow)
    }

    private fun frame(
        height: Long,
        shielded: Map<String, String> = mapOf("commitments" to "", "nullifiers" to ""),
        dust: Map<String, String> = mapOf("first-coins" to "", "first-coins-changes" to "", "spends" to ""),
    ): String {
        fun entries(e: Map<String, String>): String = "{" + e.toSortedMap().map { "\"${it.key}\":\"${it.value}\"" }.joinToString(",") + "}"
        return "{\"type\":\"height\",\"height\":\"${height + 1}\",\"messages\":[" +
            "{\"topic\":\"shielded.generations\",\"value\":{\"height\":$height,\"entries\":${entries(shielded)}}}," +
            "{\"topic\":\"dust.generations\",\"value\":{\"height\":$height,\"entries\":${entries(dust)}}}]}"
    }

    @Test
    fun testFramesWaitDuringTheWalletsOtherOperationsAndAreTakenAfter() {
        val (wallet, follow) = wallet()
        follow.holdFrames()
        assertFalse(follow.received(frame(101, shielded = mapOf("commitments" to "11".repeat(36), "nullifiers" to ""))))
        assertEquals(
            listOf(SocketOutcome.waitingForTheWallet, SocketOutcome.waitingForTheWallet),
            follow.socketView.log.lastOrNull()?.messages?.map { it.outcome },
        )
        assertEquals("nothing is appended while the wallet's operation runs", 0, wallet.shielded.commitments.size)
        follow.releaseFrames()
        assertEquals(listOf(SocketOutcome.applied, SocketOutcome.applied), follow.socketView.log.lastOrNull()?.messages?.map { it.outcome })
        assertEquals(36, wallet.shielded.commitments.size)
        assertEquals(101L, follow.status.shieldedHeight)
    }

    @Test
    fun testAFrameOutsideTheTopicsSchemaIsUnreadableAndNothingOfItApplies() {
        val (wallet, follow) = wallet()
        // Not whole entries of file/commitments (35 bytes), upper-case hex, a spend chunk that does not decode.
        for (
            raw in listOf(
                frame(101, shielded = mapOf("commitments" to "11".repeat(35), "nullifiers" to "")),
                frame(101, shielded = mapOf("commitments" to "", "nullifiers" to "AABBCCDDEEFF00")),
                frame(101, dust = mapOf("first-coins" to "", "first-coins-changes" to "", "spends" to "0011")),
                "{\"type\":\"height\",\"messages\":{\"topic\":\"shielded.generations\"}}",
            )
        ) {
            assertFalse(follow.received(raw))
            assertEquals(raw, "unreadable", follow.socketView.log.lastOrNull()?.type)
        }
        assertEquals(4L, follow.status.gaps)
        assertEquals("an unreadable frame is not a height received", 0L, follow.status.frames)
        assertNull("an unreadable frame leaves the files out of step", follow.status.shieldedHeight)
        assertFalse(follow.inStep)
        assertEquals(0, wallet.shielded.commitments.size + wallet.shielded.nullifiers.size + wallet.dust!!.spends.count)
    }

    /**
     * The Swift checks that both files stay where they are held (the same buffers, capacity reserved). Here the spend
     * entries are appended to the columns held (the same object), and the commitments file, an array that does not
     * grow, is replaced by a longer copy (`ShieldedWallet` never changes it in place): its bytes are checked instead.
     */
    @Test
    fun testAFrameIsAppendedToTheFilesInPlace() {
        val (wallet, follow) = wallet()
        val w = wallet.shielded
        w.commitments = ByteArray(36 * 1000) { 7 }
        w.state = w.state.copy(scanned = 1000)
        val d = wallet.dust!!
        d.spends = SpendColumns(first = 4093)
        val spendsBefore = d.spends
        val chunk = unwrap(Vectors.json("dust-spends/chunks.json")["chunks"]?.array?.firstOrNull { it["first"]?.int == 4093L })
        assertFalse(
            follow.received(
                frame(
                    101, shielded = mapOf("commitments" to "22".repeat(72), "nullifiers" to ""),
                    dust = mapOf("first-coins" to "", "first-coins-changes" to "", "spends" to chunk["bytes"]!!.string!!),
                ),
            ),
        )
        assertEquals(listOf(SocketOutcome.applied, SocketOutcome.applied), follow.socketView.log.lastOrNull()?.messages?.map { it.outcome })
        assertEquals(1002L, w.commitmentsHeld)
        assertEquals(4093L + chunk["count"]!!.int!!, d.spendsHeld)
        assertTrue("the entries held stay as they were", w.commitments.copyOfRange(0, 36 * 1000).all { it == 7.toByte() })
        assertTrue("the message's entries after them", w.commitments.copyOfRange(36 * 1000, 36 * 1002).all { it == 0x22.toByte() })
        assertSame("the spend entries are appended to the columns held", spendsBefore, d.spends)
    }

    @Test
    fun testStopKeepsTheSocketsRecordAsStoppedAndAFollowOpensANewOne() {
        val (wallet, follow) = wallet()
        assertFalse(follow.received(frame(101)))
        assertNotNull(wallet.view().following)
        wallet.stopFollowing()
        val view = wallet.view()
        assertNull(view.following)
        assertEquals(SocketState.stopped, view.socket?.state)
        assertEquals(1L, view.socket?.frames)
        assertEquals("stopped", view.json["socket"]?.get("state")?.string)
        assertEquals(JSONValue.Null, view.json["following"])
        val again = wallet.follow()
        assertEquals(0L, wallet.view().socket?.frames)
        assertEquals(SocketState.connecting, wallet.view().socket?.state)
        assertEquals("ws://127.0.0.1:10540", again.socketView.url)
        wallet.forget()
        assertNull("Forget synced data stops following", wallet.following)
    }

    /**
     * A frame that is a gap leaves the height seen as it was: its height may be one no server reached. An applied frame's
     * height counts (spec 00105, B1).
     */
    @Test
    fun testAGapFrameLeavesTheHeightSeenUnset() {
        val (wallet, follow) = wallet()
        assertFalse(follow.received(frame(105)))
        assertEquals(listOf(SocketOutcome.gap, SocketOutcome.gap), follow.socketView.log.lastOrNull()?.messages?.map { it.outcome })
        assertNull(wallet.heightSeen)
        val (other, next) = wallet()
        assertFalse(next.received(frame(101)))
        assertEquals(listOf(SocketOutcome.applied, SocketOutcome.applied), next.socketView.log.lastOrNull()?.messages?.map { it.outcome })
        assertEquals(101L, other.heightSeen)
    }

    /**
     * A frame marks a held coin spent; the save writes the nullifier file and the state's write fails, as when the
     * process ends between the two. At the next launch the coin is spent: the entries past the count the stored state
     * was compared with are compared at load (spec 00105, B8).
     */
    @Test
    fun testASpendWhoseStateWasNotWrittenIsFoundAtTheNextLaunch() {
        val storage = FailingStorage()
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = storage)
        val follow = wallet.follow()
        wallet.filesAt = FilesAt(100, 100)
        val w = wallet.shielded
        val zeros = "00".repeat(32)
        w.state = w.state.copy(
            genesis = "a1".repeat(32), filesHeight = 100,
            coins = listOf(
                WalletCoin(
                    position = 0, commitment = zeros, nonce = zeros, type = zeros, value = "1", nullifier = "ab".repeat(7) + "00".repeat(25),
                    foundAt = 90, spentEntries = emptyList(), spend = null, cleanReads = emptyList(), pathHeight = null, sentIn = null,
                ),
            ),
        )
        wallet.saveFiles()
        assertFalse(follow.received(frame(101, shielded = mapOf("commitments" to "", "nullifiers" to "ab".repeat(7)))))
        assertEquals("spent in memory", listOf(0L), w.state.coins[0].spentEntries)
        storage.failingSuffix = "/wallet.json"
        try {
            wallet.saveFiles()
            fail("the state's write did not fail")
        } catch (error: WalletError) {
            // The process ends here.
        }
        storage.failingSuffix = null
        assertEquals("the nullifier file written", 7, storage.read("${wallet.storagePrefix}/shielded/nullifiers")?.size)
        val reopened = Wallet.open(server = followServer, secret = followPhrase, storage = storage)
        assertEquals(1L, reopened.shielded.nullifiersHeld)
        assertEquals("spent at the next launch", listOf(0L), reopened.shielded.state.coins.firstOrNull()?.spentEntries)
    }

    /**
     * An unreadable frame during a sync asks for a catch-up; the sync then writes the heights it left: the catch-up
     * outlasts that write, and the files are out of step after `synced` (spec 00105, C2).
     */
    @Test
    fun testACatchUpAskedForDuringASyncOutlastsItsWrite() {
        val (wallet, follow) = wallet()
        follow.syncStarted()
        assertFalse(follow.received("{\"type\":\"height\",\"messages\":{\"topic\":\"shielded.generations\"}}"))
        assertEquals("unreadable", follow.socketView.log.lastOrNull()?.type)
        wallet.filesAt = FilesAt(100, 100)
        follow.synced()
        assertFalse(follow.inStep)
        assertNull(follow.status.shieldedHeight)
    }

    /**
     * A frame that waits during a sync, then an unreadable one: after the sync the waiting frame is applied first, at the
     * heights the sync wrote, and the catch-up comes after it (spec 00105, C2).
     */
    @Test
    fun testAFrameHeldBeforeAnUnreadableOneIsAppliedBeforeTheCatchUp() {
        val (wallet, follow) = wallet()
        follow.syncStarted()
        wallet.filesAt = FilesAt(100, 100)
        assertFalse(follow.received(frame(101)))
        assertFalse(follow.received("{\"type\":\"height\",\"messages\":{\"topic\":\"shielded.generations\"}}"))
        follow.synced()
        assertEquals(
            listOf(SocketOutcome.applied, SocketOutcome.applied),
            follow.socketView.log.firstOrNull { it.height == 101L }?.messages?.map { it.outcome },
        )
        assertEquals(101L, wallet.heightSeen)
        assertFalse(follow.inStep)
        assertNull(follow.status.shieldedHeight)
    }

    /**
     * Frames wait during a sync; Stop; the sync ends: none of them is applied after Stop, and the heights stay where the
     * sync left them (spec 00105, C3).
     */
    @Test
    fun testFramesHeldWhenFollowingStopsAreNotAppliedAfter() {
        val (wallet, follow) = wallet()
        follow.syncStarted()
        assertFalse(follow.received(frame(101)))
        assertEquals(
            listOf(SocketOutcome.waitingForTheWallet, SocketOutcome.waitingForTheWallet),
            follow.socketView.log.lastOrNull()?.messages?.map { it.outcome },
        )
        follow.stop()
        follow.synced()
        assertEquals(100L, wallet.filesAt.shielded)
        assertEquals(100L, wallet.filesAt.dust)
        assertEquals(
            listOf(SocketOutcome.waitingForTheWallet, SocketOutcome.waitingForTheWallet),
            follow.socketView.log.lastOrNull()?.messages?.map { it.outcome },
        )
    }

    // The socket's loop.

    /** A socket the test opens and feeds: its events are the test's, what the follower sends is kept. */
    class StandInSocket : TopicSocket {
        private val feed = Channel<TopicSocketEvent>(Channel.UNLIMITED)
        override val events: ReceiveChannel<TopicSocketEvent> get() = feed
        private val lock = ReentrantLock()
        private val sentNow = ArrayList<String>()

        val sent: List<String> get() = lock.withLock { sentNow.toList() }

        /** An event of the socket (the Swift continuation's `yield`). */
        fun yield(event: TopicSocketEvent) {
            feed.trySend(event)
        }

        /** No event after this one (the continuation's `finish`). */
        fun finish() {
            feed.close()
        }

        override fun send(text: String) {
            lock.withLock { sentNow.add(text) }
        }

        override fun close() {
            feed.trySend(TopicSocketEvent.closed)
            feed.close()
        }
    }

    /** The owner of a follower in the test, as the app's model: every call on the test's one thread. */
    class Owner(val follow: Follow) {
        val sockets = ArrayList<StandInSocket>()
        val addresses = ArrayList<String>()
        var works = 0
        var changes = 0

        suspend fun run(reconnectSeconds: Double) {
            follow.run(
                open = { url ->
                    addresses.add(url.toString())
                    val socket = StandInSocket()
                    sockets.add(socket)
                    socket
                },
                reconnectSeconds = reconnectSeconds, due = { works += 1 }, changed = { changes += 1 },
            )
        }

        fun socket(i: Int): StandInSocket? = sockets.getOrNull(i)

        fun sent(i: Int): List<String> = sockets[i].sent

        fun view(): SocketView = follow.socketView

        fun stop() = follow.stop()

        fun syncStarted() = follow.syncStarted()

        /** The end of a sync that left the files at `height`: its write of the heights, then `synced`. */
        fun synced(height: Long) {
            follow.wallet.filesAt = FilesAt(height, height)
            follow.synced()
        }

        fun inStep(): Boolean = follow.inStep
    }

    private suspend fun until(what: String, condition: () -> Boolean) {
        repeat(400) {
            if (condition()) return
            delay(5)
        }
        fail("waited for: $what")
    }

    @Test
    fun testTheLoopSubscribesFollowsReconnectsAndStops(): Unit = runBlocking {
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())
        val follow = wallet.follow()
        wallet.filesAt = FilesAt(100, 100)
        val owner = Owner(follow)
        assertEquals(3.0, Follow.reconnectSeconds, 0.0)
        val loop = launch { owner.run(reconnectSeconds = 0.3) }
        until("a socket opened") { owner.socket(0) != null }
        assertEquals(listOf("ws://127.0.0.1:10540"), owner.addresses.toList())
        val first = unwrap(owner.socket(0))
        first.yield(TopicSocketEvent.opened)
        until("the subscription sent") { owner.sent(0).size == 1 }
        assertEquals(listOf("{\"type\":\"subscribe\",\"topics\":[\"shielded.generations\",\"dust.generations\"]}"), owner.sent(0))
        first.yield(TopicSocketEvent.message("{\"type\":\"subscribed\",\"topics\":[\"shielded.generations\",\"dust.generations\"],\"height\":\"100\"}"))
        until("the subscription taken") { owner.view().state == SocketState.connected }
        first.yield(TopicSocketEvent.message(frame(101)))
        first.yield(TopicSocketEvent.message(frame(102)))
        until("two heights") { owner.view().frames == 2L }
        assertEquals(102L, owner.view().shieldedHeight)
        // The server closes it: another opens after the delay, and the heights held stay.
        val closedAt = System.nanoTime()
        first.yield(TopicSocketEvent.closed)
        first.finish()
        until("connecting again") { owner.view().state == SocketState.connecting }
        until("a second socket") { owner.socket(1) != null }
        assertTrue((System.nanoTime() - closedAt) / 1e9 >= 0.29)
        val second = unwrap(owner.socket(1))
        second.yield(TopicSocketEvent.opened)
        until("subscribed again") { owner.sent(1).size == 1 }
        assertEquals("in step and nothing found: no update; the socket's first subscription is no missed height", 0, owner.works)
        // Stop: the socket closes, the loop ends, no other opens.
        owner.stop()
        loop.join()
        assertEquals(SocketState.stopped, owner.view().state)
        delay(400)
        assertNull(owner.socket(2))
    }

    /**
     * The connection ends and a new one is acknowledged while a sync runs: the catch-up the acknowledgement asks for
     * outlasts the sync's write of the heights it left, and the files are out of step after `synced` (spec 00105, C2).
     */
    @Test
    fun testACatchUpAfterAReconnectDuringASyncOutlastsItsWrite(): Unit = runBlocking {
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())
        val follow = wallet.follow()
        wallet.filesAt = FilesAt(100, 100)
        val owner = Owner(follow)
        val loop = launch { owner.run(reconnectSeconds = 0.05) }
        val subscribed = "{\"type\":\"subscribed\",\"topics\":[\"shielded.generations\",\"dust.generations\"],\"height\":\"100\"}"
        until("a socket opened") { owner.socket(0) != null }
        val first = unwrap(owner.socket(0))
        first.yield(TopicSocketEvent.opened)
        first.yield(TopicSocketEvent.message(subscribed))
        until("connected") { owner.view().state == SocketState.connected }
        owner.syncStarted()
        first.yield(TopicSocketEvent.closed)
        first.finish()
        until("a second socket") { owner.socket(1) != null }
        val second = unwrap(owner.socket(1))
        second.yield(TopicSocketEvent.opened)
        second.yield(TopicSocketEvent.message(subscribed))
        until("connected again") { owner.view().state == SocketState.connected }
        owner.synced(100)
        assertFalse("the reconnect's catch-up stands", owner.inStep())
        owner.stop()
        loop.join()
    }
}
