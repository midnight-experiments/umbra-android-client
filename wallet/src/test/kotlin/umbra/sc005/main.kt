// sc005: the spec's one real transfer (SC-005) from the Android wallet library on this Mac's JVM, without the app: a
// test wallet sends an amount of one shielded token to another wallet's shielded address. `scripts/sc005.sh`, run
// without the words, compiles it and writes the JVM's arguments; the JVM then runs it directly, under what puts one
// wallet's words in its environment:
//
//   java @wallet/build/sc005.args --env NAME --server URL --list
//   java @wallet/build/sc005.args --env NAME --server URL --receiver [--token HEX] [--expect VALUE]
//   java @wallet/build/sc005.args --env NAME --server URL --node URL --material DIR --to ADDRESS --token HEX
//        --amount N [--threads N] [--submit --record FILE]
//
// - `--list`: a sync, then the wallet's shielded tokens (each type, its balance, and the coins and the value that can be
//   spent now) and its Dust.
// - `--receiver`: a sync, then the wallet's shielded address and its balance of `--token` (of every token without
//   one); with `--expect`, it exits 1 unless that balance is VALUE (the receipt's check).
// - The send, in the steps of the app's Send now (`TransferModel`): a sync; the syncs for the paths of the coins and
//   the Dust the transfer uses, when one is not synced (Decision 8 of spec 00105); the unproved transaction of `--amount` base
//   units of `--token` to `--to`, which must not be the wallet's own address; the node's genesis and its Zswap root at
//   the coins' height; the proofs, with the Rust library's prover, the proving material downloaded from the folder
//   `--material` through a local stand-in source and checked against the ledger's hashes; the node's verdict, asked
//   without submitting; the check that the Dust spend is still good.
//   Without `--submit` it ends there (a dry run): every connection to the node goes through a socket that refuses a
//   submission's method, and the submission is never called. With `--submit` (the go-ahead) and a `--record` file
//   that does not exist yet, the record is created first, then the transaction is submitted once, on a connection of
//   its own, and followed to finality, and the record holds the outcome; a second run with the same record submits
//   nothing. The program never submits again on its own.
// - The node's answers: the root and the verdict each within 20 s, as in the app's Send; the submission's first status
//   within 30 s, its finality within 3 minutes of its block, and an outcome within 15 minutes of the submission.
// - Exit status: 0 when what was asked is done (with `--submit`, the transfer finalized); 1 when it failed or its
//   outcome is not known; 2 for a usage error; 3 when the record exists; 4 when the node took the transfer and its
//   finality was not seen.
//
// The words are read from the variable `--env` names and handed to the Rust library in memory: never printed or
// written. The wallet's storage is in memory, so each run starts from nothing. The unproved transaction, a secret, is
// cleared when the proofs end; the proved one is kept in memory only and zeroed at the end. Printed (`SC005`) and
// recorded: token types, amounts, counts, the fee, heights, times, the addresses and the transaction's hash.
// Android's own: the iOS wallet has no such program.

package umbra.sc005

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.prove
import uniffi.ps_client.transactionHash
import umbra.wallet.MaterialStandIn
import umbra.wallet.MaterialStore
import umbra.wallet.MemoryStorage
import umbra.wallet.NoSubmissionSocket
import umbra.wallet.NodeConnection
import umbra.wallet.NotSynced
import umbra.wallet.OkHttpTopicSocket
import umbra.wallet.Prover
import umbra.wallet.ProvingState
import umbra.wallet.SyncOptions
import umbra.wallet.Wallet
import umbra.wallet.WalletError
import umbra.wallet.WalletOptions
import umbra.wallet.awaited
import umbra.wallet.checkRoot
import umbra.wallet.checkStillGood
import umbra.wallet.currentMilliseconds
import umbra.wallet.draft
import umbra.wallet.dustText
import umbra.wallet.expiredReason
import umbra.wallet.isoString
import umbra.wallet.nodeVerdict
import umbra.wallet.preprodGenesis
import umbra.wallet.spendable
import umbra.wallet.submitTransaction
import umbra.wallet.temporaryFolder
import umbra.wallet.withNode
import java.io.File
import java.math.BigInteger
import java.net.URI
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private class Usage(message: String) : Exception(message)

/** The time a node has for each answer before the submission, as the app's Send gives it. */
private val nodeAnswer = 20.seconds

