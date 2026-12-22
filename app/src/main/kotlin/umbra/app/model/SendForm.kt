// The Send form's checks and the figures that need no proof: the coins or unshielded outputs a transfer could spend now,
// the ones it would spend for an amount and the change back to the wallet. Ported from the web wallet's `readSendForm`
// and `sendChoices` (`src/ui/main.ts`) and `spendable` (`src/send/shielded.ts`); the coins it would spend are the
// `wallet` library's `chooseCoins`, the outputs `chooseOutputs`: the choices the transfer itself makes (`transferInputs`,
// and the Rust library's `draftUnshieldedTransfer`). Nothing here proves or submits: Send now, after the review, does
// (`TransferModel`).
//
// A transfer has a kind: shielded coins, or unshielded outputs (NIGHT and other unshielded tokens). The form's token
// choice carries it, as the web wallet's: a shielded token by its type, an unshielded one by `u:` and its type, since
// the two kinds of token type are different sets and a value of one could be a value of the other. The unshielded
// tokens are offered only while the wallet reads them (the Wallet screen's switch, which Send never turns on).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/SendForm.swift.

package umbra.app

import umbra.wallet.CoinView
import umbra.wallet.UnshieldedOutputView
import umbra.wallet.WalletView
import umbra.wallet.chooseCoins
import umbra.wallet.chooseOutputs

/** What a transfer sends. */
enum class SendKind {
    shielded,
    unshielded,
}

/** The prefix of an unshielded token's choice in the form. */
const val unshieldedChoice = "u:"

/** A choice of the form: its kind and its token type, hex (Swift's tuple). */
data class SendChoice(val kind: SendKind, val type: String)

/** A choice of the form: its kind and its token type (hex). */
fun choiceOf(value: String): SendChoice =
    if (value.startsWith(unshieldedChoice)) SendChoice(SendKind.unshielded, value.drop(unshieldedChoice.length)) else SendChoice(SendKind.shielded, value)

/** A choice's token: an unshielded token's symbol and decimals for an unshielded choice, a shielded token's otherwise. */
fun choiceToken(value: String): Token {
    val c = choiceOf(value)
    return if (c.kind == SendKind.unshielded) unshieldedTokenOf(c.type) else tokenOf(c.type)
}

/**
 * The coins of `type` a transfer can spend: unspent, and not in a transfer already sent. A coin whose path waits for a
 * sync is among them: the transfer syncs the coins it chooses before its draft (step Paths, Decision 8 of spec 00105).
 */
fun spendableCoins(view: WalletView, type: String): List<CoinView> =
    view.coins.filter { it.type == type && !it.spent && it.sentIn == null }

/** The outputs of `type` an unshielded transfer can spend now: unspent, and not in a transfer already sent. */
fun spendableOutputs(view: WalletView, type: String): List<UnshieldedOutputView> =
    (view.unshielded?.outputs ?: emptyList()).filter { it.type == type && !it.spent && it.sentIn == null }

fun sumValues(coins: List<CoinView>): String = coins.fold("0") { sum, coin -> addDecimal(sum, coin.value) }

@JvmName("sumOutputValues")
fun sumValues(outputs: List<UnshieldedOutputView>): String = outputs.fold("0") { sum, output -> addDecimal(sum, output.value) }

/** What the wallet can send now of a choice, in base units. */
fun availableOf(view: WalletView, choice: String): String {
    val c = choiceOf(choice)
    return if (c.kind == SendKind.unshielded) sumValues(spendableOutputs(view, type = c.type)) else sumValues(spendableCoins(view, type = c.type))
}

/**
 * The form's token choices: the shielded tokens with an unspent coin, then the unshielded ones with an unspent output,
 * each in the order held.
 */
