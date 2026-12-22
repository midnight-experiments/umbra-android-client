// A sync, an update and a scan cancelled while they run (the app's Logout, plan 00067 task 7.0.16), and the store a
// Logout closes (`ClosableStorage`). The sync and the update run against the stand-in `mod-shielded` of `TopicTests`
// (`TopicStandIns.kt`; no Dust half), through a transport that holds the reads a test names until the coroutine is
// cancelled, as OkHttp's call ends when its coroutine is: a sync cancelled in the middle of a file's read throws
// `CancellationException`, leaves the store and the wallet as they were, and keeps no report; one cancelled while it
// waits for a height the server has not reached (`409 height-ahead`) ends at once; the CPU scan stops at the end of the
// piece each worker is on. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/CancelTests.swift`.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.JSONValue
import umbra.client.Vectors
import umbra.client.commitmentEntryBytes
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/**
 * A transport in front of another that holds every request `holds` names until the coroutine that sent it is cancelled,
 * then ends with that `CancellationException`, as OkHttp's call does when its coroutine is cancelled.
 */
class HoldingTransport(val inner: HTTPTransport, holds: (HTTPRequest) -> Boolean) : HTTPTransport {
    private val lock = ReentrantLock()
    private var holdsNow: (HTTPRequest) -> Boolean = holds
    private var waitingNow = 0
    private var cancelledNow = 0

    /** Requests held now, and held then cancelled so far. */
    val waiting: Int get() = lock.withLock { waitingNow }
    val cancelled: Int get() = lock.withLock { cancelledNow }

    /** Holds nothing from now on. */
    fun release() {
        lock.withLock { holdsNow = { false } }
    }

    override suspend fun send(request: HTTPRequest): HTTPResponse {
        if (lock.withLock { holdsNow(request) }) {
            lock.withLock { waitingNow += 1 }
            try {
                delay(120_000)
            } catch (error: CancellationException) {
                lock.withLock { cancelledNow += 1 }
                throw error
            } finally {
                lock.withLock { waitingNow -= 1 }
            }
        }
        return inner.send(request)
    }
}

