// umbra-sync: one sync of a wallet on this Mac's JVM, without the app, for tests and comparisons with the web wallet and
// the iOS wallet. Ported from the web wallet's `scripts/headless-sync.ts`, with the same options and the same `--out`
// JSON (`{ view, reports }`):
//
//   umbra-sync [--server URL] [--env NAME] [--syncs N] [--history] [--out FILE] [--genesis HEX|any]
//              [--start-date YYYY-MM-DD] [--calls N] [--padding full|pad8|pad4|pow2|none] [--short] [--no-dust]
//              [--storage DIR] [--scan cpu] [--scan-threads N] [--at TIME]
//              [--network NAME] [--unshielded] [--follow SECONDS]
//              [--draft auto|TYPE:AMOUNT]… [--to ADDRESS] [--now SECONDS] [--draft-out FILE]
//
// It is run by `scripts/umbra-sync.sh`. The mnemonic is read from the environment variable `--env` names
// (PSS_MNEMONIC_A by default) and handed to the Rust library in memory: it is never printed or written. The wallet's
// storage is in memory, so each run starts from nothing, unless `--storage` names a folder (files and one JSON state
// file, nothing secret), from which a second run syncs incrementally. A wallet opened from a mnemonic syncs Dust unless
// `--no-dust` is given.
//
// `--unshielded` reads the wallet's unshielded outputs too (`/unshielded/outputs`, `/unshielded/changes`): the requests
// name the wallet's unshielded address, so it is off unless asked for, as in the app. `--network` is the network of the
// wallet's addresses (`preprod` by default; `preview` against a Preview server, which refuses another network's
// address). `--follow SECONDS` then follows the topics for that long, as the app does, and prints what the socket saw.
//
// `--scan` (not in `headless-sync.ts`) is where the commitments file is scanned: `cpu`, on the CPU's threads, the only
// scan here and the default (the iOS wallet's default, `metal`, is its Mac's GPU scan, which this build does not have:
// `--scan metal` is refused). `--scan-threads` sets those threads.
//
// `--at` (not in `headless-sync.ts`) is the time the view values the Dust at, as `2026-12-01T01:42:30.123Z` or
// milliseconds since 1970; by default the time the view is made, as there. Two readings given the same time compare
// their balances exactly.
//
// `--draft` (not in `headless-sync.ts`; repeated for several) drafts a shielded transfer after the syncs, up to the
// unproved transaction (`transferInputs`, then the Rust library's `draftTransfer`), and writes what it took and its
// review as JSON to `--draft-out`, for `scripts/compare-transfer.sh`. Its value is `TYPE:AMOUNT` (a token type in 64 hex
// digits, base units) or `auto`, which picks cases from the coins that can be spent now (`autoDrafts` below). `--to` is
// the recipient's shielded address, `--now` the time in seconds since 1970 (now by default). Nothing is proved or sent;
// of the unproved transaction, a secret, only its length is written, and its bytes are zeroed once measured.
// Ported from the iOS wallet's `Sources/umbra-sync/main.swift`.

package umbra.sync

import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import umbra.client.Bytes
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.wallet.CoreScanner
import umbra.wallet.FileStorage
import umbra.wallet.Follow
import umbra.wallet.MemoryStorage
import umbra.wallet.Padding
import umbra.wallet.SocketView
import umbra.wallet.Storage
import umbra.wallet.SyncReport
import umbra.wallet.Wallet
import umbra.wallet.WalletCoin
import umbra.wallet.WalletError
import umbra.wallet.WalletOptions
import umbra.wallet.WalletView
import umbra.wallet.currentMilliseconds
import umbra.wallet.describeError
import umbra.wallet.draftTransfer
import umbra.wallet.json
import umbra.wallet.millisecondsOf
import umbra.wallet.preprodGenesis
import umbra.wallet.spendable
import umbra.wallet.transferInputs
import uniffi.ps_client.PsException
import uniffi.ps_client.TransferRequest

/** The options, as given (Swift's `var`s). */
class Options {
    var server = "http://127.0.0.1:10540"
    var env = "PSS_MNEMONIC_A"
    var syncs = 1L
    var wait = 0L
    var history = false
    var out: String? = null
    var genesis = preprodGenesis
    var startDate: String? = null
    var short = false
    var padding: String? = null
    var calls = 4L
    var noDust = false
    var storage: String? = null
    var scan = "cpu"
    var scanThreads: Int? = null
    var at: String? = null
    val drafts = ArrayList<String>()
    var to: String? = null
    var now: ULong? = null
    var draftOut: String? = null
    var network = "preprod"
    var unshielded = false
    var follow = 0L
}

