// The app's frame: the three screens of the web wallet (Wallet, Details, Config) as tabs, each under a bar with the
// Midnight mark, the app's name and the network, and the sync's status; and their sheets. While a wallet is open the tab
// bar holds Receive and Send too, between the Wallet and Details: a tap opens its sheet over the screen shown, which
// does not change, and the entry is never selected; TalkBack says so after its name (the iOS app's `TabBarHints`, here
// the click label of the two entries).
// While the activity is not resumed (the recent apps, the background, a system dialog over it) a plain cover hides the
// screen, so no snapshot of it holds a wallet's words. Leaving the foreground closes the WebSocket of the following;
// coming back syncs, then opens it again: the process's lifecycle tells the model (`AppLifecycle`), as the iOS app's
// scene phase does here.
//
// The sheets, the status's popover, Logout's alert and the menus are drawn in the activity's one window, over the
// screens, and the cover over all of them: no other window holds what the app shows. A dApp opened from Config → dApps
// shows in its modal over all of them, under the cover (spec 00104, Part 4); its session ends at Close, at a logout,
// with another wallet, and at a change of network or server.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Views/RootView.swift and Views/TabBarHints.swift.

package umbra.app

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ListAlt
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.ArrowCircleDown
import androidx.compose.material.icons.outlined.ArrowCircleUp
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.flow.drop

