// A transfer's steps up to the submission, against a real UmbraDB server and a real node, skipped unless
// `UMBRA_SEND_SERVER` (for example `http://127.0.0.1:10620`), `UMBRA_SEND_NODE` (for example
// `wss://preprod-rpc.zkdojo.com`) and `UMBRA_MATERIAL` (a folder of the 12 files of the proving material) are set, and
// a test wallet's words are in the environment (`PSS_MNEMONIC_A` or `PSS_MNEMONIC_B`; never printed).
//
// - The steps the app's Send now runs, in its order, up to the submission: a sync; the unproved transaction of one
//   base unit of a token the wallet can spend, to its own shielded address; the node's genesis and its Zswap root at
//   the coins' height; the proofs, with the Rust library's prover; the node's verdict, asked without submitting; and
//   the check that the Dust spend is still good. Nothing is submitted: the test never calls the submission, and every
//   message to the node goes through a socket that fails the test on a submission's method.
// - The unproved transaction, a secret, is cleared when the proofs end; the proved one is kept in memory only, and
//   only its size and the start of its hash are printed (`SEND-LIVE`).
// Android's own: the iOS wallet has no such test.

package umbra.wallet

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.prove
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger

/** A socket that refuses every message calling a submission's method, and counts them (also `umbra.sc005`'s guard). */
class NoSubmissionSocket(private val inner: TopicSocket) : TopicSocket {
    val refused = AtomicInteger(0)

    override val events: ReceiveChannel<TopicSocketEvent> get() = inner.events

    override fun send(text: String) {
        if (text.contains("author_submit")) {
            refused.incrementAndGet()
            throw IllegalStateException("a submission was about to be sent to the node")
        }
        inner.send(text)
    }

    override fun close() = inner.close()
}

class SendLiveTests {
    @Test
    fun testATransferIsBuiltCheckedProvedAndJudgedWithoutASubmission(): Unit = runBlocking {
        val server = System.getenv("UMBRA_SEND_SERVER")
        val node = System.getenv("UMBRA_SEND_NODE")
        assumeTrue("UMBRA_SEND_SERVER and UMBRA_SEND_NODE name the server and the node", server != null && node != null)
        val env = System.getenv()
        val name = listOf("PSS_MNEMONIC_A", "PSS_MNEMONIC_B").firstOrNull { env[it] != null }
        assumeTrue("PSS_MNEMONIC_A or PSS_MNEMONIC_B holds a test wallet's words", name != null)
        val who = if (name == "PSS_MNEMONIC_A") "A" else "B"
        val standIn = materialStandIn()
        val folder = temporaryFolder("send-live")
        val sockets = ArrayList<NoSubmissionSocket>()
        val openNode: suspend () -> NodeConnection = {
            NodeConnection.open(node!!, socket = { uri: URI -> NoSubmissionSocket(OkHttpTopicSocket(url = uri)).also { sockets.add(it) } })
        }
        // The words go to the wallet alone: never printed, logged or kept beyond this call.
        val wallet = Wallet.open(
            server = server!!,
            secret = env[name]!!,
            options = WalletOptions(sync = SyncOptions(expectedGenesis = preprodGenesis)),
            storage = MemoryStorage(),
        )
        try {
            // 1. The sync.
            val report = wallet.sync()
            assertNull("the sync of wallet $who", report.error)
            val view = wallet.view()
            val genesis = view.genesis
            assertNotNull("the sync's genesis", genesis)

            // 2. The unproved transaction: one base unit of the token with the most coins that can be spent now.
            val type = view.balances.map { it.type }.maxByOrNull { spendable(wallet.shielded, type = it).size }
            assumeTrue("wallet $who holds a token it can spend now", type != null && spendable(wallet.shielded, type = type).isNotEmpty())
            val request = TransferRequest(tokenType = umbra.client.Bytes.fromHex(type!!, length = 32), amount = "1", to = view.addresses.shielded)
            // Every coin and Dust chain the draft uses synced before it (Decision 8 of spec 00105).
            wallet.syncFor(request)
            val started = System.nanoTime()
            val drafted = wallet.draft(request, now = (currentMilliseconds() / 1000).toULong())
            val draftMs = (System.nanoTime() - started) / 1_000_000
            val r = drafted.review
            val proofs = r.inputs.size + (if (r.change == null) 1 else 2) + r.feeChains.size
            var proved: ByteArray? = null
            try {
                // 3. The node's genesis, and its Zswap root at the coins' height.
                val forRoot = openNode()
                try {
                    checkRoot(forRoot, genesis = genesis!!, height = r.rootHeight.toLong(), root = r.root)
                } finally {
                    forRoot.close()
                }

                // 4. The proofs.
                run {
                    val store = MaterialStore(folder)
                    store.download(from = "${standIn.address}/good/")
                    store.material().use { material ->
                        val prover = Prover(neededMemory = 570uL shl 20, prove = { unproven, threads -> prove(unproven, material, threads) }) // the JVM reports no room: not used
                        val ended = awaited(prover.ended(prover.submit(drafted, label = "the send check", threads = 4).id))
                        assertEquals(ended.error ?: "", ProvingState.done, ended.state)
                        proved = awaited(ended.proved)
                        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(proved!!)
                        assertEquals(digest.joinToString("") { "%02x".format(it) }, ended.hash)

                        // 5. The node's verdict, asked without submitting.
                        val forVerdict = openNode()
                        val verdict = try {
                            nodeVerdict(forVerdict, transaction = proved!!)
                        } finally {
                            forVerdict.close()
                        }
                        assertNull("the node's verdict on wallet $who's transfer", verdict)

                        // 6. Instead of the submission: the Dust spend is still good, and nothing was submitted.
                        checkStillGood(goodUntil = r.goodUntil, now = currentMilliseconds())
                        assertTrue("both connections were opened", sockets.size == 2)
                        assertEquals("messages calling a submission", 0, sockets.sumOf { it.refused.get() })
                        println(
                            "SEND-LIVE wallet $who at height ${r.rootHeight}: ${r.inputs.size} coin(s) of ${type.take(8)}… spent for 1, " +
                                "change ${if (r.change == null) "none" else "back"}, fee ${dustText(r.fee)} DUST from Dust chains ${r.feeChains.joinToString { "${it.chain}" }}, built in $draftMs ms; " +
                                "the node's genesis and root equal the wallet's; $proofs proofs in ${"%.2f".format(ended.seconds ?: 0.0)} s " +
                                "with ${ended.threads} threads, ${ended.peakFootprint?.takeIf { it > 0uL }?.let { "peak ${it shr 20} MiB" } ?: "no footprint read on this system"}, ${proved!!.size} bytes, " +
                                "hash ${ended.hash?.take(16)}…; the node would take it; nothing submitted",
                        )
                    }
                }
            } finally {
                drafted.clear()
                proved?.fill(0)
            }
        } finally {
            wallet.keys.close()
            folder.deleteRecursively()
            standIn.close()
        }
    }
}
