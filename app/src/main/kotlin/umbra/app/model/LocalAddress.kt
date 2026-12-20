// Plain HTTP and WebSocket only to a local address. The app's network configuration allows cleartext, so that a server
// or a node on this device, the emulator's host or a local network can be reached without TLS (as the iOS app's local
// networking exception allows); every other address must be `https://` or `wss://`. The check runs before any request
// of the app: a wallet opened or moved to a server, Config's Test buttons, the node of a transfer, the proving
// material's download. The topics' WebSocket is the server's address with `ws` for `http`, so the server's check
// covers it. The library's clients follow no redirect, so no request reaches an address this check did not see.
//
// Local means: this device (`localhost`, 127.0.0.0/8, `::1`), the emulator's host (`10.0.2.2`), the private networks
// (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7), the link-local ones (169.254.0.0/16, fe80::/10), and names
// ending `.local` (multicast DNS). The host is read as OkHttp reads it, the client that makes the requests: in
// `http://127.0.0.1@example.com` it is `example.com`. No name is looked up.
//
// Android's own: the iOS app has no such check (App Transport Security refuses cleartext there, but to local
// addresses).

package umbra.app

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Why the app does not send to `address`: plain `http://` or `ws://` to an address that is not local, in words that go
 * inside a sentence. Null when it may: `https://` or `wss://`, a local address, or an address of another scheme (which
 * the request refuses itself).
 */
fun plainTextRefusal(address: String): String? {
    val text = trimmingSpacesAndNewlines(address)
    val colon = text.indexOf(':')
    if (colon <= 0) return null
    val scheme = text.substring(0, colon).lowercase()
    val tls = when (scheme) {
        "http" -> "https"
        "ws" -> "wss"
        else -> return null
    }
    // OkHttp reads a WebSocket's address as the same address over HTTP.
    val host = ("http" + text.substring(colon)).toHttpUrlOrNull()?.host
    if (host != null && isLocalHost(host)) return null
    return "${host ?: text} is not a local address: plain $scheme:// goes only to this device, the emulator's host or a private " +
        "network; use $tls://"
}

/** Whether `host` (a name, an IPv4 address, or an IPv6 address with or without its brackets) is a local address. */
fun isLocalHost(host: String): Boolean {
    val h = host.lowercase().removePrefix("[").removeSuffix("]").removeSuffix(".")
    if (h == "localhost" || h.endsWith(".local")) return true
    ipv4(h)?.let { return isLocalIPv4(it) }
    if (h.contains(':')) {
        val a = ipv6(h) ?: return false
        // An IPv4 address written as IPv6 (`::ffff:10.0.0.1`).
        if ((0 until 10).all { a[it] == 0 } && a[10] == 0xff && a[11] == 0xff) return isLocalIPv4(a.subList(12, 16))
        return isLocalIPv6(a)
    }
    return false
}

private fun isLocalIPv4(a: List<Int>): Boolean =
    a[0] == 127 || a[0] == 10 || (a[0] == 172 && a[1] in 16..31) || (a[0] == 192 && a[1] == 168) || (a[0] == 169 && a[1] == 254)

private fun isLocalIPv6(a: List<Int>): Boolean =
    ((0 until 15).all { a[it] == 0 } && a[15] == 1) || // ::1
        (a[0] and 0xfe) == 0xfc || // fc00::/7
        (a[0] == 0xfe && (a[1] and 0xc0) == 0x80) // fe80::/10

/**
 * The four bytes of a dotted IPv4 address, or null for text that is not one. A part with a leading zero is no part
 * here: the system's resolver may read it as octal (`010` as 8).
 */
private fun ipv4(text: String): List<Int>? {
    val parts = text.split('.')
    if (parts.size != 4) return null
    return parts.map { p ->
        if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' } || (p.length > 1 && p[0] == '0')) return null
        p.toInt().takeIf { it <= 255 } ?: return null
    }
}

/** The sixteen bytes of an IPv6 address (`::` and a trailing IPv4 part read, a zone left out), or null. */
private fun ipv6(text: String): List<Int>? {
    val t = text.substringBefore('%')
    val halves = t.split("::")
    if (halves.size > 2) return null
    fun groups(s: String): List<Int>? {
        if (s.isEmpty()) return emptyList()
        val parts = s.split(':')
        val out = ArrayList<Int>()
        for ((i, p) in parts.withIndex()) {
            if (i == parts.lastIndex && p.contains('.')) {
                val v4 = ipv4(p) ?: return null
                out.add((v4[0] shl 8) or v4[1])
                out.add((v4[2] shl 8) or v4[3])
                continue
            }
            if (p.isEmpty() || p.length > 4 || !p.all { it in '0'..'9' || it in 'a'..'f' }) return null
            out.add(p.toInt(16))
        }
        return out
    }
    val head = groups(halves[0]) ?: return null
    val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
    val total = head.size + tail.size
    if (halves.size == 1 && total != 8) return null
    if (halves.size == 2 && total > 7) return null
    val all = head + List(8 - total) { 0 } + tail
    return all.flatMap { listOf(it shr 8, it and 0xff) }
}
