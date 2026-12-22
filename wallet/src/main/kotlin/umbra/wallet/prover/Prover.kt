// The prover in the app: the ledger's own prover, called natively through the Rust library's
// `prove(unproven, material, threads)` (the code the proof server runs, `midnight-ledger` tag `ledger-9.1.0.2`), wrapped
// in requests the screens can follow. It takes the place of the web wallet's proof server (`src/send/prove.ts`): where
// the web wallet posts the unproved transaction to `/prove`, the app proves it on the device.
//
// - **A request** has an identifier and a state: waiting, proving, then done, failed or cancelled. It takes an unproved
//   transaction (a transfer's `DraftedTransfer` or `DraftedUnshieldedTransfer`, or one of the synthetic test
//   transactions) and gives the proved, bound transaction and its hash (`transactionHash`, what the web wallet marks a
//   transfer's spent coins with), or an error.
//   It records the time the proofs took, the threads, the process's peak memory during the proofs, and the room the
//   system reported for the app before they started.
// - **One request at a time**, in the order they were made, on a thread of the prover's own: the prover's thread pools
//   are one for the process (two proofs at once would share the last thread count), and a proof takes about 570 MiB on
//   an iPhone 13. That figure is not copied: the app gives what a proof needs on Android as `neededMemory`, measured on
//   a device.
// - **Threads** are a setting (`defaultThreads`: the processor count, at most 8), passed to `prove`.
// - **Cancelling**: a waiting request ends at once; a proof under way cannot be stopped (the native prover has no way
//   to), so its result is discarded when it ends, and the next request proves as usual.
// - **The background**: each proof asks the system for time to end (`ProverSystem.beginBackground`), so leaving the app
//   during a proof does not stop it at once; the time is given back when the proof ends, or when the system says it is
//   up. The JVM has none to ask for; the app gives Android's.
// - **Memory**: an allocation that fails ends the whole app, so before a proof starts the room the system reports for
//   the app is read and the request refused, with the reason, when it is below what a proof needs. A system that reports
//   none (the JVM) is not refused.
// - **At a proof server** (`submit`'s `server`, Android's own as the web wallet's): the request's proofs are made there
//   (`ProofServer`) in place of `prove`, after the requests made before it like any other. The room is not read and no
//   memory rule applies, as the proofs are the server's work; neither the threads nor the footprint are the proofs'.
//   Cancelling a request proving there cancels the server's requests, so it ends at once.
// - **Observers**: `onChange` and the system's readings are the app's, and Kotlin cannot rule out that they throw (the
//   Swift's cannot). One that throws does not hold the transaction: an observer's error is dropped, and a request whose
//   own steps threw fails, its transaction cleared and its waiters told.
//
// **The unproved transaction is a secret** when it is a wallet's transfer: its proofs' inputs hold the coin and Dust
// secret keys. The prover reaches its bytes only inside `withTransaction`, hands them to the Rust library (which zeroes
// its copies), keeps no copy, and clears the holder (zeroing it) when the request ends, whatever the outcome. An error
// carries only the Rust library's fixed reasons and this package's own words, never the prover's own text.
// Ported from the iOS wallet's `Sources/UmbraWallet/Prover/Prover.swift`.

package umbra.wallet

import kotlinx.coroutines.CompletableDeferred
import uniffi.ps_client.PsException
import uniffi.ps_client.transactionHash
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * An unproved transaction the prover can take: its bytes reached only inside `withTransaction`, and zeroed by `clear`.
 * A transfer's `DraftedTransfer` (`send/Transfer.kt`) is one, and so is an unshielded transfer's
 * `DraftedUnshieldedTransfer` (`send/UnshieldedTransfer.kt`).
 */
interface UnprovedTransaction {
    fun <T> withTransaction(body: (ByteArray) -> T): T
    fun clear()
}

/** Where a request stands. */
enum class ProvingState(val rawValue: String) {
    waiting("waiting"),
    proving("proving"),
    done("done"),
    failed("failed"),
    cancelled("cancelled"),
    ;

    /** Whether the request has ended. */
    val ended: Boolean get() = this == done || this == failed || this == cancelled
}

