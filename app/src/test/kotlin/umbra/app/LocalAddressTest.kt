// Plain HTTP and WebSocket only to a local address (`LocalAddress.kt`): what is local, what must be TLS, and the
// refusal's words.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAddressTest {
    @Test
    fun tlsAndOtherSchemesPass() {
        for (a in listOf("https://example.com", "wss://example.com/ws", "HTTPS://Example.com", "ftp://example.com", "", "example.com", "  https://x.example ")) {
            assertNull(a, plainTextRefusal(a))
        }
    }

    @Test
    fun plainTextToALocalAddressPasses() {
        val local = listOf(
            "http://127.0.0.1:10540", "http://127.255.0.9", "http://localhost:3000", "ws://localhost", "http://LOCALHOST", "http://localhost.",
            "http://10.0.2.2:8080", "http://10.1.2.3", "http://172.16.0.1", "http://172.31.255.255", "http://192.168.1.10",
            "http://169.254.1.1", "http://[::1]:8080", "ws://[fd00::1]:9944", "http://[fc00::5]", "http://[fe80::1]", "http://[febf::1]",
            "http://[::ffff:192.168.0.1]", "http://mybox.local:8080", "ws://node.local", " http://127.0.0.1 \n",
        )
        for (a in local) assertNull(a, plainTextRefusal(a))
    }

    @Test
    fun plainTextElsewhereIsRefused() {
        val remote = listOf(
            "http://example.com", "ws://example.com", "HTTP://example.com", "http://172.32.0.1", "http://172.15.255.255", "http://11.0.0.1",
            "http://192.169.0.1", "http://169.253.0.1", "http://8.8.8.8", "http://[2001:db8::1]", "http://[fec0::1]", "http://[::2]",
            "http://localhost.example.com", "http://box.local.example.com", "http://127.0.0.1@example.com", "http://010.0.0.1",
            "http://127.1", "http://0x7f.0.0.1", "http://", "http://[::ffff:8.8.8.8]",
        )
        for (a in remote) assertTrue(a, plainTextRefusal(a) != null)
    }

    @Test
    fun theRefusalSaysWhatToUse() {
        assertEquals(
            "example.com is not a local address: plain http:// goes only to this device, the emulator's host or a private network; use https://",
            plainTextRefusal("http://example.com/path"),
        )
        assertEquals(
            "node.example is not a local address: plain ws:// goes only to this device, the emulator's host or a private network; use wss://",
            plainTextRefusal("ws://node.example:9944"),
        )
        // The host as the request would reach it, not the text before an `@`.
        assertTrue(plainTextRefusal("http://127.0.0.1@example.com")!!.startsWith("example.com is not a local address"))
    }

    @Test
    fun localHosts() {
        assertTrue(isLocalHost("127.0.0.1"))
        assertTrue(isLocalHost("[::1]"))
        assertTrue(isLocalHost("::1"))
        assertTrue(isLocalHost("fd12:3456::1"))
        assertTrue(isLocalHost("fe80::1%wlan0"))
        assertTrue(isLocalHost("Printer.Local"))
        assertFalse(isLocalHost("local"))
        assertFalse(isLocalHost("256.0.0.1"))
        assertFalse(isLocalHost("10.0.0"))
        assertFalse(isLocalHost("1:2:3:4:5:6:7:8:9"))
        assertFalse(isLocalHost("fe80::1::2"))
    }
}
