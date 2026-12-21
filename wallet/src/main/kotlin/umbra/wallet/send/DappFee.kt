// Paying the Dust fee of a dApp's transaction (spec 00099, Part 4; the web wallet's `src/send/balance.ts`): the dApp's
// proven, unbound transaction is read, its fee drafted as an intent of its own at the lowest free segment from the most
// valuable Dust chain that can pay now, and priced with the 5-block margin (the Rust library's `draftDappFee`, which
// refuses in the web wallet's words and with its codes). The app shows the draft's figures for approval, then proves the
// fee intent (`proveUnsealed`), merges and binds it (`sealDappBalance`) and checks the result (`checkDappBalance`).
//
// The fee intent's unproved bytes hold the Dust spend's secret: they are reached only inside `withTransaction`, the
// prover's bridge, and zeroed by `clear()` or when the draft is collected without having been cleared, as a transfer's
// are. The dApp's transaction is the page's own and public.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/DappFee.swift`.

package umbra.wallet

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.JSONValue
import uniffi.ps_client.BalanceException
import uniffi.ps_client.DappFeeDraft
import uniffi.ps_client.DappFeeReview
import uniffi.ps_client.DustFee
import uniffi.ps_client.PsException
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.draftDappFee as bindingsDraftDappFee

/** A dApp's transaction with its fee drafted: the figures the approval shows, and the fee intent to prove. */
class DraftedDappBalance internal constructor(
    val review: DappFeeReview,
    /** The dApp's proven, unbound transaction, as the page gave it. */
    val transaction: ByteArray,
    val network: String,
    /** The ledger parameters in force, the ledger's tagged serialization. */
    val ledgerParameters: ByteArray,
    balancing: ByteArray,
) : UnprovedTransaction {
    private var balancing: ByteArray = balancing
    private val lock = ReentrantLock()

    /** Hands the fee intent's unproved bytes to `body` (the prover's bridge), which must not keep, log or store them. */
    override fun <T> withTransaction(body: (ByteArray) -> T): T = lock.withLock {
        if (balancing.isEmpty()) throw WalletError("the fee's unproved intent was cleared: ask again")
        body(balancing)
    }

    /** Zeroes the fee intent's bytes and drops them. */
    override fun clear() {
        lock.withLock {
            balancing.fill(0)
            balancing = ByteArray(0)
        }
    }

    /** A holder let go without `clear()` zeroes its bytes when it is collected, as the Swift's `deinit`. */
    @Suppress("ProtectedInFinal", "unused")
    protected fun finalize() {
        clear()
    }
}

/** The DApp Connector error of a refusal of the Rust library's balancing. */
fun connectorError(error: Throwable): ConnectorError = when (error) {
    is ConnectorError -> error
    is BalanceException.Refused -> ConnectorError(ConnectorErrorCode.fromRawValue(error.code) ?: ConnectorErrorCode.internalError, error.reason)
    else -> ConnectorError(ConnectorErrorCode.internalError, connectorReason(error))
}

/**
 * An error's words as a refusal's reason gives them to a page: its message alone, with no kind before it (the web
 * wallet's connector reads `error.message`). Any other error is its own description (`toString()`, Swift's
 * `String(describing:)`).
 */
fun connectorReason(error: Throwable): String = when (error) {
    is ConnectorError -> error.reason
    is BalanceException.Refused -> error.reason
    is PsException.Failed -> error.reason
    is WalletError -> error.message
    is Failure -> error.message
    else -> error.toString()
}

/**
 * The fee of the dApp's `transaction`, drafted from the wallet's last sync at `now` (seconds since 1970), paid by the
 * most valuable Dust chain that can pay now (none: the library refuses `InsufficientFunds`). `parameters` is the core's
 * parameters route as the last sync read it. Throws a `ConnectorError`.
 */
fun draftDappBalance(
    keys: WalletKeys,
    dust: DustWallet?,
    network: String,
    parameters: JSONValue?,
    transaction: ByteArray,
    now: ULong,
): DraftedDappBalance {
    val hex = parameters?.get("parameters")?.string
    val ledgerParameters = hex?.let { runCatching { Bytes.fromHex(if (it.startsWith("0x")) it.drop(2) else it) }.getOrNull() }
        ?: throw ConnectorError(ConnectorErrorCode.internalError, "the server gave no ledger parameters: the fee cannot be priced")
    try {
        var fee: DustFee? = null
        if (dust != null) {
            val from = feeChains(keys = keys, wallet = dust).firstOrNull()
            if (from != null) fee = dustFee(keys = keys, wallet = dust, from = from)
        }
        val draft = ledgerDraftDappFee(keys, transaction, network, fee, ledgerParameters.copyOf(), now)
        // The bytes move into the holder alone, so that clearing it zeroes the one array that holds them.
        val balancing = draft.balancing
        draft.balancing = ByteArray(0)
        return DraftedDappBalance(
            review = draft.review, transaction = transaction, network = network, ledgerParameters = ledgerParameters, balancing = balancing,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw connectorError(e)
    }
}

/** The fee of a dApp's `transaction` from this wallet's last sync, at `now` (seconds since 1970). */
fun Wallet.draftDappBalance(transaction: ByteArray, now: ULong): DraftedDappBalance =
    umbra.wallet.draftDappBalance(keys = keys, dust = dust, network = network, parameters = parameters, transaction = transaction, now = now)

/** The bindings' `draftDappFee`, reached under a name of its own. */
private fun ledgerDraftDappFee(
    keys: WalletKeys,
    transaction: ByteArray,
    network: String,
    dust: DustFee?,
    parameters: ByteArray,
    now: ULong,
): DappFeeDraft = bindingsDraftDappFee(keys = keys, transaction = transaction, networkId = network, dust = dust, ledgerParameters = parameters, now = now)
