// The connector's transactions (spec 00104, Part 4), as the web wallet's `makeTransfer`, `balanceUnsealedTransaction`
// and `submitTransaction` answer them (`src/connector/service.ts`, `src/send/balance.ts`):
//
// - `makeTransfer`: one shielded output, drafted from the wallet's last sync, approved, proved and bound on this device
//   (or at Config's proof server, below), handed back unsubmitted.
// - `balanceUnsealedTransaction`: the page's proven, unbound transaction with its Dust fee paid by an intent of its own
//   (the Rust library's `draftDappFee`), approved with what it does and costs, the fee intent proved, merged, bound and
//   checked as well formed (contract proofs not verified, as the web wallet checks), handed back unsubmitted. The Dust
//   the transaction carries pays its part of the fee (spec 00105, Decision 6); when it pays all of it, there is no intent:
//   nothing is proved or held, and the transaction is bound alone. A registration in it may let this wallet's NIGHT pay
//   part of the fee: the draft and the check count it from the wallet's unspent NIGHT rows, and the library refuses at
//   the draft, `InvalidRequest`, what the check would refuse (spec 00105, Decisions 10 and 11). The rows the draft
//   counts are read first where the wallet lacks them (a block time a topic's frame did not give, a flag a row stored
//   before did not keep; `withNightRows`); a read that fails refuses `InternalError`.
//
// Before either draft, every coin it spends and every Dust chain that can pay its fee is synced, however recent the last
// sync, in the draft's own request of the wallet's line (`WalletModel.draftSynced`, Decision 8 of spec 00105); what is
// still not synced after 3 syncs refuses the call, `InternalError`, counted, as the page is not told the positions of
// the wallet's coins or the indexes of its Dust chains (`NotSynced.forPage`). A fee the Dust the transaction carries
// pays whole takes no chain, so it is drafted first, with no sync, though a chain is not synced
// (`draftDappBalanceBeforeSync`, as the web wallet's `draftBalance`); only a fee that takes a chain waits for the
// syncs. A fee drafted again after its NIGHT rows are read counts the first draft's syncs against the same bound
// (`draftConnectorDappFee`).
// - The proofs are made where Config's Prover says, as a transfer's of the Send sheet (Decision 1): in the app, or at
//   the proof server, where a transfer's are proved and bound (`ProofServer.prove`) and a fee intent's are proved and
//   bound without sealing (`ProofServerRequests.unsealed`, which `sealDappBalance` takes). A failure there reaches the
//   page in fixed words, without the server's own text or its address (the Prover section keeps them). Android's own,
//   as the web wallet's: the iOS app proves on the device only.
// - `submitTransaction`: to Config's node; a transaction this connection was not handed asks for an approval first.
//   Plain `ws://` goes only to a local node, as for a transfer of the Send sheet (`plainTextRefusal`).
//
// What a transaction handed back spends stays held across Send and the connector: the coins and the Dust chains carry its
// hash and it is kept with the transfers (verdict `returned`, the page's origin), so neither Send nor another call
// offers them again until a sync sees them spent or the chain can no longer take it; a node's refusal of its submission
// does not free them, since the page keeps the bytes. A draft refused or failed holds nothing: the calls that build a
// transaction run one at a time, so no other draft takes the same coins meanwhile.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/DappTransactions.swift.

package umbra.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import umbra.client.Bytes
import umbra.wallet.ConnectorAPI
import umbra.wallet.ConnectorCall
import umbra.wallet.ConnectorDocument
import umbra.wallet.ConnectorError
import umbra.wallet.ConnectorErrorCode
import umbra.wallet.DraftedDappBalance
import umbra.wallet.DraftedTransfer
import umbra.wallet.NodeConnection
import umbra.wallet.NotSynced
import umbra.wallet.PageValue
import umbra.wallet.ProvingState
import umbra.wallet.SentBlock
import umbra.wallet.SentStatus
import umbra.wallet.SentTransfer
import umbra.wallet.Submission
import umbra.wallet.UnprovedTransaction
import umbra.wallet.connectorError
import umbra.wallet.connectorReason
import umbra.wallet.currentMilliseconds
import umbra.wallet.dappBalanceRequestText
import umbra.wallet.dappDustText
import umbra.wallet.dappFeeText
import umbra.wallet.isoString
import umbra.wallet.submissionRefused
import umbra.wallet.submitTransaction
import umbra.wallet.draftConnectorDappFee
import umbra.wallet.withNode
import uniffi.ps_client.SealedBalance
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.transactionHash

