// A dApp's circuits (spec 00104, Part 4), as the web wallet's `getProvingProvider`, `check` and `prove` answer them
// (`src/connector/service.ts`): a proving provider stands for the page's key material provider; `check` and `prove`
// ask the page, through it, for the pieces of a key location the document does not hold yet (the ZKIR to check; the
// ZKIR, the prover key and the verifier key to prove), once per document, and keep them in memory for that document
// alone. The Rust library checks and proves with them (`checkCircuit`, `proveCircuit`; ZKIR v2 or v3 by its header),
// with the parameters of the circuit's size fetched from Config's material source when the device lacks them and
// checked by hash (`parametersFile`).
//
// The page's material is never used for the wallet's own circuits: for one of the wallet's key locations nothing is
// asked of the page and the wallet's own material is used, and the library refuses page material for them. The
// wallet's unproved transactions never pass through here. Limits: the library's on a circuit's rows and each piece's
// size, 64 MiB of a page's material held at once, 4 of a page's circuits worked on at a time, and the memory a proof of
// the circuit's size needs. A piece's size is checked in the page before it crosses, one ask at a time, so a piece
// over the limits is refused with its size before the app holds any of it.
//
// With Config's Prover at a proof server (Decision 1), the checks and proofs are made there, and neither the wallet's
// material nor a circuit's parameters are read or fetched: a check posts the library's `circuitCheckBody` to the
// server's `/check` and reads its answer (`circuitCheckAnswer`); a proof posts `circuitProveBody` (the page's ZKIR and
// keys in it for the page's circuits, none for the wallet's, which the server holds) to its `/prove` through the
// prover's queue, as the server's request, and reads the answer (`circuitProofAnswer`, not verified here: the node
// verifies the call). The page is asked for the same pieces either way. A failure at the server reaches the page in
// fixed words, without the server's own text or its address (a proof's stays in the Prover section).
//
// Where the iOS app asks the page with `callAsyncJavaScript`, this one posts an ask through the document's reply proxy
// and waits for its answer through the bridge object (`DappSession.askPage`); the memory a proof needs is the figure the
// app gives Android (`proofNeededMemory`), where the iOS app uses `Prover.neededMemory`; plain `http://` to a material
// source that is not local is refused before a download, as the Prover section's download refuses it; and the proof
// server is Android's own, as the web wallet's (the iOS app proves on the device only).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/DappCircuits.swift.

package umbra.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import umbra.wallet.ConnectorAPI
import umbra.wallet.ConnectorCall
import umbra.wallet.ConnectorError
import umbra.wallet.ConnectorErrorCode
import umbra.wallet.PageValue
import umbra.wallet.ProofServer
import umbra.wallet.Prover
import umbra.wallet.ProvingState
import umbra.wallet.UnprovedTransaction
import umbra.wallet.WalletError
import uniffi.ps_client.CircuitMaterial
import uniffi.ps_client.ProvingMaterial
import uniffi.ps_client.checkCircuit
import uniffi.ps_client.circuitCheckAnswer
import uniffi.ps_client.circuitCheckBody
import uniffi.ps_client.circuitLimits
import uniffi.ps_client.circuitProofAnswer
import uniffi.ps_client.circuitProveBody
import uniffi.ps_client.circuitRows
import uniffi.ps_client.isWalletCircuit
import uniffi.ps_client.parametersFile
import uniffi.ps_client.proveCircuit
import java.util.Base64
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The most of a page's key material a document holds at once. */
const val dappMaterialLimit = 64 shl 20

/** The most of a page's circuits checked or proved at once. */
const val dappCircuitsAtOnce = 4

/** The pieces of key material, as the refusals name them. */
private val pieceNames = mapOf("getZKIR" to "ZKIR", "getProverKey" to "prover key", "getVerifierKey" to "verifier key")

/** A preimage the page gave, handed to the prover as its request's bytes. */
class PageBytes(bytes: ByteArray) : UnprovedTransaction {
    private var bytes: ByteArray = bytes
    private val lock = ReentrantLock()

