// The node's client (`send/Node.kt`, `send/Metadata.kt`) against the web wallet's `src/send/node.ts`:
//
// - `NodeTests`, with no network: the Preprod node's metadata recorded on 2026-12-01 (`fixtures/preprod-metadata.bin`,
//   `state_getMetadata` of `wss://preprod-rpc.zkdojo.com`, spec version 2001100) read as the web wallet's bindings read
//   it; the unsigned extrinsic of a made-up wallet's proved transaction (`fixtures/transfer-proved.bin`, public) equal
//   to the web wallet's; the verdicts, the SCALE compact integers and the refusals in its words
//   (`fixtures/node-web-wallet.json`, written by `scripts/node-web-wallet.mts fixture`); and the connection over a
//   socket stood in for in the test: answers in any order, a refusal, notifications before their subscription's
//   answer, a socket that closes, one that never opens, a submission followed through each of its endings; its end as
//   spec 00105 sets it (D1 to D4): the deadline from the first status, a late header or lookup counted only for the block
//   that holds it, the notifications in order, the handlers let go at the end, a failed lookup that is no refusal.
// - `NodeLiveTests`, when `UMBRA_STAND_IN_NODE` names a stand-in node (the iOS wallet's `scripts/compare-node.sh` starts
//   one): the same calls as the web wallet's `scripts/node-web-wallet.mts live` made, over OkHttp's WebSocket, each
//   result equal to the web wallet's; with `UMBRA_PREPROD_NODE` and `UMBRA_ROOT_SERVER`, reads of the public node only
//   (its genesis, its Zswap root at the local server's height against the manifest's root, the extrinsic from its
//   metadata).
// Nothing is submitted to a real node: submissions go to the stand-in socket or the stand-in node only.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/NodeTests.swift`.

package umbra.wallet

import java.io.File
import java.io.FileNotFoundException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONNumber
import umbra.client.JSONValue

private fun fixtureBytes(name: String): ByteArray =
    (NodeTests::class.java.getResourceAsStream("/fixtures/$name") ?: throw FileNotFoundException("fixtures/$name")).use { it.readBytes() }

private fun message(error: Throwable): String = when (error) {
    is WalletError -> error.message
    is NodeRefusal -> error.description
    else -> error.toString()
}

private fun str(text: String): JSONValue = JSONValue.string(text)

private fun num(value: Long): JSONValue = JSONValue.number(JSONNumber(value))

private fun obj(vararg members: Pair<String, JSONValue>): JSONValue = JSONValue.`object`(members.toList())

/** A decimal integer's little-endian bytes (none for 0). */
private fun littleEndian(decimal: String): ByteArray {
    var digits = decimal.toByteArray(Charsets.UTF_8).map { it.toInt() - 48 }
    val out = java.io.ByteArrayOutputStream()
    while (!(digits.isEmpty() || digits.all { it == 0 })) {
        var rest = 0
        val next = ArrayList<Int>()
        for (d in digits) {
            val v = rest * 10 + d
            if (next.isNotEmpty() || v / 256 > 0) next.add(v / 256)
            rest = v % 256
        }
        out.write(rest)
        digits = next
    }
    return out.toByteArray()
}

/** A WebSocket stood in for: `respond` answers what the client sends; `opens` decides whether it opens at all. */
private class StandInSocket(opens: Boolean = true, closesAtOnce: Boolean = false) : TopicSocket {
    private val channel = Channel<TopicSocketEvent>(Channel.UNLIMITED)
    override val events: ReceiveChannel<TopicSocketEvent> get() = channel
    private val lock = ReentrantLock()
    private val sentList = ArrayList<JSONValue>()
    val sent: List<JSONValue> get() = lock.withLock { sentList.toList() }

    @Volatile
    var respond: (StandInSocket, JSONValue) -> Unit = { _, _ -> }

    /** Whether the connection's reader has taken every event sent so far. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val idle: Boolean get() = channel.isEmpty

    /** Waits up to 2 s until the reader has taken every event sent, then 50 ms for it to hand the last one on. */
    fun waitTaken() {
        for (i in 0 until 400) {
            if (idle) break
            Thread.sleep(5)
        }
        Thread.sleep(50)
    }

    init {
        if (opens) channel.trySend(TopicSocketEvent.opened)
        if (closesAtOnce) close()
    }

    override fun send(text: String) {
        val value = JSON.value(text)
        lock.withLock { sentList.add(value) }
        respond(this, value)
    }

    fun deliver(value: JSONValue) {
        channel.trySend(TopicSocketEvent.message(value.compactText))
    }

    fun answer(request: JSONValue, result: JSONValue) {
        deliver(obj("jsonrpc" to str("2.0"), "id" to request["id"]!!, "result" to result))
    }

    fun notify(subscription: String, result: JSONValue) {
        deliver(
            obj(
                "jsonrpc" to str("2.0"),
                "method" to str("author_extrinsicUpdate"),
                "params" to obj("subscription" to str(subscription), "result" to result),
            ),
        )
    }

    override fun close() {
        channel.trySend(TopicSocketEvent.closed)
        channel.close()
    }
}