fun sendChoices(view: WalletView): List<String> {
    val choices = ArrayList<String>()
    for (c in view.coins) if (!c.spent && !choices.contains(c.type)) choices.add(c.type)
    for (o in view.unshielded?.outputs ?: emptyList()) {
        if (!o.spent && !choices.contains(unshieldedChoice + o.type)) choices.add(unshieldedChoice + o.type)
    }
    return choices.toList()
}

/**
 * A transfer the form asks for, with its figures: what the review shows. Equal when all but the inputs' and outputs'
 * values are.
 */
class SendReview(
    val kind: SendKind,
    val type: String,
    /** Base units. */
    val amount: String,
    val to: String,
    /** The coins a shielded transfer would spend; none for an unshielded one. */
    val inputs: List<Input>,
    /** The outputs an unshielded transfer would spend; none for a shielded one. */
    val outputs: List<Output>,
    /** Base units back to the wallet; null when the coins or outputs hold the amount exactly. */
    val change: String?,
    /**
     * The height whose root a shielded transfer's paths lead to; for an unshielded transfer, the height its outputs are
     * synced to.
     */
    val rootHeight: Long,
) {
    /** A coin the transfer would spend: its position and its value in base units (Swift's named tuple). */
    data class Input(val position: Long, val value: String)

    /** An output the transfer would spend: its intent's hash, its number in it, its value in base units (Swift's named tuple). */
    data class Output(val intentHash: String, val outputNo: Long, val value: String)

    /** The token's symbol and decimals, of the transfer's kind. */
    val token: Token get() = if (kind == SendKind.unshielded) unshieldedTokenOf(type) else tokenOf(type)

    override fun equals(other: Any?): Boolean = other is SendReview && kind == other.kind && type == other.type && amount == other.amount &&
        to == other.to && change == other.change && rootHeight == other.rootHeight && inputs.map { it.position } == other.inputs.map { it.position } &&
        outputs.map { "${it.intentHash}/${it.outputNo}" } == other.outputs.map { "${it.intentHash}/${it.outputNo}" }

    override fun hashCode(): Int =
        listOf(kind, type, amount, to, change, rootHeight, inputs.map { it.position }, outputs.map { "${it.intentHash}/${it.outputNo}" }).hashCode()

    override fun toString(): String =
        "SendReview(kind=$kind, type=$type, amount=$amount, to=$to, inputs=$inputs, outputs=$outputs, change=$change, rootHeight=$rootHeight)"
}

/** What the form's check found wrong, in words. */
class SendProblem(val text: String) : Exception(text) {
    override fun equals(other: Any?): Boolean = other is SendProblem && text == other.text

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = text
}

/**
 * Checks the form and says what is wrong with it, or returns the review of the transfer it asks for. `type` is the
 * form's token choice (`sendChoices`; Swift's parameter `choice` under the label `type`).
 */
fun reviewSendForm(view: WalletView, type: String, address: String, amountText: String): Result<SendReview> {
    val (kind, chosen) = choiceOf(type)
    if (kind == SendKind.unshielded) return reviewUnshielded(view, type = chosen, address = address, amountText = amountText)
    val t = tokenOf(chosen)
    val to = trimmingSpacesAndNewlines(address)
    if (to.isEmpty()) return Result.failure(SendProblem("Give the address to send to."))
    shieldedAddressProblem(to, network = view.network)?.let { return Result.failure(SendProblem(it)) }
    if (to == view.addresses.shielded) return Result.failure(SendProblem("That is this wallet's own address."))
    val amount = parseUnits(amountText, t.decimals)
    if (amount == null || amount == "0") {
        val how = if (t.decimals > 0) ", with at most ${t.decimals} decimals" else ", a whole number of base units"
        return Result.failure(SendProblem("Give an amount of ${t.symbol}$how."))
    }
    val coins = spendableCoins(view, type = chosen)
    val available = sumValues(coins)
    if (compareDecimal(amount, available) > 0) {
        val balance = view.balances.firstOrNull { it.type == chosen }?.value ?: "0"
        val rest = if (compareDecimal(available, balance) < 0) " (the rest is in a transfer sent and not seen yet)" else ""
        return Result.failure(SendProblem("The wallet can send ${units(available, t.decimals)} ${t.symbol} now$rest."))
    }
    // No proof server is asked for (the web wallet's form asks for one here): the proofs are made on this device.
    if (view.dust == null) return Result.failure(SendProblem("This wallet has no Dust key: it cannot pay a fee."))
    // The library's choice, the one the transfer makes: the smallest coin that holds the amount, or the largest first.
    val chosenCoins = try {
        chooseCoins(coins, amount)
    } catch (e: Exception) {
        return Result.failure(SendProblem("The coins that can be spent now hold less than the amount."))
    }
    val total = sumValues(chosenCoins)
    val change = if (compareDecimal(total, amount) > 0) subtractDecimal(total, amount) else null
    return Result.success(
        SendReview(
            kind = SendKind.shielded, type = chosen, amount = amount, to = to, inputs = chosenCoins.map { SendReview.Input(it.position, it.value) },
            outputs = emptyList(), change = change, rootHeight = view.shieldedHeight ?: 0,
        ),
    )
}

