// A transfer from the Send sheet, once its review is accepted (Send now): the web wallet's steps, in its order
// (`reviewSend`, then the draft's `finish`, then `submitSend`; `src/wallet.ts` and `src/send/transfer.ts`,
// `umbra-web-client` 3ba6dfb), each shown with its state and its time:
//
// 1. **Sync**, only when the wallet's last sync is more than 3 minutes old or read no ledger parameters (the web
//    wallet's `SYNC_FRESH_MS`). Opening Send starts a sync already (`AppModel.openSend`, specification 00072,
//    FR-013), and Review waits for it: this step runs when that sync failed, or the sheet stayed open over 3 minutes.
//    The parameters are not stored between launches: the fee is priced and the Dust spend dated from a sync this
//    recent.
// 2. **Build**: the coins and their paths, the payment and the change, the fee in Dust; the unproved transaction
//    (`OpenWallet.draft`, in the wallet's line of requests). For an unshielded transfer (NIGHT or another unshielded
//    token), the outputs that can be spent now, the payment and the change, signed with the wallet's unshielded key,
//    and the fee in Dust (`OpenWallet.draftUnshielded`). A NIGHT transfer that costs more to dismiss than the ledger
//    allows is refused here, before any proof, with the draft's reason: any amount one transfer can send (spec 00099,
//    decision 3).
// 3. **Root against the node**: the node's chain is the wallet's and its Zswap root after the last sync's block is the
//    one the coins' paths lead to. An unshielded transfer states no root: **Chain against the node** compares the
//    genesis alone.
// 4. **Prove**, on this device, by the app's one prover (`ProverModel`), the transfer's proofs (an unshielded transfer
//    has one, its Dust spend's). A proof cannot be stopped: Cancel discards its result when it ends, and nothing is
//    submitted. With an external proof server set in Config (Android's own, as the web wallet's), the same prover sends
//    the proofs' inputs there instead, the address checked first (`plainTextRefusal`), with no memory rule; Cancel then
//    ends the server's requests at once. An unshielded transfer's one proof goes there the same way; its outputs are
//    signed in the app, by the Rust library, whatever Config's prover.
// 5. **Check**, for an unshielded transfer: the web wallet's check before a submission, the Rust library's
//    `checkWellFormed` (balanced, signed, within the ledger's limits), on this device. A refusal ends the transfer with
//    the ledger's reason, the node not asked. It is the last guard of the ledger's limit the draft checks.
// 6. **Node's verdict**, asked without submitting.
// 7. **Submit**: the coins, or the unshielded outputs, and the Dust chain are marked as spent by the transfer as soon as
//    the node takes it, and it is followed into a block and to finality; the record is kept with the wallet's data
//    (`SentTransfer`), an unshielded transfer's with its kind and the outputs it spends. The record is kept from before
//    the transaction goes to the node (unknown), and again when the node takes it (submitted), so a process ended
//    while it waits leaves the record the next sync settles the marked coins or outputs by. Android's own: the iOS app
//    keeps the record when the submission ends, so an app ended in between left coins and a chain marked with no record
//    to free them, and Android ends background processes.
//
// Then the outcome: accepted (finalized, or in a block), refused (by the node's verdict or at the submission: no coin
// or output stays marked), a failure before the submission (nothing was submitted), cancelled, or unknown (the node did
// not say whether it took it; the record says so). A node that gives no answer within a time fails its step with that
// reason (`withNode`). An expired root (the node's verdict by the ledger's codes, or the Dust spend's time passed before
// the submission) is said, and the transfer is built and proved again from a new sync, twice at most. Nothing is ever
// submitted twice on its own.
//
// One transfer at a time: the Send sheet cannot be closed while one runs. The unproved transaction lives only in the
// `DraftedTransfer` or `DraftedUnshieldedTransfer`, which the prover clears when its request ends; nothing of it is kept
// or shown here. Plain `ws://` goes only to a local node (`plainTextRefusal`), checked before each step that asks the
// node. In debug builds `-UmbraUITestNodeSeconds <n>` shortens the time a node has to answer, and
// `-UmbraUITestStepPause <s>` holds each step that long once it shows as running, so the UI tests can read and
// photograph it.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/TransferModel.swift.

