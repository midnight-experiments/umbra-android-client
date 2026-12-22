// The prover's requests (`Prover`) with a stand-in proving function and a stand-in system, on the JVM: an identifier
// and the states each request goes through; an error carrying the Rust library's reason and never another error's text;
// a cancellation while proving (the result discarded, the next request proved) and while waiting (never proved); one
// request at a time, in order; the refusal when the system reports too little room, and no refusal when it reports none;
// the background time asked for and given back once a proof, and not again when the system ended it; the transaction
// cleared whatever the outcome; the threads; a Logout's forgetting of every request (spec 00105, E2).
// Also the two test transactions (phase 1's, by their SHA-256) and the hash binding.
// Android's own: a request's own proving function, hash and memory (spec 00099, Part 4), which the Swift does not test.
//
// No proof is made here: `MaterialStoreTests.kt`'s `ProverLiveTests` proves with the Rust library's prover.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/ProverTests.swift`.

package umbra.wallet

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uniffi.ps_client.PsException
import uniffi.ps_client.transactionHash
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** `XCTUnwrap` of a value an `await` gave. */
fun <T> awaited(value: T?): T {
    assertNotNull(value)
    return value!!
}

/** A transaction that records what the prover did with it. */
class HeldTransaction(bytes: ByteArray = byteArrayOf(1, 2, 3, 4)) : UnprovedTransaction {
    private val lock = ReentrantLock()
    private var bytes: ByteArray = bytes
    var clears = 0
        private set

    override fun <T> withTransaction(body: (ByteArray) -> T): T = lock.withLock {
        if (bytes.isEmpty()) throw WalletError("the unproved transaction was cleared")
        body(bytes)
    }

    override fun clear() {
        lock.withLock {
            bytes = ByteArray(0)
            clears += 1
        }
    }

    val held: Boolean get() = lock.withLock { bytes.isNotEmpty() }
}

/** What the stand-in system was asked. */
class SystemLog {
    private val lock = ReentrantLock()
    private val entries = ArrayList<String>()

    fun add(entry: String) {
        lock.withLock { entries.add(entry) }
    }

    val all: List<String> get() = lock.withLock { entries.toList() }
}

/** The states a request went through, as `onChange` told them. */
class StateLog {
    private val lock = ReentrantLock()
    private val states = HashMap<UUID, MutableList<ProvingState>>()
    private val waiting = ArrayList<Triple<UUID, ProvingState, CountDownLatch>>()

    fun add(r: ProvingRequest) {
        val fulfilled = lock.withLock {
            val list = states.getOrPut(r.id) { ArrayList() }
            if (list.lastOrNull() != r.state) list.add(r.state)
            val hit = waiting.filter { it.first == r.id && it.second == r.state }
            waiting.removeAll(hit)
            hit.map { it.third }
        }
        fulfilled.forEach { it.countDown() }
    }

    fun of(id: UUID): List<ProvingState> = lock.withLock { states[id]?.toList() ?: emptyList() }

    /** A latch released when `id` reaches `state` (at once when it has already). */
    fun expect(id: UUID, state: ProvingState): CountDownLatch {
        val e = CountDownLatch(1)
        val now = lock.withLock {
            if (states[id]?.contains(state) == true) {
                true
            } else {
                waiting.add(Triple(id, state, e))
                false
            }
        }
        if (now) e.countDown()
        return e
    }
}

