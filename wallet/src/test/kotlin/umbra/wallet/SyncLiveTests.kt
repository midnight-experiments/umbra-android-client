// Syncs against a real UmbraDB server, skipped unless `UMBRA_SYNC_SERVER` names it (for example `http://127.0.0.1:10540`).
// Ordinary wallet requests only.
//
// - A test wallet's first and second syncs, its words taken from the environment (`PSS_MNEMONIC_A` or `PSS_MNEMONIC_B`,
//   put there by `with-mnemonic.sh`; never printed): both pass, every request is counted to its own half's phase while
//   the halves run at the same time, each sync asks the server's height first and reads every file, the manifest and
//   the calls as of that one height, no request goes to the latest manifest, the second sync reads the files by their
//   tails, and the reading is printed (`SYNC-LIVE`: the coins, the balances, the Dust; per sync and per module the
//   requests, bytes and time).
// - A sync whose Dust half fails (the public BIP-39 test phrase; every `mod-dust` request fails in the transport): the
//   shielded half's result stands, the Dust half is as before, the report names the Dust failure.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/SyncLiveTests.swift`.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import umbra.client.unwrap
import java.net.ConnectException

class SyncLiveTests {
    companion object {
        /** Per module: requests, calls, bytes up and down, and the time of its phases (added up). */
        fun costs(report: SyncReport): String = listOf("shielded", "dust").joinToString("; ") { module ->
            val phases = report.phases.filter { it.phase.startsWith("$module · ") }
            val requests = phases.sumOf { it.requests }
            val calls = phases.sumOf { it.calls }
            val up = phases.sumOf { it.bytesUp }
            val down = phases.sumOf { it.bytesDown }
            val ms = phases.sumOf { it.ms }
            "$module $requests requests ($calls calls), $up B up, $down B down, ${ms.toLong()} ms"
        }

        /** Every request of a report but the server's height names `height`, and none is the latest manifest. */
        fun assertOneHeight(report: SyncReport, height: Long) {
            for (request in report.requests) {
                if (request.phase == "height" || request.phase == "parameters") continue
                assertTrue(
                    "${request.phase}: ${request.path} is not of height $height",
                    request.path.startsWith("shielded/$height/") || request.path.startsWith("dust/$height/"),
                )
            }
            assertFalse("the latest manifest read", report.requests.any { it.path == "shielded/manifest" || it.path == "dust/manifest" })
        }
    }

    private val server: String
        get() {
            val server = System.getenv("UMBRA_SYNC_SERVER")
            assumeTrue("UMBRA_SYNC_SERVER names the server", server != null)
            return server!!
        }

    @Test
    fun testATestWalletsFirstAndSecondSync(): Unit = runBlocking {
        val server = server
        val env = System.getenv()
        val name = listOf("PSS_MNEMONIC_A", "PSS_MNEMONIC_B").firstOrNull { env[it] != null }
        assumeTrue("PSS_MNEMONIC_A or PSS_MNEMONIC_B holds a test wallet's words", name != null)
        val who = if (name == "PSS_MNEMONIC_A") "A" else "B"
        val options = WalletOptions(sync = SyncOptions(expectedGenesis = preprodGenesis))
        // The words go to the wallet alone: never printed, logged or kept beyond this call.
        val wallet = Wallet.open(server = server, secret = env[name]!!, options = options, storage = MemoryStorage())
        for (round in listOf("first", "second")) {
            val report = wallet.sync()
            assertNull("$round sync of wallet $who", report.error)
            assertEquals(if (round == "first") "first" else "incremental", report.kind)
            // Each request is counted to its own half's phase, though the halves ran at the same time.
            for (request in report.requests) {
                if (request.phase.startsWith("shielded · ")) assertTrue("${request.phase}: ${request.path}", request.path.startsWith("shielded/"))
                if (request.phase.startsWith("dust · ")) assertTrue("${request.phase}: ${request.path}", request.path.startsWith("dust/"))
            }
            // One height for every file, the manifests and the calls: the target the server's height gave.
            assertEquals("height", report.requests.firstOrNull()?.phase)
            assertEquals("shielded/file/commitments", report.requests.firstOrNull()?.path)
            val target = unwrap(report.shielded?.height)
            assertEquals(target, report.dust?.height)
            assertOneHeight(report, target)
            if (round == "second") {
                val files = report.requests.filter { it.phase == "shielded · files" }
                assertEquals(
                    listOf("shielded/$target/file/commitments", "shielded/$target/file/nullifiers", "shielded/$target/file/paths"),
                    files.map { it.path }.sorted(),
                )
            }
            println(
                "SYNC-LIVE wallet $who $round sync: ${(report.wallMs ?: 0.0).toLong()} ms, ${report.totals.requests} requests " +
                    "(${report.totals.calls} calls), ${report.totals.bytesUp} B up, ${report.totals.bytesDown} B down; ${costs(report)}",
            )
            for (request in report.requests) {
                println("SYNC-LIVE request $round ${request.phase} | ${request.method} ${request.path} ${request.status} ${request.bytesDown} B")
            }
        }
        val view = wallet.view()
        val balances = view.balances.joinToString(", ") { "${it.type.take(8)}… ${it.value}" }
        println(
            "SYNC-LIVE wallet $who at ${view.shieldedHeight ?: 0}: ${view.coins.size} coins (${view.coins.count { it.spent }} spent), " +
                "${view.pending} pending; $balances; Dust ${view.dust?.chains?.size ?: 0} chains, ${view.dust?.balance ?: "-"} specks at ${view.dust?.at ?: "-"}",
        )
    }

    /** A transport that fails every request to `mod-dust`, and passes the others to OkHttp. */
    class DustGone : HTTPTransport {
        private val inner = OkHttpTransport()

        override suspend fun send(request: HTTPRequest): HTTPResponse {
            if (request.url.path.startsWith("/dust/")) throw ConnectException("cannot connect to host")
            return inner.send(request)
        }
    }

    @Test
    fun testAFailureOfOneHalfKeepsTheOthersResult(): Unit = runBlocking {
        val server = server
        val storage = MemoryStorage()
        val wallet = Wallet.open(server = server, secret = followPhrase, storage = storage, transport = DustGone())
        val report = wallet.sync()
        assertNotNull("the shielded half's result stands", report.shielded)
        assertNull(report.dust)
        assertTrue(report.error ?: "", report.error?.startsWith("Dust sync: NetworkError") == true)
        assertNotNull(wallet.shielded.state.manifest)
        assertNull("the Dust half is as before", wallet.dust?.state?.manifest)
        assertTrue("nothing of the Dust half stored", storage.keys(wallet.storagePrefix + "/dust/").isEmpty())
        // Opened again from storage: the shielded half as synced, the Dust half empty.
        val again = Wallet.open(server = server, secret = followPhrase, storage = storage)
        assertEquals(wallet.shielded.state.manifest?.height, again.shielded.state.manifest?.height)
        assertEquals(wallet.shielded.commitments.size, again.shielded.commitments.size)
        assertNull(again.dust?.state?.manifest)
        // The next sync, with the Dust routes back, brings the Dust half and goes on from the shielded half held.
        val next = again.sync()
        assertNull(next.error)
        assertNotNull(next.dust)
        assertOneHeight(next, unwrap(next.shielded?.height))
        println("SYNC-LIVE one half failing: ${report.error ?: ""}")
    }
}
