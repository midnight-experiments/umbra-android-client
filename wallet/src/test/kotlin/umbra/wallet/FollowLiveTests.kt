// The following against a real UmbraDB server, through OkHttp's WebSocket (`OkHttpTopicSocket`): skipped unless
// `UMBRA_FOLLOW_SERVER` names the server (for example `http://127.0.0.1:10540`). The wallet of the BIP-39 test phrase
// (public) syncs, follows until three heights were applied to its files, stops, and syncs again: that sync reads the
// files' tails from the counts held and checks each file held whole against the answer's ETag, so it passes only when
// every message applied appended the server's own bytes in order. While following no sync runs, and nothing is sent
// but the subscription and, when the files are out of step, every file as of one height (no manifest, no mask, no
// call). The follower and its owner run on the test's one thread (`runBlocking`), as the app's model runs them on the
// main thread.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/FollowLiveTests.swift`.

package umbra.wallet

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class FollowLiveTests {
    /** The owner of the live follower: runs what it asks for (a sync, its work), one at a time, and tells it of each sync. */
    class LiveOwner(val wallet: Wallet, val follow: Follow, private val scope: CoroutineScope) {
        val syncs = ArrayList<SyncReport>()
        var works = 0
        var busy = false

        suspend fun run() {
            follow.run(due = { scope.launch { work() } }, changed = {})
        }

        suspend fun sync() {
            while (busy) delay(50)
            busy = true
            follow.syncStarted()
            try {
                syncs.add(wallet.sync())
            } finally {
                // Told after the sync, passed, failed or cancelled.
                follow.synced()
                busy = false
            }
        }

        suspend fun work() {
            while (busy) delay(50)
            busy = true
            works += 1
            follow.work()
            busy = false
        }

        fun view(): SocketView = follow.socketView

        fun stop() = follow.stop()
    }

    @Test
    fun testFollowsTheServersHeightsAndASyncAfterThemPasses(): Unit = runBlocking {
        val server = System.getenv("UMBRA_FOLLOW_SERVER")
        assumeTrue("UMBRA_FOLLOW_SERVER is not set: no server to follow", server != null)
        val wallet = Wallet.open(server = server!!, secret = followPhrase, storage = MemoryStorage())
        val first = wallet.sync()
        assertNull(first.error)
        val follow = wallet.follow()
        val owner = LiveOwner(wallet, follow, this)
        val loop = launch { owner.run() }
        val started = System.nanoTime()
        var applied = 0
        while ((System.nanoTime() - started) / 1e9 < 120) {
            delay(500)
            val view = owner.view()
            applied = view.log.flatMap { it.messages }.count { it.topic == "shielded.generations" && it.outcome == SocketOutcome.applied }
            if (applied >= 3) break
        }
        owner.stop()
        loop.join()
        val view = owner.view()
        val syncs = owner.syncs
        val works = owner.works
        val between = wallet.reports.drop(1)
        println(
            "FOLLOW-LIVE frames ${view.frames}, gaps ${view.gaps}, applied $applied, syncs ${syncs.size}, steps ${view.steps}, tail reads " +
                "${view.tailReads}, works $works, requests between ${between.map { "${it.kind}: ${it.totals.requests}" }}, received ${view.bytes} characters, " +
                "heights ${view.shieldedHeight?.toString() ?: "-"}/${view.dustHeight?.toString() ?: "-"}, " +
                "outcomes ${view.log.flatMap { it.messages }.map { it.outcome.rawValue }}",
        )
        assertTrue("three heights applied within two minutes", applied >= 3)
        assertEquals("subscribed", view.log.firstOrNull()?.type)
        assertTrue("no sync while following", syncs.isEmpty())
        assertTrue("only updates that found nothing: no call", between.all { it.kind == "update" && it.totals.calls == 0 && it.error == null })
        assertFalse(
            between.flatMap { it.requests }.any { it.path.contains("manifest") || it.path.contains("/masks/") || it.path.contains("/query/") },
        )
        // The files as the messages left them: the next sync reads from their counts and checks them against the etag.
        val after = wallet.sync()
        assertNull("a sync after the applied heights: ${after.error ?: ""}", after.error)
        after.shielded?.height?.let { SyncLiveTests.assertOneHeight(after, it) }
        println(
            "FOLLOW-LIVE the sync after: ${after.kind}, ${after.totals.requests} requests, ${after.totals.bytesDown} bytes down, " +
                "${after.totals.ms.toLong()} ms; shielded ${after.shielded?.let { "${it.newEntries} new entries" } ?: "-"}",
        )
    }
}
