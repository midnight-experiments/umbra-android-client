// One opening of a dApp in the modal (spec 00104, Part 4): the bridge between its page and the wallet, and the DApp
// Connector API's methods, as the web wallet's connector answers them (`src/connector/service.ts`, `umbra-web-client`):
// the same method signatures, refusals and approvals.
//
// - **The bridge**: the injected script (`ConnectorScript`) posts each message through the bridge object
//   `umbraConnector` with an id, and the reply returns through the document's reply proxy with that id. A hello gives the
//   main frame's document its token (`ConnectorGate`) and ties the document to its proxy (one per document on WebView
//   124, as measured); every call names the token and is refused from a frame, from another origin, from an earlier
//   document, through another proxy, or once the session ended, and a hello through the proxy of an earlier document is
//   refused too. A message from a frame, one that is not text, and one longer than any the page sends are refused before
//   their text is read. The app's asks to the page go through the document's proxy and are answered through the bridge
//   object with the ask's id, taken from the document's proxy and origin only.
// - **What a call belongs to**: one document, its origin, the wallet open when it connected and its network. A
//   navigation of the main frame ends the document's calls, approvals, handles and connection; closing the modal, a
//   logout, another wallet and another network end the session. Work under way is dropped: its reply is answered
//   `Disconnected` at once, its approval refused, its proof's result discarded, and nothing is held or returned after.
// - **Approvals**: native, one at a time (`ApprovalQueue`), each naming the page's origin; a refusal answers `Rejected`.
//   The calls that build a transaction (`makeTransfer`, `balanceUnsealedTransaction`) run one at a time, from their
//   draft to the transaction handed back, and not while the Send sheet sends a transfer.
//
// Everything here runs on the main thread, where the WebView's listener calls in and the calls' coroutines run (the
// Swift's main actor). The transactions, the circuits and the asks to the page are in `DappTransactions.kt` and
// `DappCircuits.kt`.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/DappSession.swift.

package umbra.app

import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.JavaScriptReplyProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import umbra.client.JSON
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.wallet.ApprovalQueue
import umbra.wallet.ApprovalRequest
import umbra.wallet.ConnectorAPI
import umbra.wallet.ConnectorCall
import umbra.wallet.ConnectorDocument
import umbra.wallet.ConnectorError
import umbra.wallet.ConnectorErrorCode
import umbra.wallet.ConnectorGate
import umbra.wallet.DocumentLife
import umbra.wallet.PageValue
import umbra.wallet.TurnLock
import umbra.wallet.WalletView
import umbra.wallet.bech32mEncode
import umbra.wallet.connectorError
import umbra.wallet.connectorReason
import umbra.wallet.connectorReply
import uniffi.ps_client.circuitLimits
import java.lang.ref.WeakReference
import java.net.URI
import java.util.UUID

/** A connection of the page: the network and the wallet it was made with, and the transactions it was given. */
data class DappConnection(
    val id: Int,
    val network: String,
    val walletId: String,
    /**
     * The transactions this connection's calls returned, by their bytes in hex (a `ByteArray` is equal to itself only):
     * `submitTransaction` sends these without an approval.
     */
    val returned: Set<String> = emptySet(),
)