package umbra.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import umbra.client.Bytes
import umbra.wallet.DraftedTransfer
import umbra.wallet.DraftedUnshieldedTransfer
import umbra.wallet.NodeConnection
import umbra.wallet.NodeRefusal
import umbra.wallet.ProofServer
import umbra.wallet.ProvingState
import umbra.wallet.SentBlock
import umbra.wallet.SentStatus
import umbra.wallet.SentTransfer
import umbra.wallet.UnprovedTransaction
import umbra.wallet.WalletError
import umbra.wallet.checkGenesis
import umbra.wallet.checkRoot
import umbra.wallet.checkStillGood
import umbra.wallet.currentMilliseconds
import umbra.wallet.dustText
import umbra.wallet.expiredReason
import umbra.wallet.isoString
import umbra.wallet.nodeVerdict
import umbra.wallet.submitTransaction
import umbra.wallet.withNode
import uniffi.ps_client.PsException
import uniffi.ps_client.checkWellFormed
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.TransferReview
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A step of a transfer, as the Send sheet shows it. */
data class TransferStep(
    val key: Key,
    val state: State = State.waiting,
    val ms: Double? = null,
    val note: String = "",
) {
    enum class Key(val rawValue: String) {
        sync("sync"), build("build"), root("root"), chain("chain"), prove("prove"), check("check"), verdict("verdict"), submit("submit"),
    }

    enum class State(val rawValue: String) { waiting("waiting"), running("running"), done("done"), failed("failed"), skipped("skipped") }

    val id: String get() = key.rawValue

    val name: String
        get() = when (key) {
            Key.sync -> "Sync"
            Key.build -> "Build"
            Key.root -> "Root against the node"
            Key.chain -> "Chain against the node"
            Key.prove -> "Prove"
            Key.check -> "Check"
            Key.verdict -> "Node's verdict"
            Key.submit -> "Submit"
        }
}

/** How a transfer ended. */
sealed class TransferOutcome {
    /** The node took it: finalized, in a block, or submitted with no block yet. */
    data class accepted(val value: String) : TransferOutcome()

    /** The node refused it, at its verdict or at the submission. */
    data class refused(val value: String) : TransferOutcome()

    /** A step before the submission failed: nothing was submitted. */
    data class failed(val value: String) : TransferOutcome()

    data object cancelled : TransferOutcome()

    /** The node did not say whether it took it. */
    data class unknown(val value: String) : TransferOutcome()

    val text: String
        get() = when (this) {
            is accepted -> value
            is refused -> value
            is failed -> value
            is unknown -> value
            cancelled -> "Cancelled: the proof's result was discarded when it ended. Nothing was submitted, and no coin is marked spent."
        }
}

/** The Send sheet's transfer. Its state changes on the main thread. */
class TransferModel {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var steps by mutableStateOf<List<TransferStep>>(emptyList())
        private set
    var running by mutableStateOf(false)
        private set
    var outcome by mutableStateOf<TransferOutcome?>(null)
        private set

    /** The transfer's proving request, as the prover holds it. */
    var proving by mutableStateOf<UUID?>(null)
        private set
    var cancelling by mutableStateOf(false)
        private set

    /** What happened between the steps: a root that expired and the transfer built again. */
    var notes by mutableStateOf<List<String>>(emptyList())
        private set

    /** The proved transaction's hash and size, and the record kept. */
    var hash by mutableStateOf<String?>(null)
        private set
    var record by mutableStateOf<SentTransfer?>(null)
        private set

    private var app: AppModel? = null
    private var prover: ProverModel? = null

    companion object {
        /** How old the last sync may be for a transfer to be built from it without syncing again: the web wallet's 3 minutes. */
        const val freshSyncMilliseconds: Long = 3 * 60 * 1000

        /** Builds of one transfer when the root expires: the first and two more. */
        const val attempts = 3
    }