/** One shielded output, built, proved and its fee paid, returned unsubmitted after an approval. */
suspend fun DappSession.makeTransfer(call: ConnectorCall, document: ConnectorDocument, connection: DappConnection): PageValue {
    val outputs = (call.arg(0) as? PageValue.Array)?.value
        ?: throw ConnectorError(ConnectorErrorCode.invalidRequest, "makeTransfer takes a list of outputs")
    if (call.arg(1)["payFees"] == PageValue.bool(false)) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, ConnectorAPI.notImplementedReason("makeTransfer with payFees: false"))
    }
    if (outputs.isEmpty()) throw ConnectorError(ConnectorErrorCode.invalidRequest, "makeTransfer needs one output")
    if (outputs.size > 1) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, ConnectorAPI.notImplementedReason("makeTransfer with ${outputs.size} outputs"))
    }
    if (outputs[0] !is PageValue.Object) throw ConnectorError(ConnectorErrorCode.invalidRequest, "an output of makeTransfer is an object")
    val output = outputs[0]
    val kind = output["kind"] ?: PageValue.undefined
    if (kind == PageValue.string("unshielded")) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, ConnectorAPI.notImplementedReason("makeTransfer with an unshielded output"))
    }
    if (kind != PageValue.string("shielded")) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "an output's kind is shielded or unshielded, not ${kind.text}")
    }
    val type = output["type"]?.string
    val typeBytes = if (type != null && type.length == 64) runCatching { Bytes.fromHex(type, length = 32) }.getOrNull() else null
    if (type == null || typeBytes == null) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "an output's type is a token type of 64 hex digits")
    }
    val value = (output["value"] as? PageValue.Bigint)?.value
    if (value == null || value.startsWith("-") || value.all { it == '0' }) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "an output's value is a positive bigint")
    }
    val recipient = output["recipient"]?.string
        ?: throw ConnectorError(ConnectorErrorCode.invalidRequest, "an output's recipient is a shielded address")
    shieldedAddressProblem(recipient, network = connection.network)?.let { problem ->
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "the recipient is not a shielded address of ${connection.network}: ${clause(problem)}")
    }
    val amount = value.trimStart('0')
    val to = trimmingSpacesAndNewlines(recipient)
    val app = app
    val prover = prover
    if (app == null || prover == null) throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")

    val turn = building.take()
    try {
        val mine = epoch
        refuseWhileSending()
        syncedView()
        val request = TransferRequest(tokenType = typeBytes, amount = amount, to = to)
        val draft: DraftedTransfer = try {
            app.model.draftSynced(request, dropped = { it.clear() }) { w -> w.draft(request, now = (w.transferNow() / 1000).toULong()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSynced) {
            throw ConnectorError(ConnectorErrorCode.internalError, "the coins this transfer uses could not be synced: ${e.forPage}")
        } catch (e: Exception) {
            val reason = clause(connectorReason(e))
            // The coin choice's words, as the web wallet's `checkTransfer` reads them.
            if (Regex("^the coins that can be spent now hold \\d+, less than \\d+$").containsMatchIn(reason)) {
                throw ConnectorError(
                    ConnectorErrorCode.insufficientFunds,
                    "the wallet's coins that can be spent now do not hold $amount of the token ${type.lowercase()}",
                )
            }
            throw ConnectorError(
                if (reason.contains("no Dust coin of this wallet can pay a fee")) ConnectorErrorCode.insufficientFunds else ConnectorErrorCode.internalError,
                reason,
            )
        }
        try {
            stillCurrent(mine)
            val r = draft.review
            approve(
                document, "Transfer",
                listOf(
                    "${document.origin} asks this wallet to build a transfer and hand it back unsubmitted.",
                    "Pays $amount base units of the token ${type.lowercase()} to $to.",
                    "The fee is ${dappDustText(r.fee)} DUST, paid from this wallet.",
                ),
            )
            stillCurrent(mine)
            val (proved, hash) = proveForDapp(
                draft, label = "a dApp's transfer of ${plural(r.inputs.size, "coin")}", proofs = transferProofs(r), mine = mine, prover = prover,
            )
            // The chain takes it until the earlier of the Dust spend's limit and the intent's time to live: past it after the
            // approval and the proof, nothing is handed back or held.
            val limit = minOf(r.goodUntil, r.ttl)
            val now = try {
                app.model.inLine { it.transferNow() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentMilliseconds()
            }
            stillCurrent(mine)
            if (now > limit.toLong() * 1000) {
                throw ConnectorError(
                    ConnectorErrorCode.internalError,
                    "the transfer passed the time the chain takes it while it waited for its approval and proof: ask again",
                )
            }
            val record = SentTransfer(
                hash = hash, at = isoString(milliseconds = currentMilliseconds()), type = type.lowercase(), amount = amount, to = to,
                fee = r.fee, feeChains = r.feeChains.map { it.chain.toLong() }, goodUntil = isoString(milliseconds = limit.toLong() * 1000),
                status = SentStatus.returned, positions = r.inputs.map { it.position.toLong() }, change = r.change, dapp = document.origin,
            )
            hold(record, mine = mine)
            returned(connection, proved)
            return PageValue.`object`(mapOf("tx" to PageValue.string(Bytes.hex(proved))))
        } finally {
            clearAside(draft)
        }
    } finally {
        building.give(turn)
    }
}

/**
 * The page's proven, unbound transaction with its Dust fee paid by an intent of its own, bound, returned unsubmitted as
 * hex without `0x` after an approval that shows what it does and costs.
 */
suspend fun DappSession.balanceUnsealedTransaction(call: ConnectorCall, document: ConnectorDocument, connection: DappConnection): PageValue {
    val bytes = call.arg(0).string?.let { transactionHex(it) }
        ?: throw ConnectorError(ConnectorErrorCode.invalidRequest, "balanceUnsealedTransaction takes a serialized transaction as hex")
    if (call.arg(1)["payFees"] == PageValue.bool(false)) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, ConnectorAPI.notImplementedReason("balanceUnsealedTransaction with payFees: false"))
    }
    val app = app
    val prover = prover
    if (app == null || prover == null) throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")

    val turn = building.take()
    try {
        val mine = epoch
        refuseWhileSending()
        syncedView()
        // First with the wallet as it is: when its Dust is not synced, only a fee the Dust the transaction carries pays
        // whole, which takes no chain; any other fee is drafted again after the syncs for the Dust's paths. Those syncs
        // may read new ledger parameters: refused after them, the fee is priced once more against the carried Dust alone
        // before the refusal stands. The NIGHT rows a fee allowance counts are read before, and once more after a refusal
        // above what they generated; the syncs of every draft count against the one bound.
        val draft: DraftedDappBalance = draftConnectorDappFee(
            beforeSync = {
                app.model.inLine(dropped = { it?.clear() }) { w -> w.draftDappBalanceBeforeSync(bytes, now = (w.transferNow() / 1000).toULong()) }
            },
            synced = { after ->
                app.model.draftSyncedCounting(null, after = after, dropped = { it.getOrNull()?.clear() }) { w ->
                    try {
                        Result.success(w.draftDappBalance(bytes, now = (w.transferNow() / 1000).toULong()))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                }
            },
            read = { since, catchUp -> app.model.readNightRows(bytes, since = since, catchUp = catchUp) },
        )
        try {
            stillCurrent(mine)
            val r = draft.review
            approve(
                document, "Balance a transaction",
                listOf(dappBalanceRequestText(origin = document.origin, review = r)) +
                    r.deploys.map { "Deploys the contract $it." } +
                    r.calls.map { "Calls ${entryPointText(it.entryPoint)} on the contract ${it.address}." } +
                    listOf("${dappFeeText(r)} No other token leaves this wallet or comes back to it."),
            )
            stillCurrent(mine)
            // Nothing to prove when the Dust the transaction carries pays the whole fee: the transaction is sealed alone.
            val provedFee = if (draft.proves) {
                proveForDapp(draft, label = "the fee of a dApp's transaction", proofs = r.feeChains.size, mine = mine, prover = prover).first
            } else {
                null
            }
            val sealed: SealedBalance = try {
                val sealed = withContext(Dispatchers.Default) { draft.seal(provedFee = provedFee) }
                val now = (app.model.inLine { it.transferNow() } / 1000).toULong()
                withContext(Dispatchers.Default) { draft.check(sealed, now = now) }
                sealed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw connectorError(e)
            }
            stillCurrent(mine)
            // Held until the earlier of the Dust spends' limit and the transaction's first time to live; a fee the Dust the
            // transaction carries pays holds no chain, and the record keeps none.
            val goodUntil = minOf(r.goodUntil, sealed.earliestTtl)
            val record = SentTransfer(
                hash = sealed.hash, at = isoString(milliseconds = currentMilliseconds()), kind = "fee", type = "", amount = "0",
                to = document.origin, fee = r.fee, feeChains = r.feeChains.map { it.chain.toLong() }, goodUntil = isoString(milliseconds = goodUntil.toLong() * 1000),
                status = SentStatus.returned, positions = emptyList(), change = null, dapp = document.origin,
            )
            hold(record, mine = mine)
            returned(connection, sealed.transaction)
            return PageValue.`object`(mapOf("tx" to PageValue.string(Bytes.hex(sealed.transaction))))
        } finally {
            clearAside(draft)
        }
    } finally {
        building.give(turn)
    }
}

/**
 * Submits to Config's node. A transaction this connection's calls returned goes at once; any other asks for an approval
 * first. The node's refusal is `InvalidRequest` in the node's words.
 */
suspend fun DappSession.submitTransaction(call: ConnectorCall, document: ConnectorDocument, connection: DappConnection): PageValue {
    val bytes = call.arg(0).string?.let { transactionHex(it) }
        ?: throw ConnectorError(ConnectorErrorCode.invalidRequest, "submitTransaction takes a serialized transaction as hex")
    val app = app ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
    val mine = epoch
    if (!connection.returned.contains(Bytes.hex(bytes))) {
        approve(
            document, "Submit a transaction",
            listOf(
                "${document.origin} asks to submit a transaction of ${int(bytes.size)} bytes that this wallet did not build for it.",
                "The wallet cannot show what it does; submit it only if you trust this page.",
            ),
        )
    }
    stillCurrent(mine)
    val node = trimmingSpacesAndNewlines(app.config.node)
    if (node.isEmpty()) throw ConnectorError(ConnectorErrorCode.internalError, "no node is set to submit to")
    val hash = runCatching { transactionHash(proved = bytes) }.getOrNull()
    val held = try {
        app.model.inLine { w -> w.currentState(version = 0, scanSetup = null).view.sent.firstOrNull { it.hash == hash } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
    try {
        // Plain `ws://` to a node that is not local is refused before anything is sent (iOS's App Transport Security).
        plainTextRefusal(node)?.let { throw umbra.wallet.WalletError(it) }
        val submission = withNode(node, answerWithin = 20.0) { n, answered ->
            // Checked again right before the bytes go: the document, the session and the wallet may have ended while the
            // wallet's queue or the node's connection made this wait.
            stillAllowed(mine, connection)
            PsClientNode.submit(n, bytes, answered)
        }
        if (held != null) {
            val record = held.copy(
                status = if (submission.finalized != null) SentStatus.finalized else if (submission.inBlock != null) SentStatus.inBlock else SentStatus.submitted,
                inBlock = submission.inBlock?.let { SentBlock(hash = it.hash, height = it.height) },
                finalized = submission.finalized?.let { SentBlock(hash = it.hash, height = it.height) },
                toInBlockMs = submission.toInBlockMs,
                toFinalizedMs = submission.toFinalizedMs,
            )
            keepOnConnectionWallet(record, connection)
        }
        return PageValue.undefined
    } catch (e: CancellationException) {
        throw e
    } catch (e: ConnectorError) {
        throw e
    } catch (e: Exception) {
        // A refusal leaves what the transaction holds held, as the web wallet does: the page still has the bytes and may
        // submit them again, so its coins are free only once a sync sees them spent or the chain can no longer take it.
        // A failed lookup of its block, or no block in time, is taken by its type before its words: not a refusal.
        val reason = clause(connectorReason(e))
        if (submissionRefused(e)) throw ConnectorError(ConnectorErrorCode.invalidRequest, reason)
        throw ConnectorError(ConnectorErrorCode.internalError, reason)
    }
}

// Shared steps.

/** The bytes a connection's call handed back: `submitTransaction` sends them without an approval. */
private fun DappSession.returned(connection: DappConnection, transaction: ByteArray) {
    val current = this.connection
    if (current?.id == connection.id) this.connection = current.copy(returned = current.returned + Bytes.hex(transaction))
}

/** Not while the Send sheet sends a transfer: both would draw on the same coins and Dust. */
private fun DappSession.refuseWhileSending() {
    if (transfer?.running == true) {
        throw ConnectorError(ConnectorErrorCode.internalError, "the wallet is sending a transfer from its Send sheet: ask again when it ends")
    }
}

/**
 * Proves `unproved` with the app's prover after the requests before it, in the app or at Config's proof server; the
 * result is dropped if the document ended meanwhile.
 */
private suspend fun DappSession.proveForDapp(
    unproved: UnprovedTransaction,
    label: String,
    proofs: Int,
    mine: Int,
    prover: ProverModel,
): Pair<ByteArray, String> {
    val server = proofServer()
    val id = if (unproved is DraftedDappBalance) {
        prover.proveForDapp(unproved, label = label, proofs = proofs, server = server)
    } else {
        prover.proveTransfer(unproved, label = label, proofs = proofs, server = server?.base)
    }
    proving.add(id)
    val ended = prover.ended(id)
    proving.remove(id)
    stillCurrent(mine)
    val proved = ended?.proved
    val hash = ended?.hash
    if (ended == null || ended.state != ProvingState.done || proved == null || hash == null) {
        // At a proof server, the page is not given the server's own words or its address.
        throw ConnectorError(
            ConnectorErrorCode.internalError,
            if (server != null) {
                "the proof server did not prove it; nothing was handed back"
            } else {
                "the proof failed: ${clause(ended?.error ?: "the prover gave no result")}; nothing was handed back"
            },
        )
    }
    return Pair(proved, hash)
}

/**
 * Clears a draft away from the main thread: while a proof in the app reads it, its lock is the prover's until the proof
 * ends, and a call ended during the proof (the modal closed) must not hold the main thread that long. It is cleared once
 * the proof lets it go.
 */
private fun clearAside(draft: UnprovedTransaction) {
    Dispatchers.IO.asExecutor().execute { draft.clear() }
}

/**
 * Holds what a transaction handed back spends: its record kept, then its coins and Dust chains marked with its hash (in
 * that order: marks that no record names would stay until a Full Sync). Nothing is held for a document that ended while
 * this waited on the wallet's queue. One that ends between the hold and the reply keeps it held until the
 * transaction's limit, as one never submitted.
 */
private suspend fun DappSession.hold(record: SentTransfer, mine: Int) {
    val app = app ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
    stillCurrent(mine)
    val life = life
    try {
        app.model.inLine { w ->
            if (life.ended) throw ConnectorError(ConnectorErrorCode.disconnected, DappSession.moved)
            w.record(record)
            w.markSent(record.hash, positions = record.positions, outputs = emptyList(), chains = record.feeChains ?: emptyList())
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ConnectorError) {
        throw e
    } catch (e: Exception) {
        throw ConnectorError(ConnectorErrorCode.internalError, "what the transaction spends could not be held: ${clause(connectorReason(e))}")
    }
    scope.launch { showChanges() }
    stillCurrent(mine)
}

/** Keeps a record's news (the node's answer) on the connection's wallet only: not on a wallet opened since. */
private suspend fun DappSession.keepOnConnectionWallet(record: SentTransfer, connection: DappConnection) {
    val app = app ?: return
    val walletId = connection.walletId
    val network = connection.network
    try {
        app.model.inLine { w ->
            val view = w.currentState(version = 0, scanSetup = null).view
            if (view.walletId == walletId && view.network == network) w.record(record)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The wallet closed or could not keep it: the record stays as it was.
    }
    showChanges()
}

/**
 * The wallet's screens show what a call changed (a hold, a record), as after a transfer of the Send sheet; not once
 * the wallet closed.
 */
private suspend fun DappSession.showChanges() {
    val app = app ?: return
    if (app.state == null) return
    val next = try {
        app.model.handle(WalletRequest.view)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } ?: return
    if (app.state == null) return
    app.take(next)
}

/**
 * An entry point as an approval shows it: its name, or the hex of its bytes (`0x…`) when the name holds a character
 * that is not shown as itself (a control, format or line-breaking character), which could change how the approval
 * reads.
 */
fun entryPointText(name: String): String {
    val hidden = setOf(
        Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE,
        Character.PRIVATE_USE, Character.UNASSIGNED,
    ).map { it.toInt() }.toSet()
    if (name.isEmpty()) return name
    var i = 0
    var shows = true
    while (i < name.length) {
        val c = name.codePointAt(i)
        if (Character.getType(c) in hidden) shows = false
        i += Character.charCount(c)
    }
    return if (shows) name else "0x" + Bytes.hex(name.encodeToByteArray())
}

/** A transaction's hex as the web wallet takes it, `0x` or not; null for text that is not whole bytes of hex. */
fun transactionHex(text: String): ByteArray? {
    val digits = if (text.startsWith("0x")) text.drop(2) else text
    if (digits.isEmpty() || digits.length % 2 != 0 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    return runCatching { Bytes.fromHex(digits.lowercase()) }.getOrNull()
}

/** The node's submission, reached under a name of its own (the session's method has the same name). */
object PsClientNode {
    suspend fun submit(node: NodeConnection, bytes: ByteArray, answered: () -> Unit): Submission =
        submitTransaction(node, transaction = bytes, onStatus = { answered() })
}
