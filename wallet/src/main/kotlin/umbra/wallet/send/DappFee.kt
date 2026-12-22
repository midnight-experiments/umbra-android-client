// Paying the Dust fee of a dApp's transaction (spec 00099, Part 4; the web wallet's `src/send/balance.ts`): the dApp's
// proven, unbound transaction is read, its fee drafted as an intent of its own at the lowest free segment from the Dust
// chains that can pay now, chosen among them as midnight-wallet chooses (spec 00105, F1), and priced with the 5-block
// margin (the Rust library's `draftDappFee`, which refuses in the web wallet's words and with its codes). The app shows
// the draft's figures for approval, then proves the fee intent (`proveUnsealed`), merges and binds it (`seal`,
// `sealDappBalance`) and checks the result (`check`, `checkDappBalance`).
//
// The Dust the dApp's transaction carries (its own Dust spends, its registrations' allowances) counts toward the fee,
// as midnight-wallet nets it (spec 00105, Decision 6): the library takes chains for the fee less that Dust (`carried`),
// and none when it covers the fee. Such a draft has no intent: nothing is proved or held, and the dApp's transaction is
// sealed alone (`proves` false). It needs no chain of this wallet, so none needs to be synced for it (spec 00105,
// Decision 8): the draft before any sync (`draftDappBalanceBeforeSync`) offers no chain while one is not synced, and
// only a fee that then takes a chain waits for the syncs for the Dust's paths.
//
// A registration in the dApp's transaction may let this wallet's NIGHT pay part of the fee (`allowFeePayment`). The draft
// and the check before the hand-back take this wallet's unspent NIGHT rows, the same rows for both (`nightOutputs`), and
// the check takes the keys: the library counts what that NIGHT generated since its block time, as the node does, and
// refuses at the draft, `InvalidRequest`, an allowance of another key's NIGHT, one whose NIGHT the server does not say
// already generates Dust, and one above what its NIGHT generated (spec 00105, Decisions 10 and 11). A row the wallet
// holds without its block time (a topic's frame gives none) or without that flag (stored before the wallet kept it) is
// read from `changes` before the draft when the draft counts it, as the web wallet reads the rows its transaction
// registers (`withNightRows`). The library lists no registered input, so the app asks its draft: a probe with no chain
// offered, the lacking rows' flags taken away, is refused for the flag exactly when it counts one of them
// (`countsNightOf`). A read that fails refuses `InternalError`, in the web wallet's words. Refused above what the NIGHT
// generated, the wallet reads its routes once as a catch-up (NIGHT a frame missed) and drafts again when its NIGHT rows
// differ from those the first read left (a frame the follower applied meanwhile counts). The connector's drafts, before
// the syncs for the Dust's paths and after them, count those syncs against one bound across both drafts
// (`draftConnectorDappFee`, Decision 8).
//
// The fee intent's unproved bytes hold the Dust spend's secret: they are reached only inside `withTransaction`, the
// prover's bridge, and zeroed by `clear()` or when the draft is collected without having been cleared, as a transfer's
// are. The dApp's transaction is the page's own and public.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/DappFee.swift`.

package umbra.wallet