class NodeTests {
    companion object {
        private val fixture: JSONValue by lazy { JSON.value(String(fixtureBytes("node-web-wallet.json"), Charsets.UTF_8)) }
    }

    /**
     * The recorded metadata reads as the web wallet's bindings read it: version 14, its registry's and pallets' counts,
     * the extrinsic version, and the Midnight pallet's and its `send_mn_transaction` call's indexes.
     */
    @Test
    fun testReadsTheNodesMetadataAsTheWebWallet() {
        val bytes = fixtureBytes("preprod-metadata.bin")
        val f = fixture["metadata"]!!
        assertEquals(f["sha256"]!!.string!!, Bytes.sha256Hex(bytes))
        val metadata = decodeMetadata(bytes)
        assertEquals(f["version"]!!.int!!, metadata.version.toLong())
        assertEquals(f["lookup"]!!.int!!, metadata.lookup.size.toLong())
        assertEquals(f["pallets"]!!.int!!, metadata.pallets.size.toLong())
        assertEquals(f["extrinsicVersions"]!!.array!!.map { it.int!! }, metadata.extrinsicVersions.map { it.toLong() })
        val call = midnightTransactionCall(metadata)
        assertEquals(fixture["midnight"]!!["pallet"]!!.int!!, call.pallet.toLong())
        assertEquals(fixture["midnight"]!!["call"]!!.int!!, call.call.toLong())
        // The same metadata wrapped as the runtime API's forms reads the same.
        val option = byteArrayOf(1) + scaleCompact(bytes.size.toLong()) + bytes
        assertEquals(call.pallet, midnightTransactionCall(decodeMetadata(option)).pallet)
        assertEquals(metadata.pallets.size, decodeMetadata(scaleCompact(bytes.size.toLong()) + bytes).pallets.size)
        // Refused: another version, a cut metadata, a runtime without the call.
        val v16 = bytes.copyOf()
        v16[4] = 16
        assertThrows(WalletError::class.java) { decodeMetadata(v16) }
        assertThrows(WalletError::class.java) { decodeMetadata(bytes.copyOfRange(0, minOf(5000, bytes.size))) }
        val without = RuntimeMetadata(
            version = 14,
            lookup = metadata.lookup,
            pallets = metadata.pallets.filter { it.name != "Midnight" },
            extrinsicVersions = listOf(4.toUByte()),
        )
        assertEquals(
            "the node's runtime has no Midnight pallet with calls",
            message(assertThrows(WalletError::class.java) { midnightTransactionCall(without) }),
        )
        val version5 = RuntimeMetadata(version = 14, lookup = metadata.lookup, pallets = metadata.pallets, extrinsicVersions = listOf(5.toUByte()))
        assertEquals(
            "the node takes extrinsics of version 5, not 4",
            message(assertThrows(WalletError::class.java) { midnightTransactionCall(version5) }),
        )
    }

    /**
     * The unsigned extrinsic of the made-up wallet's proved transaction equals the web wallet's, byte for byte (its
     * length, first bytes and SHA-256), built directly and through a node that answers the metadata.
     */
    @Test
    fun testBuildsTheExtrinsicAsTheWebWallet(): Unit = runBlocking {
        val transaction = fixtureBytes("transfer-proved.bin")
        assertEquals(fixture["transaction"]!!["sha256"]!!.string!!, Bytes.sha256Hex(transaction))
        val expected = fixture["extrinsic"]!!
        val direct = unsignedExtrinsic(transaction, pallet = 5u, call = 0u)
        assertEquals(expected["bytes"]!!.int!!, direct.size.toLong())
        assertEquals(expected["head"]!!.string!!, Bytes.hex(direct.copyOfRange(0, minOf(8, direct.size))))
        assertEquals(expected["sha256"]!!.string!!, Bytes.sha256Hex(direct))
        val metadata = "0x" + Bytes.hex(fixtureBytes("preprod-metadata.bin"))
        val socket = StandInSocket()
        socket.respond = { s, request -> s.answer(request, str(metadata)) }
        val node = NodeConnection.open("ws://stand-in", socket = { socket })
        val built = extrinsicFor(node, transaction)
        assertArrayEquals(direct, built)
        node.close()
    }

    /**
     * A validation's answer in the web wallet's words, for every kind of answer it names, unknown numbers and short
     * answers among them.
     */
    @Test
    fun testVerdictsInTheWebWalletsWords() {
        for (v in fixture["verdicts"]!!.array!!) {
            val answer = Bytes.fromHex(v["answer"]!!.string!!.drop(2))
            assertEquals(v["answer"]!!.string!!, v["verdict"]!!.string, verdictOf(answer = answer))
        }
    }

