// A call the server has no room for. `503 server-busy` (as many answers in the making as the server takes at a time) is
// sent again, the same bytes at the same height, after `Retry-After` and a random part of it, a bounded number of times;
// `503 height-busy` (an older height whose tables the server has no room to prepare again) moves the update to the latest
// height, as a height gone does. Against a stand-in answer, then in a whole sync against `PathsWorld`. The stand-ins'
// `Retry-After` is a fraction of a second, so that no test waits a server's 2. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/BusyTests.swift` (itself from the web wallet's `test/busy.test.ts`).

package umbra.wallet

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.RouteAnswerError
import umbra.client.RouteRefusalCode
import umbra.client.SyncModule
import umbra.client.assertThrowsError
import umbra.client.refusalRule

class BusyTests {
    private val genesis = "9a".repeat(32)

    /** The refusal's body as UmbraDB writes it (its vector `calls/server-busy.txt`). */
    private val busy =
        """{"code":"server-busy","message":"this server is answering as many calls as it takes at a time: send the same call again later","latest":100,"manifest":"/shielded/100/manifest"}"""

    /** A server that refuses the first `refusals` calls `503 server-busy` with `retryAfter`, then answers. */
    private fun busyServer(refusals: Int, retryAfter: String = "0.02"): StandInTransport = StandInTransport { _, n ->
        if (n > refusals) {
            HTTPResponse(status = 200, headers = emptyMap(), body = byteArrayOf(7, 8, 9))
        } else {
            HTTPResponse(
                status = 503,
                headers = mapOf("content-type" to "application/json; charset=utf-8", "retry-after" to retryAfter, "x-umbra-height" to "101"),
                body = busy.toByteArray(),
            )
        }
    }

    // A call refused 503 server-busy.