/**
 * The form's checks for an unshielded token, in the web wallet's order. The outputs a transfer already sent spends,
 * until the wallet sees them spent, are not offered: a second transfer cannot spend them too.
 */
private fun reviewUnshielded(view: WalletView, type: String, address: String, amountText: String): Result<SendReview> {
    val t = unshieldedTokenOf(type)
    val u = view.unshielded
        ?: return Result.failure(
            SendProblem(
                "Unshielded tokens are not read: the switch of the Wallet screen's Unshielded tokens section turns their " +
                    "reading on. Send does not turn it on.",
            ),
        )
    val to = trimmingSpacesAndNewlines(address)
    if (to.isEmpty()) return Result.failure(SendProblem("Give the address to send to."))
    unshieldedAddressProblem(to, network = view.network)?.let { return Result.failure(SendProblem(it)) }
    // Bech32m takes an address in capitals as well; the wallet's own is written in small letters.
    if (to.lowercase() == view.addresses.unshielded) return Result.failure(SendProblem("That is this wallet's own address."))
    val amount = parseUnits(amountText, t.decimals)
    if (amount == null || amount == "0") {
        val how = if (t.decimals > 0) ", with at most ${t.decimals} decimals" else ", a whole number of base units"
        return Result.failure(SendProblem("Give an amount of ${t.symbol}$how."))
    }
    val outputs = spendableOutputs(view, type = type)
    val available = sumValues(outputs)
    if (compareDecimal(amount, available) > 0) {
        val balance = u.balances.firstOrNull { it.type == type }?.value ?: "0"
        val rest = if (compareDecimal(available, balance) < 0) " (the rest is in a transfer sent and not seen yet)" else ""
        return Result.failure(SendProblem("The wallet can send ${units(available, t.decimals)} ${t.symbol} now$rest."))
    }
    if (view.dust == null) return Result.failure(SendProblem("This wallet has no Dust key: it cannot pay a fee."))
    if (u.served == false) {
        return Result.failure(SendProblem("This server does not serve unshielded tokens: the wallet cannot tell which outputs are unspent."))
    }
    // The library's choice, the one the transfer makes: the smallest output that holds the amount, or the largest first.
    val chosen = try {
        chooseOutputs(outputs, amount)
    } catch (e: Exception) {
        return Result.failure(SendProblem("The outputs that can be spent now hold less than the amount."))
    }
    val total = sumValues(chosen)
    val change = if (compareDecimal(total, amount) > 0) subtractDecimal(total, amount) else null
    return Result.success(
        SendReview(
            kind = SendKind.unshielded, type = type, amount = amount, to = to, inputs = emptyList(),
            outputs = chosen.map { SendReview.Output(it.intentHash, it.outputNo, it.value) }, change = change, rootHeight = u.height ?: 0,
        ),
    )
}
