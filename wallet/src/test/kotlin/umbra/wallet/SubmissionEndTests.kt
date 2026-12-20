// A submission whose connection to the node ends before the transaction is in a block (`submitTransaction`,
// `send/Node.kt`), against OkHttp's `MockWebServer` on 127.0.0.1 as the node, over OkHttp's WebSocket: the node closes
// the connection after the submission's first status, or right after it took the submission, and the submission ends at
// once with the reason (the app then reports the outcome as unknown); the node closes it after a status said the
// transaction was in a block, and the wait for finality runs on, as the iOS wallet's: the submission is returned with
// its block and no finality; the node closes it after a status said the block was retracted, and the submission ends
// at once, as before the block. The iOS wallet has no such test (it waits on for statuses that cannot come), so this one
// has no Swift original.

package umbra.wallet

import java.io.FileNotFoundException
import java.net.InetAddress
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON

private fun fixtureBytes(name: String): ByteArray =
    (SubmissionEndTests::class.java.getResourceAsStream("/fixtures/$name") ?: throw FileNotFoundException("fixtures/$name")).use { it.readBytes() }

/** A block's made-up hash, whose first byte is its height. */
private fun block(n: Int): String = "0x" + n.toString(16).padStart(2, '0').repeat(32)

/**
 * The node's side of the WebSocket: answers the metadata and a block's header, takes the submission and sends its
 * `statuses` (each the JSON of a status), sends `afterHeader` after a block's header, and closes the connection after
 * the submission (`closeAfterSubmission`) or after a block's header (`closeAfterHeader`).
 */