/** Writes `message` to the standard error and exits with 2. */
fun fail(message: String): Nothing {
    System.out.flush()
    System.err.print("$message\n")
    System.err.flush()
    exitProcess(2)
}

fun parse(arguments: List<String>): Options {
    val o = Options()
    var i = 0
    fun value(name: String): String {
        i += 1
        if (i >= arguments.size) fail("$name takes a value")
        return arguments[i]
    }
    fun number(name: String): Long {
        val n = value(name).toLongOrNull()
        if (n == null || n < 0) fail("$name takes a whole number")
        return n
    }
    while (i < arguments.size) {
        val a = arguments[i]
        when (a) {
            "--server" -> o.server = value(a)
            "--env" -> o.env = value(a)
            "--syncs" -> o.syncs = number(a)
            "--wait" -> o.wait = number(a)
            "--history" -> o.history = true
            "--out" -> o.out = value(a)
            "--genesis" -> o.genesis = value(a)
            "--start-date" -> o.startDate = value(a)
            "--short" -> o.short = true
            "--padding" -> o.padding = value(a)
            "--calls" -> o.calls = number(a)
            "--no-dust" -> o.noDust = true
            "--storage" -> o.storage = value(a)
            "--scan" -> {
                o.scan = value(a)
                // The iOS wallet's Metal scan runs on its Mac's GPU: not in this build.
                if (o.scan == "metal") fail("--scan metal is the iOS wallet's GPU scan, which this build does not have: use --scan cpu")
                if (o.scan != "cpu") fail("--scan is metal or cpu")
            }
            "--scan-threads" -> o.scanThreads = number(a).let { if (it > Int.MAX_VALUE) fail("$a takes a whole number") else it.toInt() }
            "--at" -> o.at = value(a)
            "--draft" -> {
                val spec = value(a)
                val parts = spec.split(":")
                if (spec != "auto" &&
                    !(parts.size == 2 && Bytes.isLowerHex(parts[0], bytes = 32) && parts[1].isNotEmpty() && parts[1].all { it in '0'..'9' })
                ) {
                    fail("--draft is auto or TYPE:AMOUNT (64 lowercase hex digits, base units)")
                }
                o.drafts.add(spec)
            }
            "--to" -> o.to = value(a)
            "--now" -> o.now = value(a).toULongOrNull() ?: fail("--now is seconds since 1970")
            "--draft-out" -> o.draftOut = value(a)
            "--network" -> o.network = value(a)
            "--unshielded" -> o.unshielded = true
            "--follow" -> o.follow = number(a)
            else -> fail("unknown option $a")
        }
        i += 1
    }
    return o
}

fun kb(n: Long): String = if (n >= 1_000_000) String.format(Locale.ROOT, "%.2f MB", n / 1e6) else String.format(Locale.ROOT, "%.1f kB", n / 1e3)

fun pad(text: String, width: Int, left: Boolean = false): String {
    val count = text.length
    if (count >= width) return text
    val fill = " ".repeat(width - count)
    return if (left) text + fill else fill + text
}

fun printReport(report: SyncReport) {
    val wall = report.wallMs?.let { String.format(Locale.ROOT, " in %.0f ms", it) } ?: ""
    val out = StringBuilder("\n${report.kind} sync at ${report.startedAt}$wall (scan: ${report.scanner})${report.error?.let { "  FAILED: $it" } ?: ""}\n")
    out.append(pad("phase", 28, left = true) + pad("requests", 9) + pad("calls", 6) + pad("up", 11) + pad("down", 11) + pad("time", 10) + pad("network", 10) + "  note\n")
    fun row(name: String, requests: Int, calls: Int, up: Long, down: Long, ms: Double, network: Double, note: String) {
        out.append(
            pad(name, 28, left = true) + pad(requests.toString(), 9) + pad(calls.toString(), 6) + pad(kb(up), 11) + pad(kb(down), 11) +
                pad(String.format(Locale.ROOT, "%.0f ms", ms), 10) + pad(String.format(Locale.ROOT, "%.0f ms", network), 10) + "  $note\n",
        )
    }
    for (p in report.phases) {
        row(p.phase, requests = p.requests, calls = p.calls, up = p.bytesUp, down = p.bytesDown, ms = p.ms, network = p.networkMs, note = p.note ?: "")
    }
    val t = report.totals
    row(
        "total", requests = t.requests, calls = t.calls, up = t.bytesUp, down = t.bytesDown, ms = t.ms, network = t.networkMs,
        note = "the phases' times added up; the two halves run at the same time",
    )
    for (line in report.log) out.append("  log: $line\n")
    print(out)
    System.out.flush()
}

