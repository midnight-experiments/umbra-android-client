// What both modules' updates share: the options, the context, how an update runs (`UpdateHow`: one target height T for
// every file), and the loops around a moving server (a target height no longer served, a height not reached yet, a new
// chain or era). Ported from the web wallet's `src/sync/common.ts`.
// Ported from the iOS wallet's Sources/UmbraWallet/Sync/Common.swift.

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import uniffi.ps_client.WalletKeys
import umbra.client.DateMap
import umbra.client.Manifest
import umbra.client.RouteAnswerError
import umbra.client.cryptoRandom
import umbra.client.dateMapDay
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** How a wallet syncs. Swift's `var`s: change one with `copy(…)`. */
data class SyncOptions(
    /** The genesis the wallet expects; a manifest of another chain is refused. Null: the server's is taken. */
    val expectedGenesis: String? = null,
    /** The wallet's start date, seconds since 1970-01-01 UTC; null for a wallet with no date, read from entry 0. */
    val startDate: Long? = null,
    /** The step back in days drawn for this first sync, one for every file of both modules. */
    val stepBackDays: Long = 0,
    /**
     * How the wallet pads each call of a sync. The documents recommend `full` at a sync; the others send fewer dummies
     * and show the server more of how many rows the wallet reads.
     */
    val padding: Padding = Padding.pow2,
    /**
     * The most calls a sync sends to `commitments` (and, for Dust, `first-coins`) for its candidates' records. A second
     * call to a name at one height shows the server that the wallet reads more rows of one table than a call holds;
     * candidates beyond the calls sent wait for the next sync (but Dust's in the sync a spend runs for its paths). The
     * group tables get one call a sync, but in the sync a spend runs for its paths (`UpdateHow.allPaths`).
     */
    val maxCalls: Long = 1,
    /**
     * Whether a sync reads the shielded `paths` table: on the wallet's schedule (every sync), or only in the sync a
     * spend runs for the paths of the shielded coins it uses (`UpdateHow.allPaths`).
     */
    val readShieldedPaths: Boolean = true,
    /**
     * The first wait, in seconds, before a read as of a height the server has not reached (`409 height-ahead`) is asked
     * again; then 2, 4, 8 and 10 times it, with no bound (tests shorten it).
     */
    val heightAheadSeconds: Double = 1.0,
)

/**
 * How a module runs its part of an update (specification FR-012, FR-018, FR-020): every file of the module as of one
 * target height T, then, for a private read, the manifest of T and the masks and calls at T.
 */
data class UpdateHow(
    /** The target height T: every file is read as of it, and the manifest and the calls are T's. */
    val target: Long,
    /**
     * Whether the files' missing bytes are read as of T and scanned. A module whose files are at T already (a topic
     * message in step brought them) reads only the files a message does not carry, and only for a private read. A
     * module whose files are at another height reads them whatever this says.
     */
    val tails: Boolean,
    /**
     * The private read: the manifest of T, each file held from byte 0 checked against it, the masks that changed and the
     * calls at T, padded as always (a sync's, on its user's request; an update's once what was found is due).
     */
    val privateRead: Boolean,
    /**
     * Without a private read: whether a module that knows no chain yet reads the manifest of T, for the genesis and era
     * its files' etags need. Not when a private read follows at T (a sync), which reads it.
     */
    val readsChain: Boolean = true,
    /**
     * Whether a private read sends the shielded `paths` call: once a sync, so a half that reads privately again after its
     * target moved sends none, and the coins it found wait for their paths until the next sync (spec 00105, B3).
     */
    val callsPaths: Boolean = true,
    /**
     * The sync a spend runs before its draft, for the paths of the coins it uses (Decision 8 of spec 00105), set for each
     * module with something not synced: its group tables' calls (`paths`, and Dust's `generation-paths`) read every
     * group the wallet lacks, and Dust's `first-coins` call every candidate's record, in as many padded calls as they
     * take, in place of one call whose rows beyond it wait for the next sync. The shielded `paths` call is sent at every
     * private read of such a sync, also after its target moved.
     */
    val allPaths: Boolean = false,
)

/**
 * The target height T is no longer served as the update needs it: it left the server's window (`410 height-gone`), a
 * file's bytes of T are gone (`410 file-changed`: `spends` or `generation-paths` rewritten since), or the server has no
 * room to prepare T's tables again (`503 height-busy`). The update starts again at a newer T for both modules, every
 * file read as of it.
 */
class TargetGone(
    val target: Long,
    /** The latest height the refusal named, when it named one: for `ahead`, the server's committed height. */
    val latest: Long?,
    override val message: String,
    /** T was above the server's committed height (`TargetAhead`): the update takes the server's height instead. */
    val ahead: Boolean = false,
) : Exception(message) {
    val description: String get() = message

    override fun toString(): String = message
}