class CancelTests {
    /**
     * The BIP-39 test phrase's wallet (its scan finds nothing on the stand-in) as a sync at height `h` left it, saved to
     * `storage`: no Dust half, the files of `h`, scanned, its manifest.
     */
    private fun wallet(module: StandInShielded, at: Long, transport: HTTPTransport, storage: Storage, heightAheadSeconds: Double = 0.02): Wallet {
        val options = WalletOptions(dust = false, sync = SyncOptions(expectedGenesis = StandInShielded.genesis, heightAheadSeconds = heightAheadSeconds))
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keysFromSecret(followPhrase), options = options, storage = storage, transport = transport,
            scanner = CoreScanner(threads = 2),
        )
        val w = wallet.shielded
        w.commitments = module.file("commitments", at)
        w.nullifiers = module.file("nullifiers", at)
        w.state = w.state.copy(genesis = StandInShielded.genesis, manifest = module.manifest(at), scanned = w.commitmentsHeld, filesHeight = at)
        wallet.see(at)
        wallet.saveFiles()
        return wallet
    }

    /** Every key of a store in memory and its bytes (as lists, compared by value). */
    private fun contents(storage: MemoryStorage): Map<String, List<Byte>> =
        storage.keys("").associateWith { storage.read(it)!!.toList() }

    /** Waits until `condition` holds, at most `seconds`. */
    private suspend fun waitUntil(seconds: Double = 10.0, condition: () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (!condition()) {
            if (System.nanoTime() > end) throw WalletError("waited $seconds s")
            delay(10)
        }
    }

    /**
     * A sync cancelled while the nullifiers file's read is held (the commitments file's tail read beside it): it throws
     * `CancellationException` within a second, the store holds what it held before byte for byte, the wallet's files and
     * height are as before, and no report is kept or saved. The next update reads from there.
     */
    @Test
    fun testASyncCancelledInTheMiddleOfAFileLeavesTheStoreAndKeepsNoReport(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val holding = HoldingTransport(module.transport) { it.url.path.endsWith("/file/nullifiers") && it.url.path.contains("/5/") }
        val storage = MemoryStorage()
        val wallet = wallet(module, at = 2, transport = holding, storage = storage)
        val before = contents(storage)
        assertFalse("the files of height 2 stored", before.isEmpty())

        var result: Result<SyncReport>? = null
        val sync = launch(Dispatchers.Default) { result = runCatching { wallet.sync() } }
        waitUntil { holding.waiting == 1 }
        val started = System.nanoTime()
        sync.cancel()
        sync.join()
        val took = (System.nanoTime() - started) / 1e9
        assertTrue("ended at once", took < 1)
        val ended = result!!
        ended.onSuccess { fail("a report, not a cancellation: ${it.error ?: "passed"}") }
        ended.onFailure { assertTrue("$it", it is CancellationException) }
        assertEquals(1, holding.cancelled)
        assertEquals("the store as it was, byte for byte", before, contents(storage))
        assertEquals("no report kept", emptyList<SyncReport>(), wallet.reports)
        assertNull(wallet.lastFullSync)
        assertNull(wallet.lastIncrementalSync)
        assertNull("no report saved", storage.read(wallet.reportsKey))
        assertArrayEquals("the files in memory as before", module.file("commitments", 2), wallet.shielded.commitments)
        assertArrayEquals(module.file("nullifiers", 2), wallet.shielded.nullifiers)
        assertEquals(2L, wallet.shielded.state.filesHeight)

        // Nothing held: an update reads every file's tail from what the wallet held at 2.
        holding.release()
        val from = module.count
        val outcome = wallet.update(readFiles = true)
        assertNull(wallet.lastUpdate?.error)
        assertEquals("commitment entries 5 to 10 and nullifier entries 4 to 9, as from height 2", 6L + 6L, outcome.shielded)
        assertTrue(module.lines(from).joinToString("\n"), module.lines(from).contains("shielded/5/file/nullifiers bytes=28- 206"))
        assertEquals(5L, wallet.shielded.state.filesHeight)
    }

    /** An update cancelled while a file's read is held keeps no report (not even in memory) and leaves the store as it was. */
    @Test
    fun testAnUpdateCancelledKeepsNoReport(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val holding = HoldingTransport(module.transport) { it.url.path.endsWith("/file/commitments") && it.url.path.contains("/5/") }
        val storage = MemoryStorage()
        val wallet = wallet(module, at = 2, transport = holding, storage = storage)
        val before = contents(storage)
        var outcome: UpdateOutcome? = null
        val update = launch(Dispatchers.Default) { outcome = wallet.update(readFiles = true) }
        waitUntil { holding.waiting == 1 }
        update.cancel()
        update.join()
        val done = outcome!!
        assertEquals(0L, done.shielded)
        assertFalse(done.privateRead)
        assertNull(wallet.lastUpdate)
        assertEquals(emptyList<SyncReport>(), wallet.reports)
        assertEquals(before, contents(storage))
        assertEquals(2L, wallet.shielded.state.filesHeight)
    }

    /**
     * A sync cancelled while its read of the ledger parameters is held, a transfer recorded whose limit has passed: the
     * sync is not dated, and the transfer's record and its coin's mark are as they were, in memory and in the store; what
     * the passes before the parameter read saved stays (spec 00105, B5).
     */
    @Test
    fun testASyncCancelledDuringItsParameterReadNeitherDatesNorSettles(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val holding = HoldingTransport(ShieldedWithTables(module)) { it.url.path == "/chain/parameters" }
        val storage = MemoryStorage()
        val wallet = wallet(module, at = 2, transport = holding, storage = storage)
        val zeros = "00".repeat(32)
        wallet.shielded.state = wallet.shielded.state.copy(
            coins = listOf(
                WalletCoin(
                    position = 0, commitment = zeros, nonce = zeros, type = zeros, value = "1", nullifier = "ee".repeat(32), foundAt = 2,
                    spentEntries = emptyList(), spend = null, cleanReads = emptyList(), pathHeight = null, sentIn = null,
                ),
            ),
        )
        wallet.record(
            SentTransfer(
                hash = "aa", at = "2025-01-01T00:00:00.000Z", type = zeros, amount = "1", to = "someone", fee = "0", feeChains = null,
                goodUntil = "2025-01-01T00:10:00.000Z", status = SentStatus.submitted, positions = listOf(0), change = null,
            ),
        )
        wallet.markSent("aa", positions = listOf(0), chains = emptyList())

        var result: Result<SyncReport>? = null
        val sync = launch(Dispatchers.Default) { result = runCatching { wallet.sync() } }
        waitUntil { holding.waiting == 1 }
        sync.cancel()
        sync.join()
        val ended = result!!
        ended.onSuccess { fail("a report, not a cancellation: ${it.error ?: "passed"}") }
        ended.onFailure { assertTrue("$it", it is CancellationException) }
        assertEquals(1, holding.cancelled)
        assertNull("not dated", wallet.syncedAt)
        assertEquals("the record kept", listOf("aa"), wallet.transfers.map { it.hash })
        assertNull("not settled", wallet.transfers.firstOrNull()?.settled)
        assertEquals("the mark kept", "aa", wallet.shielded.state.coins.firstOrNull()?.sentIn)
        val reopened = Wallet.withKeys(server = "http://stand-in", keys = wallet.keys, storage = storage, transport = module.transport)
        assertEquals(listOf("aa"), reopened.transfers.map { it.hash })
        assertNull(reopened.transfers.firstOrNull()?.settled)
        assertEquals("aa", reopened.shielded.state.coins.firstOrNull()?.sentIn)
        assertEquals("the passes' save stays", 5L, reopened.shielded.state.filesHeight)
        assertEquals(5L, reopened.shielded.state.manifest?.height)
    }

    /**
     * A sync whose every read is answered `409 height-ahead` waits before it asks again (30 s here, from the first wait's
     * length); cancelled during that wait, it ends at once with `CancellationException`, the store as it was.
     */
    @Test
    fun testASyncCancelledInA409WaitEndsAtOnce(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        module.published = 1
        val storage = MemoryStorage()
        val wallet = wallet(module, at = 2, transport = module.transport, storage = storage, heightAheadSeconds = 30.0)
        val before = contents(storage)
        var result: Result<SyncReport>? = null
        val sync = launch(Dispatchers.Default) { result = runCatching { wallet.sync() } }
        waitUntil { module.lines().any { it.endsWith(" 409") } }
        // In the wait now (the first is 30 s).
        delay(200)
        val started = System.nanoTime()
        sync.cancel()
        sync.join()
        assertTrue("ended at once", (System.nanoTime() - started) / 1e9 < 1)
        val ended = result!!
        ended.onSuccess { fail("a report, not a cancellation: ${it.error ?: "passed"}") }
        ended.onFailure { assertTrue("$it", it is CancellationException) }
        assertEquals(before, contents(storage))
        assertEquals(emptyList<SyncReport>(), wallet.reports)
    }

    /**
     * The CPU scan on one worker, cancelled after its first piece: it ends with `CancellationException` once the piece
     * under way ends, the other pieces never scanned.
     */
    @Test
    fun testTheCPUScanStopsAtTheNextPiece(): Unit = runBlocking {
        val vector = Vectors.json("commitments-file/fixture-chain.json")
        val file = hexBytes((vector["heights"]?.array ?: emptyList()).lastOrNull()?.get("file"))
        val pieces = 12
        val count = pieces * CoreScanner.pieceEntries * commitmentEntryBytes
        val entries = ByteArray(count)
        var at = 0
        while (at < count) {
            val n = minOf(file.size, count - at)
            file.copyInto(entries, destinationOffset = at, startIndex = 0, endIndex = n)
            at += n
        }
        val keys = keysFromSecret(followPhrase)
        val scanner = CoreScanner(threads = 1)
        val done = Progress()
        var result: Result<List<Long>>? = null
        val scan = launch(Dispatchers.Default) { result = runCatching { scanner.scan(entries, keys = keys) { scanned, _ -> done.set(scanned) } } }
        waitUntil(60.0) { done.value > 0 }
        scan.cancel()
        scan.join()
        val ended = result!!
        if (ended.isSuccess) fail("the scan ended with its matches, not a cancellation")
        ended.onFailure { assertTrue("$it", it is CancellationException) }
        assertTrue("the pieces under way when it was cancelled, no more", done.value <= 3L * CoreScanner.pieceEntries)
        assertTrue(done.value < pieces.toLong() * CoreScanner.pieceEntries)
        // Cancelled before it starts: no piece at all.
        var early: Result<List<Long>>? = null
        val job = launch(Dispatchers.Default) {
            cancel()
            early = runCatching { scanner.scan(entries, keys = keys, progress = null) }
        }
        job.join()
        val earlyEnded = early!!
        if (earlyEnded.isSuccess) fail("a scan whose coroutine was cancelled ran")
        earlyEnded.onFailure { assertTrue("$it", it is CancellationException) }
    }

    /** A closed store refuses every call; `close` waits for a write under way, which lands; nothing after it does. */
    @Test
    fun testAClosedStoreRefusesEveryCallAfterTheWritesUnderWay(): Unit = runBlocking {
        class SlowStorage : Storage {
            val base = MemoryStorage()

            override fun read(key: String): ByteArray? = base.read(key)

            override fun write(key: String, value: ByteArray) {
                Thread.sleep(300)
                base.write(key, value)
            }

            override fun delete(key: String) = base.delete(key)

            override fun keys(prefix: String): List<String> = base.keys(prefix)
        }
        val slow = SlowStorage()
        val store = ClosableStorage(base = slow)
        store.write("wallet/a/first", byteArrayOf(1))
        assertArrayEquals(byteArrayOf(1), store.read("wallet/a/first"))
        val writing = thread { runCatching { store.write("wallet/a/under-way", byteArrayOf(2)) } }
        delay(100)
        store.close()
        assertArrayEquals("close returned after the write under way", byteArrayOf(2), slow.base.read("wallet/a/under-way"))
        assertTrue(store.isClosed)
        for (call in listOf<() -> Unit>(
            { store.write("wallet/a/after", byteArrayOf(3)) },
            { store.delete("wallet/a/first") },
            { store.read("wallet/a/first") },
            { store.keys("wallet/") },
        )) {
            try {
                call()
                fail("a closed store took a call")
            } catch (error: StorageClosed) {
                // Refused.
            }
        }
        assertEquals(listOf("wallet/a/first", "wallet/a/under-way"), slow.base.keys(""))
        writing.join()
    }
}

/** A count shared with the scan's workers. */
private class Progress {
    private val lock = ReentrantLock()
    private var n = 0L
    val value: Long get() = lock.withLock { n }

    fun set(v: Long) {
        lock.withLock { n = maxOf(n, v) }
    }
}

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}