/**
 * The owner of the follower for `--follow`: it runs the work the follower asks for, one piece at a time, in `scope`
 * (`runBlocking`'s one thread, where the follower's events run too: the Swift's actor), and at the end waits for the
 * piece under way before the final view.
 */
class FollowOwner(val wallet: Wallet, val follow: Follow, private val scope: CoroutineScope) {
    var works = 0L
        private set
    private var busy = false

    suspend fun run() {
        follow.run(due = { scope.launch { work() } }, changed = {})
    }

    suspend fun work() {
        while (busy) delay(50)
        busy = true
        works += 1
        follow.work()
        busy = false
    }

    fun view(): SocketView = follow.socketView

    /** Stops following, then waits for the work under way: a piece asked for after the stop does nothing. */
    suspend fun stop() {
        wallet.stopFollowing()
        while (busy) delay(50)
    }
}

suspend fun run(options: Options, secret: String): Int {
    var walletOptions = WalletOptions(dust = !options.noDust, network = options.network, unshielded = options.unshielded)
    var at: Long? = null
    options.at?.let { text ->
        at = text.toLongOrNull() ?: try {
            millisecondsOf(iso = text)
        } catch (e: WalletError) {
            fail("--at is a time such as 2026-12-01T01:42:30.123Z, or milliseconds since 1970")
        }
    }
    if (options.genesis != "any") walletOptions = walletOptions.copy(sync = walletOptions.sync.copy(expectedGenesis = options.genesis))
    options.startDate?.let { date ->
        val day = try {
            LocalDate.parse(date)
        } catch (e: DateTimeParseException) {
            fail("--start-date is a date YYYY-MM-DD")
        }
        walletOptions = walletOptions.copy(sync = walletOptions.sync.copy(startDate = day.atStartOfDay(ZoneOffset.UTC).toEpochSecond()))
    }
    val padding = options.padding
    if (padding != null) {
        walletOptions = walletOptions.copy(sync = walletOptions.sync.copy(padding = Padding.fromRawValue(padding)!!))
    } else if (options.short) {
        walletOptions = walletOptions.copy(sync = walletOptions.sync.copy(padding = Padding.none))
    }
    walletOptions = walletOptions.copy(sync = walletOptions.sync.copy(maxCalls = options.calls))
    val scanner = CoreScanner(threads = options.scanThreads)
    val wallet = try {
        val storage: Storage = options.storage?.let { FileStorage(root = File(it)) } ?: MemoryStorage()
        Wallet.open(server = options.server, secret = secret, options = walletOptions, storage = storage, scanner = scanner)
    } catch (e: Exception) {
        fail("the wallet did not open: ${describeError(e)}")
    }
    val reports = ArrayList<SyncReport>()
    var failed = false
    for (i in 0 until options.syncs) {
        if (i > 0 && options.wait > 0) delay(options.wait * 1000)
        val report = try {
            wallet.sync()
        } catch (e: CancellationException) {
            fail("the sync was cancelled")
        }
        reports.add(report)
        printReport(report)
        failed = failed || report.error != null
    }
    if (options.history && !failed) {
        val report = wallet.readSpendPlaces()
        reports.add(report)
        printReport(report)
        failed = failed || report.error != null
    }
    var followed = ""
    if (options.follow > 0 && !failed) {
        coroutineScope {
            val owner = FollowOwner(wallet, wallet.follow(), this)
            val loop = launch { owner.run() }
            delay(options.follow * 1000)
            val socket = owner.view()
            val works = owner.works
            owner.stop()
            loop.join()
            followed = "\nfollowed for ${options.follow} s: ${socket.frames} frames, ${socket.gaps} gaps, ${socket.tailReads} updates while down, " +
                "${socket.steps} to get in step, $works pieces of work, ${wallet.unshieldedReads} reads of the unshielded routes; heights " +
                "${socket.shieldedHeight?.toString() ?: "-"}/${socket.dustHeight?.toString() ?: "-"}/" +
                "${socket.unshieldedHeight?.toString() ?: "-"}, unshielded topic ${socket.unshieldedTopic.rawValue}\n"
        }
    }
    val view: WalletView = try {
        at?.let { wallet.view(at = it) } ?: wallet.view()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        fail("the view could not be made: ${describeError(e)}")
    }
    val out = StringBuilder(followed)
    if (view.served.shielded == false) {
        out.append("\nshielded: unavailable, the server does not serve mod-shielded\n")
    } else {
        out.append(
            "\nshielded at height ${view.shieldedHeight?.toString() ?: "null"}: ${view.coins.size} coins " +
                "(${view.coins.count { it.spent }} spent), ${view.pending} candidates pending\n",
        )
    }
    for (b in view.balances) out.append("  ${b.type}  ${b.value}\n")
    view.dust?.let { d ->
        if (view.served.dust == false) {
            out.append("dust: unavailable, the server does not serve mod-dust\n")
        } else {
            out.append(
                "dust at height ${d.height?.toString() ?: "null"}: ${d.chains.size} chains, balance ${d.balance} specks at ${d.at}, " +
                    "${d.pending} candidates pending\n",
            )
        }
    }
    // The web wallet's line (`scripts/headless-sync.ts`), so the two outputs compare.
    view.unshielded?.let { u ->
        if (u.served == false) {
            out.append("unshielded: the server does not serve mod-unshielded\n")
        } else {
            out.append(
                "unshielded at height ${u.height?.toString() ?: "null"}: ${u.outputs.size} outputs (${u.outputs.count { it.spent }} spent), " +
                    "topic ${u.topic.rawValue}${u.problem?.let { "  FAILED: $it" } ?: ""}\n",
            )
        }
        for (b in u.balances) out.append("  ${b.type}  ${b.value}\n")
    }
    options.out?.let { path ->
        val file = File(path)
        val json = JSONValue.`object`(listOf("view" to view.json, "reports" to JSONValue.array(reports.map { it.json })))
        try {
            file.absoluteFile.parentFile?.mkdirs()
            file.writeText(json.indentedText(spaces = 2) + "\n", Charsets.UTF_8)
            out.append("written $path\n")
        } catch (e: Exception) {
            fail("--out could not be written: $e")
        }
    }
    print(out)
    System.out.flush()
    if (options.drafts.isNotEmpty() && !failed) {
        val to = options.to
        val path = options.draftOut
        if (to == null || path == null) fail("--draft needs --to and --draft-out")
        if (!drafts(wallet, options = options, to = to, now = options.now ?: (currentMilliseconds() / 1000).toULong(), path = path)) return 1
    }
    return if (failed) 1 else 0
}

