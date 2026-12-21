// The names the wallet sends, compared with written-out text and not through the wallet's own constants: every route
// of the two sync modules under its area (`/shielded/…`, `/dust/…`), the ledger parameters (`/chain/parameters`), and
// the topics (`shielded.generations`, `dust.generations`), as UmbraDB serves them from `07fe2633` on. The modules keep
// their names (`mod-shielded`, `mod-dust`) as their identity: in a file's `etag` and in what the wallet reports. Needs
// no server.
//
// Not ported here: the state saved before the areas (`testStateSavedBeforeTheAreasIsTakenUpAndUpdated`), whose fixture
// holds the iOS wallet's property list, which this wallet's state file (JSON) is not.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/RouteNamesTests.swift`.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.FileEtagContext
import umbra.client.GenerationsMessage
import umbra.client.JSONValue
import umbra.client.ModuleRoutes
import umbra.client.SyncModule
import umbra.client.Vectors
import umbra.client.fileEtag
import umbra.client.unwrap

class RouteNamesTests {
    private val genesis = "5e".repeat(32)

    /** One request of every route a module's client has, each answered `404`: what was sent, as `METHOD path?query`. */
    private suspend fun sent(module: SyncModule, file: String, table: String): Pair<List<String>, List<String>> {
        val transport = StandInTransport { _, _ -> HTTPResponse(status = 404, headers = emptyMap(), body = ByteArray(0)) }
        val meter = Meter()
        val client = ModuleClient(base = "http://stand-in", module = module, transport = transport, meter = meter)
        runCatching { client.latestManifest() }
        runCatching { client.manifestAt(7, genesis = genesis) }
        runCatching { client.manifestAt(7) }
        runCatching { client.serverHeight(file) }
        runCatching { client.fileRange(file, start = 0, end = 36, etag = "ab") }
        runCatching { client.fileRange(file, start = 0, end = 36, etag = "ab", height = 7) }
        runCatching { client.fileTail(file, from = 36) }
        runCatching { client.fileTail(file, from = 36, height = 7) }
        runCatching { client.masks(height = 7, name = table, table = 0, block = 1, genesis = genesis) }
        runCatching { client.query(height = 7, name = table, genesis = genesis, body = byteArrayOf(1), counts = null) }
        runCatching { client.query(height = 7, name = table, genesis = genesis, body = byteArrayOf(1), counts = "1,0") }
        runCatching { client.parameters() }
        val wire = transport.sent.map { "${it.method} ${it.url.path}${it.url.rawQuery?.let { q -> "?$q" } ?: ""}" }
        return Pair(wire, meter.requests.map { "${it.method} ${it.path}" })
    }

    @Test
    fun testEveryRouteOfTheShieldedModuleIsSentUnderItsArea(): Unit = runBlocking {
        val (wire, metered) = sent(SyncModule.shielded, file = "commitments", table = "paths")
        val g = "5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e"
        assertEquals(
            listOf(
                "GET /shielded/manifest",
                "GET /shielded/7/manifest?genesis=$g",
                "GET /shielded/7/manifest",
                "GET /shielded/file/commitments",
                "GET /shielded/file/commitments",
                "GET /shielded/7/file/commitments",
                "GET /shielded/file/commitments",
                "GET /shielded/7/file/commitments",
                "GET /shielded/7/masks/paths/0/1?genesis=$g",
                "POST /shielded/7/query/paths?genesis=$g",
                "POST /shielded/7/query/paths?genesis=$g&counts=1,0",
                "GET /chain/parameters",
            ),
            wire,
        )
        // What the meter keeps, and so what a report and Details show: the same paths, the genesis written `…`.
        assertEquals(
            listOf(
                "GET shielded/manifest",
                "GET shielded/7/manifest?genesis=…",
                "GET shielded/7/manifest",
                "GET shielded/file/commitments",
                "GET shielded/file/commitments",
                "GET shielded/7/file/commitments",
                "GET shielded/file/commitments",
                "GET shielded/7/file/commitments",
                "GET shielded/7/masks/paths/0/1?genesis=…",
                "POST shielded/7/query/paths?genesis=…",
                "POST shielded/7/query/paths?genesis=…&counts=1,0",
                "GET chain/parameters",
            ),
            metered,
        )
    }

    @Test
    fun testEveryRouteOfTheDustModuleIsSentUnderItsArea(): Unit = runBlocking {
        val (wire, _) = sent(SyncModule.dust, file = "spends", table = "generation-paths")
        val g = "5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e5e"
        assertEquals(
            listOf(
                "GET /dust/manifest",
                "GET /dust/7/manifest?genesis=$g",
                "GET /dust/7/manifest",
                "GET /dust/file/spends",
                "GET /dust/file/spends",
                "GET /dust/7/file/spends",
                "GET /dust/file/spends",
                "GET /dust/7/file/spends",
                "GET /dust/7/masks/generation-paths/0/1?genesis=$g",
                "POST /dust/7/query/generation-paths?genesis=$g",
                "POST /dust/7/query/generation-paths?genesis=$g&counts=1,0",
                "GET /chain/parameters",
            ),
            wire,
        )
    }