/** Waits up to 5 seconds for each latch, as `fulfillment(of:timeout:)` does. */
private fun fulfillment(vararg of: CountDownLatch) {
    for (latch in of) assertTrue("an expectation was not met within 5 s", latch.await(5, TimeUnit.SECONDS))
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

class ProverTests {
    /** What a proof needs, as an app passes it: the figure these tests were written with (570 MiB). */
    private val needed: ULong = 570uL shl 20

    private fun system(room: ULong? = null, log: SystemLog = SystemLog()): ProverSystem = ProverSystem(
        availableMemory = { room },
        footprint = { 100uL shl 20 },
        beginBackground = { name, _ ->
            log.add("begin $name")
            7
        },
        endBackground = { token -> log.add("end $token") },
    )

    /** A proving function that waits for `gate` (when given) and reverses the bytes. */
    private fun stand(gate: Semaphore? = null, calls: SystemLog = SystemLog()): Prover.ProveFunction = Prover.ProveFunction { bytes, threads ->
        calls.add("prove ${bytes.size} bytes, $threads threads")
        gate?.acquire()
        bytes.reversedArray()
    }

    @Test
    fun testARequestHasAnIdentifierAndGoesFromWaitingToDone(): Unit = runBlocking {
        val log = SystemLog()
        val calls = SystemLog()
        val states = StateLog()
        val prover = Prover(neededMemory = needed, prove = stand(calls = calls), hash = { "hash of ${it.size} bytes" }, system = system(log = log), onChange = { states.add(it) })
        val transaction = HeldTransaction()
        val made = prover.submit(transaction, label = "a test", threads = 3)
        assertEquals(ProvingState.waiting, made.state)
        assertEquals("a test", made.label)
        val ended = awaited(prover.ended(made.id))
        assertEquals(made.id, ended.id)
        assertEquals(ProvingState.done, ended.state)
        assertEquals(listOf(ProvingState.waiting, ProvingState.proving, ProvingState.done), states.of(made.id))
        assertArrayEquals(byteArrayOf(4, 3, 2, 1), ended.proved)
        assertEquals("hash of 4 bytes", ended.hash)
        assertEquals(3, ended.threads)
        assertNotNull(ended.seconds)
        assertEquals(100uL shl 20, ended.peakFootprint)
        assertNull(ended.error)
        assertEquals(listOf("prove 4 bytes, 3 threads"), calls.all)
        // The background time asked for once, and given back.
        assertEquals(listOf("begin proof", "end 7"), log.all)
        // The unproved transaction is cleared once the request ends.
        assertFalse(transaction.held)
        assertEquals(ProvingState.done, prover.request(made.id)?.state)
        val other = UUID.randomUUID()
        val none = prover.ended(other)
        assertNull(none)
    }

    @Test
    fun testAnErrorCarriesTheLibrarysReasonAndNeverAnotherErrorsText(): Unit = runBlocking {
        val log = SystemLog()
        val refusing = Prover(
            neededMemory = needed,
            prove = { _, _ -> throw PsException.Failed("the proving material lacks dust/10/spend.prover") },
            hash = { "" },
            system = system(log = log),
        )
        val t1 = HeldTransaction()
        val r1 = awaited(refusing.ended(refusing.submit(t1, label = "x").id))
        assertEquals(ProvingState.failed, r1.state)
        assertEquals("the proving material lacks dust/10/spend.prover", r1.error)
        assertNull(r1.proved)
        assertFalse(t1.held)

        val secret = "witness 0123456789abcdef"
        val leaking = Prover(neededMemory = needed, prove = { _, _ -> throw IllegalStateException(secret) }, hash = { "" }, system = system(log = log))
        val t2 = HeldTransaction()
        val r2 = awaited(leaking.ended(leaking.submit(t2, label = "x").id))
        assertEquals(ProvingState.failed, r2.state)
        assertFalse(r2.error ?: "", r2.error?.contains("0123456789") ?: true)
        assertEquals("the prover failed (its own error is not shown, as it may hold the transaction's secrets)", r2.error)
        assertFalse(t2.held)
        // The background time is given back after a failure too.
        assertEquals(listOf("begin proof", "end 7", "begin proof", "end 7"), log.all)

        // A transaction already cleared: the holder's own words.
        val cleared = HeldTransaction()
        cleared.clear()
        val ok = Prover(neededMemory = needed, prove = stand(), hash = { "" }, system = system())
        val r3 = awaited(ok.ended(ok.submit(cleared, label = "x").id))
        assertEquals("the unproved transaction was cleared", r3.error)

        // A hash that cannot be read is a failure, not a result.
        val noHash = Prover(
            neededMemory = needed,
            prove = stand(),
            hash = { throw PsException.Failed("the bytes are not a proved, signed and bound transaction") },
            system = system(),
        )
        val r4 = awaited(noHash.ended(noHash.submit(HeldTransaction(), label = "x").id))
        assertEquals(ProvingState.failed, r4.state)
        assertEquals("the bytes are not a proved, signed and bound transaction", r4.error)
        assertNull(r4.proved)
    }

    @Test
    fun testACancelledProofIsDiscardedWhenItEndsAndTheNextRequestIsProved(): Unit = runBlocking {
        val gate = Semaphore(0)
        val calls = SystemLog()
        val states = StateLog()
        val prover = Prover(neededMemory = needed, prove = stand(gate, calls = calls), hash = { "h" }, system = system(), onChange = { states.add(it) })
        val first = HeldTransaction()
        val a = prover.submit(first, label = "first")
        fulfillment(states.expect(a.id, ProvingState.proving))
        prover.cancel(a.id)
        val cancelling = awaited(prover.request(a.id))
        assertEquals("a proof under way cannot be stopped", ProvingState.proving, cancelling.state)
        assertTrue(cancelling.cancelling)
        gate.release()
        val ended = awaited(prover.ended(a.id))
        assertEquals(ProvingState.cancelled, ended.state)
        assertNull(ended.proved)
        assertNull(ended.hash)
        assertEquals(listOf(ProvingState.waiting, ProvingState.proving, ProvingState.cancelled), states.of(a.id))
        assertFalse(first.held)
        // Cancelling again, or a request that ended, changes nothing.
        prover.cancel(a.id)
        assertEquals(ProvingState.cancelled, prover.request(a.id)?.state)

        gate.release()
        val b = awaited(prover.ended(prover.submit(HeldTransaction(), label = "next").id))
        assertEquals(ProvingState.done, b.state)
        assertArrayEquals(byteArrayOf(4, 3, 2, 1), b.proved)
        assertEquals(2, calls.all.size)
    }

    /**
     * A Logout forgets every request (spec 00105, E2): the ended one and its proved bytes, the waiting one never proved,
     * the one proving dropped when its proof ends, its result discarded, and its late end adds nothing.
     */
    @Test
    fun testForgetDropsEveryRequestAndALateEndAddsNothing(): Unit = runBlocking {
        val gate = Semaphore(0)
        val calls = SystemLog()
        val states = StateLog()
        val prover = Prover(neededMemory = needed, prove = stand(gate, calls = calls), hash = { "h" }, system = system(), onChange = { states.add(it) })
        gate.release()
        val done = awaited(prover.ended(prover.submit(HeldTransaction(), label = "ended").id))
        assertEquals(ProvingState.done, done.state)
        val proving = prover.submit(HeldTransaction(), label = "proving")
        fulfillment(states.expect(proving.id, ProvingState.proving))
        val second = HeldTransaction()
        val waiting = prover.submit(second, label = "waiting")
        // Waiting for the proof under way since before the Logout, as a Send sheet does (started here, so its wait is
        // registered before the Logout).
        val late = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) { prover.ended(proving.id) }
        prover.forget()
        assertNull(prover.request(done.id))
        assertNull(prover.request(proving.id))
        assertNull(prover.request(waiting.id))
        assertFalse("the waiting one cleared at once", second.held)
        val cancelled = within(5.0) { prover.ended(waiting.id) }
        assertNull("forgotten", cancelled.getOrThrow())
        // The proof under way ends: discarded, told to whoever waited as cancelled, and not held again.
        gate.release()
        val lateEnd = awaited(within(5.0) { late.await() }.getOrThrow())
        assertEquals(ProvingState.cancelled, lateEnd.state)
        assertNull(lateEnd.proved)
        assertNull(lateEnd.hash)
        assertNull(prover.request(proving.id))
        assertEquals("the waiting one was never proved", 2, calls.all.size)
        // The prover goes on: a new request is proved.
        gate.release()
        val nextID = prover.submit(HeldTransaction(), label = "next").id
        val next = awaited(within(5.0) { prover.ended(nextID) }.getOrThrow())
        assertEquals(ProvingState.done, next.state)
    }

    @Test
    fun testARequestCancelledWhileWaitingIsNeverProved(): Unit = runBlocking {
        val gate = Semaphore(0)
        val calls = SystemLog()
        val states = StateLog()
        val prover = Prover(neededMemory = needed, prove = stand(gate, calls = calls), hash = { "h" }, system = system(), onChange = { states.add(it) })
        val a = prover.submit(HeldTransaction(), label = "first")
        fulfillment(states.expect(a.id, ProvingState.proving))
        val second = HeldTransaction()
        val b = prover.submit(second, label = "second")
        assertEquals(ProvingState.waiting, prover.request(b.id)?.state)
        prover.cancel(b.id)
        assertEquals(ProvingState.cancelled, prover.request(b.id)?.state)
        assertFalse("cleared at once", second.held)
        gate.release()
        val first = prover.ended(a.id)
        assertEquals(ProvingState.done, first?.state)
        val cancelled = prover.ended(b.id)
        assertEquals(ProvingState.cancelled, cancelled?.state)
        assertEquals(listOf(ProvingState.waiting, ProvingState.cancelled), states.of(b.id))
        assertEquals("only the first was proved", 1, calls.all.size)
    }

    @Test
    fun testOneRequestAtATimeInTheOrderMade(): Unit = runBlocking {
        class Count {
            val lock = ReentrantLock()
            var now = 0
            var most = 0
            val order = ArrayList<Byte>()
        }
        val count = Count()
        val prover = Prover(
            neededMemory = needed,
            prove = { bytes, _ ->
                count.lock.withLock {
                    count.now += 1
                    count.most = maxOf(count.most, count.now)
                    count.order.add(bytes[0])
                }
                Thread.sleep(150)
                count.lock.withLock { count.now -= 1 }
                bytes
            },
            hash = { "h" },
            system = system(),
        )
        val made = (1..3).map { prover.submit(HeldTransaction(byteArrayOf(it.toByte())), label = "$it") }
        // While the first proves, the others wait.
        delay(50)
        assertEquals(ProvingState.waiting, prover.request(made[1].id)?.state)
        assertEquals(ProvingState.waiting, prover.request(made[2].id)?.state)
        for (r in made) {
            val ended = prover.ended(r.id)
            assertEquals(ProvingState.done, ended?.state)
        }
        assertEquals(1, count.most)
        assertEquals(listOf<Byte>(1, 2, 3), count.lock.withLock { count.order.toList() })
    }

    @Test
    fun testTooLittleRoomIsRefusedBeforeAnythingIsProved(): Unit = runBlocking {
        val log = SystemLog()
        val calls = SystemLog()
        val prover = Prover(neededMemory = needed, prove = stand(calls = calls), hash = { "h" }, system = system(room = 400uL shl 20, log = log))
        val transaction = HeldTransaction()
        val r = awaited(prover.ended(prover.submit(transaction, label = "x").id))
        assertEquals(ProvingState.failed, r.state)
        assertEquals(400uL shl 20, r.availableMemory)
        assertEquals(
            "Android leaves this app 400 MiB of memory and a proof needs about 570 MiB: nothing was proved. " +
                "Close other apps and try again.",
            r.error,
        )
        assertTrue(calls.all.isEmpty())
        assertTrue("no background time asked for", log.all.isEmpty())
        assertFalse(transaction.held)

        // Room enough, or none reported (the JVM reports none): proved.
        for (room in listOf(600uL shl 20, null)) {
            val p = Prover(neededMemory = needed, prove = stand(), hash = { "h" }, system = system(room = room))
            val done = awaited(p.ended(p.submit(HeldTransaction(), label = "x").id))
            assertEquals(ProvingState.done, done.state)
            assertEquals(room, done.availableMemory)
        }
        // The rule is the app's figure, not a constant: 400 MiB is room enough for a proof said to need 300 MiB.
        val smaller = Prover(neededMemory = 300uL shl 20, prove = stand(), hash = { "h" }, system = system(room = 400uL shl 20))
        assertEquals(ProvingState.done, awaited(smaller.ended(smaller.submit(HeldTransaction(), label = "x").id)).state)
    }

    /**
     * Android's own (the Swift has no test of it): a request's own `prove`, `hash` and `neededMemory` stand for the
     * prover's for that request alone (spec 00099, Part 4: a dApp's fee intent proved without being sealed, a circuit's
     * proof with no hash), each falling back to the prover's when not given; the requests without them keep the
     * prover's.
     */
    @Test
    fun testARequestsOwnProveHashAndMemoryStandForTheProversOwn(): Unit = runBlocking {
        val calls = SystemLog()
        val own = SystemLog()
        val prover = Prover(neededMemory = needed, prove = stand(calls = calls), hash = { "hash of ${it.size} bytes" }, system = system(room = 400uL shl 20))
        val transaction = HeldTransaction()
        val fee = awaited(
            prover.ended(
                prover.submit(
                    transaction, label = "fee", threads = 2,
                    prove = Prover.ProveFunction { bytes, threads ->
                        own.add("own ${bytes.size} bytes, $threads threads")
                        bytes + bytes
                    },
                    // A plain lambda converts to the request's own function too.
                    hash = { "" }, neededMemory = 300uL shl 20,
                ).id,
            ),
        )
        assertEquals(ProvingState.done, fee.state)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 1, 2, 3, 4), fee.proved)
        assertEquals("", fee.hash)
        assertEquals(listOf("own 4 bytes, 2 threads"), own.all)
        assertTrue("the prover's own function is not called", calls.all.isEmpty())
        assertFalse(transaction.held)
        // The next request has none of its own: the prover's figure (570 MiB) refuses it in 400 MiB.
        val next = awaited(prover.ended(prover.submit(HeldTransaction(), label = "x").id))
        assertEquals(ProvingState.failed, next.state)

        // A request's own memory refuses it where the prover's would not.
        val roomy = Prover(neededMemory = needed, prove = stand(calls = calls), hash = { "h" }, system = system(room = 600uL shl 20))
        val circuit = awaited(roomy.ended(roomy.submit(HeldTransaction(), label = "circuit", neededMemory = 2048uL shl 20).id))
        assertEquals(ProvingState.failed, circuit.state)
        assertEquals(
            "Android leaves this app 600 MiB of memory and a proof needs about 2048 MiB: nothing was proved. " +
                "Close other apps and try again.",
            circuit.error,
        )
        assertTrue(calls.all.isEmpty())
        // Its own hash alone: the prover's function proves, the request's hash names the result.
        val hashed = awaited(roomy.ended(roomy.submit(HeldTransaction(), label = "x", hash = Prover.HashFunction { "own hash" }).id))
        assertEquals(ProvingState.done, hashed.state)
        assertArrayEquals(byteArrayOf(4, 3, 2, 1), hashed.proved)
        assertEquals("own hash", hashed.hash)
        assertEquals(listOf("prove 4 bytes, ${Prover.defaultThreads} threads"), calls.all)
    }

    @Test
    fun testAnObserverThatThrowsDoesNotHoldTheTransaction(): Unit = runBlocking {
        // Kotlin cannot rule out an `onChange` that throws (the Swift's cannot throw): the request still ends, and its
        // transaction is cleared.
        val states = StateLog()
        val prover = Prover(
            neededMemory = needed,
            prove = stand(),
            hash = { "h" },
            system = system(),
            onChange = {
                states.add(it)
                throw IllegalStateException("an observer's own failure")
            },
        )
        val transaction = HeldTransaction()
        val r = awaited(withTimeout(10_000) { prover.ended(prover.submit(transaction, label = "x").id) })
        assertEquals(ProvingState.done, r.state)
        assertEquals(listOf(ProvingState.waiting, ProvingState.proving, ProvingState.done), states.of(r.id))
        assertFalse(transaction.held)
    }

    @Test
    fun testASystemReadingThatThrowsFailsTheRequestAndClearsItsTransaction(): Unit = runBlocking {
        // The first reading throws, the next ones report no room.
        val readings = java.util.concurrent.atomic.AtomicInteger(0)
        val failingOnce = ProverSystem(
            availableMemory = { if (readings.getAndIncrement() == 0) throw IllegalStateException("the system's reading failed") else null },
            footprint = { null },
            beginBackground = { _, _ -> 0 },
            endBackground = { },
        )
        val prover = Prover(neededMemory = needed, prove = stand(), hash = { "h" }, system = failingOnce)
        val transaction = HeldTransaction()
        val r = awaited(withTimeout(10_000) { prover.ended(prover.submit(transaction, label = "x").id) })
        assertEquals(ProvingState.failed, r.state)
        assertEquals("the prover stopped before the request ended", r.error)
        assertFalse(transaction.held)
        // The prover's thread goes on: its next request is proved.
        assertEquals(ProvingState.done, awaited(withTimeout(10_000) { prover.ended(prover.submit(HeldTransaction(), label = "x").id) }).state)
    }

    @Test
    fun testTheThreadCount(): Unit = runBlocking {
        assertTrue(Prover.defaultThreads >= 1)
        assertTrue(Prover.defaultThreads <= 8)
        assertEquals(minOf(Runtime.getRuntime().availableProcessors(), 8), Prover.defaultThreads)
        val calls = SystemLog()
        val prover = Prover(neededMemory = needed, prove = stand(calls = calls), hash = { "h" }, system = system())
        for (threads in listOf(1, 6, 0, 10_000)) {
            prover.ended(prover.submit(HeldTransaction(), label = "x", threads = threads).id)
        }
        assertEquals(
            listOf("prove 4 bytes, 1 threads", "prove 4 bytes, 6 threads", "prove 4 bytes, 1 threads", "prove 4 bytes, ${Prover.maxThreads} threads"),
            calls.all,
        )
    }

    @Test
    fun testTheBackgroundTimeIsNotGivenBackAgainWhenIOSEndedIt(): Unit = runBlocking {
        val log = SystemLog()
        val gate = Semaphore(0)

        class Expiry {
            @Volatile
            var call: (() -> Unit)? = null
        }
        val expiry = Expiry()
        val sys = ProverSystem(
            availableMemory = { null },
            footprint = { null },
            beginBackground = { _, expired ->
                expiry.call = expired
                log.add("begin")
                9
            },
            endBackground = { log.add("end $it") },
        )
        val states = StateLog()
        // The latch wakes this thread as soon as the request moves to `proving`, before the prover's thread has asked for
        // the background time (XCTest's `fulfillment` wakes later): the expiry waits until the proof itself has started.
        val proving = CountDownLatch(1)
        val inner = stand(gate)
        val prover = Prover(
            neededMemory = needed,
            prove = { bytes, threads ->
                proving.countDown()
                inner(bytes, threads)
            },
            hash = { "h" },
            system = sys,
            onChange = { states.add(it) },
        )
        val r = prover.submit(HeldTransaction(), label = "x")
        fulfillment(states.expect(r.id, ProvingState.proving), proving)
        expiry.call?.invoke()
        gate.release()
        val ended = prover.ended(r.id)
        assertEquals("the proof goes on while the system lets it", ProvingState.done, ended?.state)
        assertNull(ended?.peakFootprint)
        // The system ended the task when the time was up: the prover does not end it again.
        assertEquals(listOf("begin"), log.all)
    }

    // The test transactions and the hash.

    @Test
    fun testTheTestTransactionsArePhaseOnesBaseline() {
        val expected = mapOf(
            "zswap-transfer" to ("48c40b14c1246c36e58b805b7d6ba452bd38b9ade75ce9440ad1d6b054ee1f39" to 2204),
            "dust-spend" to ("116d1d73768b1b77645531469ea51d516cbbfd48e99bcca6175e779706ea7d92" to 1393),
        )
        assertEquals(listOf("zswap-transfer", "dust-spend"), TestTransaction.kinds.map { it.kind })
        for ((kind, value) in expected) {
            val (sha256, size) = value
            val t = TestTransaction(kind)
            t.withTransaction { bytes ->
                assertEquals(size, bytes.size)
                assertEquals(sha256, sha256Hex(bytes))
            }
            t.clear()
            try {
                t.withTransaction { }
                fail("a cleared test transaction was read")
            } catch (e: WalletError) {
                // Expected.
            }
        }
        try {
            TestTransaction("contract-call")
            fail("contract-call is no test transaction")
        } catch (e: WalletError) {
            // Expected.
        }
    }

    @Test
    fun testTheHashBindingGivesTheSha256OfAProvedTransactionAndRefusesAnUnprovedOne() {
        // The made-up wallet's proved transfer of phase 4 (public); the Rust library's tests compare the binding with the
        // ledger package's `transactionHash()`, which is the SHA-256 of the bytes.
        val proved = ProverTests::class.java.getResourceAsStream("/fixtures/transfer-proved.bin")!!.use { it.readBytes() }
        val hash = transactionHash(proved)
        assertEquals(sha256Hex(proved), hash)
        val unproven = TestTransaction("zswap-transfer")
        unproven.withTransaction { bytes ->
            try {
                transactionHash(bytes)
                fail("an unproved transaction was hashed")
            } catch (e: PsException) {
                assertEquals("the bytes are not a proved, signed and bound transaction", Prover.reason(e))
            }
        }
    }
}