// Drafts of transfers, for the comparison with the web wallet.

/** A refusal's message alone, as the web wallet's `(error as Error).message`. */
fun messageOf(error: Throwable): String = when (error) {
    is WalletError -> error.message
    is PsException.Failed -> error.reason
    else -> error.toString()
}

fun decimalCompare(a: String, b: String): Int {
    val x = a.dropWhile { it == '0' }
    val y = b.dropWhile { it == '0' }
    if (x.length != y.length) return if (x.length < y.length) -1 else 1
    return if (x == y) 0 else if (x < y) -1 else 1
}

fun decimalAdd(a: String, b: String): String {
    val x = a.reversed()
    val y = b.reversed()
    val out = StringBuilder()
    var carry = 0
    for (i in 0 until maxOf(x.length, y.length)) {
        val s = (if (i < x.length) x[i] - '0' else 0) + (if (i < y.length) y[i] - '0' else 0) + carry
        out.append('0' + s % 10)
        carry = s / 10
    }
    if (carry > 0) out.append('0' + carry)
    return out.reverse().toString()
}

/** `a − 1` for a decimal `a` of at least 1. */
fun decimalLessOne(a: String): String {
    val digits = a.toCharArray()
    var i = digits.size - 1
    while (i >= 0) {
        if (digits[i] > '0') {
            digits[i] = digits[i] - 1
            break
        }
        digits[i] = '9'
        i -= 1
    }
    val text = String(digits).dropWhile { it == '0' }
    return text.ifEmpty { "0" }
}

/** One case to draft: a token type (hex) and an amount (base units). */
data class DraftCase(val type: String, val amount: String)

/**
 * Cases picked from the coins that can be spent now, for the token with the most of them and for one more token when
 * there is one: the smallest coin's value (one coin, no change); one less than the second smallest coin's value, when
 * that is more than the smallest's (one coin and change); one more than the largest coin's value, when the coins hold
 * it (two coins or more, and change); the coins' total, with at most 8 coins (every coin, no change); one more than
 * the total (refused).
 */