    /** No path names a module or a version, and no topic names a module. */
    @Test
    fun testNoPathOrTopicNamesAModule(): Unit = runBlocking {
        for (module in SyncModule.allCases) {
            val (wire, metered) = sent(module, file = "date-map", table = "paths")
            for (line in wire + metered) {
                assertFalse(line, line.contains("mod-") || line.contains("/v1") || line.contains("core-"))
            }
        }
        assertEquals("chain/parameters", ModuleRoutes.parameters)
        assertEquals(listOf("shielded.generations", "dust.generations"), SyncModule.allCases.map { GenerationsMessage.topic(it) })
    }

    /** The modules keep their names: the identity a manifest is parsed as, a file's `etag` hashes and the wallet shows. */
    @Test
    fun testTheModulesKeepTheirNames() {
        assertEquals(listOf("mod-shielded", "mod-dust"), SyncModule.allCases.map { it.rawValue })
        assertEquals(listOf("shielded", "dust"), SyncModule.allCases.map { it.area })
        assertEquals(SyncModule.shielded, SyncModule.fromRawValue("mod-shielded"))
        assertNull("an area is not a module's name", SyncModule.fromRawValue("shielded"))
        // A file's etag is over the module's name, not its area (UmbraDB's vector of the hashed bytes).
        val v = Vectors.json("file-etag/etags.json")
        val rows = unwrap(v["rows"]?.array)
        assertFalse(rows.isEmpty())
        for (row in rows) {
            val module = unwrap(row["module"]?.string)
            val name = unwrap(row["name"]?.string)
            assertTrue(module, listOf("mod-shielded", "mod-dust").contains(module))
            val context = FileEtagContext(genesis = unwrap(row["genesis"]?.string), era = unwrap(row["era"]?.int), module = module, name = name)
            assertEquals("$module $name", row["etag"]?.string, fileEtag(context, bytes = hexBytes(row["bytes"])))
            val area = if (module == "mod-dust") "dust" else "shielded"
            val underArea = FileEtagContext(genesis = context.genesis, era = context.era, module = area, name = name)
            assertNotEquals("$module $name: not over the area", row["etag"]?.string, fileEtag(underArea, bytes = hexBytes(row["bytes"])))
        }
    }

    // The topics.

    private fun oldFrame(height: Long, commitments: String): String =
        "{\"type\":\"height\",\"height\":\"${height + 1}\",\"messages\":[" +
            "{\"topic\":\"mod-shielded.generations\",\"value\":{\"height\":$height,\"entries\":{\"commitments\":\"$commitments\",\"nullifiers\":\"\"}}}," +
            "{\"topic\":\"mod-dust.generations\",\"value\":{\"height\":$height,\"entries\":{\"first-coins\":\"\",\"first-coins-changes\":\"\",\"spends\":\"\"}}}]}"

    private fun frame(height: Long, commitments: String): String =
        "{\"type\":\"height\",\"height\":\"${height + 1}\",\"messages\":[" +
            "{\"topic\":\"shielded.generations\",\"value\":{\"height\":$height,\"entries\":{\"commitments\":\"$commitments\",\"nullifiers\":\"\"}}}," +
            "{\"topic\":\"dust.generations\",\"value\":{\"height\":$height,\"entries\":{\"first-coins\":\"\",\"first-coins-changes\":\"\",\"spends\":\"\"}}}]}"

    /**
     * The subscription names the topics by area, and a message is taken by that name alone: one under a module's name
     * (what a server before the areas sent) is of no topic of this wallet and appends nothing.
     */
    @Test
    fun testTheSubscriptionAndTheMessagesAreNamedByArea() {
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())
        val follow = wallet.follow()
        wallet.filesAt = FilesAt(100, 100)
        assertEquals(listOf("{\"type\":\"subscribe\",\"topics\":[\"shielded.generations\",\"dust.generations\"]}"), follow.opened())
        assertEquals(listOf("shielded.generations", "dust.generations"), follow.socketView.topics)
        val entry = "11".repeat(36)
        follow.received(oldFrame(101, commitments = entry))
        assertEquals(listOf("mod-shielded.generations", "mod-dust.generations"), follow.socketView.log.lastOrNull()?.messages?.map { it.topic })
        assertEquals(
            listOf(SocketOutcome.notATopicOfThisWallet, SocketOutcome.notATopicOfThisWallet),
            follow.socketView.log.lastOrNull()?.messages?.map { it.outcome },
        )
        assertEquals(0, wallet.shielded.commitments.size)
        assertEquals(100L, wallet.filesAt.shielded)
        follow.received(frame(101, commitments = entry))
        assertEquals(listOf("shielded.generations", "dust.generations"), follow.socketView.log.lastOrNull()?.messages?.map { it.topic })
        assertEquals(listOf(SocketOutcome.applied, SocketOutcome.applied), follow.socketView.log.lastOrNull()?.messages?.map { it.outcome })
        assertEquals(36, wallet.shielded.commitments.size)
        assertEquals(101L, wallet.filesAt.shielded)
        assertEquals(101L, wallet.filesAt.dust)
    }

    /** A wallet with no Dust half subscribes to the shielded topic alone. */
    @Test
    fun testAWalletWithNoDustSubscribesToTheShieldedTopicAlone() {
        val wallet = Wallet.withKeys(server = followServer, keys = keysFromSecret(followPhrase), options = WalletOptions(dust = false), storage = MemoryStorage())
        assertEquals(listOf("{\"type\":\"subscribe\",\"topics\":[\"shielded.generations\"]}"), wallet.follow().opened())
    }
}

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}