    /**
     * SCALE compact integers written as the web wallet's `scaleCompact` writes them and read back as its
     * `decodeCompact` reads them; a byte too many is refused.
     */
    @Test
    fun testCompactIntegersAsTheWebWallet() {
        for (c in fixture["compacts"]!!.array!!) {
            val value = littleEndian(decimal = c["value"]!!.string!!)
            assertEquals(c["value"]!!.string!!, c["compact"]!!.string!!, Bytes.hex(scaleCompact(littleEndian = value)))
            var decoded = decodeCompact(Bytes.fromHex(c["compact"]!!.string!!))
            while (decoded.isNotEmpty() && decoded.last() == 0.toByte()) decoded = decoded.copyOf(decoded.size - 1)
            assertArrayEquals(c["value"]!!.string!!, value, decoded)
        }
        assertThrows(WalletError::class.java) { decodeCompact(byteArrayOf(0, 0)) }
        assertThrows(WalletError::class.java) { decodeCompact(byteArrayOf()) }
    }

    /** A node's refusal in the web wallet's words: the method, the message (or "refused"), the data. */
    @Test
    fun testRefusalsInTheWebWalletsWords() {
        for (r in fixture["refusals"]!!.array!!) {
            val e = r["error"]!!
            val refusal = NodeRefusal(method = r["method"]!!.string!!, code = e["code"]?.int, message = e["message"]?.string, data = e["data"])
            assertEquals(r["text"]!!.string!!, refusal.description)
        }
    }

    /**
     * The connection: answers in any order, a refusal, the root at a height and past the best, the genesis; a socket
     * that closes fails what waits and what follows.
     */
    @Test
    fun testTheConnectionsCallsAndItsEnd(): Unit = runBlocking {
        val socket = StandInSocket()
        val held: MutableList<JSONValue> = Collections.synchronizedList(ArrayList())
        socket.respond = { s, request ->
            when (request["method"]!!.string!!) {
                "chain_getBlockHash" -> {
                    val height = request["params"]!![0]?.int
                    s.answer(request, if (height == 0L) str("0xabcd") else if (height == 7L) str("0x" + "11".repeat(32)) else JSONValue.`null`)
                }
                "midnight_zswapStateRoot" ->
                    s.answer(request, JSONValue.array(scaleCompact(littleEndian = byteArrayOf(9, 8, 7, 6, 5)).map { num((it.toInt() and 0xff).toLong()) }))
                "system_chain" -> held.add(request) // answered after the next call
                "state_call" -> {
                    s.answer(request, str("0x00"))
                    for (h in held.toList()) s.answer(h, str("Stand-in"))
                }
                "author_pendingExtrinsics" ->
                    s.deliver(
                        obj(
                            "jsonrpc" to str("2.0"),
                            "id" to request["id"]!!,
                            "error" to obj("code" to num(-32601), "message" to str("Method not found")),
                        ),
                    )
                else -> s.close()
            }
        }
        val node = NodeConnection.open("ws://stand-in", socket = { socket })
        val genesis = genesisHash(node)
        assertEquals("abcd", genesis)
        val root = zswapRootAt(node, height = 7)
        assertArrayEquals(byteArrayOf(9, 8, 7, 6, 5) + ByteArray(27), root)
        val none = zswapRootAt(node, height = 8)
        assertNull(none)
        val chain = async { node.call("system_chain") }
        delay(50)
        val validated = node.call("state_call")
        assertEquals(str("0x00"), validated)
        val chainName = chain.await()
        assertEquals(str("Stand-in"), chainName)
        try {
            node.call("author_pendingExtrinsics")
            fail("a refusal was taken")
        } catch (e: Exception) {
            assertEquals("author_pendingExtrinsics: Method not found", message(e))
        }
        try {
            node.call("chain_getHeader")
            fail("a closed socket answered")
        } catch (e: Exception) {
            assertEquals("the connection to the node at ws://stand-in closed", message(e))
        }
        try {
            node.call("system_chain")
            fail("a closed connection answered")
        } catch (e: Exception) {
            assertEquals("the connection to the node at ws://stand-in closed", message(e))
        }
    }

    /** A socket that never opens is given up after the time given; one that closes before opening is unreachable. */
    @Test
    fun testANodeThatDoesNotAnswer(): Unit = runBlocking {
        try {
            NodeConnection.open("ws://silent", timeoutSeconds = 0.2, socket = { StandInSocket(opens = false) })
            fail("a silent node opened")
        } catch (e: Exception) {
            assertEquals("the node at ws://silent did not answer in 0.2 s", message(e))
        }
        try {
            NodeConnection.open("ws://gone", socket = { StandInSocket(opens = false, closesAtOnce = true) })
            fail("a closed socket opened")
        } catch (e: Exception) {
            assertEquals("the node at ws://gone is unreachable", message(e))
        }
        try {
            NodeConnection.open("http://not-a-socket")
            fail("an HTTP address opened")
        } catch (e: WalletError) {
        }
    }

