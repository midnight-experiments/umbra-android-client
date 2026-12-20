// What a sync cost: for each phase, the requests it sent, the bytes up and down (bodies only), and its time, split into
// the time spent waiting for the server and the wallet's own work. Ported from the web wallet's `src/net/meter.ts`.
//
// Requests of one phase may run at once (the masks' blocks), and phases too (the shielded and the Dust syncs, the files'
// tails): the meter is safe to use from several coroutines, and counts a request to the phase of the coroutine that sent
// it (a value of the coroutine's context, which child coroutines inherit, seen by the code the coroutine runs on any
// thread: call `record` from that code, not from a callback on another thread).
// Ported from the iOS wallet's `Sources/UmbraWallet/Net/Meter.swift`.

package umbra.wallet

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One request the server received, as the wallet counts it. */
@Serializable
data class RequestLog(
    val phase: String,
    val method: String,
    /** The route after the base URL, its `genesis` parameter's value written `…`. */
    val path: String,
    val status: Int,
    val bytesUp: Long,
    val bytesDown: Long,
    val ms: Double,
)

/** What one phase of a sync cost. */
@Serializable
data class PhaseCost(
    val phase: String,
    /** HTTP requests of any kind. */
    val requests: Int = 0,
    /** PIR calls among them (`POST …/query/<name>`). */
    val calls: Int = 0,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    /** Wall time of the phase. */
    val ms: Double = 0.0,
    /** Time of it spent in requests. */
    val networkMs: Double = 0.0,
    /** A short note: how many entries, candidates, coins. */
    val note: String? = null,
)

/** The sums of a sync's phases. */
@Serializable
data class CostTotals(
    val requests: Int = 0,
    val calls: Int = 0,
    val bytesUp: Long = 0,
    val bytesDown: Long = 0,
    val ms: Double = 0.0,
    val networkMs: Double = 0.0,
)

/** Milliseconds on a monotonic clock. */
fun monotonicMilliseconds(): Double = System.nanoTime() / 1_000_000.0

/** The phase a coroutine runs in, of one meter. */
internal data class PhaseMark(val meter: Meter, val index: Int)

/** The phases and requests of one sync. */
class Meter(private val now: () -> Double = ::monotonicMilliseconds) {
    companion object {
        /** The phase of the running coroutine, per meter: set on the thread that runs it, inherited by its children. */
        internal val mark = ThreadLocal<PhaseMark?>()
    }

    private val lock = ReentrantLock()
    private val phaseList = ArrayList<PhaseCost>()
    private val requestList = ArrayList<RequestLog>()
    private var heightNamed: Long? = null

    /** The phases so far, in order. */
    val phases: List<PhaseCost> get() = lock.withLock { phaseList.toList() }

    /** Every request sent so far, in the order they ended. */
    val requests: List<RequestLog> get() = lock.withLock { requestList.toList() }

    /**
     * The highest height an answer named in its `X-Umbra-Height` header (the server's height when it answered); null
     * before any did. What a candidate found in the bytes of these answers is found at.
     */
    val serverHeight: Long? get() = lock.withLock { heightNamed }

    /** An answer named the server's height. */
    fun saw(height: Long) {
        lock.withLock { heightNamed = maxOf(heightNamed ?: height, height) }
    }

    /**
     * Runs `body` as phase `name`; requests the coroutine and its child coroutines make meanwhile are counted to it.
     * Phases of other coroutines may run at the same time, each counting its own. Phases do not nest: a phase started
     * inside another counts its requests to itself, and the outer one's count again after it.
     */
    suspend fun <T> phase(name: String, body: suspend (note: (String) -> Unit) -> T): T {
        val index = lock.withLock {
            phaseList.add(PhaseCost(phase = name))
            phaseList.size - 1
        }
        val started = now()
        try {
            return withContext(mark.asContextElement(PhaseMark(this, index))) {
                body { text -> lock.withLock { phaseList[index] = phaseList[index].copy(note = text) } }
            }
        } finally {
            val ms = now() - started
            lock.withLock { phaseList[index] = phaseList[index].copy(ms = ms) }
        }
    }

    /** Counts a request to the phase of the coroutine that sent it. */
    fun record(method: String, path: String, status: Int, bytesUp: Long, bytesDown: Long, ms: Double) {
        val mark = Meter.mark.get()
        val current = if (mark != null && mark.meter === this) mark.index else null
        lock.withLock {
            val phase = current?.let { phaseList[it].phase } ?: "(none)"
            requestList.add(RequestLog(phase, method, path, status, bytesUp, bytesDown, ms))
            if (current == null) return
            val p = phaseList[current]
            phaseList[current] = p.copy(
                requests = p.requests + 1,
                calls = if (method == "POST") p.calls + 1 else p.calls,
                bytesUp = p.bytesUp + bytesUp,
                bytesDown = p.bytesDown + bytesDown,
                networkMs = p.networkMs + ms,
            )
        }
    }

    /** The sums of the phases. */
    fun totals(): CostTotals = lock.withLock {
        var sum = CostTotals()
        for (p in phaseList) {
            sum = sum.copy(
                requests = sum.requests + p.requests,
                calls = sum.calls + p.calls,
                bytesUp = sum.bytesUp + p.bytesUp,
                bytesDown = sum.bytesDown + p.bytesDown,
                ms = sum.ms + p.ms,
                networkMs = sum.networkMs + p.networkMs,
            )
        }
        sum
    }
}
