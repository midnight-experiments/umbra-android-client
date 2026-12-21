// The dApp modal (spec 00104, Part 4): the page in a `WebView` over the whole screen, with a fixed bar at the bottom that
// shows the page's address and a Close button; no address field, no tabs. The connector's script is added at every
// document's start (`ConnectorScript`, `addDocumentStartJavaScript`) and its messages reach the session (`DappSession`)
// through `addWebMessageListener`, both for every origin; JavaScript and DOM storage on, file and content access off, no
// `addJavascriptInterface`, a link meant for a new window loaded in place. The page keeps its storage in the WebView's
// default profile, by origin.
//
// An approval shows as a sheet over the page, one at a time, with the page's origin, what the call does, and Approve
// and Refuse; it cannot be dismissed otherwise, and while it shows the page is left out for TalkBack. Back closes the
// modal as Close does, and does nothing while an approval shows. Closing the modal ends the session. The modal is drawn
// in the activity's one window, over the screens: away from the foreground the wallet's privacy cover hides it.
//
// What Android does differently (spec 00104): navigations keep `http`, `https`, `about`, `data` and `blob` addresses
// only, and plain `http` to an address that is not local is refused for a page (`shouldOverrideUrlLoading`) and for a
// resource (`shouldInterceptRequest`, a service worker's too), where iOS's App Transport Security refuses it, by the
// rule the dApps' list takes an address with (the library's `isLocalHost`), so that an address the list takes loads;
// the bridge takes text messages only (an `ArrayBuffer` is refused as a malformed message); the main
// frame's `onPageStarted` ends the document; when the renderer ends (`onRenderProcessGone`), the session ends and a new
// one shows the dApp's address in a new WebView (`ConnectorModel.rendererGone`), where iOS reloads the page.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/DappModal.swift.

package umbra.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import umbra.client.JSONValue
import umbra.wallet.ApprovalRequest
import umbra.wallet.ConnectorError
import umbra.wallet.ConnectorErrorCode
import umbra.wallet.connectorReply
import umbra.wallet.pageOrigin
import umbra.wallet.isLocalHost as isLocalDappHost
import java.io.ByteArrayInputStream

/**
 * Why this device's WebView cannot open a dApp: it lacks a feature the connector's bridge needs (WebView 124 has them);
 * null when it has them.
 */
fun dappWebViewProblem(): String? {
    val has = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    } catch (e: Exception) {
        false
    }
    return if (has) {
        null
    } else {
        "This device's system WebView is too old to open a dApp: it lacks the script at a page's start or the message listener " +
            "the wallet's connection needs. Update Android System WebView."
    }
}

@Composable
fun DappModal(session: DappSession, close: () -> Unit) {
    val shown by session.approvals.shown.collectAsState()
    val head = shown.head
    // The bar and the approvals in the system's appearance, as the sheets are.
    val scheme = if (isSystemInDarkTheme()) Scheme.dark else Scheme.light
    // Back closes the modal as Close does; while an approval shows it does nothing.
    BackHandler { if (session.approvals.head == null) close() }
    Box(Modifier.fillMaxSize().background(scheme.background).blockTouches()) {
        Column(Modifier.fillMaxSize().statusBarsPadding().imePadding()) {
            DappWebView(session, covered = head != null, modifier = Modifier.weight(1f).fillMaxWidth())
            Box(Modifier.fillMaxWidth().height(1.dp / 2).background(scheme.separator))
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(scheme.bar)
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (session.shown.startsWith("https://")) Icons.Filled.Lock else Icons.Outlined.Language,
                    contentDescription = null,
                    tint = scheme.secondary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    session.shown,
                    Modifier.weight(1f).testTag("dapp-address"),
                    style = Fonts.footnote.mono(),
                    color = scheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                CompositionLocalProvider(LocalScheme provides scheme) {
                    ActionButton("Close", tag = "dapp-close", look = ButtonLook.bordered, wide = false) { close() }
                }
            }
        }
        if (head != null) {
            CompositionLocalProvider(LocalScheme provides scheme) {
                ApprovalSheet(head, behind = shown.behind) { approve -> session.approvals.decide(head.id, approve = approve) }
            }
        }
    }
}

/** An approval: the page's origin, what the call does, and the user's choice. */
@Composable
private fun ApprovalSheet(request: ApprovalRequest, behind: Int, decide: (Boolean) -> Unit) {
    val scheme = LocalScheme.current
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).blockTouches(),
        contentAlignment = Alignment.BottomCenter,
    ) {
        CompositionLocalProvider(LocalContentColor provides scheme.primary, LocalTextStyle provides Fonts.body) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight * 0.9f)
                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                    .background(scheme.row)
                    .navigationBarsPadding()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(request.title, Modifier.testTag("approval-title"), style = Fonts.title2.weight(FontWeight.SemiBold))
                Text(request.origin, Modifier.testTag("approval-origin"), style = Fonts.callout.mono(), color = scheme.secondary)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((i, line) in request.lines.withIndex()) Text(line, Modifier.fillMaxWidth().testTag("approval-line-$i"), style = Fonts.body)
                }
                if (behind > 0) {
                    Text("${plural(behind, "more approval")} waiting after this one.", style = Fonts.footnote, color = scheme.secondary)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ActionButton("Refuse", Modifier.weight(1f), tag = "approval-refuse", look = ButtonLook.bordered, large = true, wide = true) {
                        decide(false)
                    }
                    ActionButton("Approve", Modifier.weight(1f), tag = "approval-approve", look = ButtonLook.prominent, large = true, wide = true) {
                        decide(true)
                    }
                }
            }
        }
    }
}