    /**
     * A submission followed through each ending the web wallet's `submitTransaction` handles: finalized (with
     * notifications arriving before the subscription's answer), in a block with no finality in time, retracted and
     * included again, refused at once, and each status that drops it.
     */
    @Test
    fun testSubmissionsFollowedToTheirEnd(): Unit = runBlocking {
        val metadata = "0x" + Bytes.hex(fixtureBytes("preprod-metadata.bin"))
        val transaction = fixtureBytes("transfer-proved.bin")
        fun block(n: Int): String = "0x" + n.toString(16).padStart(2, '0').repeat(32)

        suspend fun run(steps: List<JSONValue>, early: Int = 0, refuse: Boolean = false, finality: Double = 5.0): Triple<Submission?, String?, List<String>> {
            val socket = StandInSocket()
            socket.respond = { s, request ->
                when (request["method"]!!.string!!) {
                    "state_getMetadata" -> s.answer(request, str(metadata))
                    "chain_getHeader" -> {
                        val hash = request["params"]!![0]!!.string!!
                        s.answer(request, obj("number" to str("0x" + hash.drop(2).take(2).toInt(16).toString(16))))
                    }
                    "author_submitAndWatchExtrinsic" -> {
                        assertEquals("0x" + Bytes.hex(unsignedExtrinsic(transaction, pallet = 5u, call = 0u)), request["params"]!![0]!!.string!!)
                        if (refuse) {
                            s.deliver(
                                obj(
                                    "jsonrpc" to str("2.0"),
                                    "id" to request["id"]!!,
                                    "error" to obj(
                                        "code" to num(1010),
                                        "message" to str("Invalid Transaction"),
                                        "data" to str("Transaction has a bad signature"),
                                    ),
                                ),
                            )
                        } else {
                            for (step in steps.take(early)) s.notify("sub", step)
                            s.answer(request, str("sub"))
                            thread(isDaemon = true) {
                                for (step in steps.drop(early)) {
                                    Thread.sleep(30)
                                    s.notify("sub", step)
                                }
                            }
                        }
                    }
                    else -> s.answer(request, JSONValue.`null`)
                }
            }
            val node = NodeConnection.open("ws://stand-in", socket = { socket })
            try {
                val statuses = LogLines()
                return try {
                    val sent = submitTransaction(node, transaction, onStatus = { statuses.add(it) }, finalitySeconds = finality)
                    delay(20)
                    Triple(sent, null, statuses.all)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Triple(null, message(e), statuses.all)
                }
            } finally {
                node.close()
            }
        }

        val (finalized, e1, s1) = run(listOf(str("ready"), obj("inBlock" to str(block(3))), obj("finalized" to str(block(3)))), early = 2)
        assertNull(e1)
        assertEquals(BlockRef(hash = block(3), height = 3), finalized?.inBlock)
        assertEquals(BlockRef(hash = block(3), height = 3), finalized?.finalized)
        assertEquals(listOf("ready", "inBlock", "in block 3", "finalized"), s1)
        val (late, _, _) = run(listOf(str("ready"), obj("inBlock" to str(block(4)))), finality = 0.3)
        assertEquals(4L, late?.inBlock?.height)
        assertNull(late?.finalized)
        val (again, _, s3) = run(
            listOf(
                obj("inBlock" to str(block(5))),
                obj("retracted" to str(block(5))),
                obj("inBlock" to str(block(6))),
                obj("finalized" to str(block(6))),
            ),
        )
        assertEquals(6L, again?.inBlock?.height)
        assertEquals(6L, again?.finalized?.height)
        assertEquals(listOf("inBlock", "in block 5", "retracted", "inBlock", "in block 6", "finalized"), s3)
        val (_, refused, _) = run(listOf(), refuse = true)
        assertEquals("author_submitAndWatchExtrinsic: Invalid Transaction (Transaction has a bad signature)", refused)
        for (status in listOf("invalid", "dropped")) {
            val (_, error, _) = run(listOf(str("ready"), str(status)))
            assertEquals("the node reports the transaction as $status", error)
        }
        val (_, usurped, _) = run(listOf(str("ready"), obj("usurped" to str(block(7)))))
        assertEquals("the node reports the transaction as usurped", usurped)
    }

    // The end of a submission (spec 00105, D1 to D4).

    private fun block(n: Int): String = "0x" + n.toString(16).padStart(2, '0').repeat(32)

    private fun headerOf(height: Int): JSONValue = obj("number" to str("0x" + height.toString(16)))

    private fun headerError(request: JSONValue, message: String): JSONValue =
        obj("jsonrpc" to str("2.0"), "id" to request["id"]!!, "error" to obj("code" to num(-32000), "message" to str(message)))

    /**
     * A stand-in node for a submission: its metadata; a block's header answered with the height its hash names, or as
     * `header` says (it gets the block's height and the request, and answers through the socket, or later, or never);
     * `steps` notified after the subscription's answer, 30 ms apart.
     */
    private fun submissionSocket(steps: List<JSONValue>, header: ((Int, JSONValue, StandInSocket) -> Unit)? = null): StandInSocket {
        val metadata = "0x" + Bytes.hex(fixtureBytes("preprod-metadata.bin"))
        val socket = StandInSocket()
        socket.respond = { s, request ->
            when (request["method"]!!.string!!) {
                "state_getMetadata" -> s.answer(request, str(metadata))
                "chain_getHeader" -> {
                    val height = request["params"]!![0]!!.string!!.drop(2).take(2).toInt(16)
                    if (header != null) header(height, request, s) else s.answer(request, headerOf(height))
                }
                "author_submitAndWatchExtrinsic" -> {
                    s.answer(request, str("sub"))
                    thread(isDaemon = true) {
                        for (step in steps) {
                            Thread.sleep(30)
                            s.notify("sub", step)
                        }
                    }
                }
                else -> s.answer(request, JSONValue.`null`)
            }
        }
        return socket
    }

