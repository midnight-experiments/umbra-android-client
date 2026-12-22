// A shielded transfer from what the wallet's last sync holds, up to the unproved transaction: the first step of the
// web wallet's `draftTransfer` (`src/send/transfer.ts`, `umbra-web-client` 3ba6dfb). Kotlin gathers what the transfer
// takes, all of it public (`transferInputs`); the Rust library's `draftTransfer` builds the transaction with the ledger
// crate, as the web wallet builds it with the ledger's package, and gives its figures (`TransferReview`).
//
// 1. **Coins and paths**: the coins of the token that can be spent now (`spendable`), the ones that pay the amount
//    (`chooseCoins`), each one's commitment checked and its path to the last sync's root (`coinPath`).
// 2. **Fee in Dust**: every chain that can pay now (`feeChains`), those worth 0 included, each with its coin and its two
//    paths (`dustFee`), their one declared time checked against the grace period with a minute in hand; the ledger
//    parameters the last sync read. The library chooses which chains pay, as midnight-wallet does (spec 00105, F1).
// 3. **The transaction**: `draftTransfer` of the Rust library; each spend's nullifier is then checked against the coin's.
//
// **The unproved transaction is a secret**: the inputs of its proofs hold the coin secret key and the Dust secret key,
// which the prover needs. `DraftedTransfer` holds its bytes in memory for the prover only, hands them out inside a
// closure, never writes them to storage, a log or the clipboard, and zeroes them when cleared, when a check of the
// draft fails, or when the holder is collected without having been cleared. The copies the bindings make on the way
// (the Rust side's buffer, freed after Kotlin copies it) are freed without being zeroed. Nothing is proved or sent here.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/Transfer.swift`.

package umbra.wallet

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import umbra.client.Bytes
import umbra.client.JSONValue
import umbra.client.MerklePath
import uniffi.ps_client.DustFee
import uniffi.ps_client.ShieldedCoin
import uniffi.ps_client.ShieldedSpend
import uniffi.ps_client.SpendableCoin
import uniffi.ps_client.TransferDraft
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.TransferReview
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.draftTransfer as ledgerDraftTransfer

/**
 * How long the transfer's intent stays valid, 30 minutes, as the web wallet's `INTENT_TTL_MS` (the Rust library adds it
 * to `now`).
 */
const val intentTtlSeconds: ULong = 1800uL

/**
 * What a transfer takes, all of it public: the request, the coins chosen and their paths, the chains that can pay and
 * their paths, the ledger parameters and the time. What the Rust library's `draftTransfer` is given.
 */
class TransferInputs(
    val network: String,
    val request: TransferRequest,
    /** The coins chosen, in the order they are spent (`chooseCoins`). */
    val coins: List<WalletCoin>,
    /** Each one's path to the last sync's root. */
    val paths: List<MerklePath>,
    /** The coins with their paths, the root and its height, as `draftTransfer` takes them. */
    val shielded: ShieldedSpend,
    /**
     * The chains that can pay, in ascending generation index, each with its value at the declared time. The draft's
     * review names those that pay (`feeChains`).
     */
    val feeChains: List<FeeChain>,
    /** In the same order, each one's coin with both paths and roots. */
    val dust: List<DustFee>,
    /** Until when the chain takes the Dust spends: their declared time plus the grace period, seconds since 1970. */
    val goodUntil: ULong,
    /** The ledger parameters in force, the ledger's tagged serialization (the core's parameters route). */
    val ledgerParameters: ByteArray,
    /** Seconds since 1970; the intent is valid for 30 minutes from it. */
    val now: ULong,
)

/**
 * What a transfer takes, from the wallet's last sync: the web wallet's `reviewSend` checks and the steps of
 * `draftTransfer` before the ledger is called. `parameters` is the core's parameters route as the last sync read it.
 * Throws the first refusal, in the web wallet's words.
 */
