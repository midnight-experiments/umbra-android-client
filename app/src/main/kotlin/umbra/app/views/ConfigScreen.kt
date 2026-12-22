// The Config screen, dark: as the web wallet's Config tab (`configTab` in `src/ui/main.ts`), in its order: the addresses
// first, the UmbraDB server's and the Midnight node's, each with Test (the address as typed, saved or not), the public
// Preprod servers by default; the prover, in this app (the default) or at an external proof server with its address and
// Test (Android's own, as the web wallet's: the iOS app has none), saying that such a server is given the coins' secret
// keys; the proving material's source; the network and the genesis expected; the start date, the padding of the PIR calls,
// keeping synced data, the following of new heights and its interval; Save Changes (and Sync, with a wallet open) and
// Restore Default Settings, each on a row of its own; for an open wallet, Logout, which deletes its key and everything
// synced for it after a confirmation that its words open it again; and last, dApps, the list of dApp addresses opened
// in the dApp modal (spec 00104, Part 4), on a screen shown in Config's place. Logout is offered whatever runs: what
// runs is stopped, and its confirmation says so.
//
// What is typed is kept while the screen is left, and applied only by Save Changes. The scan of the commitments file is
// not chosen here: Android's runs on the CPU's threads.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/ConfigScreen.swift.

package umbra.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

@Composable
fun ConfigScreen() {
    val model = LocalModel.current
    val connector = LocalConnector.current
    val prover = LocalProver.current
    val transfer = LocalTransfer.current
    // Whether Logout's confirmation shows.
    var confirmingLogout by remember { mutableStateOf(false) }
    if (connector.screenShown) {
        DappsScreen()
        return
    }
    FormList {
        addresses()
        network()
        sync()
        actions()
        model.state?.let { thisWallet(it, onLogout = { confirmingLogout = true }) }
        dapps()
    }
    if (confirmingLogout) {
        Overlay {
            Alert(
                title = "Log out of this wallet?",
                message = logoutStops(model) + "Its key and everything synced for it are deleted from this device. To open it again you need its " +
                    "words (or its Zswap seed): without them, this wallet cannot be opened.",
                confirm = "Logout",
                onConfirm = {
                    confirmingLogout = false
                    model.launch {
                        logout()
                        // The wallet's proofs and its last transfer go with it.
                        prover.forget()
                        transfer.reset()
                    }
                },
                onCancel = { confirmingLogout = false },
            )
        }
    }
}

/**
 * What Logout's confirmation says of the request that runs, if one does: "Syncing stops now, with no server waited
 * for. "
 */
private fun logoutStops(model: AppModel): String {
    val what = model.busy.trimEnd('…', '.')
    return if (what.isEmpty()) "" else "$what stops now, with no server waited for. "
}

// The addresses.

@Composable
private fun addresses() {
    val model = LocalModel.current
    FormSection(header = { header("Addresses") }) {
        address(
            UrlKey.server,
            "UmbraDB server (base URL)",
            text = model.draft.server,
            onText = { model.draft = model.draft.copy(server = it) },
            hint = "The private-sync server the wallet syncs from: the public Preprod server by default. A server of your own is typed here.",
        )
        address(
            UrlKey.node,
            "Midnight Node RPC",
            text = model.draft.node,
            onText = { model.draft = model.draft.copy(node = it) },
            hint = "Where a transfer is submitted, after the node's verdict and a second reading of the root it states. Empty: no node, " +
                "and nothing can be sent.",
        )
        proving()
        MaterialSourceField()
    }
}

/** Where a transfer is proved: in this app, or at an external proof server, with its address and Test. */
@Composable
private fun proving() {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    val atServer = model.draft.proving == AppConfig.provingAtServer
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PickerRow(
            title = "Prover",
            options = listOf(AppConfig.provingInApp to "In this app", AppConfig.provingAtServer to "External proof server"),
            selection = model.draft.proving,
            onSelect = { model.draft = model.draft.copy(proving = it) },
            tag = "prover-picker",
        )
        Text(
            if (atServer) {
                "A transfer's proofs are made at the proof server below, which is given the coins' secret keys and the Dust secret key: " +
                    "it should be your own, run without its verbose logging, which writes each request to its log. This app's check " +
                    "that the device has the memory a proof needs does not apply."
            } else {
                "A transfer's proofs are made in this app, and the coins' secret keys do not leave the device."
            },
            Modifier.testTag("prover-hint"),
            style = Fonts.caption,
            color = if (atServer) Brand.warning else scheme.secondary,
        )
    }
    if (atServer) {
        address(
            UrlKey.prover,
            "Proof server (base URL)",
            text = model.draft.proofServer,
            onText = { model.draft = model.draft.copy(proofServer = it) },
            hint = "A proof server of the chain's ledger release, such as midnightntwrk/proof-server:9.0.0 run on a machine of your own; " +
                "plain http:// only to a local address. Test asks its version and whether it takes jobs; nothing is proved.",
        )
    }
}

