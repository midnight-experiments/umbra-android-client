// The Send form's checks and the figures that need no proof: the coins a transfer could spend now, the ones it would
// spend for an amount and the change back to the wallet. Ported from the web wallet's `readSendForm` (`src/ui/main.ts`)
// and `spendable` (`src/send/shielded.ts`); the coins it would spend are the `wallet` library's `chooseCoins`, the
// choice the transfer itself makes (`transferInputs`). Nothing here proves or submits: Send now, after the review, does
// (`TransferModel`).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/SendForm.swift.

package umbra.app

import umbra.wallet.CoinView
import umbra.wallet.WalletView
import umbra.wallet.chooseCoins

/**
 * The coins of `type` a transfer can spend now: unspent, not in a transfer already sent, with a path to the root of the
 * last sync.
 */
fun spendableCoins(view: WalletView, type: String): List<CoinView> =
    view.coins.filter { it.type == type && !it.spent && it.sentIn == null && it.pathHeight != null && it.pathHeight == view.shieldedHeight }

fun sumValues(coins: List<CoinView>): String = coins.fold("0") { sum, coin -> addDecimal(sum, coin.value) }

/** A transfer the form asks for, with its figures: what the review shows. Equal when all but the inputs' values are. */
class SendReview(
    val type: String,
    /** Base units. */
    val amount: String,
    val to: String,
    val inputs: List<Input>,
    /** Base units back to the wallet; null when the coins hold the amount exactly. */
    val change: String?,
    val rootHeight: Long,
) {
    /** A coin the transfer would spend: its position and its value in base units (Swift's named tuple). */
    data class Input(val position: Long, val value: String)

    override fun equals(other: Any?): Boolean = other is SendReview && type == other.type && amount == other.amount && to == other.to &&
        change == other.change && rootHeight == other.rootHeight && inputs.map { it.position } == other.inputs.map { it.position }

    override fun hashCode(): Int = listOf(type, amount, to, change, rootHeight, inputs.map { it.position }).hashCode()

    override fun toString(): String = "SendReview(type=$type, amount=$amount, to=$to, inputs=$inputs, change=$change, rootHeight=$rootHeight)"
}

/** What the form's check found wrong, in words. */
class SendProblem(val text: String) : Exception(text) {
    override fun equals(other: Any?): Boolean = other is SendProblem && text == other.text

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = text
}

/** Checks the form and says what is wrong with it, or returns the review of the transfer it asks for. */
fun reviewSendForm(view: WalletView, type: String, address: String, amountText: String): Result<SendReview> {
    val t = tokenOf(type)
    val to = trimmingSpacesAndNewlines(address)
    if (to.isEmpty()) return Result.failure(SendProblem("Give the address to send to."))
    shieldedAddressProblem(to, network = view.network)?.let { return Result.failure(SendProblem(it)) }
    if (to == view.addresses.shielded) return Result.failure(SendProblem("That is this wallet's own address."))
    val amount = parseUnits(amountText, t.decimals)
    if (amount == null || amount == "0") {
        val how = if (t.decimals > 0) ", with at most ${t.decimals} decimals" else ", a whole number of base units"
        return Result.failure(SendProblem("Give an amount of ${t.symbol}$how."))
    }
    val coins = spendableCoins(view, type = type)
    val available = sumValues(coins)
    if (compareDecimal(amount, available) > 0) {
        val balance = view.balances.firstOrNull { it.type == type }?.value ?: "0"
        val rest = if (compareDecimal(available, balance) < 0) " (the rest waits for a sync)" else ""
        return Result.failure(SendProblem("The wallet can send ${units(available, t.decimals)} ${t.symbol} now$rest."))
    }
    // No proof server is asked for (the web wallet's form asks for one here): the proofs are made on this device.
    if (view.dust == null) return Result.failure(SendProblem("This wallet has no Dust key: it cannot pay a fee."))
    // The library's choice, the one the transfer makes: the smallest coin that holds the amount, or the largest first.
    val chosen = try {
        chooseCoins(coins, amount)
    } catch (e: Exception) {
        return Result.failure(SendProblem("The coins that can be spent now hold less than the amount."))
    }
    val total = sumValues(chosen)
    val change = if (compareDecimal(total, amount) > 0) subtractDecimal(total, amount) else null
    return Result.success(
        SendReview(
            type = type, amount = amount, to = to, inputs = chosen.map { SendReview.Input(it.position, it.value) }, change = change,
            rootHeight = view.shieldedHeight ?: 0,
        ),
    )
}
