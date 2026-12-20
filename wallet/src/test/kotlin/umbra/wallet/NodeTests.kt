// The node's client (`send/Node.kt`, `send/Metadata.kt`) against the web wallet's `src/send/node.ts`:
//
// - `NodeTests`, with no network: the Preprod node's metadata recorded on 2026-12-01 (`fixtures/preprod-metadata.bin`,
//   `state_getMetadata` of `wss://preprod-rpc.zkdojo.com`, spec version 2001100) read as the web wallet's bindings read
//   it; the unsigned extrinsic of a made-up wallet's proved transaction (`fixtures/transfer-proved.bin`, public) equal
//   to the web wallet's; the verdicts, the SCALE compact integers and the refusals in its words
//   (`fixtures/node-web-wallet.json`, written by `scripts/node-web-wallet.mts fixture`); and the connection over a
//   socket stood in for in the test: answers in any order, a refusal, notifications before their subscription's
//   answer, a socket that closes, one that never opens, a submission followed through each of its endings.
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
}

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