/** A proving request as it stands: what the screens show. */
data class ProvingRequest(
    val id: UUID,
    /** What is proved, in words ("the test Zswap transfer", "a transfer of 3 coins"). */
    val label: String,
    val state: ProvingState = ProvingState.waiting,
    val threads: Int,
    /** Asked to be cancelled while proving: the result is discarded when the proof ends. */
    val cancelling: Boolean = false,
    /** The proofs' time in seconds, once they ended. */
    val seconds: Double? = null,
    /** The process's footprint before the proofs and its peak during them, in bytes. */
    val footprintBefore: ULong? = null,
    val peakFootprint: ULong? = null,
    /** The room the system reported for the app before the proofs, in bytes; null when it reports none (the JVM). */
    val availableMemory: ULong? = null,
    /** The proof server the proofs are made at (its base URL); null for the prover in the app. */
    val server: String? = null,
    /** The requests the proof server answered: the circuit, the bytes sent and received, the time. */
    val serverCalls: List<ProofServer.ProofCall> = emptyList(),
    /** The proved, bound transaction (public: what is submitted), and its hash. */
    val proved: ByteArray? = null,
    val hash: String? = null,
    val error: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is ProvingRequest && id == other.id && label == other.label &&
        state == other.state && threads == other.threads && cancelling == other.cancelling && seconds == other.seconds &&
        footprintBefore == other.footprintBefore && peakFootprint == other.peakFootprint &&
        availableMemory == other.availableMemory && server == other.server && serverCalls == other.serverCalls &&
        sameBytes(proved, other.proved) && hash == other.hash && error == other.error

    override fun hashCode(): Int = listOf(
        id, label, state, threads, cancelling, seconds, footprintBefore, peakFootprint, availableMemory, server, serverCalls,
        proved?.contentHashCode(), hash, error,
    ).hashCode()

    private fun sameBytes(a: ByteArray?, b: ByteArray?): Boolean = if (a == null || b == null) a === b else a.contentEquals(b)
}

/** What the prover needs of the system, so the tests can stand in for it. */
data class ProverSystem(
    /** The room the system reports for the app, in bytes; null when none is reported. */
    val availableMemory: () -> ULong?,
    /** The process's footprint, in bytes. */
    val footprint: () -> ULong?,
    /**
     * Asks for time to end work in the background. Returns a token. When the time is up the system ends the task
     * itself, then calls `expired`; the caller must not end it again.
     */
    val beginBackground: (name: String, expired: () -> Unit) -> Int,
    /** Gives the time back, once the work ended before it was up. */
    val endBackground: (token: Int) -> Unit,
) {
    companion object {
        /**
         * This JVM: no room reported, the footprint `physicalFootprint` reads, and no background time to ask for. The
         * app gives Android's.
         */
        val current: ProverSystem
            get() = ProverSystem(
                availableMemory = { null },
                footprint = { physicalFootprint() },
                beginBackground = { _, _ -> 0 },
                endBackground = { },
            )
    }
}

/**
 * The process's resident memory (`VmRSS` of `/proc/self/status`), in bytes: Linux's and Android's count of what the
 * process holds in memory. Null where there is no such file (macOS) or it names none.
 */
fun physicalFootprint(): ULong? {
    val status = File("/proc/self/status")
    if (!status.exists()) return null
    val line = try {
        status.useLines { lines -> lines.firstOrNull { it.startsWith("VmRSS:") } }
    } catch (e: IOException) {
        null
    } ?: return null
    val kib = line.removePrefix("VmRSS:").trim().removeSuffix("kB").trim().toULongOrNull() ?: return null
    return kib * 1024uL
}

