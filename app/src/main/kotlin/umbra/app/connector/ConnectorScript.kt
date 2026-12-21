// The script the dApp modal injects at every document's start (spec 00104, Part 4), and the names it is filled with:
// the bridge object it captures, the wallet's key, names and icon, and the connected API's methods. The script itself is
// a Java resource of the app (`umbra/app/connector-script.js`), which says what it gives the page; the modal adds it
// with `WebViewCompat.addDocumentStartJavaScript` for every origin, and it gives the entry to the top frame only.
//
// Android's bridge differs from WebKit's (spec 00104, "What Android does differently"): `addWebMessageListener`
// injects a bridge object into every frame of every origin, whose messages reach the app with their origin, whether the
// main frame sent them, and the document's reply proxy, but no promise reply. So each message carries an id and the
// app's reply returns through the proxy with that id; and the app asks the page's key material provider with a message
// of its own, answered through the bridge object with the ask's id, where the iOS app calls `__umbraConnectorAsk` with
// `callAsyncJavaScript`.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Connector/ConnectorScript.swift.

package umbra.app

import umbra.wallet.ConnectorAPI

object ConnectorScript {
    /** The name of the bridge object the script captures (`addWebMessageListener`'s `jsObjectName`). */
    const val handler = "umbraConnector"

    /** The wallet's icon as a data URL, so the page loads nothing to show it. */
    val icon: String = "data:image/svg+xml," + percentEncoded(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 64 64\"><rect width=\"64\" height=\"64\" rx=\"14\" fill=\"#0000FE\"/>" +
            "<circle cx=\"32\" cy=\"32\" r=\"17\" fill=\"none\" stroke=\"#FFFFFF\" stroke-width=\"4\"/>" +
            "<rect x=\"29\" y=\"22\" width=\"6\" height=\"6\" fill=\"#FFFFFF\"/><rect x=\"29\" y=\"30\" width=\"6\" height=\"6\" fill=\"#FFFFFF\"/>" +
            "<rect x=\"29\" y=\"38\" width=\"6\" height=\"6\" fill=\"#FFFFFF\"/></svg>",
    )

    /** The script, its names filled in. */
    val source: String by lazy {
        val methods = ConnectorAPI.connectedMethods.joinToString(",") { "\"$it\"" }
        body
            .replace("%HANDLER%", handler)
            .replace("%KEY%", ConnectorAPI.key)
            .replace("%RDNS%", ConnectorAPI.rdns)
            .replace("%NAME%", ConnectorAPI.name)
            .replace("%VERSION%", ConnectorAPI.version)
            .replace("%ICON%", icon)
            .replace("%METHODS%", methods)
    }

    private val body: String
        get() = ConnectorScript::class.java.getResourceAsStream("/umbra/app/connector-script.js")?.use { it.readBytes().decodeToString() }
            ?: throw IllegalStateException("the connector's script is missing from the app")

    /** Every byte of `text`'s UTF-8 but ASCII letters and digits as `%XX` (Foundation's `.alphanumerics`, for ASCII). */
    private fun percentEncoded(text: String): String {
        val out = StringBuilder()
        for (b in text.encodeToByteArray()) {
            val c = (b.toInt() and 0xff).toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9') out.append(c) else out.append('%').append("%02X".format(b.toInt() and 0xff))
        }
        return out.toString()
    }
}
