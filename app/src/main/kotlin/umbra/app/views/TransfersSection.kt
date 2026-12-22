// Details' "Transfers sent", folded as every section (`FoldingSection`, key `transfers`): the transfers the open wallet
// sent, newest first, as its records keep them (`SentTransfer`, saved with the wallet's data, deleted by Logout). Each
// one: the token and amount, the recipient, the fee, the transaction's hash, the node's verdict (finalized, in block,
// submitted, refused, unknown) with its reason, the height of the block that holds it, the coins it spent or, for an
// unshielded transfer, its outputs, and the change, and what the wallet found since (its coins or outputs seen spent,
// or freed when the chain could no longer take it). A transaction built for a dApp shows the page's origin and the
// verdict "returned" until the page has the wallet submit it; the fee of a dApp's own transaction shows its fee and the
// Dust chains it holds (spec 00104, Part 4; several since spec 00105, F1).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/TransfersSection.swift.

package umbra.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import umbra.wallet.SentStatus
import umbra.wallet.SentTransfer

@Composable
fun TransfersSection(sent: List<SentTransfer>) {
    val scheme = LocalScheme.current
    FoldingSection(
        key = "transfers",
        header = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Transfers sent")
                Text(if (sent.isEmpty()) "None yet" else plural(sent.size, "transfer"), style = Fonts.subheadline, color = scheme.secondary)
            }
        },
        content = {
            if (sent.isEmpty()) {
                Text(
                    "None yet: a transfer sent from the Send sheet is kept here, with the node's verdict.",
                    Modifier.testTag("transfers-none"),
                    style = Fonts.footnote,
                    color = scheme.secondary,
                )
            }
            for ((i, t) in sent.withIndex().reversed()) key(t.hash) { row(t, i) }
        },
    )
}

/** The transfer's token: an unshielded token's for an unshielded transfer. */
private fun token(t: SentTransfer): Token = if (t.isUnshielded) unshieldedTokenOf(t.type) else tokenOf(t.type)

/** What it spends, in a word: "coins" or "outputs". */
private fun spends(t: SentTransfer): String = if (t.isUnshielded) "outputs" else "coins"

@Composable
private fun row(t: SentTransfer, i: Int) {
    val scheme = LocalScheme.current
    val token = token(t)
    // TalkBack and the UI tests read a transfer as one line.
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = summary(t)
                testTag = "transfer-sent-$i"
            }
            .padding(vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (t.isFee) "Fee of a dApp's transaction" else "${units(t.amount, token.decimals)} ${token.symbol}${if (t.isUnshielded) " (unshielded)" else ""}",
                Modifier.weight(1f),
                style = Fonts.callout.weight(FontWeight.SemiBold).digits(),
            )
            Badge(verdict(t), tone(t))
        }
        t.dapp?.let { PairRow(name = "For the dApp", value = it, mono = true, long = true) }
        if (!t.isFee) PairRow(name = "To", value = shortAddress(t.to), mono = true)
        PairRow(name = "Fee", value = "${dust(t.fee)} DUST")
        PairRow(name = "Height", value = t.height?.let { int(it) } ?: "none")
        if (t.isFee) {
            PairRow(
                name = if ((t.feeChains?.size ?: 0) > 1) "Dust chains it holds" else "Dust chain it holds",
                value = t.feeChains?.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "none",
            )
        } else if (t.isUnshielded) {
            PairRow(
                name = "Outputs it spends",
                value = (t.outputs ?: emptyList()).joinToString(", ") { shortOutput(it) } + (t.change?.let { "; change ${units(it, token.decimals)}" } ?: ""),
            )
        } else {
            PairRow(
                name = "Coins it spends",
                value = t.positions.joinToString(", ") { int(it) } + (t.change?.let { "; change ${units(it, token.decimals)}" } ?: ""),
            )
        }
        PairRow(name = "Sent", value = "${t.at.take(19).replace("T", " ")} UTC")
        PairRow(name = "Transaction hash", value = t.hash, mono = true, long = true)
        settledText(t)?.let { Text(it, style = Fonts.caption, color = scheme.secondary) }
        t.error?.let { Text(it, style = Fonts.caption, color = if (t.status == SentStatus.refused) Brand.danger else scheme.secondary) }
    }
}

private fun verdict(t: SentTransfer): String = when (t.status) {
    SentStatus.finalized -> "finalized"
    SentStatus.inBlock -> "in block"
    SentStatus.submitted -> "submitted"
    SentStatus.refused -> "refused"
    SentStatus.unknown -> "no answer"
    SentStatus.returned -> "returned"
}

private fun tone(t: SentTransfer): Tone = when (t.status) {
    SentStatus.finalized, SentStatus.inBlock -> Tone.success
    SentStatus.submitted, SentStatus.unknown, SentStatus.returned -> Tone.warning
    SentStatus.refused -> Tone.danger
}

/** An output's name, "intent hash/output number", shortened: "output 1 of 3f2a9c01…". */
private fun shortOutput(key: String): String {
    val parts = key.split("/").filter { it.isNotEmpty() }
    if (parts.size != 2) return key
    return "output ${parts[1]} of ${parts[0].take(8)}…"
}

private fun settledText(t: SentTransfer): String? {
    if (t.isFee) {
        // A fee the Dust its transaction carries pays whole takes no chain of this wallet (spec 00105, Decision 6).
        if (t.feeChains.isNullOrEmpty()) {
            return if (t.status == SentStatus.refused) null else "The Dust the transaction carries pays its fee: no Dust chain of this wallet is held."
        }
        val held = if ((t.feeChains?.size ?: 0) > 1) "Dust chains are" else "Dust chain is"
        return if (t.settled == "expired") "Not seen paid before the chain stopped taking it: its $held free again."
        else if (t.status == SentStatus.refused) null
        else "Its $held held until the fee is seen paid or the chain stops taking the transaction."
    }
    if (t.status == SentStatus.returned && t.settled == null) {
        return "Handed back to the dApp unsubmitted: its ${spends(t)} are held until ${if (t.isUnshielded) "the wallet" else "a sync"} sees them spent " +
            "or the chain stops taking it."
    }
    // Unshielded outputs are seen spent by a read of their routes (at a sync, or by the topic), coins by a sync.
    val seen = if (t.isUnshielded) "The wallet" else "A sync"
    return when (t.settled) {
        "spent" -> "$seen saw its ${spends(t)} spent."
        "expired" -> "Not seen spent before the chain stopped taking it: its ${spends(t)} are free again."
        else -> if (t.status == SentStatus.refused || (t.status == SentStatus.unknown && t.inBlock == null)) null
        else "Its ${spends(t)} show as sent until ${seen.lowercase()} sees them spent."
    }
}

private fun summary(t: SentTransfer): String {
    val token = token(t)
    val spent = if (t.isUnshielded) "outputs ${(t.outputs ?: emptyList()).joinToString(" ")}" else "coins ${t.positions.joinToString(" ")}"
    val what = if (t.isFee) "fee of a dApp's transaction, Dust ${t.feeChains?.let { chainsText(it) } ?: "chain none"}"
    else "${units(t.amount, token.decimals)} ${token.symbol}${if (t.isUnshielded) " unshielded" else ""} to ${t.to}"
    val parts = mutableListOf(
        what, verdict(t),
        "fee ${t.fee} specks", "height ${t.height?.toString() ?: "none"}", spent, "change ${t.change ?: "none"}", "hash ${t.hash}",
    )
    t.settled?.let { parts.add("settled $it") }
    t.dapp?.let { parts.add("for $it") }
    t.error?.let { parts.add("reason $it") }
    return parts.joinToString("; ")
}