/** The prover (see the file's description). */
class Prover(
    private val prove: Prover.ProveFunction,
    private val hash: Prover.HashFunction = Prover.HashFunction { transactionHash(it) },
    private val system: ProverSystem = ProverSystem.current,
    /** What a proof needs, in bytes: the app's figure for Android (the iPhone's is not copied). */
    neededMemory: ULong,
    private val onChange: (ProvingRequest) -> Unit = {},
) {
    /** Proves an unproved transaction's bytes with this many threads: the Rust library's `prove` with the material. */
    fun interface ProveFunction {
        operator fun invoke(unproven: ByteArray, threads: UInt): ByteArray
    }

    /** The proved transaction's hash. */
    fun interface HashFunction {
        operator fun invoke(proved: ByteArray): String
    }

    companion object {
        /** The processor count, at most 8. */
        val defaultThreads: Int get() = maxOf(1, minOf(Runtime.getRuntime().availableProcessors(), 8))

        /** The most threads a request takes. */
        val maxThreads: Int get() = maxOf(8, Runtime.getRuntime().availableProcessors())

        /**
         * An error in words: the Rust library's fixed reasons and this package's own, never another error's text (the
         * prover's own could hold a witness).
         */
        fun reason(error: Throwable): String = when (error) {
            is PsException.Failed -> error.reason
            is WalletError -> error.message
            else -> "the prover failed (its own error is not shown, as it may hold the transaction's secrets)"
        }
    }

    private val needed: ULong = neededMemory

    /** One thread, the requests in the order they were made; it ends when no request has come for a while. */
    private val queue = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "umbra.prover").apply { isDaemon = true }
    }
    private val lock = ReentrantLock()
    private val requests = HashMap<UUID, ProvingRequest>()
    private val transactions = HashMap<UUID, UnprovedTransaction>()
    private val servers = HashMap<UUID, ProofServer>()

    /** A request's own prove and hash functions and memory, when it has them (a dApp's fee intent or circuit). */
    private class Own(val prove: ProveFunction?, val hash: HashFunction?, val needed: ULong?)

    private val own = HashMap<UUID, Own>()
    private val waiters = HashMap<UUID, MutableList<CompletableDeferred<ProvingRequest?>>>()

    /**
     * A request to prove `transaction` with `threads` threads (1 to `maxThreads`), proved after those made before it:
     * in the app, or at `server` when one is given (with no memory rule). The prover clears the transaction when the
     * request ends.
     * `prove`, `hash` and `neededMemory`, when given, stand for the prover's own for this request alone: a dApp's fee
     * intent is proved without being sealed, a dApp's circuit gives a proof and no transaction (spec 00099, Part 4).
     * With `server` too, `prove` stands for the server's proofs (`ProofServer.prove`): the request is still the
     * server's (no memory rule, cancelling cancels the server's requests), and `neededMemory` is not used.
     */
    fun submit(
        transaction: UnprovedTransaction,
        label: String,
        threads: Int = defaultThreads,
        server: ProofServer? = null,
        prove: ProveFunction? = null,
        hash: HashFunction? = null,
        neededMemory: ULong? = null,
    ): ProvingRequest {
        val request = ProvingRequest(
            id = UUID.randomUUID(), label = label, threads = maxOf(1, minOf(threads, maxThreads)), server = server?.base,
        )
        lock.withLock {
            requests[request.id] = request
            transactions[request.id] = transaction
            if (server != null) servers[request.id] = server
            if (prove != null || hash != null || neededMemory != null) own[request.id] = Own(prove, hash, neededMemory)
        }
        tell(request)
        // The queue holds the identifier alone: a request forgotten while it waits (`forget`) is not kept by it.
        val id = request.id
        queue.execute { run(id) }
        return request
    }

    /**
     * Cancels a request: a waiting one ends now; one proving in the app ends when its proof does, its result discarded;
     * one proving at a proof server ends as soon as its requests are cancelled.
     */
    fun cancel(id: UUID) {
        var ended: ProvingRequest? = null
        var changed: ProvingRequest? = null
        var server: ProofServer? = null
        lock.withLock {
            val current = requests[id]
            if (current != null && !current.state.ended && !current.cancelling) {
                val r = if (current.state == ProvingState.waiting) {
                    current.copy(state = ProvingState.cancelled).also { ended = it }
                } else {
                    current.copy(cancelling = true)
                }
                requests[id] = r
                changed = r
                if (current.state == ProvingState.proving) server = servers[id]
            }
        }
        if (ended != null) finish(id)
        changed?.let(::tell)
        server?.cancel()
    }

    /**
     * Forgets every request (a Logout): an ended one at once, its proved bytes with it; a waiting one ends as cancelled
     * and is forgotten, never proved; one proving is forgotten now and ends as cancelled when its proof does, its result
     * discarded (at a proof server, its requests are cancelled now, as `cancel` does). Those waiting for a request are
     * told it ended; `request` knows none of them any more.
     */
    fun forget() {
        val waiting: List<ProvingRequest>
        val proving: List<ProofServer>
        lock.withLock {
            waiting = requests.values.filter { it.state == ProvingState.waiting }.map { it.copy(state = ProvingState.cancelled) }
            proving = requests.values.filter { it.state == ProvingState.proving }.mapNotNull { servers[it.id] }
            requests.clear()
        }
        for (r in waiting) finish(r.id, given = r)
        for (server in proving) server.cancel()
    }

    /** The request as it stands. */
    fun request(id: UUID): ProvingRequest? = lock.withLock { requests[id] }

    /** Waits until the request ends, and gives it as it ended; null for a request this prover never made. */
    suspend fun ended(id: UUID): ProvingRequest? {
        val waiter = CompletableDeferred<ProvingRequest?>()
        lock.withLock {
            val r = requests[id] ?: return null
            if (r.state.ended) return r
            waiters.getOrPut(id) { ArrayList() }.add(waiter)
        }
        return waiter.await()
    }

    /** Tells the observer of a change; an observer that throws does not stop the prover (its error is its own). */
    private fun tell(r: ProvingRequest) {
        try {
            onChange(r)
        } catch (e: Exception) {
            // Dropped: the request goes on, and ends as it would have.
        }
    }

    // One request, on the prover's thread.

    private fun run(id: UUID) {
        try {
            proveRequest(id)
        } catch (e: Exception) {
            // A step the request did not expect threw: it fails below, and the prover's thread goes on to the next.
        } finally {
            // Whatever the steps above did, the request ends: one still open (a system reading or the background time threw)
            // fails, or is cancelled if that was asked; then its transaction is cleared and its waiters told. For a request
            // that ended above, this finds nothing left to do.
            val stopped = lock.withLock {
                val r = requests[id]
                if (r == null || r.state.ended) {
                    null
                } else {
                    val s = if (r.cancelling) {
                        r.copy(state = ProvingState.cancelled)
                    } else {
                        r.copy(state = ProvingState.failed, error = reason(WalletError("the prover stopped before the request ended")))
                    }
                    requests[id] = s
                    s
                }
            }
            stopped?.let(::tell)
            finish(id)
        }
    }

    private fun proveRequest(id: UUID) {
        var r = request(id) ?: return
        if (r.state != ProvingState.waiting) return
        val transaction = lock.withLock { transactions[id] } ?: return
        val server = lock.withLock { servers[id] }
        val own = lock.withLock { own[id] }
        val ownProve = own?.prove
        val hash = own?.hash ?: this.hash
        val needed = own?.needed ?: this.needed

        if (server == null) {
            // The room the system leaves the app, before anything is allocated.
            r = r.copy(availableMemory = system.availableMemory())
            val room = r.availableMemory
            if (room != null && room < needed) {
                r = r.copy(
                    state = ProvingState.failed,
                    error = "Android leaves this app ${room shr 20} MiB of memory and a proof needs about ${needed shr 20} MiB: " +
                        "nothing was proved. Close other apps and try again.",
                )
                if (move(r, from = ProvingState.waiting)) finish(id)
                return
            }
        }
        r = r.copy(state = ProvingState.proving, footprintBefore = if (server == null) system.footprint() else null)
        // Cancelled while this thread was reading the room: it ended already.
        if (!move(r, from = ProvingState.waiting)) return

        val background = BackgroundTime(system)
        val sampler = if (server == null) PeakSampler(system.footprint) else null
        val started = System.nanoTime()
        val result: Result<ByteArray> = try {
            val threads = r.threads.toUInt()
            Result.success(
                transaction.withTransaction { unproven ->
                    when {
                        ownProve != null -> ownProve(unproven, threads)
                        server != null -> server.prove(unproven)
                        else -> prove(unproven, threads)
                    }
                },
            )
        } catch (e: Throwable) {
            Result.failure(e)
        }
        // The unproved transaction is not needed any more: zeroed now, whatever the outcome.
        transaction.clear()
        r = r.copy(
            seconds = (System.nanoTime() - started) / 1e9,
            peakFootprint = sampler?.stop(),
            serverCalls = server?.calls ?: emptyList(),
        )
        background.end()

        val proved = result.getOrNull()
        val hashed: Result<String>? = proved?.let {
            try {
                Result.success(hash(it))
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
        // The outcome, and whether a cancellation came while proving, read and written at once. A request forgotten
        // meanwhile (`forget`) ends as cancelled and is not held again.
        val ended = lock.withLock {
            val forgotten = requests[id] == null
            r = r.copy(cancelling = forgotten || (requests[id]?.cancelling ?: false))
            r = when {
                r.cancelling -> r.copy(state = ProvingState.cancelled)
                proved != null && hashed != null && hashed.isSuccess ->
                    r.copy(proved = proved, hash = hashed.getOrThrow(), state = ProvingState.done)
                proved != null && hashed != null -> r.copy(state = ProvingState.failed, error = reason(hashed.exceptionOrNull()!!))
                proved == null -> r.copy(state = ProvingState.failed, error = reason(result.exceptionOrNull()!!))
                else -> r.copy(state = ProvingState.failed, error = reason(WalletError("the proved transaction's hash was not read")))
            }
            if (!forgotten) requests[id] = r
            r
        }
        tell(ended)
        finish(id, given = ended)
    }

    /**
     * Moves the request to `r` if it is still in state `from` (a cancellation may have ended it meanwhile); says whether
     * it moved.
     */
    private fun move(r: ProvingRequest, from: ProvingState): Boolean {
        val moved = lock.withLock {
            if (requests[r.id]?.state != from) {
                false
            } else {
                requests[r.id] = r
                true
            }
        }
        if (moved) tell(r)
        return moved
    }

    /** The request has ended: its transaction cleared and dropped, its waiters told (as `given`, or as it is held). */
    private fun finish(id: UUID, given: ProvingRequest? = null) {
        val transaction: UnprovedTransaction?
        val waiting: List<CompletableDeferred<ProvingRequest?>>
        val ended: ProvingRequest?
        lock.withLock {
            transaction = transactions.remove(id)
            servers.remove(id)
            own.remove(id)
            waiting = waiters.remove(id) ?: emptyList()
            ended = given ?: requests[id]
        }
        transaction?.clear()
        for (w in waiting) w.complete(ended)
    }
}

/**
 * The time asked of the system for one proof: given back once when the proof ends, unless the system ended it first when
 * the time was up.
 */
private class BackgroundTime(private val system: ProverSystem) {
    private val lock = ReentrantLock()
    private var token: Int? = null
    private var ended = false

    init {
        val token = system.beginBackground("proof") { expired() }
        val endNow = lock.withLock {
            this.token = token
            ended
        }
        if (endNow) system.endBackground(token)
    }

    /** The system ended the task when the time was up: it is not ended again. */
    private fun expired() {
        lock.withLock { ended = true }
    }

    fun end() {
        val token = lock.withLock {
            if (ended) {
                null
            } else {
                ended = true
                this.token
            }
        }
        if (token != null) system.endBackground(token)
    }
}

/** The process's peak footprint while a proof runs: sampled every 10 ms on a thread of its own. */
private class PeakSampler(private val read: () -> ULong?) {
    private val lock = ReentrantLock()
    private var peak: ULong = 0uL
    private var running = true
    private val done = CountDownLatch(1)

    init {
        sample()
        val thread = Thread {
            try {
                while (lock.withLock { running }) {
                    sample()
                    Thread.sleep(10)
                }
            } catch (e: InterruptedException) {
                // Stopped from outside: the peak so far stands.
            } finally {
                done.countDown()
            }
        }
        thread.name = "prover-memory"
        thread.isDaemon = true
        thread.start()
    }

    private fun sample() {
        val value = read() ?: return
        lock.withLock { if (value > peak) peak = value }
    }

    /** Stops sampling and gives the peak seen; null when the footprint could not be read. */
    fun stop(): ULong? {
        lock.withLock { running = false }
        done.await()
        sample()
        return lock.withLock { if (peak == 0uL) null else peak }
    }
}
