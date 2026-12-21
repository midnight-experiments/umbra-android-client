// Config → dApps (spec 00104, Part 4): the dApp addresses the user added, kept in the app's settings (public addresses,
// nothing secret), and the dApp open in the modal, one at a time. An address is added only as `https`, or as plain
// `http` for a local one (`dappAddressProblem`). Tapping one opens it in the modal (`DappModal`), a session of its own
// (`DappSession`); closing the modal ends the session, and so do a logout, another wallet and another network. When the
// WebView's renderer ends, the session ends and a new one opens the same address in a new WebView.
//
// In debug builds `-UmbraUITestDapp <address>` adds an address at launch, for the UI tests, and `-UmbraUITestReset`
// empties the list (`Fixtures.dapps`).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/ConnectorModel.swift.

package umbra.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import umbra.wallet.dappAddressProblem

/** The connector's model, as the screens reach it. */
val LocalConnector = staticCompositionLocalOf<ConnectorModel> { error("no ConnectorModel") }

class ConnectorModel(private val settings: SettingsStore = Settings.store) {
    var dapps by mutableStateOf(emptyList<String>())
        private set

    /** The dApp open in the modal. */
    var session by mutableStateOf<DappSession?>(null)
        private set

    /** Whether Config shows the dApps screen (the iOS app's navigation link to it). */
    var screenShown by mutableStateOf(false)

    private var app: AppModel? = null
    private var prover: ProverModel? = null
    private var transfer: TransferModel? = null

    init {
        val kept = read()
        val listed = Fixtures.dapps(kept)
        if (listed != kept) write(listed)
        dapps = listed
    }

    fun attach(app: AppModel, prover: ProverModel, transfer: TransferModel) {
        this.app = app
        this.prover = prover
        this.transfer = transfer
    }

    /** Adds an address; returns why it cannot be added, or null. */
    fun add(text: String): String? {
        val address = trimmingSpacesAndNewlines(text)
        dappAddressProblem(address)?.let { return it }
        if (dapps.contains(address)) return "this address is in the list already"
        dapps = dapps + address
        write(dapps)
        return null
    }

    fun delete(address: String) {
        dapps = dapps.filter { it != address }
        write(dapps)
    }

    /** Opens a listed address in the modal; not when the WebView lacks what the bridge needs (`dappWebViewProblem`). */
    fun open(address: String) {
        val app = app
        val prover = prover
        val transfer = transfer
        if (session != null || dappAddressProblem(address) != null || app == null || prover == null || transfer == null) return
        if (dappWebViewProblem() != null) return
        val opened = DappSession(address = address)
        opened.attach(app = app, prover = prover, transfer = transfer)
        session = opened
    }

    /** The modal's Close (and Back): the session ends, as a navigation of the main frame ends a document. */
    fun close() {
        session?.end("the wallet's page for this dApp was closed: open it again and connect")
        session = null
    }

    /** The wallet was logged out, another opened, or the network or server changed: the session ends. */
    fun walletChanged() {
        val session = session ?: return
        session.end("the wallet was logged out, or another wallet or network was opened: connect again")
        this.session = null
    }

    /**
     * The WebView's renderer ended (`onRenderProcessGone`): the WebView is not to be used again, so `ended`'s session
     * ends and a new one opens the dApp's address, which the modal shows in a new WebView with the script and the
     * listener added again (iOS reloads the page in the same web view).
     */
    fun rendererGone(ended: DappSession) {
        if (session !== ended) return
        ended.end(DappSession.moved)
        session = null
        open(ended.address)
    }

    private fun read(): List<String> {
        val text = settings.string(KEY) ?: return emptyList()
        return runCatching { Json.decodeFromString(ListSerializer(String.serializer()), text) }.getOrDefault(emptyList())
    }

    private fun write(list: List<String>) {
        settings.setString(KEY, Json.encodeToString(ListSerializer(String.serializer()), list))
    }

    companion object {
        private const val KEY = "umbra-dapps"
    }
}