    /**
     * Follows a submission over `socket` with `finality` seconds for a block and for finality, given `limit` seconds to
     * end: its end (a submission or an error), and the statuses it reported.
     */
    private suspend fun follow(
        socket: StandInSocket,
        finality: Double,
        limit: Double = 5.0,
        onStatus: (String) -> Unit = {},
    ): Pair<Result<Submission>, List<String>> {
        val transaction = fixtureBytes("transfer-proved.bin")
        val node = NodeConnection.open("ws://stand-in", socket = { socket })
        try {
            val statuses = LogLines()
            val end = within(limit) {
                submitTransaction(node, transaction, onStatus = {
                    statuses.add(it)
                    onStatus(it)
                }, finalitySeconds = finality)
            }
            return end to statuses.all
        } finally {
            node.close()
        }
    }

    /** The error a submission ended with; fails the test when it gave a submission. */
    private fun failure(end: Result<Submission>, what: String = ""): Throwable =
        end.exceptionOrNull() ?: throw AssertionError("$what: a submission, ${end.getOrNull()}, where an error was expected")

    /**
     * D1: the node's first status ends the wait for an answer and starts the time a block has to come; with no block by
     * then the submission ends, its outcome not known. A node that answers the subscription and sends no status still
     * ends at `withNode`'s time. Android's own: the connection closing before a block ends the submission at once, before
     * or after the first status (the iOS wallet ends it at once only before the first status, at the deadline after).
     */
    @Test
    fun testASubmissionWithNoBlockEndsAtItsDeadline(): Unit = runBlocking {
        val (ready, readyStatuses) = follow(submissionSocket(listOf(str("ready"))), finality = 0.3)
        val readyError = failure(ready, "ready")
        assertTrue("$readyError", readyError is SubmissionUnknown)
        assertEquals("the node took the transaction and no block held it within 0.3 s", readyError.message)
        assertFalse(submissionRefused(readyError))
        assertEquals(listOf("ready"), readyStatuses)
        // "In block" whose header the node never answers: no block known by the deadline.
        val unanswered = submissionSocket(listOf(str("ready"), obj("inBlock" to str(block(4))))) { _, _, _ -> }
        val (silentHeader, _) = follow(unanswered, finality = 0.3)
        assertTrue("${silentHeader.exceptionOrNull()}", failure(silentHeader, "silent header") is SubmissionUnknown)
        // The subscription answered and no status: `withNode`'s time ends it, as before; the deadline has not started.
        val quiet = submissionSocket(listOf())
        val transaction = fixtureBytes("transfer-proved.bin")
        val silent = within(5.0) {
            withNode("ws://stand-in", answerWithin = 1.0, socket = { quiet }) { n, answered ->
                submitTransaction(n, transaction, onStatus = { answered() }, finalitySeconds = 0.3)
            }
        }
        assertEquals("the node at ws://stand-in did not answer in 1 s", message(failure(silent, "quiet")))
        // A first status within `withNode`'s time: the submission's own deadline ends it.
        val taken = submissionSocket(listOf(str("ready")))
        val deadline = within(5.0) {
            withNode("ws://stand-in", answerWithin = 1.0, socket = { taken }) { n, answered ->
                submitTransaction(n, transaction, onStatus = { answered() }, finalitySeconds = 0.3)
            }
        }
        assertTrue("${deadline.exceptionOrNull()}", failure(deadline, "deadline") is SubmissionUnknown)
        // The connection closing after the first status, no block yet: Android ends it at once (before the deadline of
        // 5 s), whether a block comes not known.
        val closing = submissionSocket(listOf(str("ready")))
        val (closed, _) = follow(closing, finality = 5.0, limit = 2.0, onStatus = { status ->
            if (status == "ready") {
                thread(isDaemon = true) {
                    Thread.sleep(100)
                    closing.close()
                }
            }
        })
        val closedError = failure(closed, "closed after ready")
        assertFalse("$closedError", closedError is SubmissionUnknown)
        assertEquals("the connection to the node at ws://stand-in closed before the transaction was in a block", message(closedError))
        // Closing before the first status: no status can come, and it ends at once.
        val bare = submissionSocket(listOf())
        val ended = within(5.0) {
            val node = NodeConnection.open("ws://stand-in", socket = { bare })
            thread(isDaemon = true) {
                Thread.sleep(300)
                bare.close()
            }
            submitTransaction(node, transaction, finalitySeconds = 30.0)
        }
        val endedError = failure(ended, "closed before a status")
        assertFalse("$endedError", endedError is SubmissionUnknown)
        assertEquals("the connection to the node at ws://stand-in closed before the transaction was in a block", message(endedError))
    }