/**
 * The page's WebView, its script and its message listener; left out for TalkBack while `covered` (an approval over it).
 * The WebView goes with the composition: the session's document ends with it, and a session that goes on (the activity
 * made again) shows its address in a new one.
 */
@Composable
private fun DappWebView(session: DappSession, covered: Boolean, modifier: Modifier) {
    val connector = LocalConnector.current
    AndroidView(
        factory = { context -> makeWebView(context, session, connector) },
        modifier = modifier,
        update = { web ->
            web.importantForAccessibility = if (covered) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        },
        onRelease = { web ->
            if (session.webView === web) session.webView = null
            if (!session.ended) session.documentGone()
            // A WebView whose renderer ended is only destroyed.
            if (web.tag != rendererGone) web.stopLoading()
            web.destroy()
        },
    )
}

@SuppressLint("SetJavaScriptEnabled")
private fun makeWebView(context: Context, session: DappSession, connector: ConnectorModel): WebView {
    val web = WebView(context)
    web.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    web.settings.javaScriptEnabled = true
    web.settings.domStorageEnabled = true
    web.settings.allowFileAccess = false
    web.settings.allowContentAccess = false
    web.settings.setSupportMultipleWindows(false)
    // Debug builds let Chrome's inspector reach the page (iOS's `isInspectable` in Debug builds).
    if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true)
    WebViewCompat.addDocumentStartJavaScript(web, ConnectorScript.source, setOf("*"))
    WebViewCompat.addWebMessageListener(web, ConnectorScript.handler, setOf("*")) { view, message, sourceOrigin, isMainFrame, replyProxy ->
        // The script's messages are text: another kind (an `ArrayBuffer`) is a malformed message, whose `data` would throw.
        val text = if (message.type == WebMessageCompat.TYPE_STRING) message.data else null
        val origin = origin(sourceOrigin)
        if (view !== session.webView) {
            val refused = connectorReply(Result.failure(ConnectorError(ConnectorErrorCode.disconnected, "the wallet's page for this dApp closed")))
            runCatching { replyProxy.postMessage(JSONValue.`object`(listOf("id" to DappSession.leadingId(text), "reply" to refused)).compactText) }
            return@addWebMessageListener
        }
        session.received(text, origin = origin, isMainFrame = isMainFrame, proxy = replyProxy)
    }
    watchServiceWorkers()
    web.webViewClient = DappClient(session, connector)
    session.webView = web
    web.loadUrl(session.address)
    return web
}

/** The tag of a WebView whose renderer ended. */
private const val rendererGone = "renderer gone"

/** A frame's origin as `window.origin` writes it; "null" for an opaque one. */
private fun origin(uri: Uri): String {
    val scheme = uri.scheme ?: return "null"
    return pageOrigin(scheme = scheme, host = uri.host ?: "", port = uri.port)
}

/**
 * Why the WebView may not load `url`: plain `http` to an address that is not local, by the rule the dApps' list takes an
 * address with (the library's `isLocalHost`); null when it may. The app's own requests keep theirs (`plainTextRefusal`).
 */
private fun refusal(url: Uri): String? {
    if (url.scheme?.lowercase() != "http") return null
    val host = url.host ?: ""
    if (host.isNotEmpty() && isLocalDappHost(host)) return null
    return "${host.ifEmpty { url.toString() }} is not a local address: plain http:// goes only to this device, the emulator's host or a " +
        "private network; use https://"
}

/** The answer to a resource the WebView may not load: 403, with the refusal's words. */
private fun refused(why: String): WebResourceResponse =
    WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(why.toByteArray()))

@Volatile
private var serviceWorkersWatched = false

/** A service worker's requests meet the same refusal as the page's (once a process: the setting is the process's). */
private fun watchServiceWorkers() {
    if (serviceWorkersWatched) return
    serviceWorkersWatched = true
    try {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) ||
            !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) {
            return
        }
        ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? =
                refusal(request.url)?.let { refused(it) }
        })
    } catch (e: Exception) {
        // No service worker client: the WebView has none to give.
    }
}

/** The page's navigations and resources, its document's ends, and its renderer's. */
private class DappClient(private val session: DappSession, private val connector: ConnectorModel) : WebViewClient() {
    /** Pages open in this view; a link meant for a new window opens here too (`setSupportMultipleWindows(false)`). */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url
        val scheme = url.scheme?.lowercase() ?: ""
        if (scheme !in listOf("http", "https", "about", "data", "blob")) return true
        return refusal(url) != null
    }

    /** A resource over plain `http` from an address that is not local is refused (on the WebView's own thread). */
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        refusal(request.url)?.let { refused(it) }

    /** The main frame starts a new document: the one before it ended. */
    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        if (view !== session.webView) return
        session.documentGone()
        session.showAddress(url)
    }

    /** The address changed, a `pushState` among the changes. */
    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
        if (view === session.webView) session.showAddress(url)
    }

    /** The page loaded: its address after any redirect. */
    override fun onPageFinished(view: WebView, url: String?) {
        if (view === session.webView) session.showAddress(view.url ?: url)
    }

    /** The page's renderer ended (Android reclaimed it, or it crashed): this WebView is not to be used again. */
    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        view.tag = rendererGone
        if (view === session.webView) {
            session.webView = null
            connector.rendererGone(session)
        }
        return true
    }
}