/** What TalkBack says of Receive and Send after their names: what a tap does (the iOS app's `TabBarHints`). */
val actionHints = mapOf(
    "Receive" to "Opens the Receive sheet over this screen. The screen does not change.",
    "Send" to "Opens the Send sheet over this screen. The screen does not change.",
)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun RootView() {
    val model = LocalModel.current
    val connector = LocalConnector.current
    val overlays = remember { Overlays() }
    val sheet = model.sheet
    val dapp = connector.session
    val sheetScheme = if (isSystemInDarkTheme()) Scheme.dark else Scheme.light
    SystemBars(lightBars = if (dapp != null || sheet != null) !sheetScheme.dark else !context(model.tab).dark)
    // The dApp's session ends with the wallet it may reach: at a logout, with another wallet, network or server.
    LaunchedEffect(connector) {
        snapshotFlow { Triple(model.state?.let { it.view.walletId }, model.config.network, model.config.server) }
            .drop(1)
            .collect { connector.walletChanged() }
    }

    CompositionLocalProvider(LocalOverlays provides overlays) {
        val resumed = rememberResumed()
        Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
            // Under the privacy cover nothing is left for TalkBack either.
            Box(Modifier.fillMaxSize().then(if (resumed) Modifier else Modifier.clearAndSetSemantics {})) {
                // What lies under a sheet, a layer or the dApp modal is left out for TalkBack, as it is not reached.
                val covered = sheet != null || overlays.shown || dapp != null
                Column(Modifier.fillMaxSize().then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (model.tab) {
                            Tab.wallet -> Framed(Tab.wallet) { WalletScreen() }
                            Tab.details -> Framed(Tab.details) { DetailsScreen() }
                            Tab.config -> Framed(Tab.config) { ConfigScreen() }
                        }
                    }
                    TabBar(context(model.tab))
                }
                if (sheet != null) {
                    // A layer over the sheet (its menu, the address book) leaves the sheet out for TalkBack too.
                    Box(Modifier.fillMaxSize().then(if (overlays.shown || dapp != null) Modifier.clearAndSetSemantics {} else Modifier)) {
                        CompositionLocalProvider(LocalScheme provides sheetScheme) {
                            when (sheet) {
                                Sheet.receive -> ReceiveSheet()
                                Sheet.send -> SendSheet()
                                Sheet.frames -> FramesSheet()
                                Sheet.syncs -> SyncsSheet()
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxSize().then(if (dapp != null) Modifier.clearAndSetSemantics {} else Modifier)) { OverlayLayer(overlays) }
                // A dApp from Config → dApps: a WebView of its own for each session.
                if (dapp != null) key(dapp.id) { DappModal(dapp) { connector.close() } }
            }
            if (!resumed) PrivacyCover()
        }
    }
}

/**
 * The tab bar's selection: a screen becomes the one shown; Receive and Send open their sheets and leave the screen
 * selected as it was.
 */
private fun select(model: AppModel, entry: BarEntry) {
    when (entry) {
        is BarEntry.screen -> model.tab = entry.tab
        BarEntry.receive -> model.openReceive()
        BarEntry.send -> model.openSend()
    }
}

/** A screen's context: the Wallet on the brand's blue, the Details light, the Config dark. */
private fun context(tab: Tab): Scheme = when (tab) {
    Tab.wallet -> Scheme.wallet
    Tab.details -> Scheme.light
    Tab.config -> Scheme.config
}

/** A screen under its bar, with the context of its tab. */
@Composable
private fun Framed(tab: Tab, content: @Composable () -> Unit) {
    val scheme = context(tab)
    CompositionLocalProvider(LocalScheme provides scheme, LocalContentColor provides scheme.primary, LocalTextStyle provides Fonts.body) {
        Column(Modifier.fillMaxSize().background(scheme.background)) {
            TopBar(tab, scheme)
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
    }
}

/** The bar over a screen: the mark, the app's name and the network at its centre, the sync's status at its end. */
@Composable
private fun TopBar(tab: Tab, scheme: Scheme) {
    val model = LocalModel.current
    Box(Modifier.fillMaxWidth().background(scheme.bar).statusBarsPadding().height(52.dp).padding(horizontal = 8.dp)) {
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.semantics(mergeDescendants = true) { heading() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                MidnightMark(if (scheme.dark) Color.White else Color.Black, Modifier.size(15.dp))
                Text("UmbraDB PIR Wallet", style = Fonts.subheadline.weight(FontWeight.SemiBold), maxLines = 1)
            }
            Text(
                networkLabel(model.view?.network ?: model.config.network),
                Modifier.testTag(if (model.tab == tab) "network" else "network-${tab.rawValue}"),
                style = Fonts.caption2.weight(FontWeight.Medium),
                color = scheme.secondary,
            )
        }
        Box(Modifier.align(Alignment.CenterEnd)) { SyncStatusView(tab) }
    }
}

/**
 * The tab bar: the three screens, and while a wallet is open Receive and Send between the Wallet and Details. A tap on a
 * screen shows it; Receive and Send open their sheets and leave the screen selected as it was.
 */
@Composable
private fun TabBar(scheme: Scheme) {
    val model = LocalModel.current
    val on = if (scheme == Scheme.wallet) Color.White else scheme.tint
    val off = scheme.secondary
    Row(
        Modifier
            .fillMaxWidth()
            .background(scheme.bar)
            .navigationBarsPadding()
            .height(56.dp)
            .testTag("tab-bar")
            .selectableGroup(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TabBarItem("Wallet", Icons.Outlined.AccountBalanceWallet, model.tab == Tab.wallet, on, off) { select(model, BarEntry.screen(Tab.wallet)) }
        if (model.state != null) {
            TabBarItem("Receive", Icons.Outlined.ArrowCircleDown, false, on, off, hint = actionHints["Receive"]) { select(model, BarEntry.receive) }
            TabBarItem("Send", Icons.Outlined.ArrowCircleUp, false, on, off, hint = actionHints["Send"]) { select(model, BarEntry.send) }
        }
        TabBarItem("Details", Icons.AutoMirrored.Outlined.ListAlt, model.tab == Tab.details, on, off) { select(model, BarEntry.screen(Tab.details)) }
        TabBarItem("Config", Icons.Outlined.Settings, model.tab == Tab.config, on, off) { select(model, BarEntry.screen(Tab.config)) }
    }
}

/** An entry of the tab bar: a screen (`hint` null), or an entry that opens a sheet, never selected, with what a tap does. */
@Composable
private fun RowScope.TabBarItem(
    title: String,
    icon: ImageVector,
    selected: Boolean,
    on: Color,
    off: Color,
    hint: String? = null,
    onClick: () -> Unit,
) {
    val color = if (selected) on else off
    Column(
        Modifier
            .weight(1f)
            .fillMaxHeight()
            .then(
                if (hint == null) Modifier.selectable(selected = selected, role = Role.Tab, onClick = onClick)
                else Modifier.clickable(role = Role.Tab, onClickLabel = hint, onClick = onClick).semantics { this.selected = false },
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(24.dp))
        Text(title, color = color, style = Fonts.caption2.weight(FontWeight.Medium))
    }
}

/** The status bar's and the navigation bar's icons: dark over a light bar, light over a dark one. */
@Composable
private fun SystemBars(lightBars: Boolean) {
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
    }
}

/** Whether the activity is resumed: SwiftUI's scene phase `active`. */
@Composable
fun rememberResumed(): Boolean {
    val state by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    return state.isAtLeast(Lifecycle.State.RESUMED)
}

/** What the screen shows while the app is not active. */
@Composable
fun PrivacyCover() {
    Box(
        Modifier
            .fillMaxSize()
            .background(Brand.blue)
            .blockTouches()
            .clearAndSetSemantics { testTag = "privacy-cover" },
        contentAlignment = Alignment.Center,
    ) {
        MidnightMark(Color.White, Modifier.size(72.dp))
    }
}