@Composable
private fun address(which: UrlKey, label: String, text: String, onText: (String) -> Unit, hint: String) {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = Fonts.subheadline.weight(FontWeight.Medium))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FieldBox(
                value = text,
                onValueChange = onText,
                placeholder = if (which == UrlKey.node) "ws://…" else "http://…",
                modifier = Modifier.weight(1f),
                tag = "address-${which.rawValue}",
                style = Fonts.callout.mono(),
                keyboardType = KeyboardType.Uri,
            )
            ActionButton(
                "Test",
                tag = "test-${which.rawValue}",
                look = ButtonLook.bordered,
                enabled = model.tests[which]?.outcome != UrlTest.Outcome.running,
                wide = false,
            ) { model.launch { test(which) } }
        }
        model.tests[which]?.let { t ->
            Text(
                t.text,
                Modifier.testTag("test-result-${which.rawValue}"),
                style = Fonts.footnote,
                color = when (t.outcome) {
                    UrlTest.Outcome.ok -> Color(0.37f, 0.84f, 0.6f)
                    UrlTest.Outcome.failed -> Color(0.95f, 0.49f, 0.51f)
                    else -> scheme.secondary
                },
            )
        }
        Text(hint, style = Fonts.caption, color = scheme.secondary)
    }
}

// The network.

@Composable
private fun network() {
    val model = LocalModel.current
    FormSection(header = { header("Network") }) {
        PickerRow(
            title = "Network",
            options = networks.map { it.key to it.label },
            selection = model.draft.network,
            onSelect = { model.pickNetwork(it) },
            tag = "network-picker",
        )
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Genesis expected (empty takes the server's)", style = Fonts.subheadline.weight(FontWeight.Medium))
            // One line that scrolls: a field that wraps a hash breaks it where it wraps.
            FieldBox(
                value = model.draft.genesis,
                onValueChange = { model.draft = model.draft.copy(genesis = it) },
                placeholder = "64 hex digits",
                modifier = Modifier.fillMaxWidth(),
                tag = "genesis",
                style = Fonts.caption.mono(),
            )
        }
    }
}

// The sync.

/** Today, in UTC. */
private fun today(): LocalDate = LocalDate.now(ZoneOffset.UTC)

/** The start date typed, or today when it is not a day. */
private fun startDate(text: String): LocalDate = try {
    LocalDate.parse(text, dayFormatter)
} catch (e: DateTimeParseException) {
    today()
}

@Composable
private fun sync() {
    val model = LocalModel.current
    val scheme = LocalScheme.current
    var picking by remember { mutableStateOf(false) }
    FormSection(header = { header("Sync") }) {
        ToggleRow(
            checked = model.draft.startDate.isNotEmpty(),
            onCheckedChange = { on -> model.draft = model.draft.copy(startDate = if (on) today().format(dayFormatter) else "") },
            tag = "start-date-switch",
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Wallet's start date")
                Text("Off reads every file from its start", style = Fonts.caption, color = scheme.secondary)
            }
        }
        if (model.draft.startDate.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Start date (UTC)", Modifier.weight(1f))
                Text(
                    startDate(model.draft.startDate).format(dayFormatter),
                    Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(scheme.primary.copy(alpha = 0.12f))
                        .clickable(role = Role.Button) { picking = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    color = scheme.tint,
                )
            }
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PickerRow(
                title = "Padding of the PIR calls",
                options = paddingTexts.map { it.padding.rawValue to it.padding.rawValue },
                selection = model.draft.padding,
                onSelect = { model.draft = model.draft.copy(padding = it) },
                tag = "padding-picker",
            )
            Text(paddingTexts.firstOrNull { it.padding.rawValue == model.draft.padding }?.text ?: "", style = Fonts.footnote)
            Text(
                "A call's requests to a table are the wallet's rows, then dummies up to this count. The server sees the count, never which rows. " +
                    "Fewer dummies upload less and show more of how many rows the wallet reads.",
                style = Fonts.caption,
                color = scheme.secondary,
            )
        }
        ToggleRow(
            checked = model.draft.persist,
            onCheckedChange = { model.draft = model.draft.copy(persist = it) },
            tag = "persist-switch",
        ) {
            Text("Keep what is synced on this device (never the key), so the next sync reads only what is new")
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ToggleRow(
                checked = model.draft.follow,
                onCheckedChange = { model.draft = model.draft.copy(follow = it) },
                tag = "follow-switch",
            ) { Text("Follow new heights") }
            StepperRow(
                value = model.draft.delay.toLong(),
                range = 0L..1000L,
                onChange = { model.draft = model.draft.copy(delay = it.toInt()) },
                tag = "delay-stepper",
            ) {
                Text(
                    if (model.draft.delay == 0) "Read what is found at once (0)" else "Read what is found after ${plural(model.draft.delay, "block")}",
                )
            }
            Text(
                "When an update finds something of this wallet's in the new bytes (a coin, a Dust chain that moved), it shows as incoming, " +
                    "and the wallet reads it privately (the manifest, the masks that changed, the calls) after this many blocks; 0, the default, " +
                    "reads it at once. With nothing found an update sends no call. Incremental Sync reads everything at once. The WebSocket closes " +
                    "when the app leaves the foreground; after a minute away the wallet updates on return.",
                style = Fonts.caption,
                color = scheme.secondary,
            )
        }
    }
    if (picking) {
        Overlay {
            StartDatePicker(
                selection = startDate(model.draft.startDate),
                onSelect = { model.draft = model.draft.copy(startDate = it.format(dayFormatter)) },
                onDismiss = { picking = false },
            )
        }
    }
}