/** The time a submission has for its outcome (a block, then its finality), after which the outcome is not known. */
private val toOutcome = 15.minutes

private class Options(args: Array<String>) {
    val values = HashMap<String, String>()
    val flags = HashSet<String>()

    init {
        val withValue = setOf("--env", "--server", "--genesis", "--node", "--material", "--to", "--token", "--amount", "--threads", "--record", "--expect")
        val bare = setOf("--list", "--receiver", "--submit")
        var i = 0
        while (i < args.size) {
            val a = args[i]
            when (a) {
                in withValue -> {
                    if (i + 1 >= args.size) throw Usage("$a needs a value")
                    values[a] = args[i + 1]
                    i += 2
                }
                in bare -> {
                    flags.add(a)
                    i += 1
                }
                else -> throw Usage("unknown argument $a")
            }
        }
    }

    fun need(name: String): String = values[name] ?: throw Usage("$name is needed")
}

private fun say(text: String) = println("SC005 $text")

private fun sum(values: List<String>): BigInteger = values.fold(BigInteger.ZERO) { a, v -> a + BigInteger(v) }

fun main(args: Array<String>) {
    val code = try {
        run(Options(args))
    } catch (e: Usage) {
        System.err.println("sc005: ${e.message}")
        2
    }
    exitProcess(code)
}

