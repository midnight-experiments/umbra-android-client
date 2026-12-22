// An unshielded transfer (NIGHT or another unshielded token) from what the wallet holds of its unshielded outputs, up to
// the unproved transaction: the web wallet's `draftTransfer` for a transfer of kind "unshielded" (`src/send/transfer.ts`
// and `src/send/unshielded.ts`, `umbra-web-client` 3573ee0). Kotlin gathers what the transfer takes, all of it public
// (`unshieldedTransferInputs`); the Rust library's `draftUnshieldedTransfer` chooses the outputs, builds the intent,
// signs each input with the wallet's unshielded key, pays the fee from an intent of its own and gives the transfer's
// figures (`UnshieldedTransferReview`).
//
// 1. **Outputs**: the rows of the token type that are unspent and not marked by a transfer already sent
//    (`UnshieldedWallet.spendable`), in the order held, and the height they are synced to. The library spends the
//    smallest that holds the amount, else the largest first; `chooseOutputs` makes the same choice for the Send form's
//    review, before the draft.
// 2. **Fee in Dust**: as for a shielded transfer (`Transfer.kt`): every chain that can pay now, each with its coin
//    and its two paths, their one declared time checked against the grace period with a minute in hand; the ledger
//    parameters the last sync read. The library chooses which chains pay (spec 00105, F1).
// 3. **The transaction**: `draftUnshieldedTransfer` of the Rust library; each output its review says it spends is then
//    checked to be one of the rows given, once, with its value.
//
// After the proofs the app checks the finished transaction as the web wallet does before a submission: the Rust
// library's `checkWellFormed`, against a blank ledger state that holds the parameters in force, with balancing,
// signatures and limits enforced (`Sending.kt`). A NIGHT transfer of several outputs can cost more to dismiss than
// the ledger allows: the Rust library's draft refuses it before any proof, with any amount one transfer can send
// (spec 00099, decision 3), and that check stays as the last guard.
//
// **The unproved transaction is a secret**: its Dust spend's proof inputs hold the Dust secret key.
// `DraftedUnshieldedTransfer` holds its bytes as `DraftedTransfer` holds a shielded transfer's: for the prover only,
// inside a closure, never written to storage or a log, zeroed when cleared, when a check of the draft fails, or when the
// holder is collected without having been cleared. The copies the bindings make on the way (the Rust side's buffer,
// freed after Kotlin copies it) are freed without being zeroed, as a shielded draft's are. Nothing is proved or sent
// here. Its one proof, the Dust spend's, is made where the caller's prover request says, as a shielded transfer's are:
// in the app, or at the proof server Config names (`Prover.submit`'s `server`, Android's own).
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/UnshieldedTransfer.swift`.

package umbra.wallet

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import umbra.client.Bytes
import umbra.client.JSONValue
import uniffi.ps_client.DustFee
import uniffi.ps_client.SpendableOutput
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.UnshieldedSpend
import uniffi.ps_client.UnshieldedTransferDraft
import uniffi.ps_client.UnshieldedTransferReview
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.draftUnshieldedTransfer as bindingsDraftUnshieldedTransfer

/**
 * An unshielded output with what the output choice reads: its value in base units (decimal), the height that made it,
 * its number among its intent's outputs. The wallet's rows and the screens' output rows both are: Kotlin cannot add the
 * interface to `UnshieldedRow` and `UnshieldedOutputView` from here (the Swift's `extension UnshieldedRow:
 * ValuedOutput {}`), so `chooseOutputs` takes each of them in an overload of its own.
 */
interface ValuedOutput {
    val intentHash: String
    val outputNo: Long

    /** Base units, decimal. */
    val value: String
    val height: Long
}

/**
 * The outputs that pay `amount` (base units, decimal), as the Rust library's `draftUnshieldedTransfer` and the web
 * wallet's `chooseOutputs` take them: the smallest one that holds it, or, when none does, the largest first until they
 * do. Outputs of the same value are ordered by height, then by number, then as given. Throws, in the library's words,
 * for an amount that is not positive or that the outputs do not hold.
 */
fun <Output : ValuedOutput> chooseOutputs(outputs: List<Output>, amount: String): List<Output> =
    choose(outputs, amount, value = { it.value }, height = { it.height }, outputNo = { it.outputNo })

/** `chooseOutputs` of the wallet's rows. */
@JvmName("chooseUnshieldedRows")
fun chooseOutputs(outputs: List<UnshieldedRow>, amount: String): List<UnshieldedRow> =
    choose(outputs, amount, value = { it.value }, height = { it.height }, outputNo = { it.outputNo })

/** `chooseOutputs` of the screens' output rows. */
@JvmName("chooseUnshieldedOutputViews")
fun chooseOutputs(outputs: List<UnshieldedOutputView>, amount: String): List<UnshieldedOutputView> =
    choose(outputs, amount, value = { it.value }, height = { it.height }, outputNo = { it.outputNo })

private fun <Output> choose(
    outputs: List<Output>,
    amount: String,
    value: (Output) -> String,
    height: (Output) -> Long,
    outputNo: (Output) -> Long,
): List<Output> {
    if (!isDecimal(amount) || compareDecimal(amount, "0") <= 0) throw WalletError("the amount must be positive")
    // A stable sort, as the library's and the web wallet's: equal outputs keep the order given.
    val byValue = outputs.withIndex().sortedWith { a, b ->
        val c = compareDecimal(value(a.value), value(b.value))
        when {
            c != 0 -> c
            height(a.value) != height(b.value) -> height(a.value).compareTo(height(b.value))
            outputNo(a.value) != outputNo(b.value) -> outputNo(a.value).compareTo(outputNo(b.value))
            else -> a.index.compareTo(b.index)
        }
    }.map { it.value }
    byValue.firstOrNull { compareDecimal(value(it), amount) >= 0 }?.let { return listOf(it) }
    val chosen = ArrayList<Output>()
    var sum = "0"
    for (output in byValue.asReversed()) {
        chosen.add(output)
        sum = addDecimal(sum, value(output))
        if (compareDecimal(sum, amount) >= 0) return chosen.toList()
    }
    throw WalletError("the outputs that can be spent now hold $sum, less than $amount")
}

/**
 * What an unshielded transfer takes, all of it public: the request, the rows it may spend and the height they are
 * synced to, the chains that can pay and their paths, the ledger parameters and the time. What the Rust library's
 * `draftUnshieldedTransfer` is given.
 */
class UnshieldedTransferInputs(
    val network: String,
    /** The genesis of the chain the Dust state was synced from (its manifest's): what the node is checked against. */
    val genesis: String,
    val request: TransferRequest,
    /** The rows of the token type that can be spent now (unspent, not marked by a transfer sent), in the order held. */
    val outputs: List<UnshieldedRow>,
    /** The same rows and the height they are synced to, as `draftUnshieldedTransfer` takes them. */
    val unshielded: UnshieldedSpend,
    /**
     * The chains that can pay, in ascending generation index, each with its value at the declared time; and, in the
     * same order, each one's coin with both paths and roots. The draft's review names those that pay (`feeChains`).
     */
    val feeChains: List<FeeChain>,
    val dust: List<DustFee>,
    /**
     * Until when the chain takes the Dust spends: their declared time plus the grace period, seconds since 1970. The
     * transfer's own limit (`UnshieldedTransferReview.goodUntil`) is the earlier of this and its intent's time to live.
     */
    val dustGoodUntil: ULong,
    /** The ledger parameters in force, the ledger's tagged serialization (the core's parameters route). */
    val ledgerParameters: ByteArray,
    /** Seconds since 1970; the intent is valid for 30 minutes from it. */
    val now: ULong,
)

/**
 * What an unshielded transfer of `request` takes from the wallet's last read of its unshielded outputs and its last
 * sync, at `now` (seconds since 1970): the web wallet's checks before it drafts one. `parameters` is the core's
 * parameters route as the last sync read it. `unshielded` is null for a wallet that does not read its unshielded tokens:
 * one opened from a Zswap seed (no unshielded key), or one whose reading of them is off. Throws the first refusal.
 */
fun unshieldedTransferInputs(
    keys: WalletKeys,
    unshielded: UnshieldedWallet?,
    dust: DustWallet?,
    network: String,
    parameters: JSONValue?,
    request: TransferRequest,
    now: ULong,
): UnshieldedTransferInputs {
    val hex = parameters?.get("parameters")?.string ?: throw WalletError("the server gave no ledger parameters: the fee cannot be priced")
    if (dust == null) throw WalletError("the wallet has no Dust key: it cannot pay a fee")
    val half = unshielded
    if (half == null) {
        if (keys.addresses(network = network).unshielded == null) {
            throw WalletError("the wallet has no unshielded key: it was opened from a Zswap seed")
        }
        throw WalletError("this wallet does not read its unshielded tokens: their reading must be turned on before one is sent")
    }
    // The web wallet's checks of the half: served, read without a failure since, read at all.
    if (half.served == false) {
        throw WalletError("the server does not serve unshielded tokens (mod-unshielded): the wallet cannot tell which outputs are unspent")
    }
    half.problem?.let { throw WalletError("the unshielded outputs could not be read: $it") }
    val height = half.state.height ?: throw WalletError("the wallet's unshielded outputs are not synced yet")
    val dustManifest = dust.state.manifest ?: throw WalletError("the wallet has not synced yet")

    // The outputs, in the order held: the library chooses among them.
    val rows = half.spendable(type = Bytes.hex(request.tokenType)).map { it.row }
    val spend = UnshieldedSpend(
        outputs = rows.map { row ->
            // The routes give numbers up to 2^53 - 1; the ledger's are 32 bits.
            if (row.outputNo < 0 || row.outputNo > UInt.MAX_VALUE.toLong()) {
                throw WalletError("the server gave the output ${row.key} a number the ledger does not hold")
            }
            SpendableOutput(
                intentHash = Bytes.fromHex(row.intentHash, length = 32), outputNo = row.outputNo.toUInt(),
                tokenType = Bytes.fromHex(row.tokenType, length = 32), value = row.value, height = row.height.toULong(),
            )
        },
        height = height.toULong(),
    )

    // The fee: every Dust chain that can pay now, as a shielded transfer's; the library chooses among them.
    val pool = feeChains(keys = keys, wallet = dust)
    val first = pool.firstOrNull()
        ?: throw WalletError("no Dust coin of this wallet can pay a fee now: it holds none, or each pays a transfer already sent")
    val grace = dustManifest.parameters?.dustGracePeriodSeconds ?: throw WalletError("the mod-dust manifest has no Dust parameters")
    // Checked, as the Swift's `addingReportingOverflow`: a grace period past any time is refused, not wrapped round.
    if (grace > ULong.MAX_VALUE - first.ctime) throw WalletError("the mod-dust manifest's grace period, $grace s, is beyond what a time holds")
    val goodUntil = first.ctime + grace
    // A minute in hand for the proof and the block.
    if (now > goodUntil || goodUntil - now < 60uL) {
        throw WalletError(
            "the Dust paths are of ${isoString(milliseconds = first.ctime.toLong() * 1000)}, too old for the chain to take a spend dated then: sync again",
        )
    }
    val fees = dustFees(keys = keys, wallet = dust, pool = pool)
    val ledgerParameters = Bytes.fromHex(if (hex.startsWith("0x")) hex.drop(2) else hex)
    return UnshieldedTransferInputs(
        // A copy: the bindings' request is mutable, and the draft must take the request these inputs were made for.
        network = network, genesis = dustManifest.genesis, request = request.copy(tokenType = request.tokenType.copyOf()), outputs = rows, unshielded = spend, feeChains = pool, dust = fees,
        dustGoodUntil = goodUntil, ledgerParameters = ledgerParameters, now = now,
    )
}

/**
 * The unproved transaction of an unshielded transfer and its figures. The transaction's bytes are a secret (see the
 * file's description): they are reached only inside `withTransaction`, and zeroed by `clear()`, or when this is
 * collected without having been cleared (the Swift's `deinit`).
 */
class DraftedUnshieldedTransfer internal constructor(
    /** The public figures: the outputs spent, the payment and the change, the fee and the chains that pay it, the limits. */
    val review: UnshieldedTransferReview,
    /** What the transfer was built from, all public. */
    val inputs: UnshieldedTransferInputs,
    transaction: ByteArray,
) : UnprovedTransaction {
    /** The transaction's length in bytes, kept after it is cleared. */
    val size: Long = transaction.size.toLong()
    private var transaction: ByteArray = transaction
    private val lock = ReentrantLock()

    /**
     * The outputs it spends by their names in the wallet ("intent hash/output number", `UnshieldedRow.key`): what is
     * marked once the node takes it.
     */
    val outputKeys: List<String> get() = review.outputs.map { "${Bytes.hex(it.intentHash)}/${it.outputNo}" }

    /**
     * Hands the unproved transaction's bytes to `body` (the prover's bridge), which must not keep, log or store them.
     * Throws once the transaction was cleared.
     */
    override fun <T> withTransaction(body: (ByteArray) -> T): T = lock.withLock {
        if (transaction.isEmpty()) throw WalletError("the unproved transaction was cleared: draft the transfer again")
        body(transaction)
    }

    /** Whether the transaction's bytes are still held. */
    val held: Boolean get() = lock.withLock { transaction.isNotEmpty() }

    /** Zeroes the transaction's bytes and drops them. */
    override fun clear() {
        lock.withLock {
            transaction.fill(0)
            transaction = ByteArray(0)
        }
    }

    /** A holder let go without `clear()` zeroes its bytes when it is collected, as the Swift's `deinit`. */
    @Suppress("ProtectedInFinal", "unused")
    protected fun finalize() {
        clear()
    }
}

/**
 * Builds the unproved transaction of `inputs` with the Rust library (`draftUnshieldedTransfer` of the bindings), then
 * checks that each output its review spends is one of the rows given, once, with the row's value. The secret keys stay
 * in `keys`.
 */
fun draftUnshieldedTransfer(keys: WalletKeys, inputs: UnshieldedTransferInputs): DraftedUnshieldedTransfer {
    val draft = ledgerDraftUnshieldedTransfer(keys, inputs)
    // The bytes move into the holder alone, so that clearing it zeroes the one array that holds them (the bindings' own
    // copies are described in the file's header).
    val transaction = draft.transaction
    draft.transaction = ByteArray(0)
    val drafted = DraftedUnshieldedTransfer(review = draft.review, inputs = inputs, transaction = transaction)
    try {
        val given = HashMap<String, String>()
        for (row in inputs.outputs) given[row.key] = row.value
        val spent = HashSet<String>()
        if (drafted.review.outputs.isEmpty()) throw WalletError("the transaction spends no output")
        for ((key, output) in drafted.outputKeys.zip(drafted.review.outputs)) {
            val value = given[key]
            if (value == null || compareDecimal(value, output.value) != 0 || !spent.add(key)) {
                throw WalletError("the transaction spends the output $key, which is not one of the outputs given once with its value")
            }
        }
    } catch (e: Throwable) {
        drafted.clear()
        throw e
    }
    return drafted
}

/** What an unshielded transfer of `request` takes from this wallet, at `now` (seconds since 1970). */
fun Wallet.unshieldedTransferInputs(request: TransferRequest, now: ULong): UnshieldedTransferInputs =
    umbra.wallet.unshieldedTransferInputs(
        keys = keys, unshielded = unshielded, dust = dust, network = network, parameters = parameters, request = request, now = now,
    )

/** The unproved transaction of an unshielded transfer of `request` from this wallet, at `now` (seconds since 1970). */
fun Wallet.draftUnshielded(request: TransferRequest, now: ULong): DraftedUnshieldedTransfer =
    umbra.wallet.draftUnshieldedTransfer(keys = keys, inputs = unshieldedTransferInputs(request, now = now))

/** The bindings' `draftUnshieldedTransfer`, reached under a name of its own. */
private fun ledgerDraftUnshieldedTransfer(keys: WalletKeys, inputs: UnshieldedTransferInputs): UnshieldedTransferDraft =
    bindingsDraftUnshieldedTransfer(
        keys = keys, unshielded = inputs.unshielded, dust = inputs.dust, networkId = inputs.network, request = inputs.request,
        ledgerParameters = inputs.ledgerParameters.copyOf(), now = inputs.now,
    )