private class StandInNode(
    private val metadata: String,
    private val statuses: List<String>,
    private val closeAfterSubmission: Boolean,
    private val closeAfterHeader: Boolean,
    private val afterHeader: List<String> = emptyList(),
) : WebSocketListener() {
    val submitted = Collections.synchronizedList(ArrayList<String>())

    override fun onMessage(webSocket: WebSocket, text: String) {
        val request = JSON.value(text)
        val id = request["id"]!!.compactText
        fun answer(result: String) {
            webSocket.send("{\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":$result}")
        }
        when (request["method"]!!.string!!) {
            "state_getMetadata" -> answer("\"$metadata\"")
            "author_submitAndWatchExtrinsic" -> {
                submitted.add(request["params"]!![0]!!.string!!)
                answer("\"sub\"")
                for (status in statuses) {
                    webSocket.send("{\"jsonrpc\":\"2.0\",\"method\":\"author_extrinsicUpdate\",\"params\":{\"subscription\":\"sub\",\"result\":$status}}")
                }
                if (closeAfterSubmission) webSocket.close(1000, "gone")
            }
            "chain_getHeader" -> {
                val hash = request["params"]!![0]!!.string!!
                answer("{\"number\":\"0x${hash.drop(2).take(2).toInt(16).toString(16)}\"}")
                for (status in afterHeader) {
                    webSocket.send("{\"jsonrpc\":\"2.0\",\"method\":\"author_extrinsicUpdate\",\"params\":{\"subscription\":\"sub\",\"result\":$status}}")
                }
                if (closeAfterHeader) webSocket.close(1000, "gone")
            }
            else -> answer("null")
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
    }
}

/** How a submission ended: what it returned or the message it threw, the statuses it told, and how long it took. */
private class Ending(val submission: Submission?, val error: String?, val statuses: List<String>, val seconds: Double, val url: String)

class SubmissionEndTests {
    private val loopback: InetAddress = InetAddress.getByName("127.0.0.1")
    private val metadata = "0x" + Bytes.hex(fixtureBytes("preprod-metadata.bin"))
    private val transaction = fixtureBytes("transfer-proved.bin")

    /** Submits the proved transaction to a stand-in node (`finalitySeconds` as given), within 30 seconds at most. */
    private suspend fun submit(
        statuses: List<String>,
        closeAfterSubmission: Boolean,
        closeAfterHeader: Boolean = false,
        afterHeader: List<String> = emptyList(),
        finalitySeconds: Double = 180.0,
    ): Ending {
        val side = StandInNode(
            metadata, statuses, closeAfterSubmission = closeAfterSubmission, closeAfterHeader = closeAfterHeader, afterHeader = afterHeader,
        )
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(side))
        server.start(loopback, 0)
        try {
            val url = "ws://127.0.0.1:${server.port}/"
            val node = NodeConnection.open(url)
            val told = Collections.synchronizedList(ArrayList<String>())
            val started = System.nanoTime()
            try {
                return withTimeout(30_000) {
                    try {
                        val sent = submitTransaction(node, transaction, onStatus = { told.add(it) }, finalitySeconds = finalitySeconds)
                        Ending(sent, null, told.toList(), (System.nanoTime() - started) / 1e9, url)
                    } catch (e: WalletError) {
                        Ending(null, e.message, told.toList(), (System.nanoTime() - started) / 1e9, url)
                    }
                }
            } finally {
                node.close()
                assertEquals("one submission", 1, side.submitted.size)
                assertEquals("0x" + Bytes.hex(unsignedExtrinsic(transaction, pallet = 5u, call = 0u)), side.submitted[0])
            }
        } finally {
            server.shutdown()
        }
    }

    /** The node closes the connection after the submission's first status: the submission ends at once, with the reason. */
    @Test
    fun testAConnectionClosedAfterTheFirstStatusEndsTheSubmissionAtOnce(): Unit = runBlocking {
        val end = submit(statuses = listOf("\"ready\""), closeAfterSubmission = true)
        assertNull(end.submission)
        assertEquals("the connection to the node at ${end.url} closed before the transaction was in a block", end.error)
        assertEquals(listOf("ready"), end.statuses)
        assertTrue("at once, not after the 180 s of the wait for finality: ${end.seconds} s", end.seconds < 10)
    }

    /** The node closes the connection right after it took the submission, before any status: the same. */
    @Test
    fun testAConnectionClosedBeforeAnyStatusEndsTheSubmissionAtOnce(): Unit = runBlocking {
        val end = submit(statuses = emptyList(), closeAfterSubmission = true)
        assertNull(end.submission)
        assertEquals("the connection to the node at ${end.url} closed before the transaction was in a block", end.error)
        assertEquals(emptyList<String>(), end.statuses)
        assertTrue("at once: ${end.seconds} s", end.seconds < 10)
    }

    /**
     * The node closes the connection after a status said the transaction was in a block (and after its header's
     * answer): the wait for finality runs on, as the iOS wallet's, and the submission is returned with its block and no
     * finality once the wait is over.
     */
    @Test
    fun testAConnectionClosedAfterTheBlockKeepsTheWaitForFinality(): Unit = runBlocking {
        val end = submit(
            statuses = listOf("\"ready\"", "{\"inBlock\":\"${block(7)}\"}"),
            closeAfterSubmission = false,
            closeAfterHeader = true,
            finalitySeconds = 0.5,
        )
        assertNull(end.error)
        assertEquals(BlockRef(hash = block(7), height = 7), end.submission?.inBlock)
        assertNull(end.submission?.finalized)
        assertEquals(listOf("ready", "inBlock", "in block 7"), end.statuses)
        assertTrue("after the wait for finality: ${end.seconds} s", end.seconds >= 0.45)
    }

    /**
     * The node says the block was retracted, then closes the connection: the transaction is in no block any more, so the
     * submission ends at once with the reason, as before the block, and not after the 180 s of the wait for finality.
     */
    @Test
    fun testAConnectionClosedAfterARetractionEndsTheSubmissionAtOnce(): Unit = runBlocking {
        val end = submit(
            statuses = listOf("\"ready\"", "{\"inBlock\":\"${block(7)}\"}"),
            closeAfterSubmission = false,
            closeAfterHeader = true,
            afterHeader = listOf("{\"retracted\":\"${block(7)}\"}"),
        )
        assertNull(end.submission)
        assertEquals("the connection to the node at ${end.url} closed before the transaction was in a block", end.error)
        assertTrue("the retraction told: ${end.statuses}", end.statuses.contains("retracted"))
        assertTrue("at once, not after the 180 s of the wait for finality: ${end.seconds} s", end.seconds < 10)
    }
}