private fun run(o: Options): Int = runBlocking {
    val name = o.need("--env")
    val server = o.need("--server")
    val genesis = o.values["--genesis"] ?: preprodGenesis
    val send = !o.flags.contains("--list") && !o.flags.contains("--receiver")
    // The send's arguments are read before anything is synced: a run that cannot send stops before the sync.
    val to = if (send) o.need("--to").trim() else null
    val token = o.values["--token"]?.lowercase()
    if (token != null && !Regex("^[0-9a-f]{64}$").matches(token)) throw Usage("--token is a token type in 64 hex digits")
    val amount = if (send) o.need("--amount") else null
    if (amount != null && !Regex("^[1-9][0-9]*$").matches(amount)) throw Usage("--amount is a whole number of base units, above 0")
    val node = if (send) o.need("--node") else null
    val material = if (send) File(o.need("--material")) else null
    if (send && token == null) throw Usage("--token is needed")
    val submit = o.flags.contains("--submit")
    val record = o.values["--record"]?.let(::File)
    if (submit && record == null) throw Usage("--submit needs --record FILE, a file that does not exist yet")
    if (submit && record!!.exists()) {
        say("the record ${record.path} exists: a transfer was submitted with it already; nothing was synced or sent")
        return@runBlocking 3
    }
    val threads = o.values["--threads"]?.toIntOrNull() ?: 4

    val words = System.getenv(name)
    if (words.isNullOrBlank()) throw Usage("the variable $name holds no words")
    // The words go to the wallet alone: never printed, logged or kept beyond this call.
    val wallet = Wallet.open(server = server, secret = words, options = WalletOptions(sync = SyncOptions(expectedGenesis = genesis)), storage = MemoryStorage())
    try {
        val started = System.nanoTime()
        val report = wallet.sync()
        if (report.error != null) {
            say("the sync failed: ${report.error}")
            return@runBlocking 1
        }
        val view = wallet.view()
        say("synced in ${(System.nanoTime() - started) / 1_000_000} ms to height ${view.shieldedHeight}, genesis ${view.genesis?.take(16)}…")
        val own = view.addresses.shielded

        if (o.flags.contains("--receiver")) {
            say("shielded address $own")
            val balances = view.balances.filter { token == null || it.type == token }
            val value = if (token == null) null else balances.firstOrNull()?.value ?: "0"
            if (token == null) balances.forEach { say("balance ${it.type}: ${it.value}") } else say("balance $token: $value")
            val expect = o.values["--expect"]
            if (expect != null) {
                if (token == null) throw Usage("--expect needs --token")
                if (BigInteger(value!!) != BigInteger(expect)) {
                    say("the balance is $value, not the $expect expected")
                    return@runBlocking 1
                }
                say("the balance is the $expect expected")
            }
            return@runBlocking 0
        }

        // The tokens, and what can be spent now.
        for (b in view.balances) {
            val coins = spendable(wallet.shielded, type = b.type)
            say("token ${b.type}: balance ${b.value}; ${coins.size} coin(s) can be spent now, ${sum(coins.map { it.value })} in all")
        }
        say("Dust: ${view.dust?.let { dustText(it.balance) } ?: "none"} DUST; a Dust coin can pay a fee now: ${view.feeReady}")
        if (!send) return@runBlocking 0

        // 1. The unproved transaction.
        if (to!!.lowercase() == own.lowercase()) {
            say("--to is this wallet's own address: nothing was drafted")
            return@runBlocking 1
        }
        val coins = spendable(wallet.shielded, type = token!!)
        if (sum(coins.map { it.value }) < BigInteger(amount!!)) {
            say("the coins of $token that can be spent now hold less than $amount: nothing was drafted")
            return@runBlocking 1
        }
        val request = TransferRequest(tokenType = umbra.client.Bytes.fromHex(token, length = 32), amount = amount, to = to)
        // Every coin and Dust chain the draft uses synced before it, as the app's step Paths (Decision 8 of spec 00105).
        try {
            val syncs = wallet.syncFor(request)
            if (syncs > 0) say("$syncs sync(s) for the paths of the coins and Dust the transfer uses")
        } catch (e: NotSynced) {
            say("the coins this transfer uses could not be synced: ${e.message}; nothing was drafted")
            return@runBlocking 1
        }
        val sockets = ArrayList<NoSubmissionSocket>()

        // One answer of the node within `nodeAnswer`, on a connection whose socket refuses a submission's method.
        suspend fun <T> askNode(what: String, body: suspend (NodeConnection) -> T): T = try {
            withTimeout(nodeAnswer) {
                val c = NodeConnection.open(node!!, socket = { uri: URI -> NoSubmissionSocket(OkHttpTopicSocket(url = uri)).also { sockets.add(it) } })
                try {
                    body(c)
                } finally {
                    c.close()
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw WalletError("the node did not give $what in ${nodeAnswer.inWholeSeconds} s")
        }

        // The material's folder and stand-in come first, so that nothing between the draft and its clearing can fail.
        val folder = temporaryFolder("sc005-material")
        try {
            return@runBlocking MaterialStandIn(material!!).use { standIn ->
                val drafted = wallet.draft(request, now = (currentMilliseconds() / 1000).toULong())
                var proved: ByteArray? = null
                try {
                    val r = drafted.review
                    // One a coin spent, one a new coin, one a Dust chain that pays the fee (spec 00105, F1).
                    val proofs = r.inputs.size + (if (r.change == null) 1 else 2) + r.feeChains.size
                    say(
                        "drafted: $amount of $token to $to; ${r.inputs.size} coin(s) spent, change ${r.change ?: "none"}, fee ${dustText(r.fee)} DUST " +
                            "from Dust chains ${r.feeChains.joinToString { "${it.chain}" }}, good until ${isoString(milliseconds = r.goodUntil.toLong() * 1000)}, root of height ${r.rootHeight}",
                    )

                    // 2. The node's genesis, and its Zswap root at the coins' height.
                    try {
                        askNode("its genesis and root") { checkRoot(it, genesis = view.genesis!!, height = r.rootHeight.toLong(), root = r.root) }
                    } catch (e: Exception) {
                        say("the root could not be checked against the node: ${e.message ?: e.javaClass.simpleName}; nothing was proved or submitted")
                        return@runBlocking 1
                    }
                    say("the node's genesis and its Zswap root at height ${r.rootHeight} are the wallet's")

                    // 3. The proofs, with the Rust library's prover.
                    val store = MaterialStore(folder)
                    store.download(from = "${standIn.address}/good/")
                    val ended = store.material().use { m ->
                        // The JVM reports no room: the memory rule does not apply here.
                        val prover = Prover(neededMemory = 798uL shl 20, prove = { unproven, t -> prove(unproven, m, t) })
                        awaited(prover.ended(prover.submit(drafted, label = "SC-005", threads = threads).id))
                    }
                    if (ended.state != ProvingState.done) {
                        say("the proofs failed: ${ended.error}; nothing was submitted")
                        return@runBlocking 1
                    }
                    val transaction = awaited(ended.proved)
                    proved = transaction
                    val hash = transactionHash(transaction)
                    say("$proofs proofs in ${"%.2f".format(ended.seconds ?: 0.0)} s with ${ended.threads} threads; ${transaction.size} bytes, hash $hash")

                    // 4. The node's verdict, asked without submitting.
                    val verdict = try {
                        askNode("its verdict") { nodeVerdict(it, transaction = transaction) }
                    } catch (e: Exception) {
                        say("the node's verdict could not be read: ${e.message ?: e.javaClass.simpleName}; nothing was submitted")
                        return@runBlocking 1
                    }
                    if (verdict != null) {
                        say("the node would refuse it: ${expiredReason(verdict) ?: verdict}; nothing was submitted")
                        return@runBlocking 1
                    }
                    checkStillGood(goodUntil = r.goodUntil, now = currentMilliseconds())
                    say("the node would take it now, and the Dust spend is still good")
                    check(sockets.sumOf { it.refused.get() } == 0) { "a message called a submission" }

                    if (!submit) {
                        say("dry run: nothing was submitted (${sockets.size} connections to the node, each refusing a submission)")
                        return@runBlocking 0
                    }

                    // 5. The go-ahead: the record first, then one submission, followed to finality.
                    record!!.absoluteFile.parentFile?.mkdirs()
                    if (!record.createNewFile()) {
                        say("the record ${record.path} exists: nothing was submitted")
                        return@runBlocking 3
                    }
                    fun write(fields: Map<String, Any?>) {
                        val o = JsonObject(
                            fields.mapValues { (_, v) ->
                                when (v) {
                                    null -> kotlinx.serialization.json.JsonNull
                                    is Number -> JsonPrimitive(v)
                                    else -> JsonPrimitive(v.toString())
                                }
                            },
                        )
                        record.writeText("$o\n")
                    }
                    val base = linkedMapOf<String, Any?>(
                        "spec" to "00100 SC-005", "from" to own, "to" to to, "token" to token, "amount" to amount, "fee" to r.fee,
                        "feeChains" to r.feeChains.joinToString(",") { "${it.chain}" }, "hash" to hash, "submittedAt" to isoString(milliseconds = currentMilliseconds()),
                    )
                    write(base + ("status" to "submitting"))
                    val submittedAt = System.nanoTime()
                    val outcome = try {
                        withTimeout(toOutcome) {
                            withNode(node!!, answerWithin = 30.0) { n, answered ->
                                submitTransaction(n, transaction = transaction, onStatus = { status ->
                                    answered()
                                    say("node: $status")
                                })
                            }
                        }
                    } catch (e: TimeoutCancellationException) {
                        write(base + mapOf("status" to "not known", "error" to "no outcome within ${toOutcome.inWholeMinutes} minutes"))
                        say("the submission had no outcome within ${toOutcome.inWholeMinutes} minutes. Do not submit again: the record ${record.path} keeps it")
                        return@runBlocking 1
                    } catch (e: Exception) {
                        val reason = e.message ?: e.javaClass.simpleName
                        write(base + mapOf("status" to "not known", "error" to reason))
                        say("the submission ended without an outcome: $reason. Do not submit again: the record ${record.path} keeps it")
                        return@runBlocking 1
                    }
                    val status = when {
                        outcome.finalized != null -> "finalized"
                        outcome.inBlock != null -> "in block"
                        else -> "submitted"
                    }
                    write(
                        base + mapOf(
                            "status" to status, "inBlock" to outcome.inBlock?.height, "inBlockHash" to outcome.inBlock?.hash,
                            "finalized" to outcome.finalized?.height, "finalizedHash" to outcome.finalized?.hash,
                            "toInBlockMs" to outcome.toInBlockMs, "toFinalizedMs" to outcome.toFinalizedMs,
                        ),
                    )
                    say(
                        "submitted: $status" + (outcome.inBlock?.let { ", in block ${it.height}" } ?: "") + (outcome.finalized?.let { ", finalized in ${it.height}" } ?: "") +
                            " (${(System.nanoTime() - submittedAt) / 1_000_000} ms); the record is ${record.path}",
                    )
                    if (outcome.finalized == null) {
                        say("its finality was not seen: do not submit again; wallet B's sync shows whether it arrived")
                        return@runBlocking 4
                    }
                    0
                } finally {
                    drafted.clear()
                    proved?.fill(0)
                }
            }
        } finally {
            folder.deleteRecursively()
        }
    } finally {
        wallet.keys.close()
    }
}
