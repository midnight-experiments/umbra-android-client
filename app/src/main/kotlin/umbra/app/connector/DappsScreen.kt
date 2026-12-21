// Config → dApps (spec 00104, Part 4): the dApp addresses the user added, an address field with Add, and each address a
// row that opens the dApp in the modal; a row is deleted by swiping it to the left (TalkBack: its action Delete). An
// address is taken as `https`, or as plain `http` for a local one; a refusal says why under the field. When this
// device's system WebView lacks the features the connector's bridge needs, the screen says so and no dApp opens.
//
// The screen shows in Config's place, with a bar that leads back to Config (the iOS app's navigation link and its back
// button); Back leads there too.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/DappsScreen.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBackIos
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun DappsScreen() {
    val connector = LocalConnector.current
    val model = LocalModel.current
    val scheme = LocalScheme.current
    var typed by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    val webViewProblem = remember { dappWebViewProblem() }
    BackHandler { connector.screenShown = false }

    fun add() {
        val refused = connector.add(typed)
        if (refused != null) {
            problem = refused
        } else {
            problem = ""
            typed = ""
        }
    }

    Column(Modifier.fillMaxSize().background(scheme.background)) {
        // The bar: back to Config, and the screen's title.
        Box(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp)) {
            Row(
                Modifier
                    .align(Alignment.CenterStart)
                    .clickable(role = Role.Button) { connector.screenShown = false }
                    .testTag("dapps-back")
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBackIos, contentDescription = null, tint = scheme.tint, modifier = Modifier.size(17.dp))
                Text("Config", style = Fonts.body, color = scheme.tint)
            }
            Text("dApps", Modifier.align(Alignment.Center).semantics { heading() }, style = Fonts.headline, color = scheme.primary)
        }
        FormList(Modifier.weight(1f)) {
            FormSection(
                header = { header("Add a dApp") },
                footer = { Text("An https address, or plain http for an address of this device or the local network.") },
            ) {
                FieldBox(
                    typed, { typed = it }, placeholder = "https://dapp.example.org", tag = "dapp-field", style = Fonts.callout.mono(),
                    keyboardType = KeyboardType.Uri, bordered = false, onDone = { add() },
                )
                ActionButton("Add", tag = "dapp-add", enabled = typed.trim(' ', '\t').isNotEmpty()) { add() }
                if (problem.isNotEmpty()) Message("The address cannot be added: $problem.", place = "dapps")
            }
            FormSection(
                header = { header("dApps") },
                footer = {
                    Text(
                        if (model.state == null) {
                            "A dApp connects to the wallet open in the app: open one first. Each connection and each transaction asks for your " +
                                "approval."
                        } else {
                            "A dApp sees the wallet's addresses and balances once you approve its connection, and asks again before each " +
                                "transaction."
                        },
                    )
                },
            ) {
                if (webViewProblem != null) Message(webViewProblem, place = "dapps-webview")
                if (connector.dapps.isEmpty()) {
                    Text("No dApp yet.", Modifier.testTag("dapps-none"), color = scheme.secondary)
                }
                for (address in connector.dapps) key(address) { DappRow(address) }
            }
        }
    }
}

/** A listed address: a tap opens it in the modal, a swipe to the left deletes it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DappRow(address: String) {
    val connector = LocalConnector.current
    val scheme = LocalScheme.current
    val state = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value == SwipeToDismissBoxValue.EndToStart) {
                connector.delete(address)
                true
            } else {
                false
            }
        },
    )
    SwipeToDismissBox(
        state = state,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(Modifier.fillMaxSize().background(Color(255, 59, 48)).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterEnd) {
                Text("Delete", color = Color.White, style = Fonts.body)
            }
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(scheme.row)
                .clickable(role = Role.Button) { connector.open(address) }
                .semantics {
                    customActions = listOf(
                        CustomAccessibilityAction("Delete") {
                            connector.delete(address)
                            true
                        },
                    )
                }
                .testTag("dapp-row-$address")
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(address, Modifier.weight(1f), style = Fonts.callout.mono(), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, tint = scheme.secondary, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun header(text: String) {
    Text(text, style = Fonts.headline, color = LocalScheme.current.primary)
}