    /** The time a node has to answer a step (for a submission, until its first status). */
    val answerSeconds: Double
        get() = LaunchArguments.value("-UmbraUITestNodeSeconds")?.toDoubleOrNull() ?: 20.0

    /** Debug builds: a pause at the start of each step, for the UI tests. */
    private suspend fun pause() {
        val s = LaunchArguments.value("-UmbraUITestStepPause")?.toDoubleOrNull() ?: return
        delay((s * 1000).toLong())
    }

    fun attach(app: AppModel, prover: ProverModel) {
        this.app = app
        this.prover = prover
    }

    /** Clears the last transfer's steps and outcome; not while one runs. */
    fun reset() {
        if (running) return
        steps = emptyList()
        outcome = null
        proving = null
        cancelling = false
        notes = emptyList()
        hash = null
        record = null
    }

    /** Cancel: before the proofs the transfer stops at the next step; during them the result is discarded when they end. */
    fun cancel() {
        if (!running || cancelling) return
        cancelling = true
        proving?.let { prover?.cancel(it) }
    }

    /** Send now: runs the transfer of `review` to the node at `node`. */
    fun send(review: SendReview, node: String) {
        val app = app ?: return
        val prover = prover ?: return
        if (running) return
        reset()
        running = true
        scope.launch {
            try {
                run(review, node = node, app = app, prover = prover)
            } finally {
                running = false
                cancelling = false
                proving = null
            }
            val next = try {
                app.model.handle(WalletRequest.view)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            next?.let { app.take(it) }
        }
    }

    // The steps.

    private fun set(key: TransferStep.Key, state: TransferStep.State, ms: Double? = null, note: String? = null) {
        val i = steps.indexOfFirst { it.key == key }
        steps = if (i >= 0) {
            steps.toMutableList().also { it[i] = it[i].copy(state = state, ms = ms ?: it[i].ms, note = note ?: it[i].note) }
        } else {
            steps + TransferStep(key = key, state = state, ms = ms, note = note ?: "")
        }
    }

    private fun since(started: Long): Double = (System.nanoTime() - started) / 1e6

    /** Runs one step, timed; its note from its value. Throws its error, the step marked failed with it. */
    private suspend fun <T> step(key: TransferStep.Key, body: suspend () -> T, note: (T) -> String): T {
        set(key, TransferStep.State.running, note = "")
        pause()
        val started = System.nanoTime()
        try {
            val value = body()
            set(key, TransferStep.State.done, ms = since(started), note = note(value))
            return value
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            set(key, TransferStep.State.failed, ms = since(started), note = words(e))
            throw e
        }
    }

    /** An error in words, with no full stop at its end: it goes inside a sentence. */
    private fun words(error: Throwable): String = when (error) {
        is WalletError -> clause(error.message)
        is PsException.Failed -> clause(error.reason)
        is NodeRefusal -> clause(error.description)
        else -> clause(message(error))
    }

    /** `body` with a connection to the node at `node`, refused before it opens when plain text would leave this device. */
    private suspend fun <T> askNode(node: String, body: suspend (NodeConnection, () -> Unit) -> T): T {
        plainTextRefusal(node)?.let { throw WalletError(it) }
        return withNode(node, answerWithin = answerSeconds, body = body)
    }

    private suspend fun run(review: SendReview, node: String, app: AppModel, prover: ProverModel) {
        val tokenType = try {
            Bytes.fromHex(review.type, length = 32)
        } catch (e: Exception) {
            ByteArray(0)
        }
        val request = TransferRequest(tokenType = tokenType, amount = review.amount, to = review.to)
        var forceSync = false
        for (attempt in 1..attempts) {
            if (attempt > 1) {
                // A new round of steps after the root expired; the earlier ones stay in the notes.
                steps = emptyList()
            }
            when (val round = once(request, review = review, node = node, app = app, prover = prover, forceSync = forceSync)) {
                is Round.ended -> {
                    outcome = round.outcome
                    return
                }
                is Round.expired -> {
                    if (attempt == attempts) {
                        outcome = TransferOutcome.failed(
                            "The root expired again (${round.reason}) after $attempts builds: nothing was submitted. Try again later.",
                        )
                        return
                    }
                    notes = notes + "The transfer was built against a state the chain has moved past: ${round.reason}. It is built and proved again from a new sync."
                    forceSync = true
                }
            }
        }
    }

    private sealed class Round {
        data class ended(val outcome: TransferOutcome) : Round()
        data class expired(val reason: String) : Round()
    }

    /** One build of the transfer, from the sync to the submission. */
    private suspend fun once(
        request: TransferRequest,
        review: SendReview,
        node: String,
        app: AppModel,
        prover: ProverModel,
        forceSync: Boolean,
    ): Round {
        // 1. A sync, when the last one is not recent or read no parameters.
        val held = try {
            app.model.inLine { Triple(it.syncedAt, it.hasParameters, it.transferNow()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Round.ended(TransferOutcome.failed("No wallet is open: ${words(e)}."))
        }
        val (syncedAt, parameters, _) = held
        if (forceSync || (syncedAt?.let { currentMilliseconds() - it > freshSyncMilliseconds } ?: true) || !parameters) {
            set(TransferStep.Key.sync, TransferStep.State.running)
            pause()
            val started = System.nanoTime()
            app.sync()
            val ms = since(started)
            if (app.error.isNotEmpty()) {
                set(TransferStep.Key.sync, TransferStep.State.failed, ms = ms, note = app.error)
                return Round.ended(TransferOutcome.failed("The sync before the transfer failed: ${clause(app.error)}. Nothing was submitted."))
            }
            set(
                TransferStep.Key.sync, TransferStep.State.done, ms = ms,
                note = if (forceSync) "a new sync, for new paths" else "the last sync was older than 3 minutes",
            )
        }
        if (cancelling) return Round.ended(TransferOutcome.cancelled)

        // 2. The unproved transaction: cleared when this round does not get to hold it (the caller cancelled while the
        // wallet made it, or the step failing after it was made).
        var made: Draft? = null
        val draft = try {
            step(
                TransferStep.Key.build,
                {
                    when (review.kind) {
                        SendKind.shielded -> Draft.shielded(
                            app.model.inLine(dropped = { it.clear() }) { w -> w.draft(request, now = (w.transferNow() / 1000).toULong()) },
                        )
                        SendKind.unshielded -> Draft.unshielded(
                            app.model.inLine(dropped = { it.clear() }) { w -> w.draftUnshielded(request, now = (w.transferNow() / 1000).toULong()) },
                        )
                    }.also { made = it }
                },
                note = { it.buildNote },
            )
        } catch (e: CancellationException) {
            made?.clear()
            throw e
        } catch (e: Exception) {
            made?.clear()
            return Round.ended(TransferOutcome.failed("The transfer could not be built: ${words(e)}. Nothing was submitted."))
        }
        // Whatever happens next, the unproved transaction does not outlive this round.
        try {
            return proveAndSubmit(draft, review = review, node = node, app = app, prover = prover)
        } finally {
            draft.clear()
        }
    }

    /** Steps 3 to 7 of one build: the root or the chain, the proofs, the check, the verdict and the submission. */
    private suspend fun proveAndSubmit(
        draft: Draft,
        review: SendReview,
        node: String,
        app: AppModel,
        prover: ProverModel,
    ): Round {
        val proofs = draft.proofs
        val noun = draft.noun
        if (cancelling) return Round.ended(TransferOutcome.cancelled)

        // 3. The root against the node; for an unshielded transfer, which states no root, the node's chain alone.
        val genesis = app.view?.genesis ?: ""
        when (draft) {
            is Draft.shielded -> {
                val r = draft.drafted.review
                try {
                    step(
                        TransferStep.Key.root,
                        { askNode(node) { n, _ -> checkRoot(n, genesis = genesis, height = r.rootHeight.toLong(), root = r.root) } },
                        note = { "the node's Zswap root after height ${int(r.rootHeight.toLong())} is the wallet's" },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Round.ended(TransferOutcome.failed("The root could not be checked against the node: ${words(e)}. Nothing was proved or submitted."))
                }
            }
            is Draft.unshielded -> {
                // The genesis of the Dust state the transfer was drafted from: a server may serve no shielded module.
                val chain = draft.drafted.inputs.genesis
                try {
                    step(
                        TransferStep.Key.chain,
                        { askNode(node) { n, _ -> checkGenesis(n, genesis = chain) } },
                        note = { "the node's chain is the wallet's (genesis ${chain.take(16)}…)" },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return Round.ended(TransferOutcome.failed("The node's chain could not be checked: ${words(e)}. Nothing was proved or submitted."))
                }
            }
        }
        if (cancelling) return Round.ended(TransferOutcome.cancelled)

        // 4. The proofs, on this device or at the proof server Config sets.
        val server = app.config.proofServerInUse
        if (server != null) {
            // Checked on the address the requests go to, as the proof server's client reads it.
            val url = ProofServer.proveUrl(server)
            (if (url == null) "it is not an http:// or https:// address" else plainTextRefusal(url.toString()))?.let { refusal ->
                set(TransferStep.Key.prove, TransferStep.State.failed, note = "the proof server's address: $refusal")
                return Round.ended(TransferOutcome.failed("The proof server cannot be used: $refusal. Nothing was proved or submitted."))
            }
        }
        val where = if (server == null) "on this device" else "at the proof server $server"
        set(TransferStep.Key.prove, TransferStep.State.running, note = "${plural(proofs, "proof")} $where")
        pause()
        val started = System.nanoTime()
        val id = prover.proveTransfer(draft.unproved, label = draft.label, proofs = proofs, server = server)
        proving = id
        if (cancelling) prover.cancel(id)
        val ended = prover.ended(id)
        proving = null
        val ms = ended?.seconds?.let { it * 1000 } ?: since(started)
        val proved = ended?.proved
        val hash = ended?.hash
        if (ended == null || ended.state != ProvingState.done || proved == null || hash == null) {
            if (ended?.state == ProvingState.cancelled || cancelling) {
                set(
                    TransferStep.Key.prove, TransferStep.State.skipped, ms = ms,
                    note = if (server == null) "cancelled: the result was discarded when the proofs ended" else "cancelled: the proof server's requests were cancelled",
                )
                return Round.ended(TransferOutcome.cancelled)
            }
            val reason = clause(ended?.error ?: "the prover gave no result")
            set(TransferStep.Key.prove, TransferStep.State.failed, ms = ms, note = reason)
            return Round.ended(TransferOutcome.failed("The proof failed: $reason. Nothing was submitted, and no $noun is marked spent."))
        }
        set(
            TransferStep.Key.prove, TransferStep.State.done, ms = ms,
            note = if (server == null) {
                "${plural(proofs, "proof")}, ${plural(ended.threads, "thread")}, ${bytes(proved.size)} proved and bound"
            } else {
                "${plural(ended.serverCalls.size, "proof")} at the proof server (${bytes(ended.serverCalls.sumOf { it.up })} sent, " +
                    "${bytes(ended.serverCalls.sumOf { it.down })} received), ${bytes(proved.size)} proved and bound"
            },
        )
        this.hash = hash
        if (cancelling) return Round.ended(TransferOutcome.cancelled)

        // 5. An unshielded transfer: the web wallet's check before a submission, on this device. Its refusal is the
        //    ledger's reason, said as it is; a transfer over the ledger's limit on the time to dismiss was refused by the
        //    draft already.
        if (draft is Draft.unshielded) {
            val network = draft.drafted.inputs.network
            val parameters = draft.drafted.inputs.ledgerParameters
            val checkedAt = try {
                app.model.inLine { it.transferNow() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentMilliseconds()
            }
            // Past its limit after the proofs, the transfer is built again from a new sync, as at the submission.
            try {
                checkStillGood(goodUntil = draft.goodUntil, now = checkedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                set(TransferStep.Key.check, TransferStep.State.failed, note = "past the time the chain takes it")
                return Round.expired("it is past the time the chain takes it")
            }
            try {
                step(
                    TransferStep.Key.check,
                    {
                        val now = (checkedAt / 1000).toULong()
                        // Off the main thread, as the Swift's detached task: the ledger's check takes the CPU.
                        withContext(Dispatchers.Default) {
                            checkWellFormed(proved = proved, networkId = network, ledgerParameters = parameters, now = now)
                        }
                    },
                    note = { "well formed: balanced, signed and within the ledger's limits" },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return Round.ended(
                    TransferOutcome.failed(
                        "The check before the node refused the transaction: ${words(e)}. Nothing was submitted, and no output is marked spent.",
                    ),
                )
            }
            if (cancelling) return Round.ended(TransferOutcome.cancelled)
        }

        // 6. The node's verdict, nothing submitted.
        val verdict = try {
            step(
                TransferStep.Key.verdict,
                { askNode(node) { n, _ -> nodeVerdict(n, transaction = proved) } },
                note = { v -> v?.let { "the node would refuse it: $it" } ?: "the node would take it now (asked without submitting)" },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Round.ended(TransferOutcome.failed("The node's verdict could not be read: ${words(e)}. Nothing was submitted."))
        }
        if (verdict != null) {
            expiredReason(verdict = verdict)?.let { reason ->
                set(TransferStep.Key.verdict, TransferStep.State.failed)
                return Round.expired("the node's verdict is $verdict: $reason")
            }
            set(TransferStep.Key.verdict, TransferStep.State.failed)
            return Round.ended(TransferOutcome.refused("The node would refuse the transaction ($verdict). Nothing was submitted, and no $noun is marked spent."))
        }
        if (cancelling) return Round.ended(TransferOutcome.cancelled)

        // 7. The submission, which cannot be undone.
        val walletNow = try {
            app.model.inLine { it.transferNow() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentMilliseconds()
        }
        try {
            checkStillGood(goodUntil = draft.goodUntil, now = walletNow)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            set(TransferStep.Key.submit, TransferStep.State.failed, note = words(e))
            // An unshielded transfer's limit is its intent's time to live when that comes before its Dust spend's.
            return Round.expired(
                if (review.kind == SendKind.unshielded) "it is past the time the chain takes it" else "its Dust spend is past the time the chain takes it",
            )
        }
        return submit(proved, hash = hash, draft = draft, form = review, node = node, app = app)
    }

    private suspend fun submit(bytes: ByteArray, hash: String, draft: Draft, form: SendReview, node: String, app: AppModel): Round {
        val positions = draft.positions
        val outputs = draft.outputs
        val chain = draft.feeChain
        val noun = draft.noun
        // What sees them spent: a sync, or for unshielded outputs a read of their routes (at a sync, or by the topic).
        val seen = if (form.kind == SendKind.unshielded) "the wallet sees them spent" else "a sync sees them spent"
        var record = SentTransfer(
            hash = hash, at = isoString(milliseconds = currentMilliseconds()), kind = if (form.kind == SendKind.unshielded) "unshielded" else null,
            type = form.type, amount = form.amount, to = form.to, fee = draft.fee, feeChain = chain,
            goodUntil = isoString(milliseconds = draft.goodUntil.toLong() * 1000), status = SentStatus.unknown, positions = positions,
            outputs = outputs.ifEmpty { null }, change = draft.change,
        )
        val taken = Taken()
        val takenRecord = record.copy(status = SentStatus.submitted)
        set(TransferStep.Key.submit, TransferStep.State.running, note = "sent to the node")
        pause()
        store(record, app)
        val started = System.nanoTime()
        try {
            val submission = askNode(node) { n, answered ->
                submitTransaction(n, transaction = bytes, onStatus = { status ->
                    answered()
                    val first = taken.take()
                    scope.launch {
                        set(TransferStep.Key.submit, TransferStep.State.running, note = status)
                        if (first) {
                            // The node took it: the coins or outputs and the chain it spends are marked, so they are not offered
                            // again.
                            taken.marking = scope.launch {
                                try {
                                    app.model.inLine { it.markSent(hash, positions = positions, outputs = outputs, chain = chain) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // The record keeps the transfer; the next sync settles its coins or outputs.
                                }
                                store(takenRecord, app)
                            }
                        }
                    }
                })
            }
            taken.marked()
            record = record.copy(
                status = when {
                    submission.finalized != null -> SentStatus.finalized
                    submission.inBlock != null -> SentStatus.inBlock
                    else -> SentStatus.submitted
                },
                inBlock = submission.inBlock?.let { SentBlock(hash = it.hash, height = it.height) },
                finalized = submission.finalized?.let { SentBlock(hash = it.hash, height = it.height) },
                toInBlockMs = submission.toInBlockMs,
                toFinalizedMs = submission.toFinalizedMs,
            )
            keep(record, app)
            val f = submission.finalized
            val b = submission.inBlock
            val text = when {
                f != null -> "Accepted: finalized in block ${int(f.height)}. Its ${noun}s show as sent until $seen."
                b != null -> "Accepted: in block ${int(b.height)}, not finalized within 3 minutes. Its ${noun}s show as sent until $seen."
                else -> "Submitted: the node took it; no block yet."
            }
            set(TransferStep.Key.submit, TransferStep.State.done, ms = since(started), note = record.status.rawValue + (record.height?.let { " at height ${int(it)}" } ?: ""))
            return Round.ended(TransferOutcome.accepted(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            taken.marked()
            val reason = words(e)
            record = record.copy(error = reason)
            if (e is NodeRefusal || Regex("reports the transaction as (invalid|dropped|usurped)").containsMatchIn(reason)) {
                // Refused, or dropped by the node: nothing was spent; the marks come off.
                record = record.copy(status = SentStatus.refused)
                try {
                    app.model.inLine { it.markSent(null, positions = positions, outputs = outputs, chain = chain) }
                } catch (e2: CancellationException) {
                    throw e2
                } catch (e2: Exception) {
                    // The next sync settles the coins or outputs.
                }
                keep(record, app)
                set(TransferStep.Key.submit, TransferStep.State.failed, ms = since(started), note = reason)
                return Round.ended(TransferOutcome.refused("The node refused the transaction: $reason. No $noun is marked spent."))
            }
            record = record.copy(status = if (taken.wasTaken) SentStatus.submitted else SentStatus.unknown)
            keep(record, app)
            set(TransferStep.Key.submit, TransferStep.State.failed, ms = since(started), note = reason)
            if (taken.wasTaken) {
                return Round.ended(
                    TransferOutcome.unknown(
                        "The node took the transaction, then stopped answering: $reason. Its ${noun}s stay marked as sent until " +
                            "$seen, or until the chain can no longer take it.",
                    ),
                )
            }
            return Round.ended(
                TransferOutcome.unknown(
                    "The node did not answer the submission: $reason. It may or may not reach the chain; its ${noun}s are not " +
                        "marked, and the record says so.",
                ),
            )
        }
    }

    private suspend fun keep(record: SentTransfer, app: AppModel) {
        this.record = record
        store(record, app)
    }

    /** Keeps `record` with the wallet's data, replacing the one of the same hash; the sheet's record is not changed. */
    private suspend fun store(record: SentTransfer, app: AppModel) {
        try {
            app.model.inLine { it.record(record) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Shown on the sheet; kept with the wallet's data when the wallet is still open.
        }
    }
}

/** Whether the node took a submission (its first status), and the marking that follows. */
private class Taken {
    private val lock = ReentrantLock()
    private var taken = false
    private var stored: Job? = null

    var marking: Job?
        get() = lock.withLock { stored }
        set(value) {
            lock.withLock { stored = value }
        }

    /** True the first time. */
    fun take(): Boolean = lock.withLock {
        if (taken) return@withLock false
        taken = true
        true
    }

    val wasTaken: Boolean get() = lock.withLock { taken }

    /** Waits for the marking, if the node took the transaction. */
    suspend fun marked() {
        // The marking is started on the main thread just after the first status: give it the moment to start.
        var tries = 0
        while (tries < 50 && wasTaken && marking == null) {
            delay(10)
            tries += 1
        }
        marking?.join()
    }
}

/**
 * The proofs a transfer takes: one for each coin spent, one for each new coin (the payment and the change), one for
 * the Dust spend that pays the fee.
 */
fun transferProofs(r: TransferReview): Int = r.inputs.size + (if (r.change == null) 1 else 2) + 1

/** A round's draft: a shielded transfer's or an unshielded one's, and what the steps after it read of it. */
private sealed class Draft {
    class shielded(val drafted: DraftedTransfer) : Draft()

    class unshielded(val drafted: DraftedUnshieldedTransfer) : Draft()

    /** What the prover takes, and clears when its request ends. */
    val unproved: UnprovedTransaction
        get() = when (this) {
            is shielded -> drafted
            is unshielded -> drafted
        }

    fun clear() = unproved.clear()

    /** What it spends, in a word. */
    val noun: String get() = if (this is unshielded) "output" else "coin"

    /**
     * Its proofs: a shielded transfer's (`transferProofs`); an unshielded transfer's outputs are signed, not proved, so
     * it has its Dust spend's alone.
     */
    val proofs: Int
        get() = when (this) {
            is shielded -> transferProofs(drafted.review)
            is unshielded -> 1
        }

    /** The prover's name for it. */
    val label: String
        get() = when (this) {
            is shielded -> "a transfer of ${plural(drafted.review.inputs.size, "coin")}"
            is unshielded -> "a transfer of ${plural(drafted.review.outputs.size, "unshielded output")}"
        }

    /** What the step Build found. */
    val buildNote: String
        get() = when (this) {
            is shielded -> {
                val r = drafted.review
                "${plural(r.inputs.size, "coin")} spent against the root of height ${int(r.rootHeight.toLong())}; " +
                    "${if (r.change == null) "no change" else "change back to this wallet"}; fee ${dust(r.fee)} DUST from chain ${r.feeChain}"
            }
            is unshielded -> {
                val r = drafted.review
                "${plural(r.outputs.size, "output")} spent, each signed with the unshielded key; " +
                    "${if (r.change == null) "no change" else "change back to this wallet"}; fee ${dust(r.fee)} DUST from chain ${r.feeChain}"
            }
        }

    val fee: String
        get() = when (this) {
            is shielded -> drafted.review.fee
            is unshielded -> drafted.review.fee
        }

    val feeChain: Long
        get() = when (this) {
            is shielded -> drafted.review.feeChain.toLong()
            is unshielded -> drafted.review.feeChain.toLong()
        }

    /**
     * Until when the chain takes it, seconds since 1970: for an unshielded transfer the earlier of its Dust spend's
     * limit and its intent's time to live.
     */
    val goodUntil: ULong
        get() = when (this) {
            is shielded -> drafted.review.goodUntil
            is unshielded -> drafted.review.goodUntil
        }

    val change: String?
        get() = when (this) {
            is shielded -> drafted.review.change
            is unshielded -> drafted.review.change
        }

    /** The coins it spends, by position; none for an unshielded transfer. */
    val positions: List<Long>
        get() = if (this is shielded) drafted.review.inputs.map { it.position.toLong() } else emptyList()

    /** The unshielded outputs it spends, by their names in the wallet; none for a shielded transfer. */
    val outputs: List<String>
        get() = if (this is unshielded) drafted.outputKeys else emptyList()
}

/** Specks as DUST, 6 decimals, as the web wallet's draft note writes them. */
fun dust(specks: String): String = dustText(specks = specks)

/** A reason without the full stops at its end, to sit inside a sentence. */
fun clause(text: String): String = text.trimEnd('.')
