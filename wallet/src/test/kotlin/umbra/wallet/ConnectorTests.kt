// The connector's parts with no web view (spec 00099, Part 4; `connector/Connector.kt`): what crosses the bridge, the
// calls' refusals, the gate that ties a call to one document of the page's main frame, the approvals one at a time (a
// logout during one among them), the turns of an ended document, the dApps' addresses, and Bech32m as the web wallet
// writes a key. The keys are made from a fixed test phrase, public.
// Android's own: the values and the addresses read as Foundation reads them (`java.util.Base64` and `java.net.URI` in
// its place), and the replies Kotlin's `Result` allows.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/ConnectorTests.swift`.

package umbra.wallet

import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.assertThrowsError
import umbra.client.unwrap
import uniffi.ps_client.BalanceException
import uniffi.ps_client.WalletKeys

class ConnectorTests {
    // Values.

    @Test
    fun testValuesCrossTheBridgeAsTheInjectedScriptWritesThem() {
        // The body as Android's bridge carries it: JSON text.
        val bytes = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 255.toByte()))
        val body = JSON.value(
            """{"token": "t", "method": "prove", "args": ["pp-1", {"${'$'}bytes": "$bytes"}, "contract/increment",
               {"${'$'}bigint": "-12345678901234567890"}, {"${'$'}undefined": true}, null, true, 2.5, {"keyMaterial": "kmp-1"}]}""",
        )
        val call = ConnectorCall.read(body)
        assertEquals("prove", call.method)
        assertEquals(
            listOf(
                PageValue.string("pp-1"), PageValue.bytes(byteArrayOf(1, 2, 255.toByte())), PageValue.string("contract/increment"),
                PageValue.bigint("-12345678901234567890"), PageValue.undefined, PageValue.`null`, PageValue.bool(true), PageValue.number(2.5),
                PageValue.`object`(mapOf("keyMaterial" to PageValue.string("kmp-1"))),
            ),
            call.args,
        )
        assertEquals(PageValue.undefined, call.arg(20))
        // A reply as the script reads it, and back.
        val value = PageValue.`object`(
            mapOf(
                "tx" to PageValue.string("00ff"), "proof" to PageValue.bytes(byteArrayOf(9, 8)), "cap" to PageValue.bigint("10"),
                "skip" to PageValue.array(listOf(PageValue.undefined, PageValue.bigint("3"))),
            ),
        )
        assertEquals(value, PageValue.of(value.reply))
        // Android's own: the reply crosses as text, and reads back the same.
        assertEquals(value, PageValue.of(JSON.value(value.reply.compactText)))
        val reply = connectorReply(Result.failure(ConnectorError(ConnectorErrorCode.rejected, "the user refused: connect")))
        assertEquals(false, reply["ok"]?.bool)
        // Swift's `as? [String: String]`: every value of the error a string.
        val error = unwrap(reply["error"]?.members)
        assertTrue(error.all { it.second is JSONValue.String })
        assertEquals("Rejected", reply["error"]?.get("code")?.string)
        // Shapes the bridge does not carry: bytes that are not base64, a big integer that is not one.
        assertNull(PageValue.of(JSONValue.`object`(listOf("\$bytes" to JSONValue.string("not base64!")))))
        assertNull(PageValue.of(JSONValue.`object`(listOf("\$bigint" to JSONValue.string("12a")))))
    }

    @Test
    fun testACallThatIsMalformedOrNamesNoMethodIsRefusedAsTheWebWalletsBridgeRefusesIt() {
        fun refusal(body: JSONValue): ConnectorError? =
            try {
                ConnectorCall.read(body)
                null
            } catch (e: Exception) {
                e as? ConnectorError
            }
        val malformed = ConnectorError(ConnectorErrorCode.invalidRequest, "a malformed call: it needs a method name and an array of arguments")
        assertEquals(malformed, refusal(JSON.value("""{"token": "t", "method": "connect"}""")))
        assertEquals(malformed, refusal(JSON.value("""{"token": "t", "args": []}""")))
        assertEquals(malformed, refusal(JSON.value("""{"method": "connect", "args": []}""")))
        assertEquals(malformed, refusal(JSONValue.string("connect")))
        assertEquals(
            ConnectorError(ConnectorErrorCode.invalidRequest, "stealKeys is not a method of the DApp Connector API"),
            refusal(JSON.value("""{"token": "t", "method": "stealKeys", "args": []}""")),
        )
        assertNull(refusal(JSON.value("""{"token": "t", "method": "getTxHistory", "args": [1, 10]}""")))
        assertEquals("signData is not implemented by this wallet yet", ConnectorAPI.notImplementedReason("signData"))
        assertTrue(ConnectorAPI.isHandle("kmp-1"))
        assertFalse(ConnectorAPI.isHandle("kmp 1"))
        assertFalse(ConnectorAPI.isHandle("a".repeat(65)))
    }

    // The gate.

    @Test
    fun testACallFromAFrameAnotherOriginOrAnEarlierDocumentIsRefused() {
        var n = 0
        val gate = ConnectorGate(makeToken = {
            n += 1
            "token-$n"
        })
        val origin = "http://127.0.0.1:5173"
        assertEquals(
            ConnectorError(ConnectorErrorCode.invalidRequest, "the wallet answers the page's main frame only"),
            assertThrowsError<ConnectorError> { gate.hello(origin = origin, isMainFrame = false) },
        )
        assertThrowsError<Throwable> { gate.hello(origin = "file://", isMainFrame = true) }
        val first = gate.hello(origin = origin, isMainFrame = true)
        assertEquals("token-1", first.token)
        assertFalse(first.replaced)
        assertEquals(origin, gate.admit(token = "token-1", origin = origin, isMainFrame = true).origin)
        // A frame, another origin, a made-up token.
        assertThrowsError<Throwable> { gate.admit(token = "token-1", origin = origin, isMainFrame = false) }
        assertEquals(
            ConnectorError(
                ConnectorErrorCode.invalidRequest,
                "the call comes from https://other.example, not from http://127.0.0.1:5173, the page the wallet answers",
            ),
            assertThrowsError<ConnectorError> { gate.admit(token = "token-1", origin = "https://other.example", isMainFrame = true) },
        )
        assertEquals(
            ConnectorErrorCode.disconnected,
            assertThrowsError<ConnectorError> { gate.admit(token = "token-0", origin = origin, isMainFrame = true) }.code,
        )

        // A navigation that fails leaves the document; one that commits ends it, also when a second navigation started
        // before the first was reported failed.
        gate.navigationStarted("first")
        assertFalse(gate.navigationEnded("first", committed = false))
        gate.admit(token = "token-1", origin = origin, isMainFrame = true)
        gate.navigationStarted("second")
        gate.navigationStarted("third")
        assertFalse(gate.navigationEnded("second", committed = false))
        gate.admit(token = "token-1", origin = origin, isMainFrame = true)
        assertTrue(gate.navigationEnded("third", committed = true))
        assertEquals(
            ConnectorErrorCode.disconnected,
            assertThrowsError<ConnectorError> { gate.admit(token = "token-1", origin = origin, isMainFrame = true) }.code,
        )

        // The new document's hello may reach the app before the commit: the commit leaves it.
        gate.hello(origin = origin, isMainFrame = true)
        gate.navigationStarted("fourth")
        val next = gate.hello(origin = "https://dapp.example", isMainFrame = true)
        assertTrue(next.replaced)
        assertFalse(gate.navigationEnded("fourth", committed = true))
        gate.admit(token = next.token, origin = "https://dapp.example", isMainFrame = true)
        assertThrowsError<Throwable> { gate.admit(token = "token-2", origin = origin, isMainFrame = true) }

        // The session ended: everything is refused with its reason.
        gate.end("the wallet's page for this dApp was closed")
        for (attempt in listOf<() -> Unit>(
            { gate.admit(token = next.token, origin = "https://dapp.example", isMainFrame = true) },
            { gate.hello(origin = origin, isMainFrame = true) },
        )) {
            assertEquals(
                ConnectorError(ConnectorErrorCode.disconnected, "the wallet's page for this dApp was closed"),
                assertThrowsError<ConnectorError> { attempt() },
            )
        }
    }

    @Test
    fun testAPagesOriginIsWrittenAsTheBrowserWritesIt() {
        assertEquals("https://dapp.example", pageOrigin(scheme = "https", host = "dapp.example", port = 443))
        assertEquals("https://dapp.example", pageOrigin(scheme = "https", host = "dapp.example", port = 0))
        assertEquals("http://127.0.0.1:5173", pageOrigin(scheme = "http", host = "127.0.0.1", port = 5173))
        assertEquals("http://[::1]:8080", pageOrigin(scheme = "http", host = "::1", port = 8080))
    }

    // Approvals.

    @Test
    fun testApprovalsAreShownOneAtATimeInOrderAndALogoutRefusesThoseWaiting(): Unit = runBlocking {
        // A supervisor: a call refused is read from its own result, as a Swift task's, and fails nothing else.
        supervisorScope {
            val queue = ApprovalQueue()
            val connect = ApprovalRequest(origin = "https://dapp.example", title = "Connect", lines = listOf("…"))
            val balance = ApprovalRequest(origin = "https://dapp.example", title = "Balance a transaction", lines = listOf("…"))
            val first = async { queue.ask(connect) }
            yield()
            val second = async { queue.ask(balance) }
            yield()
            assertEquals("Connect", queue.head?.title)
            assertEquals(1, queue.behind)
            // A choice on an approval not shown is ignored.
            queue.decide(balance.id, approve = true)
            assertEquals("Connect", queue.head?.title)
            queue.decide(connect.id, approve = false)
            val refused = first.await()
            assertFalse(refused)
            assertEquals("Balance a transaction", queue.head?.title)
            assertEquals(0, queue.behind)

            // The wallet is logged out while the approval shows: it is refused `Disconnected`, and nothing shows.
            queue.clear(ConnectorError(ConnectorErrorCode.disconnected, "the wallet was logged out"))
            try {
                second.await()
                fail("an approval cleared answered")
            } catch (e: ConnectorError) {
                assertEquals(ConnectorError(ConnectorErrorCode.disconnected, "the wallet was logged out"), e)
            }
            assertNull(queue.head)

            // A call whose task ends (its document went) takes its approval off the screen.
            val third = async { queue.ask(connect) }
            yield()
            assertNotNull(queue.head)
            third.cancel()
            runCatching { third.await() }
            repeat(10) { if (queue.head != null) yield() }
            assertNull(queue.head)
        }
    }

    // Turns.

    @Test
    fun testATurnOfAnEndedDocumentDoesNotFreeALaterDocumentsTurn(): Unit = runBlocking {
        supervisorScope {
            val lock = TurnLock()
            val old = lock.take()
            val waiting = async { lock.take() }
            repeat(20) { if (lock.queued == 0) yield() }
            assertEquals(1, lock.queued)

            // The document ends while its call holds the turn: the one waiting is refused, and the turn is free.
            lock.reset(ConnectorError(ConnectorErrorCode.disconnected, "the page moved"))
            try {
                waiting.await()
                fail("a call waiting for the turn of an ended document got it")
            } catch (e: ConnectorError) {
                assertEquals(ConnectorError(ConnectorErrorCode.disconnected, "the page moved"), e)
            }
            val later = lock.take()
            assertNotEquals(old, later)

            // The ended document's call ends after: it gives nothing back, and the later call keeps the turn.
            lock.give(old)
            val next = async { lock.take() }
            repeat(20) { if (lock.queued == 0) yield() }
            assertEquals("the turn is still held", 1, lock.queued)
            lock.give(later)
            val handed = next.await()
            assertEquals(later, handed)
            assertEquals(0, lock.queued)
        }
    }

    // The dApps' addresses.

    @Test
    fun testADappIsAddedAsHttpsOrAsPlainHttpForALocalAddress() {
        for (good in listOf(
            "https://dapp.example.org", "https://dapp.example.org:8443/app/?x=1", "http://localhost:5173", "http://127.0.0.1:4173/dapp/",
            "http://192.168.1.20:8080", "http://10.0.0.5", "http://172.20.1.1", "http://my-mac.local:5173", "http://[::1]:8080",
            "http://[fd00::1]/", " https://dapp.example.org ",
        )) {
            assertNull(good, dappAddressProblem(good))
        }
        assertEquals(
            "plain http is for a local address only (this device or the local network): use https",
            dappAddressProblem("http://dapp.example.org"),
        )
        assertEquals("plain http is for a local address only (this device or the local network): use https", dappAddressProblem("http://172.32.0.1"))
        assertEquals("an address starts with https:// (or http:// for a local one), not ftp://", dappAddressProblem("ftp://dapp.example.org"))
        assertEquals("not an address with a scheme and a host", dappAddressProblem("javascript:alert(1)"))
        assertEquals("an address with a user name or a password is not taken", dappAddressProblem("https://user:secret@dapp.example.org"))
        assertEquals("an address is needed", dappAddressProblem(""))
    }

    /**
     * Android's own: the bridge's values and the dApps' addresses read as Foundation reads them on iOS (the figures below
     * were measured with Swift), where the port reads them with `java.util.Base64` and `java.net.URI`; and what a reply
     * carries that the Swift's never meets.
     */
    @Test
    fun testTheBridgeAndTheAddressesReadAsFoundationReadsThem() {
        fun bytes(text: String): PageValue? = PageValue.of(JSONValue.`object`(listOf("\$bytes" to JSONValue.string(text))))
        // `Data(base64Encoded:)`: padded, and nothing else in it.
        assertEquals(PageValue.bytes(byteArrayOf(1)), bytes("AQ=="))
        assertEquals(PageValue.bytes(byteArrayOf(1, 2)), bytes("AQI="))
        assertEquals(PageValue.bytes(ByteArray(0)), bytes(""))
        for (bad in listOf("AQ", "AQI", "A===", "AB=C", "AQ==\n")) assertNull(bad, bytes(bad))
        // A number as a refusal names it (`String(Int64(n))` or `String(n)`).
        for ((n, text) in listOf(
            0.0 to "0", -0.0 to "0", 2.5 to "2.5", 1e15 to "1000000000000000.0", 1e20 to "1e+20", 123456789012345.0 to "123456789012345",
            Double.POSITIVE_INFINITY to "inf", Double.NEGATIVE_INFINITY to "-inf", Double.NaN to "nan", 0.1 to "0.1", 1e-7 to "1e-07",
        )) {
            assertEquals(text, PageValue.number(n).text)
        }
        // `URLComponents`: a port of digits only, a user name even when empty, a host as written.
        for (bad in listOf("http://localhost:abc", "http://:8080", "https://", "localhost:5173")) {
            assertEquals(bad, "not an address with a scheme and a host", dappAddressProblem(bad))
        }
        assertEquals("an address with a user name or a password is not taken", dappAddressProblem("https://@dapp.example.org"))
        for (good in listOf("http://my_host.local:5173", "https://dápp.example", "http://localhost:", "HTTP://LOCALHOST:5173", "https://dapp.example.org:99999")) {
            assertNull(good, dappAddressProblem(good))
        }
        // `UInt8(_:)` reads "-0" as 0 and "-1" as nothing.
        assertTrue(isLocalHost("10.-0.0.1"))
        assertFalse(isLocalHost("10.-1.0.1"))
        // JSON has no NaN or infinity: a reply carries null for them, as `JSON.stringify` writes them.
        assertEquals(JSONValue.`null`, PageValue.number(Double.NaN).reply)
        assertEquals(JSONValue.`null`, PageValue.number(Double.POSITIVE_INFINITY).reply)
        // A failure that is not the API's error (Kotlin's `Result` holds any) is answered as `connectorError` reads it.
        val refused = connectorReply(Result.failure(BalanceException.Refused("InsufficientFunds", "no Dust chain can pay the fee now")))
        assertEquals("InsufficientFunds", refused["error"]?.get("code")?.string)
        assertEquals("no Dust chain can pay the fee now", refused["error"]?.get("reason")?.string)
    }

    // getDustBalance's cap.

    /** The cap is NIGHT (up to 24 billion NIGHT in Stars) times the Dust ratio (5 billion on Preprod), past 64 bits. */
    @Test
    fun testTheCapIsADecimalProductPast64Bits() {
        assertEquals("120000000000000000000000000", multiplyDecimal("24000000000000000", 5_000_000_000uL))
        assertEquals("5000000000", multiplyDecimal("1", 5_000_000_000uL))
        assertEquals("0", multiplyDecimal("0", 5_000_000_000uL))
        assertEquals("0", multiplyDecimal("123", 0uL))
        assertEquals("340282366920938463426481119284349108225", multiplyDecimal("18446744073709551615", ULong.MAX_VALUE))
        assertEquals("0", multiplyDecimal("12a", 2uL))
    }

    // Bech32m.

    @Test
    fun testBech32mIsWrittenAsTheWalletsAddresses() {
        // BIP-350's vector with no data.
        assertEquals("a1lqfn3a", bech32mEncode(prefix = "a", bytes = ByteArray(0)))
        WalletKeys.fromSecret(secret = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about").use { keys ->
            val addresses = keys.addresses(network = "preprod")
            assertEquals(addresses.shielded, bech32mEncode(prefix = "mn_shield-addr_preprod", bytes = keys.coinPublicKey() + keys.encryptionPublicKey()))
            val unshielded = unwrap(keys.unshieldedAddress())
            assertEquals(addresses.unshielded, bech32mEncode(prefix = "mn_addr_preprod", bytes = unshielded))
        }
    }
}