class DappSession(
    /** The address the user opened. */
    val address: String,
) {
    val id: UUID = UUID.randomUUID()

    /** The page's address now, for the modal's bar. */
    var shown by mutableStateOf(address)
        private set
    var ended by mutableStateOf(false)
        private set
    val approvals = ApprovalQueue()
    val gate = ConnectorGate()

    var app: AppModel? = null
        private set
    var prover: ProverModel? = null
        private set
    var transfer: TransferModel? = null
        private set

    /** The modal's WebView while it shows the page (the iOS session's `webView`): set and cleared by the modal. */
    var webView: WebView? = null

    // The document's state: reset by a navigation of the main frame.
    var connection: DappConnection? = null
    private var nextConnection = 1

    /** The reply proxy of the document the gate answers: the app's asks go through it, and a call through another is refused. */
    private var documentProxy: JavaScriptReplyProxy? = null

    /**
     * The proxies that said hello, held weakly and compared by identity: a hello through one of them that is not the
     * current document's comes from an earlier document.
     */
    private val greeted = ArrayList<WeakReference<JavaScriptReplyProxy>>()

    /** The replies waiting, by call: answered once, `Disconnected` when the document or the session ends first. */
    private val replies = HashMap<UUID, Reply>()
    private val tasks = HashMap<UUID, Job>()

    /** The app's asks to the page waiting for their answer, by id. */
    private val asks = HashMap<Long, CompletableDeferred<JSONValue>>()
    private var nextAsk = 1L

    /** Proving providers this document got, each standing for a key material provider of the page. */
    val providers = HashMap<String, String>()
    var nextProvider = 1

    /** The page's key material, by "proving provider / key location / piece", for this document alone. */
    val material = HashMap<String, ByteArray>()
    val materialAsked = HashMap<String, Deferred<ByteArray>>()
    var circuitsOutstanding = 0

    /** The prover's requests of this document, cancelled when it ends. */
    val proving = HashSet<UUID>()

    /** One transaction-building call at a time. */
    val building = TurnLock()

    /** One ask for the page's key material at a time, so that what crosses stays within the room the limits leave. */
    val asking = TurnLock()

    /** Counts the documents: a result of an earlier one is dropped. */
    var epoch = 0
        private set

    /** This document's life, as work queued on the wallet reads it. */
    var life = DocumentLife()
        private set

    /** Where the calls run: the main thread, dispatched, so a call's task is kept before it starts. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun attach(app: AppModel, prover: ProverModel, transfer: TransferModel) {
        this.app = app
        this.prover = prover
        this.transfer = transfer
    }

    /** Where a message's reply goes: the proxy it came through, with its id. */
    private class Reply(private val proxy: JavaScriptReplyProxy, private val id: JSONValue) {
        operator fun invoke(reply: JSONValue) {
            try {
                proxy.postMessage(JSONValue.`object`(listOf("id" to id, "reply" to reply)).compactText)
            } catch (e: Exception) {
                // The page went with its WebView: no one waits for the reply.
            }
        }
    }

    /**
     * The page's document is gone (Android's counterpart of a navigation that committed): the main frame's
     * `onPageStarted` (WebView 124 calls it before the new document's first message, and not for `pushState`), or the
     * modal's WebView let go. Its calls, approvals, handles and connection end.
     */
    fun documentGone() {
        val navigation = Any()
        gate.navigationStarted(navigation)
        if (gate.navigationEnded(navigation, committed = true)) resetDocument(moved)
    }

    /** The session ends for good: the modal closed, the wallet logged out or another opened, or the network changed. */
    fun end(reason: String) {
        if (ended) return
        gate.end(reason)
        resetDocument(reason)
        ended = true
    }

    private fun resetDocument(reason: String) {
        epoch += 1
        life.end()
        life = DocumentLife()
        val error = ConnectorError(ConnectorErrorCode.disconnected, reason)
        approvals.clear(error)
        for (task in tasks.values) task.cancel()
        tasks.clear()
        val waiting = replies.values.toList()
        replies.clear()
        for (reply in waiting) reply(connectorReply(Result.failure(error)))
        for (id in proving) prover?.cancel(id)
        proving.clear()
        for (task in materialAsked.values) task.cancel()
        materialAsked.clear()
        for (answer in asks.values) answer.cancel()
        asks.clear()
        documentProxy = null
        connection = null
        providers.clear()
        material.clear()
        circuitsOutstanding = 0
        val moved = ConnectorError(ConnectorErrorCode.disconnected, moved)
        building.reset(moved)
        asking.reset(moved)
    }

    fun showAddress(url: String?) {
        shown = url ?: shown
    }

    // The bridge.

    /**
     * A message of the page, as the WebView's listener gives it: its text, the origin of the frame that sent it, whether
     * that frame is the main one, and its document's reply proxy. The hello, a call, or the answer to an ask.
     */
    fun received(text: String?, origin: String, isMainFrame: Boolean, proxy: JavaScriptReplyProxy) {
        // Refused before the text is read: a message that is not text, one from a frame, and one longer than any the page
        // sends. The refusal carries the id the message starts with, as the injected script writes it; an answer to an
        // ask gets none.
        val early: String? = when {
            text == null -> "a message to the wallet is JSON text"
            !isMainFrame -> "the wallet answers the page's main frame only"
            text.length > messageLimit -> "a message of ${int(text.length)} characters is over the wallet's limit of ${int(messageLimit)}"
            else -> null
        }
        if (early != null || text == null) {
            if (text?.startsWith("{\"answer\":") != true) {
                Reply(proxy, leadingId(text))(connectorReply(Result.failure(ConnectorError(ConnectorErrorCode.invalidRequest, early ?: ""))))
            } else if (isMainFrame && proxy === documentProxy && origin == gate.document?.origin) {
                // An answer over the limit ends its ask with the refusal, read no further than its id: the call that
                // asked fails, where it would wait for an answer that cannot come.
                leadingAnswer(text)?.let { id ->
                    asks[id]?.complete(JSONValue.`object`(listOf("ok" to JSONValue.bool(false), "reason" to JSONValue.string(early ?: ""))))
                }
            }
            return
        }
        val body = runCatching { JSON.value(text) }.getOrNull()
        body?.get("answer")?.let { answer ->
            // An answer to an ask: taken through the document's proxy, from its origin, only.
            val id = answer.int
            if (proxy === documentProxy && origin == gate.document?.origin && id != null) asks[id]?.complete(body["reply"] ?: JSONValue.`null`)
            return
        }
        val reply = Reply(proxy, body?.get("id") ?: JSONValue.`null`)
        if (body?.get("hello") != null) {
            try {
                gate.ended?.let { throw ConnectorError(ConnectorErrorCode.disconnected, it) }
                if (body["hello"]?.bool != true) throw ConnectorError(ConnectorErrorCode.invalidRequest, "a malformed hello: its value is true")
                // One proxy per document: a hello through a proxy that said hello before, and is not the current
                // document's, comes from an earlier document.
                greeted.removeAll { it.get() == null }
                if (proxy !== documentProxy && greeted.any { it.get() === proxy }) {
                    throw ConnectorError(ConnectorErrorCode.disconnected, otherDocument)
                }
                val said = gate.hello(origin = origin, isMainFrame = isMainFrame)
                // A later hello is a new document: the one before it ended.
                if (said.replaced) resetDocument(moved)
                documentProxy = proxy
                if (greeted.none { it.get() === proxy }) greeted.add(WeakReference(proxy))
                reply(connectorReply(Result.success(PageValue.string(said.token))))
            } catch (e: Exception) {
                reply(connectorReply(Result.failure(connectorError(e))))
            }
            return
        }
        val call: ConnectorCall
        val document: ConnectorDocument
        try {
            call = ConnectorCall.read(body ?: JSONValue.`null`)
            document = gate.admit(token = call.token, origin = origin, isMainFrame = isMainFrame)
            // One proxy per document: a call through another comes from another document.
            if (proxy !== documentProxy) throw ConnectorError(ConnectorErrorCode.disconnected, otherDocument)
        } catch (e: Exception) {
            reply(connectorReply(Result.failure(connectorError(e))))
            return
        }
        val id = UUID.randomUUID()
        replies[id] = reply
        val mine = epoch
        tasks[id] = scope.launch {
            val result: Result<PageValue> = try {
                Result.success(handle(call, document))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(connectorError(e))
            }
            if (epoch != mine) return@launch
            tasks.remove(id)
            replies.remove(id)?.invoke(connectorReply(result))
        }
    }

    /**
     * Asks the page's key material provider for a piece through the document's proxy, with its token; the page's
     * answer (`{ok, bytes}`, `{ok: false, size}` or `{ok: false, reason}`) comes back through the bridge object with the
     * ask's id. Android's counterpart of the iOS session's `callAsyncJavaScript` of `__umbraConnectorAsk`.
     */
    suspend fun askPage(handle: String, piece: String, location: String, max: Int): JSONValue {
        val proxy = documentProxy
        val token = gate.document?.token
        if (proxy == null || token == null) throw ConnectorError(ConnectorErrorCode.disconnected, moved)
        val id = nextAsk++
        val answer = CompletableDeferred<JSONValue>()
        asks[id] = answer
        try {
            proxy.postMessage(
                JSONValue.`object`(
                    listOf(
                        "ask" to JSONValue.number(JSONNumber(id)), "token" to JSONValue.string(token), "handle" to JSONValue.string(handle),
                        "piece" to JSONValue.string(piece), "location" to JSONValue.string(location),
                        "max" to JSONValue.number(JSONNumber(max.toLong())),
                    ),
                ).compactText,
            )
            return answer.await()
        } finally {
            if (asks[id] === answer) asks.remove(id)
        }
    }

    /** Whether a call of document `epoch` may still act: its document is the page's, and its task was not cancelled. */
    suspend fun stillCurrent(mine: Int) {
        if (!currentCoroutineContext().isActive || mine != epoch || ended) {
            throw ConnectorError(ConnectorErrorCode.disconnected, gate.ended ?: moved)
        }
    }

    /** `stillCurrent`, and the connection's wallet still the one open on its network: right before a submission. */
    suspend fun stillAllowed(mine: Int, connection: DappConnection) {
        stillCurrent(mine)
        checkWallet(connection)
    }

    // The methods.

    private suspend fun handle(call: ConnectorCall, document: ConnectorDocument): PageValue {
        when (call.method) {
            "connect" -> return connect(call, document)
            "getConnectionStatus" -> {
                val connection = connection ?: return PageValue.`object`(mapOf("status" to PageValue.string("disconnected")))
                return PageValue.`object`(mapOf("status" to PageValue.string("connected"), "networkId" to PageValue.string(connection.network)))
            }
            // Approvals are asked per call, whatever the page hints.
            "hintUsage" -> return PageValue.undefined
        }
        if (ConnectorAPI.notImplemented.contains(call.method)) {
            throw ConnectorError(ConnectorErrorCode.invalidRequest, ConnectorAPI.notImplementedReason(call.method))
        }
        val connection = connection
            ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet is not connected to this page: call connect first")
        checkWallet(connection)
        return when (call.method) {
            "getConfiguration" -> configuration(connection)
            "getShieldedAddresses" -> shieldedAddresses()
            "getUnshieldedAddress" -> {
                val unshielded = view().addresses.unshielded
                    ?: throw ConnectorError(ConnectorErrorCode.internalError, "the wallet was opened from a Zswap seed: it has no unshielded key")
                PageValue.`object`(mapOf("unshieldedAddress" to PageValue.string(unshielded)))
            }
            "getDustAddress" -> {
                val dust = view().addresses.dust
                    ?: throw ConnectorError(ConnectorErrorCode.internalError, "the wallet was opened from a Zswap seed: it has no Dust key")
                PageValue.`object`(mapOf("dustAddress" to PageValue.string(dust)))
            }
            "getShieldedBalances" -> {
                val v = syncedView()
                val balances = LinkedHashMap<String, PageValue>()
                for (b in v.balances) balances.putIfAbsent(b.type, PageValue.bigint(b.value))
                PageValue.`object`(balances)
            }
            "getDustBalance" -> dustBalance()
            "submitTransaction" -> submitTransaction(call, document, connection)
            "makeTransfer" -> makeTransfer(call, document, connection)
            "balanceUnsealedTransaction" -> balanceUnsealedTransaction(call, document, connection)
            "getProvingProvider" -> getProvingProvider(call)
            "check" -> check(call, connection)
            "prove" -> prove(call, connection)
            else -> throw ConnectorError(ConnectorErrorCode.invalidRequest, ConnectorAPI.notImplementedReason(call.method))
        }
    }

    /**
     * Opens a connection after the user's approval, naming the page's origin and the network. A network other than the
     * open wallet's is refused before anything is shown; with no wallet open there is nothing to connect to.
     */
    private suspend fun connect(call: ConnectorCall, document: ConnectorDocument): PageValue {
        val networkId = call.arg(0).string
        if (networkId.isNullOrEmpty()) throw ConnectorError(ConnectorErrorCode.invalidRequest, "connect takes a network id")
        val state = app?.state ?: throw ConnectorError(ConnectorErrorCode.internalError, "no wallet is open in the app: open one, then connect")
        val network = state.view.network
        if (networkId != network) {
            throw ConnectorError(ConnectorErrorCode.invalidRequest, "the dApp asks for the network $networkId, and the wallet is set to $network")
        }
        val mine = epoch
        approve(
            document, "Connect",
            listOf(
                "${document.origin} asks to connect to this wallet on $network.",
                "It will see the wallet's addresses and balances, and ask again before each transaction.",
            ),
        )
        stillCurrent(mine)
        // A connection made again keeps the transactions it was returned.
        if (connection == null) {
            connection = DappConnection(id = nextConnection, network = network, walletId = state.view.walletId)
            nextConnection += 1
        }
        return PageValue.undefined
    }

    /** The approval of `title`, naming the page's origin; a refusal answers `Rejected`. */
    suspend fun approve(document: ConnectorDocument, title: String, lines: List<String>) {
        val approved = approvals.ask(ApprovalRequest(origin = document.origin, title = title, lines = lines))
        if (!approved) throw ConnectorError(ConnectorErrorCode.rejected, "the user refused: ${title.lowercase()}")
    }

    /** The connection's wallet is still the one open, on its network; otherwise the session ends. */
    fun checkWallet(connection: DappConnection) {
        val state = app?.state
        if (state == null || state.view.walletId != connection.walletId || state.view.network != connection.network) {
            val reason = "the wallet was logged out, or another wallet or network was opened, since this connection was made: connect again"
            end(reason)
            throw ConnectorError(ConnectorErrorCode.disconnected, reason)
        }
    }

    /** The wallet's view, after the requests before it (a sync under way among them). */
    suspend fun view(): WalletView = state().view

    /**
     * The wallet's view as of its last sync, after the requests before it; `InternalError` when no sync has passed, as
     * the web wallet's connector answers balances and drafts.
     */
    suspend fun syncedView(): WalletView {
        val state = state()
        if (!state.synced) {
            throw ConnectorError(ConnectorErrorCode.internalError, "the wallet has not synced yet" + (app?.syncFailure?.let { ": ${clause(it)}" } ?: ""))
        }
        return state.view
    }

    private suspend fun state(): WalletState {
        val app = app ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
        try {
            return app.model.inLine { it.currentState(version = 0, scanSetup = null) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ConnectorError(ConnectorErrorCode.internalError, "the wallet could not be read: ${clause(connectorReason(e))}")
        }
    }

    /**
     * The official indexer's GraphQL paths on Config's UmbraDB server, which refuses them plainly; Config's node and
     * the network. A refusal names the setting, never its value.
     */
    private fun configuration(connection: DappConnection): PageValue {
        val config = app?.config ?: throw ConnectorError(ConnectorErrorCode.disconnected, "the wallet closed")
        fun url(field: String, value: String, schemes: List<String>): URI {
            val u = if (value.trim(' ', '\t') == value) runCatching { URI(value) }.getOrNull() else null
            val scheme = u?.scheme
            val host = u?.host
            if (u == null || scheme == null || scheme !in schemes || host.isNullOrEmpty()) {
                val what = if (value.isEmpty()) "is not set" else "is not a ${schemes.joinToString(" or ") { "$it:" }} URL with a host"
                throw ConnectorError(ConnectorErrorCode.internalError, "the wallet's $field $what")
            }
            return u
        }
        val server = url("UmbraDB server", config.server, listOf("http", "https"))
        url("node", config.node, listOf("ws", "wss", "http", "https"))
        val path = (server.path ?: "").trimEnd('/')
        val host = server.host
        val shownHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
        val base = "$shownHost${if (server.port >= 0) ":${server.port}" else ""}$path"
        val secure = server.scheme == "https"
        return PageValue.`object`(
            mapOf(
                "indexerUri" to PageValue.string("${if (secure) "https" else "http"}://$base/api/v4/graphql"),
                "indexerWsUri" to PageValue.string("${if (secure) "wss" else "ws"}://$base/api/v4/graphql"),
                "substrateNodeUri" to PageValue.string(config.node),
                "networkId" to PageValue.string(connection.network),
            ),
        )
    }

    /** The shielded address, and its two keys as the wallet SDK writes them in Bech32m. */
    private suspend fun shieldedAddresses(): PageValue {
        val v = view()
        val decoded = Bech32m.decode(v.addresses.shielded)
        if (decoded == null || decoded.bytes.size != 64) {
            throw ConnectorError(ConnectorErrorCode.internalError, "the wallet's shielded address does not read as two keys")
        }
        val prefix = { type: String -> if (v.network == "mainnet") "mn_$type" else "mn_${type}_${v.network}" }
        return PageValue.`object`(
            mapOf(
                "shieldedAddress" to PageValue.string(v.addresses.shielded),
                "shieldedCoinPublicKey" to PageValue.string(bech32mEncode(prefix = prefix("shield-cpk"), bytes = decoded.bytes.copyOfRange(0, 32))),
                "shieldedEncryptionPublicKey" to PageValue.string(bech32mEncode(prefix = prefix("shield-epk"), bytes = decoded.bytes.copyOfRange(32, 64))),
            ),
        )
    }

    /** The Dust balance and its cap: what the Night behind the chains not spent can generate. */
    private suspend fun dustBalance(): PageValue {
        val v = syncedView()
        val dust = v.dust ?: throw ConnectorError(ConnectorErrorCode.internalError, "the wallet was opened from a Zswap seed: it has no Dust key")
        return PageValue.`object`(mapOf("cap" to PageValue.bigint(dust.cap), "balance" to PageValue.bigint(dust.balance)))
    }

    companion object {
        const val moved = "the page loaded again or moved while the call waited: connect again"

        /** A message through the proxy of a document that is not the current one. */
        const val otherDocument = "the page loaded again or moved since this call's connection was made: connect again"

        /**
         * The longest message a page sends: the answer to an ask for the largest piece of key material (a prover key, 32
         * MiB) as base64 in its JSON, and 64 KiB more.
         */
        val messageLimit: Int by lazy { ((circuitLimits().proverKeyBytes.toLong() + 2) / 3 * 4 + 65_536).toInt() }

        /**
         * The id a message starts with (`{"id":12,`), as the injected script writes every message but an answer, read
         * without reading the rest; JSON's null when it starts otherwise.
         */
        fun leadingId(text: String?): JSONValue {
            val digits = text?.take(32)?.let { Regex("^\\{\"id\":(\\d{1,15})[,}]").find(it) }?.groupValues?.get(1) ?: return JSONValue.`null`
            return JSONValue.number(JSONNumber(digits.toLong()))
        }

        /** The ask an answer names at its start (`{"answer":<id>,`), as the injected script writes it; null otherwise. */
        fun leadingAnswer(text: String): Long? =
            Regex("^\\{\"answer\":(\\d{1,15})[,}]").find(text.take(32))?.groupValues?.get(1)?.toLong()

        /** One download or read of a circuit's parameters at a time, across sessions. */
        val parametersTurn = TurnLock()
    }
}