    /**
     * D2: a header's answer counts only while its block holds the transaction: the header of 5 answered after "in block
     * 6" was reported leaves block 6; a retraction stops the time finality has, so a retracted block whose header answers
     * late is no outcome, and the time finality has starts again at the next block.
     */
    @Test
    fun testALateHeaderDoesNotBringBackARetractedBlock(): Unit = runBlocking {
        val held = HeldRequests()
        val late = AtomicInteger(-1)
        val steps = listOf(obj("inBlock" to str(block(5))), obj("retracted" to str(block(5))), obj("inBlock" to str(block(6))))
        val socket = submissionSocket(steps) { height, request, s -> if (height == 5) held.add(request) else s.answer(request, headerOf(height)) }
        val (end, statuses) = follow(socket, finality = 0.5, onStatus = { status ->
            // Block 6 reported: the header of 5 is answered now.
            if (status == "in block 6") {
                val asked = held.takeAsked()
                late.set(asked.size)
                for (r in asked) socket.answer(r, headerOf(5))
            }
        })
        val submission = end.getOrElse { throw AssertionError("a submission expected", it) }
        assertEquals("the header of 5 answered late", 1, late.get())
        assertEquals(BlockRef(hash = block(6), height = 6), submission.inBlock)
        assertNull(submission.finalized)
        assertEquals(listOf("inBlock", "retracted", "inBlock", "in block 6"), statuses)
        // Retracted with no block after it, the header of the retracted block answered after the retraction: no block.
        val alone = HeldRequests()
        val afterRetraction = AtomicInteger(-1)
        val retracted = submissionSocket(listOf(obj("inBlock" to str(block(5))), obj("retracted" to str(block(5))))) { _, request, _ -> alone.add(request) }
        val (none, noneStatuses) = follow(retracted, finality = 0.5, onStatus = { status ->
            if (status == "retracted") {
                val asked = alone.takeAsked()
                afterRetraction.set(asked.size)
                for (r in asked) retracted.answer(r, headerOf(5))
            }
        })
        assertEquals("the header of 5 answered after the retraction", 1, afterRetraction.get())
        assertTrue("${none.exceptionOrNull() ?: none.getOrNull()}", none.exceptionOrNull() is SubmissionUnknown)
        assertEquals(listOf("inBlock", "retracted"), noneStatuses)
        // Block 5's header answered (its time for finality started), retracted, block 6 some 0.3 s later: the submission
        // ends the full time after block 6, not when block 5's time would have run out.
        val again = submissionSocket(
            listOf(obj("inBlock" to str(block(5))), obj("retracted" to str(block(5)))) + List(10) { str("ready") } +
                listOf(obj("inBlock" to str(block(6)))),
        )
        val sixth = AtomicLong(0)
        val (restarted, _) = follow(again, finality = 0.8, onStatus = { if (it == "in block 6") sixth.set(System.nanoTime()) })
        val ended = System.nanoTime()
        assertEquals(BlockRef(hash = block(6), height = 6), restarted.getOrElse { throw AssertionError("a submission expected", it) }.inBlock)
        val after = (ended - sixth.get()) / 1e9
        assertTrue("ended $after s after block 6, not the 0.8 s finality has", after >= 0.7)
    }

    /**
     * D3: notifications that came before the subscription's answer are handed out first, and a later one waits for them:
     * two early, a third sent while the first is being handed out, delivered 1, 2, 3.
     */
    @Test
    fun testNotificationsAreDeliveredInOrder(): Unit = runBlocking {
        val socket = StandInSocket()
        socket.respond = { s, request ->
            s.notify("sub", num(1))
            s.notify("sub", num(2))
            s.answer(request, str("sub"))
        }
        val node = NodeConnection.open("ws://stand-in", socket = { socket })
        try {
            val delivered = LogLines()
            node.subscribe("author_submitAndWatchExtrinsic", listOf()) { result ->
                delivered.add(result.compactText)
                if (result.int == 1L) {
                    // The third arrives while the first is being handed out: the reader has it before this returns.
                    socket.notify("sub", num(3))
                    socket.waitTaken()
                }
            }
            for (i in 0 until 100) {
                if (delivered.all.size >= 3) break
                delay(10)
            }
            assertEquals(listOf("1", "2", "3"), delivered.all)
        } finally {
            node.close()
        }
    }

    /**
     * A notification that came before its subscription's answer was taken, then the connection's end: the notification
     * is still handed out (a node's first status, then its end, can come before the subscribing call goes on; without
     * it, a transaction the node took reads as one it never answered).
     */
    @Test
    fun testANotificationBeforeTheEndIsDelivered(): Unit = runBlocking {
        val socket = StandInSocket()
        socket.respond = { s, request ->
            s.answer(request, str("sub"))
            s.notify("sub", str("ready"))
            s.close()
            // The reader takes all three before the subscribing call goes on.
            s.waitTaken()
        }
        val node = NodeConnection.open("ws://stand-in", socket = { socket })
        val delivered = LogLines()
        node.subscribe("author_submitAndWatchExtrinsic", listOf()) { delivered.add(it.compactText) }
        assertEquals(listOf("\"ready\""), delivered.all)
        assertEquals("the connection to the node at ws://stand-in closed", message(node.ended()))
    }

