// The scan of the commitments file on the device's cores: the entries cut into pieces, each tested by the Rust library's
// `scan` (the scan kernel built natively, one thread) on a worker of its own, every piece whatever the others found. The
// result is the same as one thread's. Ported from the web wallet's `src/scan/pool.ts` and `src/platform/node.ts`, whose
// Web Workers and worker threads are coroutines on `Dispatchers.Default` here. The iOS wallet's scan on the GPU
// (`MetalScan.swift`) is not ported. A scan whose coroutine is cancelled hands out no further piece and throws its
// `CancellationException` once the pieces under way end.
// Ported from the iOS wallet's `Sources/UmbraWallet/Scan.swift`.

package umbra.wallet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import umbra.client.commitmentEntryBytes
import uniffi.ps_client.WalletKeys
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A pass over entries of `file/commitments`: the indexes, relative to the entries given, that match the wallet's pad 0. */
interface Scanner {
    /** How it scans, for the report: `cpu (8 threads)`; for a scanner with a fallback, how the last scan ran. */
    val name: String

    /** `progress` is told the entries done and the entries in all, from the workers' threads. */
    suspend fun scan(entries: ByteArray, keys: WalletKeys, progress: ((Long, Long) -> Unit)?): List<Long>

    /** How the scanner was set up, for the screens (a GPU's kernels compiled and checked); null when there is nothing to say. */
    val setup: String? get() = null

    /** The scanners a measurement of the scan times (the web wallet's `platform.scanners`): by default this one. */
    suspend fun measured(): List<Scanner> = listOf(this)
}

/** The scan on the CPU's cores. By default the machine's cores less one, at most 8, as the web wallet's Node platform. */
class CoreScanner(threads: Int? = null) : Scanner {
    companion object {
        /** Entries a piece holds: small enough for progress to show, large enough that the copies cost little. */
        const val pieceEntries: Int = 8192
    }

    val threads: Int = maxOf(1, threads ?: minOf(8, Runtime.getRuntime().availableProcessors() - 1))

    override val name: String get() = "cpu ($threads thread${if (threads == 1) "" else "s"})"

    override suspend fun scan(entries: ByteArray, keys: WalletKeys, progress: ((Long, Long) -> Unit)?): List<Long> {
        currentCoroutineContext().ensureActive()
        val entryBytes = commitmentEntryBytes
        if (entries.size % entryBytes != 0) throw WalletError("a scan takes whole entries of $entryBytes bytes, got ${entries.size} bytes")
        val total = entries.size / entryBytes
        if (total == 0) return emptyList()
        val pieces = (0 until total step pieceEntries).toList()
        val workers = minOf(threads, pieces.size)
        val state = ScanState(pieces)
        // A worker that fails cancels the others, and a cancelled scan cancels them all: each ends the piece it is on
        // (the Rust call is not interrupted) and takes no other; the scope ends once they all have.
        coroutineScope {
            repeat(workers) {
                launch(Dispatchers.Default) {
                    while (true) {
                        ensureActive()
                        val piece = state.next() ?: break
                        val end = minOf(total, piece + pieceEntries)
                        val bytes = entries.copyOfRange(piece * entryBytes, end * entryBytes)
                        val hits = RustLibrary.scan(bytes, keys)
                        val done = state.finish(hits = hits.map { piece.toLong() + it.toLong() }, entries = (end - piece).toLong())
                        progress?.invoke(done, total.toLong())
                    }
                }
            }
        }
        return state.hits.sorted()
    }
}

/** The pieces handed out and the hits gathered, shared by the scan's workers. */
private class ScanState(private val pieces: List<Int>) {
    private val lock = ReentrantLock()
    private var nextPiece = 0
    private var done = 0L
    private val found = ArrayList<Long>()

    val hits: List<Long> get() = lock.withLock { found.toList() }

    fun next(): Int? = lock.withLock {
        if (nextPiece >= pieces.size) return@withLock null
        val piece = pieces[nextPiece]
        nextPiece += 1
        piece
    }

    fun finish(hits: List<Long>, entries: Long): Long = lock.withLock {
        found.addAll(hits)
        done += entries
        done
    }
}
