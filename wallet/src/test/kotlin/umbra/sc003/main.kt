// sc003: spec 00104's real unshielded transfers (SC-003) from the Android wallet library on this Mac's JVM, without the
// app: a test wallet sends an amount of NIGHT or of another unshielded token to another wallet's unshielded address, its
// fee in Dust. `scripts/sc003.sh`, run without the words, compiles it and writes the JVM's arguments; the JVM then runs
// it directly, under what puts one wallet's words in its environment:
//
//   java @wallet/build/sc003.args --env NAME --server URL --list
//   java @wallet/build/sc003.args --env NAME --server URL --receiver --token HEX [--expect VALUE]
//        [--received VALUE --at HEIGHT:INDEX]
//   java @wallet/build/sc003.args --env NAME --server URL --node URL --material DIR --to ADDRESS --token HEX
//        --amount N [--threads N] [--submit --record FILE]
//
// - `--list`: a sync with the unshielded outputs read, then the wallet's unshielded address, each token type's balance
//   and the outputs a transfer can spend, and its Dust.
// - `--receiver`: the same sync, then the wallet's unshielded address and its balance of `--token`; with `--expect`, it
//   exits 1 unless that balance is VALUE; with `--received` and `--at` (the receipt's check), unless the wallet holds an
//   output of VALUE of the token made by the transaction at that block and index (the record's `inBlock` and
//   `txIndex`), so another transfer to the wallet meanwhile cannot pass for it.
// - The send, in the steps of the app's Send for an unshielded transfer (`TransferModel`): a sync; the syncs for the
//   paths of the Dust that pays the fee, when a chain is not synced (Decision 8 of spec 00105); the unproved
//   transaction of `--amount` base units of `--token` to `--to`, which must not be the wallet's own unshielded address
//   (`Wallet.draftUnshielded`: the outputs chosen, each input signed, the fee from an intent of its own; a NIGHT
//   transfer over the ledger's limit on the time to dismiss is refused here, before any proof); the node's genesis
//   against the Dust state's; the Dust spends' proofs (one a chain that pays), with the Rust library's prover, the proving material downloaded
//   from the folder `--material` through a local stand-in source and checked against the ledger's hashes; the ledger's
//   check of the finished transaction (`checkWellFormed`); the node's verdict, asked without submitting; the check that
//   the transfer is still within its time.
//   Without `--submit` it ends there (a dry run): every connection to the node goes through a socket that refuses a
//   submission's method, and the submission is never called. The verdict's question carries the whole transaction, so
//   a dry run asks it only of a node on this machine (a stand-in); with a node elsewhere it ends before the verdict. With `--submit` (the go-ahead) and a `--record` file
//   that does not exist yet, the record is created first, then the transaction is submitted once, on a connection of
//   its own, and followed to finality, and the record holds the outcome; a second run with the same record submits
//   nothing. The program never submits again on its own. Once the transfer is final, the wallet syncs again, every
//   15 s for at most 5 minutes, until its next read shows the outputs spent in the block the node named, by one
//   transaction (its index there goes in the record as `txIndex`), the change (if any) made by that transaction, and
//   the Dust spends (each chain that paid one step further, its last coin made at the transfer's declared time).
// - The node's answers: the genesis and the verdict each within 20 s, as in the app's Send; the submission's first
//   status within 30 s, and an outcome within 15 minutes of the submission.
// - Exit status: 0 when what was asked is done (with `--submit`, the transfer finalized and seen in the wallet's next
//   read); 1 when it failed or its outcome is not known; 2 for a usage error; 3 when the record exists; 4 when the node
//   took the transfer and its finality was not seen; 5 when it finalized and the wallet's reads did not show it within
//   5 minutes.
//
// The words are read from the variable `--env` names and handed to the Rust library in memory: never printed or
// written. The wallet's storage is in memory, so each run starts from nothing. The unproved transaction, a secret (its
// Dust spend's proof inputs hold the Dust secret key), is cleared when the proof ends; the proved one is kept in memory
// only and zeroed at the end. Printed (`SC003`) and recorded: token types, amounts, output names and values, the fee,
// heights, times, the addresses and the transaction's hash. Android's own: the iOS wallet has no such program; spec
// 00100's `umbra.sc005` is its model.

package umbra.sc003

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.checkWellFormed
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
import umbra.wallet.checkGenesis
import umbra.wallet.checkStillGood
import umbra.wallet.currentMilliseconds
import umbra.wallet.draftUnshielded
import umbra.wallet.dustText
import umbra.wallet.expiredReason
import umbra.wallet.isoString
import umbra.wallet.nodeVerdict
import umbra.wallet.preprodGenesis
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