import java.math.BigInteger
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
import uniffi.ps_client.NightOutput
import uniffi.ps_client.PsException
import uniffi.ps_client.SealedBalance
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.checkDappBalance
import uniffi.ps_client.sealDappBalance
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
    /** The wallet's keys: the check counts NIGHT of its Night key only. */
    private val keys: WalletKeys,
    /** This wallet's unspent NIGHT the draft counted a fee allowance from: the check counts the same. */
    val night: List<NightOutput>,
) : UnprovedTransaction {
    /**
     * Whether this wallet's Dust pays part of the fee: an intent of its own, to prove before the seal. False when the
     * Dust the dApp's transaction carries pays the whole fee (the library's draft has no intent): no chain is taken,
     * nothing is proved, and the dApp's transaction is sealed alone.
     */
    val proves: Boolean = balancing.isNotEmpty()
    private var balancing: ByteArray = balancing
    private val lock = ReentrantLock()

    /** Hands the fee intent's unproved bytes to `body` (the prover's bridge), which must not keep, log or store them. */
    override fun <T> withTransaction(body: (ByteArray) -> T): T = lock.withLock {
        if (!proves) throw WalletError("the Dust the dApp's transaction carries pays its fee: there is nothing to prove")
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

    /**
     * The finished transaction (`sealDappBalance`): `provedFee`, the fee intent proved without sealing, merged with the
     * dApp's transaction and bound, a binding drawn again while the draft's fee does not cover the whole's. A draft that
     * proves nothing takes none (null): the dApp's transaction is bound alone, under the same check of the fee. Empty
     * bytes are no proof: the bindings would bind the dApp's transaction alone.
     */
    fun seal(provedFee: ByteArray?): SealedBalance {
        if (proves && (provedFee == null || provedFee.isEmpty())) throw WalletError("the fee's intent was not proved: ask again")
        if (!proves && provedFee != null) {
            throw WalletError("the Dust the dApp's transaction carries pays its fee: there is no proved intent to add")
        }
        return sealDappBalance(
            transaction = transaction, provedFee = provedFee ?: ByteArray(0), fee = review.fee, networkId = network,
            ledgerParameters = ledgerParameters,
        )
    }

    /**
     * The check of the finished transaction before it goes back to the page (`checkDappBalance`): well formed at `now`
     * (seconds since 1970) under the ledger parameters the fee was priced with, the contracts' proofs not verified,
     * against a state that holds this wallet's NIGHT its registrations count, each at its row's block time, as the draft
     * counted it.
     */
    fun check(sealed: SealedBalance, now: ULong) {
        checkDappBalance(keys = keys, proved = sealed.transaction, night = night, networkId = network, ledgerParameters = ledgerParameters, now = now)
    }

    /** A holder let go without `clear()` zeroes its bytes when it is collected, as the Swift's `deinit`. */
    @Suppress("ProtectedInFinal", "unused")
    protected fun finalize() {
        clear()
    }
}

/** Specks as DUST, as the web wallet's connector writes a fee: up to 15 decimals, the zeros at the end cut. */
fun dappDustText(specks: String): String {
    if (specks.isEmpty() || !specks.all { it in '0'..'9' }) return "0"
    val padded = "0".repeat(maxOf(0, 16 - specks.length)) + specks
    val whole = padded.dropLast(15).trimStart('0')
    val fraction = padded.takeLast(15).trimEnd('0')
    return (whole.ifEmpty { "0" }) + (if (fraction.isEmpty()) "" else ".$fraction")
}

/** The fee and what the Dust the dApp's transaction carries pays of it (specks), as numbers; null for words that are not. */
private fun feeParts(review: DappFeeReview): Pair<BigInteger, BigInteger>? {
    fun number(text: String): BigInteger? = if (text.isNotEmpty() && text.all { it in '0'..'9' }) BigInteger(text) else null
    val fee = number(review.fee) ?: return null
    val carried = number(review.carried) ?: return null
    return Pair(fee, carried)
}

/**
 * The approval's first line for a dApp's transaction to balance, in the web wallet's words (`src/connector/service.ts`,
 * `balanceUnsealedTransaction`): the wallet pays the fee, or, when the Dust the transaction carries pays all of it,
 * completes the transaction.
 */
fun dappBalanceRequestText(origin: String, review: DappFeeReview): String {
    val parts = feeParts(review)
    if (parts != null && parts.second >= parts.first) {
        return "$origin asks this wallet to complete a transaction it built, and to hand it back unsubmitted."
    }
    return "$origin asks this wallet to pay the fee of a transaction it built, and to hand it back unsubmitted."
}

/**
 * The approval's fee for a dApp's transaction, in the web wallet's words (`src/connector/service.ts`, `feeText`): what
 * the Dust the transaction carries pays of the fee, and what this wallet pays.
 */
fun dappFeeText(review: DappFeeReview): String {
    val fee = dappDustText(review.fee)
    val parts = feeParts(review)
    if (parts == null || parts.second.signum() == 0) return "The fee is $fee DUST, paid from this wallet."
    val (whole, carried) = parts
    if (carried >= whole) return "The fee is $fee DUST, paid by the Dust the transaction carries: none from this wallet."
    return "The fee is $fee DUST: ${dappDustText(carried.toString())} DUST paid by the Dust the transaction carries, " +
        "${dappDustText((whole - carried).toString())} DUST from this wallet."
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
 * The fee of the dApp's `transaction`, drafted from the wallet's last sync at `now` (seconds since 1970): the Dust the
 * transaction carries pays what it can, and the Dust chains the library chooses among every one that can pay now pay
 * the rest (none free: the library refuses `InsufficientFunds`, unless that Dust covers the fee). The chains the
 * transaction spends itself are left out by the library. `parameters` is the core's parameters route as the last sync
 * read it; `night` this wallet's unspent NIGHT (`UnshieldedWallet.nightOutputs`), which a registration's fee allowance
 * counts. Throws a `ConnectorError`.
 */
fun draftDappBalance(
    keys: WalletKeys,
    dust: DustWallet?,
    network: String,
    parameters: JSONValue?,
    transaction: ByteArray,
    night: List<NightOutput>,
    now: ULong,
): DraftedDappBalance {
    val hex = parameters?.get("parameters")?.string
    val ledgerParameters = hex?.let { runCatching { Bytes.fromHex(if (it.startsWith("0x")) it.drop(2) else it) }.getOrNull() }
        ?: throw ConnectorError(ConnectorErrorCode.internalError, "the server gave no ledger parameters: the fee cannot be priced")
    try {
        val fees = if (dust != null) dustFees(keys = keys, wallet = dust, pool = feeChains(keys = keys, wallet = dust)) else emptyList()
        val draft = ledgerDraftDappFee(keys, transaction, network, fees, night, ledgerParameters.copyOf(), now)
        // The bytes move into the holder alone, so that clearing it zeroes the one array that holds them.
        val balancing = draft.balancing
        draft.balancing = ByteArray(0)
        return DraftedDappBalance(
            review = draft.review, transaction = transaction, network = network, ledgerParameters = ledgerParameters, balancing = balancing,
            keys = keys, night = night,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw connectorError(e)
    }
}

/**
 * The fee of the dApp's `transaction` when the Dust it carries pays all of it, drafted with no chain of this wallet
 * offered, so that none needs to be synced for it (spec 00105, Decisions 6 and 8, as the web wallet's `draftBalance`
 * drafts first); null when the fee takes a chain (offered none, the library refuses `InsufficientFunds`). Throws a
 * `ConnectorError` for any other refusal.
 */
fun draftCarriedDappBalance(
    keys: WalletKeys,
    network: String,
    parameters: JSONValue?,
    transaction: ByteArray,
    night: List<NightOutput>,
    now: ULong,
): DraftedDappBalance? =
    try {
        draftDappBalance(keys = keys, dust = null, network = network, parameters = parameters, transaction = transaction, night = night, now = now)
    } catch (e: ConnectorError) {
        if (e.code != ConnectorErrorCode.insufficientFunds) throw e
        null
    }

/**
 * The fee of a dApp's `transaction` from this wallet's last sync, at `now` (seconds since 1970), counting this wallet's
 * unspent NIGHT rows toward a fee allowance (none for a wallet that does not read them).
 */
fun Wallet.draftDappBalance(transaction: ByteArray, now: ULong): DraftedDappBalance =
    umbra.wallet.draftDappBalance(
        keys = keys, dust = dust, network = network, parameters = parameters, transaction = transaction, night = nightOutputs(now), now = now,
    )

/**
 * This wallet's unspent NIGHT as the library's dApp fee takes it at `now` (seconds since 1970); none for a wallet that
 * does not read its rows.
 */
fun Wallet.nightOutputs(now: ULong): List<NightOutput> = unshielded?.nightOutputs(now) ?: emptyList()

/**
 * The fee of a dApp's `transaction` drafted before any sync for the paths (spec 00105, Decisions 6 and 8, as the web
 * wallet's `draftBalance`): as `draftDappBalance` when the Dust is synced (`notSynced(null)` empty); else only when the
 * Dust the transaction carries pays the whole fee, which takes no chain (`draftCarriedDappBalance`). Null when the fee
 * takes a chain while something is not synced: the caller syncs (`syncFor(null)`) and drafts again.
 */
fun Wallet.draftDappBalanceBeforeSync(transaction: ByteArray, now: ULong): DraftedDappBalance? {
    if (notSynced(null).isEmpty()) return draftDappBalance(transaction, now = now)
    return draftCarriedDappBalance(keys = keys, network = network, parameters = parameters, transaction = transaction, night = nightOutputs(now), now = now)
}

/** The library's refusal of a fee allowance whose NIGHT the rows hold without saying whether it generates Dust. */
const val noGenerationFlagReason = "the server does not say which NIGHT already generates Dust, so this transaction's fee allowance cannot be checked"

/** The start of the library's refusal of a fee allowance above what its NIGHT generated, as the rows give it. */
const val aboveGeneratedReason = "this transaction's fee allowance is more than its NIGHT has generated"

/** Whether `error` is the library's refusal of an allowance above what the NIGHT it counts generated. */
fun aboveGenerated(error: Throwable): Boolean =
    error is ConnectorError && error.code == ConnectorErrorCode.invalidRequest && error.reason.startsWith("$aboveGeneratedReason: ")

/** Whether `error` is the library's refusal of an allowance whose NIGHT the rows hold without the flag. */
fun flagUnknown(error: Throwable): Boolean =
    error is ConnectorError && error.code == ConnectorErrorCode.invalidRequest && error.reason == noGenerationFlagReason

/**
 * Whether the library's draft of the dApp's `transaction` counts any of this wallet's NIGHT rows `probed` (their keys)
 * toward a fee allowance: a draft with no chain offered, given `unshielded`'s rows with the flags of `probed` taken away
 * and every other row's flag given (`UnshieldedWallet.nightOutputs`), is refused for a counted row without the flag.
 * The library refuses that before it counts what the NIGHT generated and before it looks at any Dust, so nothing else
 * of the probe changes what it tells; the probe is dropped.
 */
fun countsNightOf(
    keys: WalletKeys,
    network: String,
    parameters: JSONValue?,
    transaction: ByteArray,
    unshielded: UnshieldedWallet,
    probed: Set<String>,
    now: ULong,
): Boolean =
    try {
        draftCarriedDappBalance(
            keys = keys, network = network, parameters = parameters, transaction = transaction,
            night = unshielded.nightOutputs(now = now, probing = probed), now = now,
        )?.clear()
        false
    } catch (e: ConnectorError) {
        flagUnknown(e)
    }

/**
 * A dApp's fee drafted by `draft` with this wallet's NIGHT rows read first where the draft counts one they lack
 * (`read(null, false)`, `Wallet.readNightRows`), as the web wallet's `draftBalance` reads them; a failed read refuses.
 * Refused above what the NIGHT generated (also what an input the wallet does not hold yet gives), the routes are read
 * once more as a catch-up (`read` with the rows the first read left, and `catchUp`), and the fee drafted again when the
 * rows differ from those, whatever changed them meanwhile (a frame the follower applied); otherwise the refusal stands as
 * the library gave it. Refused for a row without its flag, the same with no read of the routes: a row a frame brought
 * after the first read has its fields read, and a server that gives no flag is asked nothing more. Drafted again once at
 * most.
 */
suspend fun <T> withNightRows(draft: suspend () -> T, read: suspend (since: List<UnshieldedRow>?, catchUp: Boolean) -> NightRowsRead): T {
    val first = read(null, false)
    first.refusal?.let { throw it }
    val refused: ConnectorError = try {
        return draft()
    } catch (e: ConnectorError) {
        if (!aboveGenerated(e) && !flagUnknown(e)) throw e
        e
    }
    val again = read(first.rows, aboveGenerated(refused))
    again.refusal?.let { throw it }
    if (!again.changed) throw refused
    return draft()
}

/**
 * The syncs for the Dust's paths one dApp fee has run, across its drafts (`draftDappFeeSyncing`): they count against the
 * one bound (`Wallet.pathSyncs`), as a transfer's step Paths' count in its step Build's.
 */
class PathSyncs {
    var count = 0
        internal set
}

/**
 * A dApp's fee drafted as the connector drafts it (spec 00105, Decisions 6 and 8): first before any sync (`beforeSync`:
 * null when the fee takes a chain while something is not synced), then with the syncs for the paths it needs (`synced`,
 * given the syncs `syncs` already ran for the same fee; it gives how many ran in all and the draft, or its refusal,
 * after them). When those throw `NotSynced`, the fee is priced once more before any sync, which offers only the Dust the
 * transaction carries while something is not synced, under the parameters the syncs read: the refusal stands only when
 * that does not cover the fee either.
 */
suspend fun <T> draftDappFeeSyncing(syncs: PathSyncs, beforeSync: suspend () -> T?, synced: suspend (after: Int) -> Pair<Int, Result<T>>): T {
    beforeSync()?.let { return it }
    val done = try {
        synced(syncs.count)
    } catch (refused: NotSynced) {
        syncs.count = refused.syncs
        beforeSync()?.let { return it }
        throw refused
    }
    syncs.count = done.first
    return done.second.getOrThrow()
}

/**
 * A dApp's fee as the connector's `balanceUnsealedTransaction` drafts it (spec 00105, Decisions 6, 8, 10 and 11):
 * `draftDappFeeSyncing` inside `withNightRows`, the syncs of every draft counted against the one bound. A `NotSynced`
 * that stands refuses `InternalError` with what it counts (`forPage`); every other error is a `ConnectorError`.
 */
suspend fun <T> draftConnectorDappFee(
    beforeSync: suspend () -> T?,
    synced: suspend (after: Int) -> Pair<Int, Result<T>>,
    read: suspend (since: List<UnshieldedRow>?, catchUp: Boolean) -> NightRowsRead,
): T {
    val syncs = PathSyncs()
    return withNightRows(
        draft = {
            try {
                draftDappFeeSyncing(syncs, beforeSync, synced)
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotSynced) {
                throw ConnectorError(ConnectorErrorCode.internalError, "this wallet's Dust could not be synced to pay the fee: ${e.forPage}")
            } catch (e: Exception) {
                throw connectorError(e)
            }
        },
        read = { since, catchUp ->
            try {
                read(since, catchUp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw connectorError(e)
            }
        },
    )
}

/** The bindings' `draftDappFee`, reached under a name of its own. */
private fun ledgerDraftDappFee(
    keys: WalletKeys,
    transaction: ByteArray,
    network: String,
    dust: List<DustFee>,
    night: List<NightOutput>,
    parameters: ByteArray,
    now: ULong,
): DappFeeDraft =
    bindingsDraftDappFee(keys = keys, transaction = transaction, networkId = network, dust = dust, night = night, ledgerParameters = parameters, now = now)
