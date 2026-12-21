// The Receive sheet: the wallet's three addresses, each with Copy, in the web wallet's words (`receiveSheet` in
// `src/ui/main.ts`). A wallet opened from a Zswap seed has the shielded address alone.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/ReceiveSheet.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import umbra.wallet.UnshieldedTopicState

@Composable
fun ReceiveSheet() {
    val model = LocalModel.current
    var copied by remember { mutableStateOf<String?>(null) }
    BackHandler { model.sheet = null }
    SheetFrame("Receive", trailing = { BarButton("Done", confirm = true) { model.sheet = null } }) {
        FormList {
            FormSection {
                Text(
                    "Each kind of asset has an address of its own. Give the sender the one for what is sent.",
                    style = Fonts.footnote,
                    color = LocalScheme.current.secondary,
                )
            }
            model.view?.addresses?.let { a ->
                block("Shielded", "Shielded tokens. What arrives shows here after the next sync.", a.shielded, copied) { copied = it }
                a.unshielded?.let { u ->
                    block("Unshielded", unshieldedText(model), u, copied) { copied = it }
                }
                a.dust?.let { d ->
                    block(
                        "Dust",
                        "The address Night is registered to, for the Dust it generates. Dust itself is not sent from wallet to wallet.",
                        d,
                        copied,
                    ) { copied = it }
                }
            }
        }
    }
}

/**
 * What the unshielded address is for, and when what arrives shows: only while the wallet reads its unshielded tokens,
 * from a server that serves them; as its block is committed while the topic keeps the rows current, within about 10
 * seconds while the wallet follows without it, at the next sync otherwise.
 */
private fun unshieldedText(model: AppModel): String {
    val what = "Night and other unshielded tokens. "
    val u = model.view?.unshielded
        ?: return what + "This wallet does not read them: what arrives here is not shown until the Wallet screen's Unshielded tokens section " +
            "turns the reading on."
    if (u.served == false) return what + "This server does not serve them: what arrives here is not shown."
    if (u.problem != null) return what + "The last read failed: what arrives here shows once a read passes."
    val following = model.view?.following ?: return what + "What arrives shows on the Wallet screen at the next sync."
    if (following.connected && u.topic == UnshieldedTopicState.subscribed) return what + "What arrives shows on the Wallet screen as its block is committed."
    return what + "What arrives shows on the Wallet screen within about 10 seconds of its block."
}

@Composable
private fun block(name: String, what: String, address: String, copied: String?, onCopied: (String) -> Unit) {
    val model = LocalModel.current
    FormSection(header = { Text(name, style = Fonts.headline, color = LocalScheme.current.primary) }) {
        Text(what, style = Fonts.footnote, color = LocalScheme.current.secondary)
        BreakingText(address, Modifier.testTag("address-${name.lowercase()}"))
        ActionButton(if (copied == name) "Copied" else "Copy", tag = "copy-${name.lowercase()}") {
            model.copy(address)
            onCopied(name)
        }
    }
}