/** How long the wallet's reads have to show a final transfer, and how often it syncs meanwhile. */
private val toSeen = 5.minutes
private val seenEvery = 15.seconds

private class Options(args: Array<String>) {
    val values = HashMap<String, String>()
    val flags = HashSet<String>()

    init {
        val withValue = setOf(
            "--env", "--server", "--genesis", "--node", "--material", "--to", "--token", "--amount", "--threads", "--record", "--expect",
            "--received", "--at",
        )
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
                // Printed only when it reads as an option's name: a value given in the wrong place may be words.
                else -> throw Usage(if (Regex("^--[a-z-]{1,24}$").matches(a)) "unknown argument $a" else "argument ${i + 1} is not one of the program's (not printed)")
            }
        }
    }

    fun need(name: String): String = values[name] ?: throw Usage("$name is needed")
}

private fun say(text: String) = println("SC003 $text")

/** Whether `node` is on this machine: a loopback address, where the stand-in node runs. */
private fun onThisMachine(node: String): Boolean =
    runCatching { URI(node).host?.removePrefix("[")?.removeSuffix("]") }.getOrNull() in setOf("127.0.0.1", "localhost", "::1")

private fun sum(values: List<String>): BigInteger = values.fold(BigInteger.ZERO) { a, v -> a + BigInteger(v) }

fun main(args: Array<String>) {
    val code = try {
        run(Options(args))
    } catch (e: Usage) {
        System.err.println("sc003: ${e.message}")
        2
    }
    exitProcess(code)
}

/** A sync with the unshielded outputs read; null, with the reason printed, when it or its unshielded read failed. */
private suspend fun synced(wallet: Wallet, what: String): Boolean {
    val started = System.nanoTime()
    val report = wallet.sync()
    if (report.error != null) {
        say("$what: the sync failed: ${report.error}")
        return false
    }
    val u = wallet.view().unshielded
    if (u == null || u.served != true || u.problem != null) {
        say("$what: the unshielded outputs were not read: ${u?.problem ?: if (u?.served == false) "the server does not serve mod-unshielded" else "no unshielded part"}")
        return false
    }
    say("$what: synced in ${(System.nanoTime() - started) / 1_000_000} ms; shielded at ${wallet.view().shieldedHeight}, unshielded at ${u.height}")
    return true
}

