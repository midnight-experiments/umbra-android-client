// Details' "Transfers sent", folded as every section (`FoldingSection`, key `transfers`): the transfers the open wallet
// sent, newest first, as its records keep them (`SentTransfer`, saved with the wallet's data, deleted by Logout). Each
// one: the token and amount, the recipient, the fee, the transaction's hash, the node's verdict (finalized, in block,
// submitted, refused, unknown) with its reason, the height of the block that holds it, the coins it spent and the change,
// and what the syncs since found (its coins seen spent, or freed when the chain could no longer take it).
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

@Composable
private fun row(t: SentTransfer, i: Int) {
    val scheme = LocalScheme.current
    val token = tokenOf(t.type)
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
            Text("${units(t.amount, token.decimals)} ${token.symbol}", Modifier.weight(1f), style = Fonts.callout.weight(FontWeight.SemiBold).digits())
            Badge(verdict(t), tone(t))
        }
        PairRow(name = "To", value = shortAddress(t.to), mono = true)
        PairRow(name = "Fee", value = "${dust(t.fee)} DUST")
        PairRow(name = "Height", value = t.height?.let { int(it) } ?: "none")
        PairRow(
            name = "Coins it spends",
            value = t.positions.joinToString(", ") { int(it) } + (t.change?.let { "; change ${units(it, token.decimals)}" } ?: ""),
        )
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
}

private fun tone(t: SentTransfer): Tone = when (t.status) {
    SentStatus.finalized, SentStatus.inBlock -> Tone.success
    SentStatus.submitted, SentStatus.unknown -> Tone.warning
    SentStatus.refused -> Tone.danger
}

private fun settledText(t: SentTransfer): String? = when (t.settled) {
    "spent" -> "A sync saw its coins spent."
    "expired" -> "Not seen spent before the chain stopped taking it: its coins are free again."
    else -> if (t.status == SentStatus.refused || (t.status == SentStatus.unknown && t.inBlock == null)) null
    else "Its coins show as sent until a sync sees them spent."
}

private fun summary(t: SentTransfer): String {
    val token = tokenOf(t.type)
    val parts = mutableListOf(
        "${units(t.amount, token.decimals)} ${token.symbol} to ${t.to}", verdict(t), "fee ${t.fee} specks",
        "height ${t.height?.toString() ?: "none"}", "coins ${t.positions.joinToString(" ")}",
        "change ${t.change ?: "none"}", "hash ${t.hash}",
    )
    t.settled?.let { parts.add("settled $it") }
    t.error?.let { parts.add("reason $it") }
    return parts.joinToString("; ")
}