/**
 * The start date's calendar, over the screen as the iOS compact date picker's: a day up to today, in UTC, taken as soon
 * as it is tapped; a tap outside closes it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StartDatePicker(selection: LocalDate, onSelect: (LocalDate) -> Unit, onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)
    val last = today().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val state = rememberDatePickerState(
        initialSelectedDateMillis = selection.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis <= last
            override fun isSelectableYear(year: Int): Boolean = year <= today().year
        },
    )
    LaunchedEffect(state.selectedDateMillis) {
        val millis = state.selectedDateMillis ?: return@LaunchedEffect
        val day = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
        if (day != selection) onSelect(day)
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).pointerInput(Unit) { detectTapGestures { onDismiss() } },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(360.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White)
                .pointerInput(Unit) { detectTapGestures { } }
                .testTag("start-date-picker"),
        ) {
            DatePicker(state = state, title = null, headline = null, showModeToggle = false)
        }
    }
}

// Save Changes, Restore Default Settings.

/** The two buttons, each on a row of its own and as wide as it. */
@Composable
private fun actions() {
    val model = LocalModel.current
    FormSection {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ActionButton(
                if (model.state != null) "Save Changes and Sync" else "Save Changes",
                tag = "save-config",
                look = ButtonLook.prominent,
                enabled = !model.running,
                large = true,
                wide = true,
            ) { model.launch { applyConfig() } }
            ActionButton(
                "Restore Default Settings",
                tag = "defaults",
                look = ButtonLook.bordered,
                enabled = !model.running,
                large = true,
                wide = true,
            ) { model.restoreDefaults() }
        }
        if (model.running) {
            Text(model.busy, style = Fonts.footnote)
        } else if (model.error.isNotEmpty()) {
            Message(model.error, place = "config")
        } else if (model.notice.isNotEmpty()) {
            Message(model.notice, bad = false, place = "config")
        }
    }
}

// This wallet.

@Composable
private fun thisWallet(s: WalletState, onLogout: () -> Unit) {
    FormSection(header = { header("This wallet") }) {
        PairRow(name = "Wallet", value = s.view.walletId, mono = true)
        PairRow(name = "Server", value = s.view.server, mono = true, long = true)
        PairRow(name = "Genesis", value = s.view.genesis ?: "not read yet", mono = true, long = true)
        ActionButton("Logout", tag = "logout", destructive = true) { onLogout() }
        Text(
            "Logout stops what the wallet is doing (a sync, an update), with no server waited for, closes this wallet and deletes " +
                "from this device its key, kept in the Keystore, and everything synced for it, from every server; the first screen " +
                "returns, and the settings above stay. Opening the wallet again takes its words, and its first sync reads everything " +
                "again.",
            style = Fonts.caption,
            color = LocalScheme.current.secondary,
        )
    }
}

// dApps.

/** The dApps the user added (spec 00104, Part 4), on a screen of their own. */
@Composable
private fun dapps() {
    val connector = LocalConnector.current
    FormSection(header = { header("dApps") }) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { connector.screenShown = true }
                .testTag("dapps")
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("dApps", Modifier.weight(1f))
            Text(if (connector.dapps.isEmpty()) "none" else "${connector.dapps.size}", color = LocalScheme.current.secondary)
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = LocalScheme.current.secondary)
        }
    }
}

@Composable
private fun header(text: String) {
    Text(text, style = Fonts.headline, color = LocalScheme.current.primary)
}

/** A day as `YYYY-MM-DD`, in UTC. */
val dayFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT).withZone(ZoneOffset.UTC)