/**
 * Whether an error of a read as of `target` means T is no longer served (`TargetGone`): a `410` other than a new chain or
 * era (`height-gone`, `file-changed`), a `503 height-busy` (an older height whose tables the server has no room to
 * prepare again, which the latest never needs), or a file's bytes of T that changed between two answers (`412`). Not a
 * `503 server-busy`, which holds at every height.
 */
fun targetGone(error: Throwable, target: Long): TargetGone? {
    if (error is TargetGone) return error
    if (error is TargetAhead) return TargetGone(target = target, latest = error.served, message = error.description, ahead = true)
    if (error is MovedOn) {
        return TargetGone(target = target, latest = null, message = "${error.file}: its bytes of height $target changed between two answers")
    }
    val refusal = error as? RouteAnswerError.refusal ?: return null
    val code = refusal.code
    if (code == "chain-changed" || code == "era-changed" || code == "height-ahead" || code == "not-ready") return null
    if (!(refusal.status == 410 || code == "height-gone" || code == "file-changed" || code == "height-busy")) return null
    return TargetGone(target = target, latest = refusal.latest, message = "height $target: ${refusal.status} $code: ${refusal.message}")
}

/** What a module's sync is given. */
class SyncContext(
    val client: ModuleClient,
    val meter: Meter,
    val keys: WalletKeys,
    val options: SyncOptions,
    val scanner: Scanner,
    /** Milliseconds, monotonic. */
    val now: () -> Double,
    /** A line for the sync's log: never a key, a position's secret or anything a server could not see. */
    val log: (String) -> Unit,
)

/** A sync that must start again from the manifest: the chain or the era changed, or the server moved past the height. */
class SyncRestart(val why: Why, override val message: String) : Exception(message) {
    enum class Why(val rawValue: String) { genesis("genesis"), era("era"), height("height") }

    val description: String get() = message

    override fun toString(): String = message
}

/** Checks a manifest serves the chain the wallet expects. */
fun checkGenesis(manifest: Manifest, expected: String?) {
    if (expected != null && manifest.genesis != expected) {
        throw WalletError("the server serves the chain of genesis ${manifest.genesis}, not $expected: nothing of it is used")
    }
}

/**
 * Runs one update of a module at a target height, again when the server is not ready yet or refuses a height ahead
 * (the masks or a call, at a server behind the one that answered the files), or the chain or era changed (after
 * `reset`). A target height no longer served is thrown as `TargetGone`: the wallet takes a newer one for both modules.
 * A refusal names nothing of the wallet: retrying shows the server only that a call was refused.
 */
suspend fun <T> withRestarts(target: Long, reset: suspend (SyncRestart.Why) -> Unit, once: suspend () -> T, log: (String) -> Unit): T {
    var attempt = 0
    while (true) {
        try {
            return once()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val gone = targetGone(error, target = target)
            if (gone != null) throw gone
            if (attempt >= 5) throw error
            attempt += 1
            if (error is SyncRestart) {
                log("starting again: ${error.message}")
                if (error.why != SyncRestart.Why.height) reset(error.why)
                continue
            }
            val refusal = error as? RouteAnswerError.refusal ?: throw error
            val code = refusal.code
            if (code == "chain-changed") {
                reset(SyncRestart.Why.genesis)
            } else if (code == "era-changed") {
                reset(SyncRestart.Why.era)
            } else if (code == "not-ready" || code == "height-ahead") {
                delay((min(10.0, refusal.retryAfterSeconds ?: 2.0) * 1000).toLong())
            } else {
                throw error
            }
            log("the server answered $code: the module's update starts again at height $target")
        }
    }
}

/** The counters a wallet of `date` starts from in a date map, after the step back: the day never below day 0. */
fun startPointer(map: DateMap, date: Long, stepBackDays: Long): Pair<Long, Long> {
    val day = max(0L, dateMapDay(map, date = date) - stepBackDays)
    if (day >= map.pointers.size) return Pair(0L, 0L)
    return Pair(map.pointers[day.toInt()].first, map.pointers[day.toInt()].second)
}

/** A whole number of days from 0 to `most`, uniformly, from the system's cryptographic source. */
fun drawStepBack(most: Long = 30): Long = cryptoRandom(most + 1)

/** Milliseconds from now, as the report's times: the monotonic clock. */
internal fun elapsed(since: Double): Double = monotonicMilliseconds() - since

/** A count in the notes' form, `76,098`. */
internal fun grouped(n: Long): String {
    val digits = if (n == Long.MIN_VALUE) "9223372036854775808" else abs(n).toString()
    val out = StringBuilder()
    for ((i, c) in digits.withIndex()) {
        if (i > 0 && (digits.length - i) % 3 == 0) out.append(',')
        out.append(c)
    }
    return if (n < 0) "-$out" else out.toString()
}

/** `grouped` of an in-memory count. */
internal fun grouped(n: Int): String = grouped(n.toLong())