    @Test
    fun testABusyCallIsSentAgainUntilTheServerAnswersIt(): Unit = runBlocking {
        val transport = busyServer(3)
        val meter = Meter()
        val lines = LogLines()
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = meter, onWait = { lines.add(it) })
        val body = byteArrayOf(1, 2, 3, 4)
        val started = monotonicMilliseconds()
        assertArrayEquals(byteArrayOf(7, 8, 9), client.query(height = 100, name = "commitments", genesis = genesis, body = body, counts = "1"))
        // Never before the 20 ms of `Retry-After`, three times.
        assertTrue(monotonicMilliseconds() - started >= 60)
        // The same bytes at the same height.
        assertEquals(List(4) { "http://stand-in/shielded/100/query/commitments?genesis=$genesis&counts=1" }, transport.sent.map { it.url.toString() })
        assertTrue(transport.sent.all { it.method == "POST" && it.body.contentEquals(body) })
        // Each refusal counted, with the bytes it took up, and told to the sync's log.
        assertEquals(listOf(503, 503, 503, 200), meter.requests.map { it.status })
        assertEquals(listOf(4L, 4L, 4L, 4L), meter.requests.map { it.bytesUp })
        assertEquals(List(3) { "a call to commitments: 503 server-busy; sent again in 0.0 s" }, lines.all)
    }

    @Test
    fun testACallNeverAnsweredEndsWithOneClearErrorAndTheUpdateDoesNotStartAgain(): Unit = runBlocking {
        val transport = busyServer(Int.MAX_VALUE)
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = Meter())
        var runs = 0
        val error = assertThrowsError<ServerBusy>("a server always busy") {
            withRestarts(target = 100, reset = {}, once = {
                runs += 1
                client.query(height = 100, name = "paths", genesis = genesis, body = byteArrayOf(1), counts = null)
            }, log = {})
        }
        assertEquals("ServerBusy: the server is busy: it refused a call to paths 11 times (503 server-busy); try again later", describeError(error))
        assertEquals(busyRetries + 1, transport.sent.size)
        assertEquals(1, runs)
    }

    @Test
    fun testTheWaitIsRetryAfterAndUpToAsMuchAgainAtRandom() {
        assertEquals(listOf(2.0, 2.0, 5.0, 10.0), listOf(null, 2.0, 5.0, 3600.0).map { busyWait(it, random = 0.0) })
        assertEquals(listOf(3.0, 3.0, 7.5, 15.0), listOf(null, 2.0, 5.0, 3600.0).map { busyWait(it, random = 0.5) })
        val waits = List(200) { busyWait(2.0) }
        assertTrue(waits.all { it >= 2 && it < 4 })
        assertTrue(waits.toSet().size > 100)
    }

    @Test
    fun testServerBusyIsNoHeightGoneAndHeightBusyIs() {
        fun refusal(code: RouteRefusalCode) = RouteAnswerError.refusal(
            status = refusalRule(code).status, code = code.rawValue, message = "", latest = 101, manifest = "/shielded/101/manifest", retryAfterSeconds = 2.0,
        )
        assertNull(targetGone(refusal(RouteRefusalCode.serverBusy), target = 100))
        assertEquals(101L, targetGone(refusal(RouteRefusalCode.heightBusy), target = 100)?.latest)
    }

    /** A call cancelled while it waits for a busy server (the app's Logout) ends at once. */
    @Test
    fun testACallCancelledWhileItWaitsEndsAtOnce(): Unit = runBlocking {
        val transport = busyServer(Int.MAX_VALUE, retryAfter = "10")
        val lines = LogLines()
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = Meter(), onWait = { lines.add(it) })
        var result: Result<ByteArray>? = null
        val call = launch(Dispatchers.Default) {
            result = runCatching { client.query(height = 100, name = "paths", genesis = genesis, body = byteArrayOf(1), counts = null) }
        }
        while (lines.all.isEmpty()) delay(5)
        val started = monotonicMilliseconds()
        call.cancel()
        call.join()
        assertTrue(monotonicMilliseconds() - started < 1000)
        assertTrue("${result?.exceptionOrNull()}", result?.exceptionOrNull() is CancellationException)
        assertEquals(1, transport.sent.size)
    }

    // A sync at a busy server.

    private fun world(): PathsWorld = PathsWorld(
        PathsWorld.Shape(
            height = 100, coins = listOf(PathsWorld.Coin(position = 5, value = 1uL)), shieldedSize = 10,
            chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = 1_000_000_000_000uL)), dustSize = 4, firstCoins = 2,
        ),
    )

    @Test
    fun testASyncPassesAtTheHeightItBeganAtWhenACallIsRefusedServerBusyTwice(): Unit = runBlocking {
        val server = world()
        var refusals = 2
        server.busy = { area, name, _ ->
            if (area == "shielded" && name == "paths" && refusals > 0) {
                refusals -= 1
                RouteRefusalCode.serverBusy
            } else {
                null
            }
        }
        val wallet = server.wallet()
        val report = wallet.sync()
        assertNull(report.error)
        assertEquals(listOf(100L to 503, 100L to 503, 100L to 200), server.calls("shielded", "paths").map { it.height to it.status })
        // No other call was sent again.
        assertEquals(1, server.calls("shielded", "commitments").size)
        assertEquals(listOf(100L), wallet.shielded.state.coins.map { it.pathHeight })
        assertEquals(2, report.log.count { it.contains("a call to paths: 503 server-busy; sent again in ") })
    }

    @Test
    fun testASyncEndsWithTheBusyServerNamedAndKeepsTheOtherModulesResult(): Unit = runBlocking {
        val server = world()
        server.busy = { area, name, _ -> if (area == "shielded" && name == "paths") RouteRefusalCode.serverBusy else null }
        val wallet = server.wallet()
        val report = wallet.sync()
        assertEquals("shielded sync: ServerBusy: the server is busy: it refused a call to paths 11 times (503 server-busy); try again later", report.error)
        assertEquals(List(11) { 100L to 503 }, server.calls("shielded", "paths").map { it.height to it.status })
        assertNull(wallet.shielded.state.manifest)
        assertEquals(100L, wallet.dust?.state?.manifest?.height)
        // The server has room again: the next sync passes.
        server.busy = null
        assertNull(wallet.sync().error)
        assertEquals(listOf(100L), wallet.shielded.state.coins.map { it.pathHeight })
    }

    @Test
    fun testASyncMovesToTheLatestHeightWhenACallIsRefusedHeightBusy(): Unit = runBlocking {
        val server = world()
        // Height 101 is ready; the server shows 100 until the first call to `paths`.
        server.spendNight(0, spentTime = server.time - 60uL)
        server.height = 100
        server.busy = { area, name, height ->
            if (area == "shielded" && name == "paths" && height == 100) {
                server.height = 101
                RouteRefusalCode.heightBusy
            } else {
                null
            }
        }
        val wallet = server.wallet()
        assertNull(wallet.sync().error)
        assertEquals(listOf(100L to 503, 101L to 200), server.calls("shielded", "paths").map { it.height to it.status })
        assertEquals(listOf(101L), wallet.shielded.state.coins.map { it.pathHeight })
    }
}