fun autoDrafts(wallet: Wallet): List<DraftCase> {
    val types = ArrayList<Pair<String, List<WalletCoin>>>()
    for (type in wallet.shielded.state.coins.map { it.type }.toSortedSet()) {
        val coins = spendable(wallet.shielded, type = type)
        if (coins.isNotEmpty()) types.add(type to coins)
    }
    types.sortWith { a, b -> if (a.second.size != b.second.size) b.second.size.compareTo(a.second.size) else a.first.compareTo(b.first) }
    val cases = ArrayList<DraftCase>()
    for ((type, coins) in types.take(2)) {
        val values = coins.map { it.value }.sortedWith { a, b -> decimalCompare(a, b) }
        val total = values.fold("0") { sum, v -> decimalAdd(sum, v) }
        cases.add(DraftCase(type, values[0]))
        if (values.size > 1 && decimalCompare(values[1], values[0]) > 0) cases.add(DraftCase(type, decimalLessOne(values[1])))
        val overLargest = decimalAdd(values[values.size - 1], "1")
        if (decimalCompare(overLargest, total) <= 0) cases.add(DraftCase(type, overLargest))
        if (values.size <= 8) cases.add(DraftCase(type, total))
        cases.add(DraftCase(type, decimalAdd(total, "1")))
    }
    return cases
}

/** Drafts each case of `--draft` and writes the inputs and reviews to `path`; false when the file could not be written. */
fun drafts(wallet: Wallet, options: Options, to: String, now: ULong, path: String): Boolean {
    val cases = ArrayList<DraftCase>()
    for (spec in options.drafts) {
        if (spec == "auto") {
            cases.addAll(autoDrafts(wallet))
        } else {
            val parts = spec.split(":")
            cases.add(DraftCase(parts[0], parts[1]))
        }
    }
    val results = ArrayList<JSONValue>()
    val text = StringBuilder("\ndrafts at $now to $to:\n")
    for ((type, amount) in cases) {
        val fields = mutableListOf(
            "request" to JSONValue.`object`(listOf("type" to JSONValue.string(type), "amount" to JSONValue.string(amount), "to" to JSONValue.string(to))),
            "spendable" to JSONValue.array(spendable(wallet.shielded, type = type).map { JSONValue.number(JSONNumber(it.position)) }),
        )
        try {
            val request = TransferRequest(tokenType = Bytes.fromHex(type, length = 32), amount = amount, to = to)
            val inputs = wallet.transferInputs(request, now = now)
            val drafted = draftTransfer(keys = wallet.keys, inputs = inputs)
            val size = drafted.size
            drafted.clear()
            fields.add("inputs" to inputs.json)
            fields.add("review" to drafted.review.json)
            fields.add("transactionBytes" to JSONValue.number(JSONNumber(size)))
            fields.add("error" to JSONValue.`null`)
            text.append(
                "  ${type.take(8)}… $amount: ${inputs.coins.size} coin(s), change ${drafted.review.change ?: "none"}, fee ${drafted.review.fee} " +
                    "in ${drafted.review.feeRounds} passes from chains ${drafted.review.feeChains.joinToString { "${it.chain}" }}; unproved transaction $size bytes (not kept)\n",
            )
        } catch (e: Exception) {
            fields.add("error" to JSONValue.string(messageOf(e)))
            text.append("  ${type.take(8)}… $amount: refused: ${messageOf(e)}\n")
        }
        results.add(JSONValue.`object`(fields.toList()))
    }
    val hex = wallet.parameters?.get("parameters")?.string?.let { if (it.startsWith("0x")) it.drop(2) else it }
    val json = JSONValue.`object`(
        listOf(
            "side" to JSONValue.string("umbra-sync"), "network" to JSONValue.string(wallet.network),
            "now" to JSONValue.number(JSONNumber(now.toString())),
            "shieldedHeight" to (wallet.shielded.state.manifest?.let { JSONValue.number(JSONNumber(it.height)) } ?: JSONValue.`null`),
            "dustHeight" to (wallet.dust?.state?.manifest?.let { JSONValue.number(JSONNumber(it.height)) } ?: JSONValue.`null`),
            "ledgerParameters" to (hex?.let { JSONValue.string(it) } ?: JSONValue.`null`),
            "cases" to JSONValue.array(results.toList()),
        ),
    )
    val file = File(path)
    try {
        file.absoluteFile.parentFile?.mkdirs()
        file.writeText(json.indentedText(spaces = 1) + "\n", Charsets.UTF_8)
    } catch (e: Exception) {
        System.err.print("--draft-out could not be written: $e\n")
        return false
    }
    print(text.append("written $path\n"))
    System.out.flush()
    return true
}

fun main(args: Array<String>) {
    val options = parse(args.toList())
    val padding = options.padding
    if (padding != null && Padding.fromRawValue(padding) == null) {
        fail("--padding is one of ${Padding.allCases.joinToString(", ") { it.rawValue }}")
    }
    val secret = System.getenv(options.env)
    if (secret == null || secret.isBlank()) fail("the environment variable ${options.env} holds no mnemonic")
    val status = runBlocking { run(options, secret) }
    System.out.flush()
    exitProcess(status)
}