    /** A subscription whose handler holds an object of its own: a weak reference to it. */
    private suspend fun subscribeHolding(node: NodeConnection): java.lang.ref.WeakReference<Any> {
        val held = Any()
        node.subscribe("author_submitAndWatchExtrinsic", listOf()) { held.hashCode() }
        return java.lang.ref.WeakReference(held)
    }

    /** Whether `ref`'s object was collected, the collector asked up to 50 times. */
    private fun collected(ref: java.lang.ref.WeakReference<Any>): Boolean {
        for (i in 0 until 50) {
            System.gc()
            if (ref.get() == null) return true
            Thread.sleep(20)
        }
        return false
    }

    /**
     * The connection's end lets its subscriptions' handlers go, and what they hold (a transfer's record, through the
     * transfer model's status handler, which Logout forgets), while the connection itself is still held. (On the JVM a
     * connection no one holds goes with its handlers anyway: the test holds it to the end.)
     */
    @Test
    fun testAnEndedConnectionLetsItsHandlersGo(): Unit = runBlocking {
        val socket = StandInSocket()
        // Answered from another thread a little later: the subscription's call waits for it, as on a real connection.
        socket.respond = { s, request ->
            thread(isDaemon = true) {
                Thread.sleep(50)
                s.answer(request, str("sub"))
            }
        }
        val node = NodeConnection.open("ws://stand-in", socket = { socket })
        val gone = subscribeHolding(node)
        // The rest runs once the frames that resumed the call have returned: until then they hold its finished
        // continuations, and through them the handler.
        yield()
        System.gc()
        assertTrue("held while the connection runs", gone.get() != null)
        node.close()
        node.ended()
        assertTrue("let go at the end", collected(gone))
        java.lang.ref.Reference.reachabilityFence(node)
    }

    /**
     * D4: a failed lookup of the block after "in block" or "finalized" is no refusal: the outcome is not known, with the
     * node's words; one whose words read like a refusal is taken by its type first.
     */
    @Test
    fun testAFailedBlockLookupIsNoRefusal(): Unit = runBlocking {
        for ((step, words) in listOf("inBlock" to "Too many requests", "finalized" to "the node reports the transaction as invalid")) {
            val socket = submissionSocket(listOf(str("ready"), obj(step to str(block(3))))) { _, request, s -> s.deliver(headerError(request, words)) }
            val (end, _) = follow(socket, finality = 5.0)
            val error = failure(end, step)
            assertTrue("$step: $error", error is SubmissionUnknown)
            assertEquals(step, "the node did not give the block ${block(3)} that holds the transaction: chain_getHeader: $words", error.message)
            assertFalse(step, submissionRefused(error))
        }
        // The refusals stay refusals.
        assertTrue(submissionRefused(NodeRefusal(method = "author_submitAndWatchExtrinsic", code = 1010, message = "Invalid Transaction", data = null)))
        assertTrue(submissionRefused(WalletError("the node reports the transaction as dropped")))
        assertFalse(submissionRefused(WalletError("the connection to the node at ws://stand-in closed")))
    }
}

/** Requests a stand-in holds back, answered when a test says. */
private class HeldRequests {
    private val lock = ReentrantLock()
    private val requests = ArrayList<JSONValue>()

    fun add(request: JSONValue) {
        lock.withLock { requests.add(request) }
    }

    fun take(): List<JSONValue> = lock.withLock {
        val all = requests.toList()
        requests.clear()
        all
    }

    /** Waits up to 2 s until a request is held, and takes them all. */
    fun takeAsked(): List<JSONValue> {
        for (i in 0 until 400) {
            val all = take()
            if (all.isNotEmpty()) return all
            Thread.sleep(5)
        }
        return take()
    }
}

/**
 * Runs `body`, and gives its end, or an error when it does not end within `seconds` (it is cancelled): a test of
 * something that could wait for ever ends either way.
 */