private fun run(o: Options): Int = runBlocking {
    val name = o.need("--env")
    // The name of a variable, never its value: anything else is not printed, as it may be the words themselves.
    if (!Regex("^[A-Za-z_][A-Za-z0-9_]{0,63}$").matches(name)) throw Usage("--env takes the name of a variable (the value given is not printed)")
    val server = o.need("--server")
    val genesis = o.values["--genesis"] ?: preprodGenesis
    val receiver = o.flags.contains("--receiver")
    val send = !o.flags.contains("--list") && !receiver
    // The send's arguments are read before anything is synced: a run that cannot send stops before the sync.
    val to = if (send) o.need("--to").trim() else null
    val token = o.values["--token"]?.lowercase()
    if (token != null && !Regex("^[0-9a-f]{64}$").matches(token)) throw Usage("--token is a token type in 64 hex digits")
    if ((send || receiver) && token == null) throw Usage("--token is needed")
    if ((o.values["--received"] == null) != (o.values["--at"] == null)) throw Usage("--received and --at go together")
    o.values["--received"]?.let { if (!Regex("^[1-9][0-9]*$").matches(it)) throw Usage("--received is a whole number of base units, above 0") }
    o.values["--at"]?.let { if (!Regex("^[0-9]{1,12}:[0-9]{1,6}$").matches(it)) throw Usage("--at is HEIGHT:INDEX, a block and a transaction's index in it") }
    val amount = if (send) o.need("--amount") else null
    if (amount != null && !Regex("^[1-9][0-9]*$").matches(amount)) throw Usage("--amount is a whole number of base units, above 0")
    val node = if (send) o.need("--node") else null
    val material = if (send) File(o.need("--material")) else null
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
    val wallet = Wallet.open(
        server = server, secret = words,
        options = WalletOptions(sync = SyncOptions(expectedGenesis = genesis), unshielded = true), storage = MemoryStorage(),
    )
    try {
        if (!synced(wallet, "first sync")) return@runBlocking 1
        // A first sync follows each Dust chain as far as its private read's call holds: a chain with a coin after its last
        // left for the next call is `waiting`, and only a `checked` chain pays a fee. The next syncs read on, as the
        // app's later syncs do, up to six in all.
        var syncs = 1
        while (syncs < 6 && wallet.view().dust?.chains?.any { it.status == "waiting" } == true) {
            syncs += 1
            if (!synced(wallet, "sync $syncs (a Dust chain waiting for the next call)")) return@runBlocking 1
        }
        val view = wallet.view()
        val unshielded = view.unshielded!!
        val own = unshielded.address

        if (receiver) {
            say("unshielded address $own")
            val value = unshielded.balances.firstOrNull { it.type == token }?.value ?: "0"
            say("balance $token: $value")
            val expect = o.values["--expect"]
            if (expect != null) {
                if (BigInteger(value) != BigInteger(expect)) {
                    say("the balance is $value, not the $expect expected")
                    return@runBlocking 1
                }
                say("the balance is the $expect expected")
            }
            // The transfer itself: an output of the amount made by the transaction at that block and index.
            val received = o.values["--received"]
            val at = o.values["--at"]
            if (received != null && at != null) {
                val (height, index) = at.split(":").map { it.toLong() }
                val row = wallet.unshielded!!.state.outputs.map { it.row }.firstOrNull {
                    it.tokenType == token && it.value == received && it.height == height && it.txIndex == index
                }
                if (row == null) {
                    say("no output of $received made by the transaction at block $height, index $index")
                    return@runBlocking 1
                }
                say("received: output ${row.key}, $received, made by the transaction at block $height, index $index")
            }
            return@runBlocking 0
        }

        // The tokens, and what can be spent now.
        say("unshielded address $own")
        for (b in unshielded.balances) {
            val outputs = wallet.unshielded!!.spendable(b.type)
            say("token ${b.type}: balance ${b.value}; ${outputs.size} output(s) can be spent now, ${sum(outputs.map { it.row.value })} in all")
            for (out in outputs) say("  output ${out.row.key}: ${out.row.value} (height ${out.row.height})")
        }
        val feeChainSteps = { index: Long -> wallet.view().dust?.chains?.firstOrNull { it.index == index }?.steps }
        say("Dust: ${view.dust?.let { dustText(it.balance) } ?: "none"} DUST; a Dust coin can pay a fee now: ${view.feeReady}")
        for (c in view.dust?.chains.orEmpty()) say("  Dust chain ${c.index}: ${c.status}, ${c.steps} steps, ${dustText(c.value)} DUST")
        if (!send) return@runBlocking 0

        // 1. The unproved transaction.
        if (to!!.lowercase() == own.lowercase()) {
            say("--to is this wallet's own unshielded address: nothing was drafted")
            return@runBlocking 1
        }
        val outputs = wallet.unshielded!!.spendable(token!!)
        if (sum(outputs.map { it.row.value }) < BigInteger(amount!!)) {
            say("the outputs of $token that can be spent now hold less than $amount: nothing was drafted")
            return@runBlocking 1
        }
        val request = TransferRequest(tokenType = umbra.client.Bytes.fromHex(token, length = 32), amount = amount, to = to)
        // Every Dust chain the fee may take synced before the draft, as the app's step Paths (Decision 8 of spec 00105).
        try {
            val syncs = wallet.syncFor(null)
            if (syncs > 0) say("$syncs sync(s) for the paths of the Dust the transfer uses")
        } catch (e: NotSynced) {
            say("the Dust this transfer uses could not be synced: ${e.message}; nothing was drafted")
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
        val folder = temporaryFolder("sc003-material")
        try {
            return@runBlocking MaterialStandIn(material!!).use { standIn ->
                val drafted = try {
                    wallet.draftUnshielded(request, now = (currentMilliseconds() / 1000).toULong())
                } catch (e: Exception) {
                    say("the draft was refused: ${e.message ?: e.javaClass.simpleName}; nothing was proved or submitted")
                    return@use 1
                }
                var proved: ByteArray? = null
                try {
                    val r = drafted.review
                    val spent = drafted.outputKeys
                    // Every chain that pays, each followed to its Dust spend (spec 00105, F1: a fee can take several).
                    val feeChains = r.feeChains.map { it.chain.toLong() }
                    val chainsBefore = feeChains.associateWith { feeChainSteps(it) }
                    say(
                        "drafted: $amount of $token to $to; ${spent.size} output(s) spent (${r.outputs.joinToString { it.value }}), " +
                            "change ${r.change ?: "none"}, fee ${dustText(r.fee)} DUST from Dust chains ${feeChains.joinToString { "$it (${chainsBefore[it] ?: "?"} steps)" }}, " +
                            "good until ${isoString(milliseconds = r.goodUntil.toLong() * 1000)}, synced at ${r.syncedHeight}; ${drafted.size} bytes unproved",
                    )
                    for (key in spent) say("  spends $key")

                    // 2. The node's chain: its genesis against the Dust state's.
                    try {
                        askNode("its genesis") { checkGenesis(it, genesis = drafted.inputs.genesis) }
                    } catch (e: Exception) {
                        say("the node's chain could not be checked: ${e.message ?: e.javaClass.simpleName}; nothing was proved or submitted")
                        return@use 1
                    }
                    say("the node's chain is the wallet's (genesis ${drafted.inputs.genesis.take(16)}…)")

                    // 3. The Dust spend's proof, with the Rust library's prover.
                    val store = MaterialStore(folder)
                    store.download(from = "${standIn.address}/good/")
                    val ended = store.material().use { m ->
                        // The JVM reports no room: the memory rule does not apply here.
                        val prover = Prover(neededMemory = 798uL shl 20, prove = { unproven, t -> prove(unproven, m, t) })
                        awaited(prover.ended(prover.submit(drafted, label = "SC-003", threads = threads).id))
                    }
                    if (ended.state != ProvingState.done) {
                        say("the proof failed: ${ended.error}; nothing was submitted")
                        return@use 1
                    }
                    val transaction = awaited(ended.proved)
                    proved = transaction
                    val hash = transactionHash(transaction)
                    say("${feeChains.size} proof(s) in ${"%.2f".format(ended.seconds ?: 0.0)} s with ${ended.threads} threads; ${transaction.size} bytes, hash $hash")

                    // 4. The ledger's check of the finished transaction, as the app's Send makes it.
                    val checkedAt = currentMilliseconds()
                    try {
                        checkStillGood(goodUntil = r.goodUntil, now = checkedAt)
                        checkWellFormed(proved = transaction, networkId = drafted.inputs.network, ledgerParameters = drafted.inputs.ledgerParameters, now = (checkedAt / 1000).toULong())
                    } catch (e: Exception) {
                        say("the check before the node refused it: ${e.message ?: e.javaClass.simpleName}; nothing was submitted")
                        return@use 1
                    }
                    say("well formed: balanced, signed and within the ledger's limits")

                    // 5. The node's verdict, asked without submitting. The question carries the whole transaction, so a
                    // dry run asks it of a node on this machine only (a stand-in); a node elsewhere first sees it with
                    // the go-ahead.
                    if (!submit && !onThisMachine(node!!)) {
                        checkStillGood(goodUntil = r.goodUntil, now = currentMilliseconds())
                        say("dry run: the node's verdict was not asked, as its question carries the transaction and the node is not on this machine; nothing was submitted")
                        return@use 0
                    }
                    val verdict = try {
                        askNode("its verdict") { nodeVerdict(it, transaction = transaction) }
                    } catch (e: Exception) {
                        say("the node's verdict could not be read: ${e.message ?: e.javaClass.simpleName}; nothing was submitted")
                        return@use 1
                    }
                    if (verdict != null) {
                        say("the node would refuse it: ${expiredReason(verdict) ?: verdict}; nothing was submitted")
                        return@use 1
                    }
                    checkStillGood(goodUntil = r.goodUntil, now = currentMilliseconds())
                    say("the node would take it now, and the transfer is still within its time")
                    check(sockets.sumOf { it.refused.get() } == 0) { "a message called a submission" }

                    if (!submit) {
                        say("dry run: nothing was submitted (${sockets.size} connections to the node, each refusing a submission)")
                        return@use 0
                    }

                    // 6. The go-ahead: the record first, then one submission, followed to finality.
                    record!!.absoluteFile.parentFile?.mkdirs()
                    if (!record.createNewFile()) {
                        say("the record ${record.path} exists: nothing was submitted")
                        return@use 3
                    }
                    fun json(v: Any?): JsonElement = when (v) {
                        null -> JsonNull
                        is Number -> JsonPrimitive(v)
                        is List<*> -> JsonArray(v.map { json(it) })
                        else -> JsonPrimitive(v.toString())
                    }
                    fun write(fields: Map<String, Any?>) = record.writeText("${JsonObject(fields.mapValues { (_, v) -> json(v) })}\n")
                    val base = linkedMapOf<String, Any?>(
                        "spec" to "00104 SC-003", "kind" to "unshielded", "from" to own, "to" to to, "token" to token, "amount" to amount,
                        "outputs" to spent, "change" to r.change, "fee" to r.fee, "feeChains" to r.feeChains.joinToString(",") { "${it.chain}" }, "hash" to hash,
                        "submittedAt" to isoString(milliseconds = currentMilliseconds()),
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
                        return@use 1
                    } catch (e: Exception) {
                        val reason = e.message ?: e.javaClass.simpleName
                        write(base + mapOf("status" to "not known", "error" to reason))
                        say("the submission ended without an outcome: $reason. Do not submit again: the record ${record.path} keeps it")
                        return@use 1
                    }
                    val status = when {
                        outcome.finalized != null -> "finalized"
                        outcome.inBlock != null -> "in block"
                        else -> "submitted"
                    }
                    val result = base + mapOf(
                        "status" to status, "inBlock" to outcome.inBlock?.height, "inBlockHash" to outcome.inBlock?.hash,
                        "finalized" to outcome.finalized?.height, "finalizedHash" to outcome.finalized?.hash,
                        "toInBlockMs" to outcome.toInBlockMs, "toFinalizedMs" to outcome.toFinalizedMs,
                    )
                    write(result)
                    say(
                        "submitted: $status" + (outcome.inBlock?.let { ", in block ${it.height}" } ?: "") + (outcome.finalized?.let { ", finalized in ${it.height}" } ?: "") +
                            " (${(System.nanoTime() - submittedAt) / 1_000_000} ms); the record is ${record.path}",
                    )
                    if (outcome.finalized == null) {
                        say("its finality was not seen: do not submit again; the wallets' next reads show whether it arrived")
                        return@use 4
                    }

                    // 7. The wallet's next reads: the outputs spent, the change, and the Dust spend.
                    val block = outcome.inBlock?.height ?: outcome.finalized?.height
                    var seenIndex: Long? = null
                    val seenStarted = System.nanoTime()
                    var seen = false
                    while (!seen && System.nanoTime() - seenStarted < toSeen.inWholeNanoseconds) {
                        delay(seenEvery)
                        if (!synced(wallet, "after the transfer")) continue
                        // Each spent in the block the node named, by one transaction: its index there names it.
                        val rows = wallet.unshielded!!.state.outputs.map { it.row }
                        val spentRows = spent.mapNotNull { key -> rows.firstOrNull { it.key == key } }
                        val spentIn = spentRows.map { it.spentHeight to it.spentTxIndex }.distinct().singleOrNull()
                        val spentSeen = spentRows.size == spent.size && spentIn != null && spentIn.first == block && spentIn.second != null
                        val txIndex = if (spentSeen) spentIn!!.second else null
                        // The change: made by that same transaction.
                        val changeSeen = r.change == null || (txIndex != null && rows.any { it.tokenType == token && it.value == r.change && it.height == block && it.txIndex == txIndex })
                        // The Dust spends: each chain that paid one step further, its last coin made at the transfer's declared time.
                        val chainsAfter = feeChains.associateWith { index -> wallet.view().dust?.chains?.firstOrNull { it.index == index } }
                        val dustSeen = feeChains.all { index ->
                            val before = chainsBefore[index]
                            val after = chainsAfter[index]
                            before != null && after != null && after.steps > before && after.ctime == isoString(milliseconds = r.dustTime.toLong() * 1000)
                        }
                        if (txIndex != null) seenIndex = txIndex
                        val dustWords = feeChains.joinToString { "chain $it: ${chainsBefore[it]} → ${chainsAfter[it]?.steps} steps" }
                        say("next read: outputs spent ${if (spentSeen) "seen (block $block, transaction $txIndex)" else "not yet"}; change ${if (r.change == null) "none" else if (changeSeen) "seen" else "not yet"}; Dust spends ${if (dustSeen) "seen ($dustWords)" else "not yet"}")
                        seen = spentSeen && changeSeen && dustSeen
                    }
                    write(result + mapOf("txIndex" to seenIndex, "seen" to if (seen) "outputs spent, change and Dust spend in the wallet's next read" else "not within ${toSeen.inWholeMinutes} minutes"))
                    if (!seen) {
                        say("the wallet's reads did not show it within ${toSeen.inWholeMinutes} minutes")
                        return@use 5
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