    override fun <T> withTransaction(body: (ByteArray) -> T): T = lock.withLock {
        if (bytes.isEmpty()) throw WalletError("the preimage was cleared")
        body(bytes)
    }

    override fun clear() {
        lock.withLock { bytes = ByteArray(0) }
    }
}

/** A check's or a proof's arguments, checked: the proving provider is one this document got. */
private class CircuitCall(val provider: String, val preimage: ByteArray, val location: String)

/** A proving provider standing for the page's key material provider: its handle. No approval: it reveals nothing. */
fun DappSession.getProvingProvider(call: ConnectorCall): PageValue {
    val handle = call.arg(0)["keyMaterial"]?.string
    if (handle == null || !ConnectorAPI.isHandle(handle)) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "a key material handle must be a short text")
    }
    val provider = "pp-$nextProvider"
    nextProvider += 1
    providers[provider] = handle
    return PageValue.`object`(mapOf("provingProvider" to PageValue.string(provider)))
}

/** The transcript checks of a proof's input: one entry per transcript operation, from the circuit's ZKIR. */
suspend fun DappSession.check(call: ConnectorCall, connection: DappConnection): PageValue {
    val c = circuitCall(call)
    val mine = epoch
    takeCircuitTurn()
    try {
        val server = proofServer()
        val own = isWalletCircuit(keyLocation = c.location)
        val ir: ByteArray? = if (own) null else piece(c, "getZKIR", mine)
        val checked: List<ULong?> = try {
            if (server != null) {
                checkAt(server, c, ir)
            } else if (own) {
                // The wallet's own material, cached by the prover: not closed here.
                val material = walletMaterial()
                withContext(Dispatchers.Default) { checkCircuit(preimage = c.preimage, keyLocation = c.location, ir = ir, material = material) }
            } else {
                ProvingMaterial(emptyList()).use { material ->
                    withContext(Dispatchers.Default) { checkCircuit(preimage = c.preimage, keyLocation = c.location, ir = ir, material = material) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConnectorError) {
            throw e
        } catch (e: Exception) {
            throw ConnectorError(ConnectorErrorCode.invalidRequest, clause(Prover.reason(e)))
        }
        stillCurrent(mine)
        return PageValue.array(checked.map { n -> n?.let { PageValue.bigint(it.toString()) } ?: PageValue.undefined })
    } finally {
        giveCircuitTurn(mine)
    }
}

/** A proof of any key location, as the ledger's tagged `proof`; `overwriteBindingInput` is a bigint or absent. */
suspend fun DappSession.prove(call: ConnectorCall, connection: DappConnection): PageValue {
    val c = circuitCall(call)
    val binding: String? = when (val given = call.arg(3)) {
        is PageValue.Undefined -> null
        is PageValue.Bigint -> given.value
        else -> throw ConnectorError(ConnectorErrorCode.invalidRequest, "overwriteBindingInput is a bigint or absent")
    }
    val prover = prover ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
    val mine = epoch
    takeCircuitTurn()
    try {
        val server = proofServer()
        if (server != null) return proveAt(server, c, binding, mine, prover)
        val own = isWalletCircuit(keyLocation = c.location)
        val circuit: CircuitMaterial?
        val material: ProvingMaterial
        val needed: ULong
        if (own) {
            circuit = null
            material = walletMaterial()
            needed = proofNeededMemory
        } else {
            val ir = piece(c, "getZKIR", mine)
            val proverKey = piece(c, "getProverKey", mine)
            val verifierKey = piece(c, "getVerifierKey", mine)
            val rows: UByte = try {
                circuitRows(ir = ir)
            } catch (e: Exception) {
                throw ConnectorError(ConnectorErrorCode.invalidRequest, clause(Prover.reason(e)))
            }
            material = parameters(rows)
            circuit = CircuitMaterial(ir = ir, proverKey = proverKey, verifierKey = verifierKey)
            // The wallet's own proofs (2^15 rows at most) need `proofNeededMemory`; a smaller circuit, less.
            needed = maxOf(64uL shl 20, proofNeededMemory shr (15 - minOf(rows.toInt(), 15)))
        }
        stillCurrent(mine)
        val location = c.location
        // The material stays with the prover's request; a circuit's own parameters are let go with it (their native
        // memory freed when they are collected), never closed while a proof may read them.
        val id = prover.proveForDapp(
            PageBytes(c.preimage), label = "a dApp's circuit $location",
            prove = Prover.ProveFunction { preimage, threads ->
                proveCircuit(
                    preimage = preimage, keyLocation = location, overwriteBindingInput = binding, circuit = circuit, material = material,
                    threads = threads,
                )
            },
            hash = Prover.HashFunction { "" }, neededMemory = needed, proofs = null,
        )
        return proof(id, location, mine, prover, atServer = false)
    } finally {
        giveCircuitTurn(mine)
    }
}

// The steps.

/**
 * The proof of the prover's request `id`, once it ends; dropped for a document that ended meanwhile. A failure at the
 * proof server reaches the page without the server's own words or its address.
 */
private suspend fun DappSession.proof(id: UUID, location: String, mine: Int, prover: ProverModel, atServer: Boolean): PageValue {
    proving.add(id)
    val ended = prover.ended(id)
    proving.remove(id)
    stillCurrent(mine)
    val proof = ended?.proved
    if (ended == null || ended.state != ProvingState.done || proof == null) {
        throw ConnectorError(
            ConnectorErrorCode.internalError,
            if (atServer) "the proof server did not prove $location" else "the proof of $location failed: ${clause(ended?.error ?: "the prover gave no result")}",
        )
    }
    return PageValue.bytes(proof)
}

/**
 * The proof server Config's Prover sets (Decision 1), for a dApp's checks and proofs, or null to make them in the app; its
 * address refused as a transfer's is (`TransferModel`): one that is not `http://` or `https://`, or plain `http://` to
 * an address that is not local.
 */
internal fun DappSession.proofServer(): ProofServer? {
    val app = app ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
    val base = app.config.proofServerInUse ?: return null
    val url = ProofServer.proveUrl(base)
    if (url == null || plainTextRefusal(url.toString()) != null) {
        // The page is not given the address.
        throw ConnectorError(
            ConnectorErrorCode.internalError,
            "the proof server Config sets cannot be used: its address is neither https:// nor plain http:// to a local address",
        )
    }
    return ProofServer(base)
}

/**
 * A check at the proof server: the library's body for it (the page's ZKIR in it for the page's circuits) posted to the
 * server's `/check`, and its answer read. The body is zeroed once the request has ended; a document that ends meanwhile
 * cancels its call, and with it the request.
 */
private suspend fun DappSession.checkAt(server: ProofServer, c: CircuitCall, ir: ByteArray?): List<ULong?> {
    // A refusal of the page's own input is the library's, as in the app.
    val body = withContext(Dispatchers.Default) { circuitCheckBody(preimage = c.preimage, keyLocation = c.location, ir = ir) }
    try {
        val answer = try {
            runInterruptible(Dispatchers.IO) { server.check(body, c.location) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Unreachable, its refusal, or cancelled: the page is not given the server's words or its address.
            throw ConnectorError(ConnectorErrorCode.internalError, "the proof server did not check ${c.location}")
        }
        return try {
            circuitCheckAnswer(answer)
        } catch (e: Exception) {
            throw ConnectorError(ConnectorErrorCode.internalError, "the proof server's answer for ${c.location} is not a check's")
        }
    } finally {
        body.fill(0)
    }
}

/**
 * A proof at the proof server, as the server's request in the prover's queue (no memory rule; a cancellation cancels the
 * request): the library's body for it (the page's ZKIR, prover key and verifier key in it for the page's circuits, none
 * for the wallet's) posted to the server's `/prove`, and its answer read as the ledger's tagged proof.
 */
private suspend fun DappSession.proveAt(server: ProofServer, c: CircuitCall, binding: String?, mine: Int, prover: ProverModel): PageValue {
    val circuit: CircuitMaterial? = if (isWalletCircuit(keyLocation = c.location)) {
        null
    } else {
        CircuitMaterial(ir = piece(c, "getZKIR", mine), proverKey = piece(c, "getProverKey", mine), verifierKey = piece(c, "getVerifierKey", mine))
    }
    stillCurrent(mine)
    val location = c.location
    val id = prover.proveForDapp(
        PageBytes(c.preimage), label = "a dApp's circuit $location",
        prove = Prover.ProveFunction { preimage, _ ->
            val body = circuitProveBody(preimage = preimage, keyLocation = location, overwriteBindingInput = binding, circuit = circuit)
            try {
                circuitProofAnswer(answer = server.proveBodies(listOf(body), listOf(location)).single(), keyLocation = location)
            } finally {
                body.fill(0)
            }
        },
        hash = Prover.HashFunction { "" }, proofs = null, server = server,
    )
    return proof(id, location, mine, prover, atServer = true)
}

/** A check's or a proof's arguments, checked: the proving provider is one this document got. */
private fun DappSession.circuitCall(call: ConnectorCall): CircuitCall {
    val given = call.arg(0)
    val provider = given.string
    if (provider == null || providers[provider] == null) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "${given.text} is not a proving provider this page got from the wallet")
    }
    val preimage = call.arg(1).bytes
        ?: throw ConnectorError(ConnectorErrorCode.invalidRequest, "a proof's input is a serialized preimage, a Uint8Array")
    val location = call.arg(2).string
    if (location.isNullOrEmpty()) throw ConnectorError(ConnectorErrorCode.invalidRequest, "a key location is a text")
    val limit = circuitLimits().preimageBytes
    if (preimage.size.toULong() > limit) {
        throw ConnectorError(
            ConnectorErrorCode.invalidRequest,
            "the preimage for $location is ${int(preimage.size)} bytes, over the wallet's limit of ${int(limit.toLong())}",
        )
    }
    return CircuitCall(provider, preimage, location)
}

private fun DappSession.takeCircuitTurn() {
    if (circuitsOutstanding >= dappCircuitsAtOnce) {
        throw ConnectorError(
            ConnectorErrorCode.invalidRequest,
            "the wallet works on at most $dappCircuitsAtOnce of a page's circuits at a time: ask again when one ends",
        )
    }
    circuitsOutstanding += 1
}

private fun DappSession.giveCircuitTurn(mine: Int) {
    // A document that ended counted its circuits from zero again.
    if (mine == epoch) circuitsOutstanding = maxOf(0, circuitsOutstanding - 1)
}

/** The wallet's own proving material, for one of its own key locations. */
private fun DappSession.walletMaterial(): ProvingMaterial {
    val prover = prover ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
    try {
        return prover.walletMaterial()
    } catch (e: Exception) {
        throw ConnectorError(ConnectorErrorCode.internalError, clause(Prover.reason(e)))
    }
}

/** A piece of the page's key material for a key location: asked of the page once per document, kept for it alone. */
private suspend fun DappSession.piece(c: CircuitCall, piece: String, mine: Int): ByteArray {
    val key = "${c.provider}\n${c.location}\n$piece"
    material[key]?.let { return it }
    val task: Deferred<ByteArray> = materialAsked[key] ?: run {
        val handle = providers[c.provider] ?: ""
        val location = c.location
        scope.async { fetch(key = key, handle = handle, piece = piece, location = location, mine = mine) }.also { materialAsked[key] = it }
    }
    val bytes = try {
        task.await()
    } catch (e: Exception) {
        if (mine == epoch && materialAsked[key] === task) materialAsked.remove(key)
        throw e
    }
    stillCurrent(mine)
    materialAsked.remove(key)
    return bytes
}

/**
 * Asks the page for a piece in this document's turn and keeps it: the page refuses to send one over the room the limits
 * leave (the piece's own limit, and what the document holds already), and says its size.
 */
private suspend fun DappSession.fetch(key: String, handle: String, piece: String, location: String, mine: Int): ByteArray {
    val turn = asking.take()
    try {
        stillCurrent(mine)
        material[key]?.let { return it }
        val limits = circuitLimits()
        val limit = (if (piece == "getZKIR") limits.irBytes else if (piece == "getProverKey") limits.proverKeyBytes else limits.verifierKeyBytes).toInt()
        val name = pieceNames[piece] ?: piece
        val held = material.values.sumOf { it.size }
        val over = { size: Int ->
            if (size > limit) {
                ConnectorError(ConnectorErrorCode.invalidRequest, "the dApp's $name for $location is ${int(size)} bytes, over the wallet's limit of ${int(limit)}")
            } else {
                ConnectorError(
                    ConnectorErrorCode.invalidRequest,
                    "the dApp's key material held for this page would pass the wallet's limit of ${int(dappMaterialLimit)} bytes " +
                        "with the $name for $location (${int(size)} bytes)",
                )
            }
        }
        val bytes = ask(handle = handle, piece = piece, location = location, max = maxOf(0, minOf(limit, dappMaterialLimit - held)), over = over)
        stillCurrent(mine)
        material[key] = bytes
        return bytes
    } finally {
        asking.give(turn)
    }
}

/**
 * Asks the page's key material provider through the bridge, with this document's token. The script sends no piece over
 * `max` bytes, only its size, which `over` turns into the refusal.
 */
private suspend fun DappSession.ask(handle: String, piece: String, location: String, max: Int, over: (Int) -> ConnectorError): ByteArray {
    val name = pieceNames[piece] ?: piece
    val reply = try {
        askPage(handle = handle, piece = piece, location = location, max = max)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ConnectorError) {
        throw e
    } catch (e: Exception) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "the dApp's key material provider gave no $name for $location: ${e.message ?: e.javaClass.simpleName}")
    }
    if (reply.members == null) {
        throw ConnectorError(ConnectorErrorCode.invalidRequest, "the dApp's key material provider gave no $name for $location: no answer")
    }
    reply["size"]?.int?.let { throw over(it.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()) }
    val text = reply["bytes"]?.string
    if (reply["ok"]?.bool != true || text == null) {
        throw ConnectorError(
            ConnectorErrorCode.invalidRequest,
            "the dApp's key material provider gave no $name for $location: ${reply["reason"]?.string ?: "no bytes"}",
        )
    }
    // Base64 of `max` bytes at most, before it is decoded.
    val length = utf8Length(text)
    if (length > (max.toLong() + 2) / 3 * 4) throw over((length / 4 * 3).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    val bytes = (if (text.length % 4 == 0) runCatching { Base64.getDecoder().decode(text) }.getOrNull() else null)
        ?: throw ConnectorError(ConnectorErrorCode.invalidRequest, "the dApp's key material provider gave no $name for $location: its bytes do not read")
    if (bytes.size > max) throw over(bytes.size)
    return bytes
}

/** The bytes of `text` in UTF-8, counted without making them. */
private fun utf8Length(text: String): Long {
    var n = 0L
    var i = 0
    while (i < text.length) {
        val c = text.codePointAt(i)
        n += when {
            c < 0x80 -> 1
            c < 0x800 -> 2
            c < 0x10000 -> 3
            else -> 4
        }
        i += Character.charCount(c)
    }
    return n
}

/**
 * The parameters of a circuit of 2^`rows` rows, from this device or downloaded from Config's material source and
 * checked by hash; one at a time, since the files share a folder and its record of where each came from.
 */
private suspend fun DappSession.parameters(rows: UByte): ProvingMaterial {
    val source = app?.config?.materialSource ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
    val turn = DappSession.parametersTurn.take()
    try {
        val file = parametersFile(rows = rows)
        val store = AppFolders.circuitParameters(file)
        if (!store.complete) {
            plainTextRefusal(source)?.let { throw WalletError(it) }
            store.download(from = source)
        }
        return withContext(Dispatchers.Default) { store.material() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw ConnectorError(ConnectorErrorCode.internalError, "the parameters of a circuit of 2^$rows rows could not be had: ${clause(Prover.reason(e))}")
    } finally {
        DappSession.parametersTurn.give(turn)
    }
}