internal suspend fun <T> within(seconds: Double, body: suspend () -> T): Result<T> =
    withTimeoutOrNull((seconds * 1000).toLong()) {
        try {
            Result.success(body())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    } ?: Result.failure(WalletError("did not end within $seconds s"))

/**
 * The node's client over OkHttp's WebSocket, against the stand-in node and, for reads, the public node; each result
 * equal to the web wallet's (the iOS wallet's `scripts/compare-node.sh`).
 */
class NodeLiveTests {
    private val environment: Map<String, String> get() = System.getenv()

    @Test
    fun testTheStandInNodeAnswersAsItAnsweredTheWebWallet(): Unit = runBlocking {
        val standIn = environment["UMBRA_STAND_IN_NODE"]
        val webPath = environment["UMBRA_NODE_WEB_WALLET"]
        val transactionPath = environment["UMBRA_NODE_TRANSACTION"]
        val unreachable = environment["UMBRA_NODE_UNREACHABLE"]
        assumeTrue(
            "UMBRA_STAND_IN_NODE, UMBRA_NODE_UNREACHABLE, UMBRA_NODE_TRANSACTION and UMBRA_NODE_WEB_WALLET: scripts/compare-node.sh sets them",
            standIn != null && webPath != null && transactionPath != null && unreachable != null,
        )
        val web = JSON.value(String(File(webPath!!).readBytes(), Charsets.UTF_8))["results"]!!
        val transaction = File(transactionPath!!).readBytes()
        fun extrinsicJSON(bytes: ByteArray): JSONValue =
            obj("bytes" to num(bytes.size.toLong()), "head" to str(Bytes.hex(bytes.copyOfRange(0, minOf(8, bytes.size)))), "sha256" to str(Bytes.sha256Hex(bytes)))
        fun refJSON(r: BlockRef?): JSONValue = r?.let { obj("hash" to str(it.hash), "height" to num(it.height)) } ?: JSONValue.`null`
        var compared = 0
        for (path in listOf("accept", "refuse", "custom", "unknown", "usurped", "retracted", "no-final", "early")) {
            val w = web[path]!!
            val node = NodeConnection.open("$standIn/$path", timeoutSeconds = 5.0)
            try {
                val genesis = genesisHash(node)
                assertEquals(path, w["genesis"]!!.string!!, genesis)
                val root = zswapRootAt(node, height = 1000)
                assertEquals(path, w["root"]!!.string, root?.let { Bytes.hex(it) })
                val past = zswapRootAt(node, height = 2000)
                assertNull(path, past)
                assertTrue(path, w["rootPastTheBest"]!!.isNull)
                val extrinsic = extrinsicFor(node, transaction)
                assertEquals(path, w["extrinsic"]!!, extrinsicJSON(extrinsic))
                val verdict = nodeVerdict(node, transaction)
                assertEquals(path, w["verdict"]!!.string, verdict)
                val statuses = LogLines()
                val submission: JSONValue = try {
                    val sent = submitTransaction(node, transaction, onStatus = { statuses.add(it) }, finalitySeconds = 1.5)
                    obj("inBlock" to refJSON(sent.inBlock), "finalized" to refJSON(sent.finalized), "error" to JSONValue.`null`)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    obj("inBlock" to JSONValue.`null`, "finalized" to JSONValue.`null`, "error" to str(message(e)))
                }
                assertEquals(path, w["submission"]!!, submission)
                assertEquals(path, w["statuses"]!!.array!!.map { it.string!! }, statuses.all)
                compared += 1
                println("NODE-LIVE $path: verdict ${w["verdict"]!!.string ?: "accepted"}, submission ${submission.compactText}, statuses ${statuses.all}")
            } finally {
                node.close()
            }
        }
        assertEquals(8, compared)
        try {
            val node = NodeConnection.open("$standIn/close", timeoutSeconds = 5.0)
            try {
                genesisHash(node)
                fail("a closed connection answered")
            } finally {
                node.close()
            }
        } catch (e: Exception) {
            assertEquals(web["close"]!!["error"]!!.string!!, message(e))
        }
        try {
            NodeConnection.open(unreachable!!, timeoutSeconds = 5.0)
            fail("a port where nothing listens answered")
        } catch (e: Exception) {
            assertEquals(web["unreachable"]!!["error"]!!.string!!, message(e))
        }
        println("NODE-LIVE close: ${web["close"]!!["error"]!!.string!!}; unreachable: ${web["unreachable"]!!["error"]!!.string!!}")

        // The public node: reads only (the genesis, a root, the metadata); nothing is validated or submitted there.
        val preprod = environment["UMBRA_PREPROD_NODE"]
        val server = environment["UMBRA_ROOT_SERVER"]
        val p = web["preprod"]
        if (preprod == null || server == null || p == null) return@runBlocking
        val body = withContext(Dispatchers.IO) {
            OkHttpClient().newCall(Request.Builder().url("$server/shielded/manifest").build()).execute().use { it.body!!.bytes() }
        }
        val manifest = JSON.value(String(body, Charsets.UTF_8))
        val height = manifest["height"]!!.int!!
        val node = NodeConnection.open(preprod)
        try {
            val genesis = genesisHash(node)
            assertEquals(preprodGenesis, genesis)
            assertEquals(p["genesis"]!!.string!!, genesis)
            assertEquals(manifest["genesis"]!!.string!!, genesis)
            val root = zswapRootAt(node, height = height)
            assertEquals("the node's root at $height against the server's manifest", manifest["paths"]!!["root"]!!.string!!, root?.let { Bytes.hex(it) })
            if (p["height"]!!.int!! == height) assertEquals(p["root"]!!.string, root?.let { Bytes.hex(it) })
            assertEquals("the web wallet's reading of the node against its manifest", p["manifestRoot"]!!.string, p["root"]!!.string)
            val extrinsic = extrinsicFor(node, transaction)
            assertEquals(p["extrinsic"]!!, extrinsicJSON(extrinsic))
            println(
                "NODE-PREPROD genesis ${genesis.take(16)}…, root at $height equal to the server's manifest; the web wallet's at " +
                    "${p["height"]!!.int!!}; extrinsic equal",
            )
        } finally {
            node.close()
        }
    }
}