fun transferInputs(
    keys: WalletKeys,
    shielded: ShieldedWallet,
    dust: DustWallet?,
    network: String,
    parameters: JSONValue?,
    request: TransferRequest,
    now: ULong,
): TransferInputs {
    val hex = parameters?.get("parameters")?.string ?: throw WalletError("the server gave no ledger parameters: the fee cannot be priced")
    if (dust == null) throw WalletError("the wallet has no Dust key: it cannot pay a fee")
    val manifest = shielded.state.manifest
    val dustManifest = dust.state.manifest
    if (manifest == null || dustManifest == null) throw WalletError("the wallet has not synced yet")

    // The coins, their paths.
    val type = Bytes.hex(request.tokenType)
    val coins = chooseCoins(spendable(shielded, type = type), amount = request.amount)
    val paths = ArrayList<MerklePath>()
    val coinPublicKey = keys.coinPublicKey()
    for (coin in coins) {
        val path = coinPath(shielded, coin)
        // As `inputOf`: the coin's fields give its commitment.
        val commitment = RustLibrary.coinCommitment(
            nonce = Bytes.fromHex(coin.nonce, length = 32), type = Bytes.fromHex(coin.type, length = 32), value = coin.value,
            coinPublicKey = coinPublicKey,
        )
        if (Bytes.hex(commitment) != coin.commitment) throw WalletError("the coin at position ${coin.position} does not give its commitment")
        paths.add(path)
    }
    val spend = ShieldedSpend(
        coins = coins.zip(paths).map { (coin, path) ->
            SpendableCoin(
                coin = ShieldedCoin(
                    nonce = runCatching { Bytes.fromHex(coin.nonce, length = 32) }.getOrNull() ?: ByteArray(0), tokenType = request.tokenType,
                    value = coin.value,
                ),
                position = coin.position.toULong(), siblings = path.siblings.map { it.copyOf() },
            )
        },
        root = paths.lastOrNull()?.root?.copyOf() ?: ByteArray(0), height = manifest.height.toULong(),
    )

    // The fee: every Dust chain that can pay now; the library chooses among them.
    val pool = feeChains(keys = keys, wallet = dust)
    val first = pool.firstOrNull()
        ?: throw WalletError("no Dust coin of this wallet can pay a fee now: it holds none, or each pays a transfer already sent")
    val grace = dustManifest.parameters?.dustGracePeriodSeconds ?: throw WalletError("the mod-dust manifest has no Dust parameters")
    // Checked, as the Swift's `+` is: a grace period past any time is refused, not wrapped round. Every chain's paths are
    // of one height: its block time is the spends' declared time.
    if (grace > ULong.MAX_VALUE - first.ctime) throw WalletError("the mod-dust manifest's Dust grace period is out of range")
    val goodUntil = first.ctime + grace
    // A minute in hand for the proofs and the block.
    if (now + 60uL > goodUntil) {
        throw WalletError(
            "the Dust paths are of ${isoString(milliseconds = first.ctime.toLong() * 1000)}, too old for the chain to take a spend dated then: sync again",
        )
    }
    val fees = dustFees(keys = keys, wallet = dust, pool = pool)
    val ledgerParameters = Bytes.fromHex(if (hex.startsWith("0x")) hex.drop(2) else hex)
    return TransferInputs(
        network = network, request = request, coins = coins.toList(), paths = paths.toList(), shielded = spend, feeChains = pool, dust = fees,
        goodUntil = goodUntil, ledgerParameters = ledgerParameters, now = now,
    )
}

/**
 * The unproved transaction of a transfer and its figures. The transaction's bytes are a secret (see the file's
 * description): they are reached only inside `withTransaction`, and zeroed by `clear()`, or when this is collected
 * without having been cleared (the Swift's `deinit`).
 */
class DraftedTransfer internal constructor(
    /** The public figures: the coins spent, the payment and the change, the root, the fee and the chains that pay it. */
    val review: TransferReview,
    /** What the transfer was built from, all public. */
    val inputs: TransferInputs,
    transaction: ByteArray,
) : UnprovedTransaction {
    /** The transaction's length in bytes, kept after it is cleared. */
    val size: Long = transaction.size.toLong()
    private var transaction: ByteArray = transaction
    private val lock = ReentrantLock()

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
 * Builds the unproved transaction of `inputs` with the Rust library (`draftTransfer` of the bindings), then checks,
 * as `inputOf` does, that each spend's nullifier is the coin's. The secret keys stay in `keys`.
 */
fun draftTransfer(keys: WalletKeys, inputs: TransferInputs): DraftedTransfer {
    val draft = ledgerDraft(keys, inputs)
    // The bytes move into the holder alone, so that clearing it zeroes the one array that holds them.
    val transaction = draft.transaction
    draft.transaction = ByteArray(0)
    val drafted = DraftedTransfer(review = draft.review, inputs = inputs, transaction = transaction)
    try {
        if (drafted.review.inputs.size != inputs.coins.size) {
            throw WalletError("the transaction spends ${drafted.review.inputs.size} coins, not the ${inputs.coins.size} chosen")
        }
        for ((coin, input) in inputs.coins.zip(drafted.review.inputs)) {
            if (input.position != coin.position.toULong() || Bytes.hex(input.nullifier) != coin.nullifier) {
                throw WalletError("the spend of position ${coin.position} does not give the coin's nullifier")
            }
        }
    } catch (e: Throwable) {
        drafted.clear()
        throw e
    }
    return drafted
}

/** What a transfer of `request` takes from this wallet's last sync, at `now` (seconds since 1970). */
fun Wallet.transferInputs(request: TransferRequest, now: ULong): TransferInputs =
    umbra.wallet.transferInputs(keys = keys, shielded = shielded, dust = dust, network = network, parameters = parameters, request = request, now = now)

/** The unproved transaction of a transfer of `request` from this wallet's last sync, at `now` (seconds since 1970). */
fun Wallet.draft(request: TransferRequest, now: ULong): DraftedTransfer =
    umbra.wallet.draftTransfer(keys = keys, inputs = transferInputs(request, now = now))

/** The bindings' `draftTransfer`, under a name of its own. */
private fun ledgerDraft(keys: WalletKeys, inputs: TransferInputs): TransferDraft =
    ledgerDraftTransfer(
        keys = keys, shielded = inputs.shielded, dust = inputs.dust, networkId = inputs.network, request = inputs.request,
        ledgerParameters = inputs.ledgerParameters.copyOf(), now = inputs.now,
    )
