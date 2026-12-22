// The incremental path (`Wallet.update`, specification FR-012, FR-013 and FR-018) and the following that runs it
// (`Follow`), against a stand-in `mod-shielded` whose files grow with the fixture chain's heights (`StandInShielded`, in
// `TopicStandIns.kt`: the commitments file of `commitments-file/fixture-chain.json`, two made-up nullifier entries a
// height), which serves every file and the manifest as of each height published, names its height in `X-Umbra-Height`,
// and serves no masks and no calls: a private read shows as the manifest of the height and a masks request, answered
// `404`. Two wallets with no Dust half: one whose scan finds nothing there (the BIP-39 test phrase), and the scan
// vector's wallet A (opened from its Zswap seed), whose scan finds entries 0, 1, 2, 6, 8, 9, 11, 12 and 13. An update
// reads every file as of one height (a topic message's, else the server's, asked first) and no manifest when it finds
// nothing; what is found is read privately after the wallet's delay, the same for a topic message and for range reads.
// The following's test is ported from the web wallet's `test/follow.test.ts`. The follower and its owner run on the
// test's one thread (`runBlocking`), as the app's model runs them on the main thread. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/TopicTests.swift`.

package umbra.wallet

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.SyncModule
import umbra.client.Vectors
import umbra.client.assertThrowsError
import umbra.client.commitmentEntryBytes
import umbra.client.fileEtag
import umbra.client.parseManifest
import umbra.client.unwrap
import umbra.client.writeManifest
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.WalletKeys

class TopicTests {
    companion object {
        /**
         * The server's height, asked by an update that no topic message gave one: a range past every file on the latest
         * route, answered `416` with no byte of the file.
         */
        val probe = "shielded/file/commitments bytes=${1L shl 50}- 416"
    }

    /**
     * A wallet with no Dust half as a sync at height `at` of the stand-in left it: the files of that height, scanned, its
     * manifest, and a coin whose nullifier is the stand-in's entry 7. `finds`: the scan vector's wallet A, whose scan
     * finds entries of the chain; else the BIP-39 test phrase, whose scan finds none. `delay`: blocks before a private
     * read.
     */
    private fun wallet(
        module: StandInShielded,
        at: Long,
        finds: Boolean = false,
        delay: Long = 0,
        storage: Storage = MemoryStorage(),
        transport: HTTPTransport? = null,
    ): Wallet {
        val keys = if (finds) {
            val scan = Vectors.json("commitments-file/scan.json")
            val a = unwrap(scan["wallets"]?.array?.firstOrNull { it["name"]?.string == "A" })
            WalletKeys.fromZswapSeed(seed = hexBytes(a["stream"]))
        } else {
            keysFromSecret(followPhrase)
        }
        val options = WalletOptions(
            dust = false, readDelay = delay, sync = SyncOptions(expectedGenesis = StandInShielded.genesis, heightAheadSeconds = 0.02),
        )
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keys, options = options, storage = storage, transport = transport ?: module.transport,
            scanner = CoreScanner(threads = 2),
        )
        assertNull(wallet.dust)
        val w = wallet.shielded
        w.commitments = module.file("commitments", at)
        w.nullifiers = module.file("nullifiers", at)
        val entry7 = module.nullifierFile.copyOfRange(7 * 7, 8 * 7)
        w.state = w.state.copy(
            genesis = StandInShielded.genesis, manifest = module.manifest(at), scanned = w.commitmentsHeld, filesHeight = at,
            coins = listOf(
                WalletCoin(
                    position = 0, commitment = "00".repeat(32), nonce = "00".repeat(32), type = "00".repeat(32), value = "1",
                    nullifier = Bytes.hex(entry7 + ByteArray(25)), foundAt = at, spentEntries = emptyList(), spend = null, cleanReads = emptyList(),
                    pathHeight = null, sentIn = null,
                ),
            ),
        )
        wallet.see(at)
        return wallet
    }

    private fun pending(wallet: Wallet): List<Long> = wallet.shielded.state.candidates.map { it.position }

    /** Whether the stand-in's lines hold a private read: the manifest of a height and a masks request (`404` here). */
    private fun privateRead(lines: List<String>, at: Long? = null): Boolean =
        lines.any { it.startsWith("shielded/${at?.toString() ?: ""}") && it.endsWith("/manifest 200") } && lines.any { it.contains("/masks/") }

    /** Whether the stand-in's lines hold a read of the latest manifest. */
    private fun latestManifest(lines: List<String>): Boolean = lines.any { it.startsWith("shielded/manifest") }

    /**
     * An update that finds nothing: the server's height, then every file's missing bytes as of it, `bytes=<held>-`, no
     * manifest, mask or call; a spend in the new nullifier entries shown at once; the files at that height, stored with
     * them; a second update finds nothing new (`416` of the size held); the files and the state saved.
     */
    @Test
    fun testAnUpdateThatFindsNothingSendsNoManifestMaskOrCall(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val storage = MemoryStorage()
        val wallet = wallet(module, at = 2, storage = storage)
        val outcome = wallet.update(readFiles = true)
        assertEquals("commitment entries 5 to 10 and nullifier entries 4 to 9", 6L + 6, outcome.shielded)
        assertFalse(outcome.privateRead)
        assertEquals(listOf("shielded/5/file/commitments bytes=180- 206", "shielded/5/file/nullifiers bytes=28- 206", probe), module.lines().sorted())
        assertEquals("the height first", probe, module.lines().firstOrNull())
        assertEquals(5L, wallet.shielded.state.filesHeight)
        assertEquals("in step with the topic at the height every file was read as of", 5L, wallet.filesAt.shielded)
        assertArrayEquals(module.file("commitments", 5), wallet.shielded.commitments)
        assertArrayEquals(module.file("nullifiers", 5), wallet.shielded.nullifiers)
        assertEquals("nothing of this wallet's", emptyList<Long>(), pending(wallet))
        assertEquals("the coin's spend, shown at once", listOf(7L), wallet.shielded.state.coins[0].spentEntries)
        assertEquals("the answers' X-Umbra-Height", 5L, wallet.heightSeen)
        val report = unwrap(wallet.lastUpdate)
        assertEquals("update", report.kind)
        assertNull(report.error)
        assertEquals(0, report.totals.calls)
        assertNull("not a sync", wallet.lastIncrementalSync)
        assertTrue(report.log.joinToString(""), report.log.contains("shielded spends: 6 new nullifier entries, 1 coin newly spent"))
        assertTrue(report.phases.firstOrNull { it.phase == "shielded · files" }?.note?.contains("etag checked: commitments, nullifiers") == true)
        // Saved: the files and the state, as a later launch reads them.
        assertArrayEquals(module.file("commitments", 5), storage.read("${wallet.storagePrefix}/shielded/commitments"))
        val reopened = Wallet.withKeys(server = "http://stand-in", keys = wallet.keys, storage = storage, transport = module.transport)
        assertEquals(listOf(7L), reopened.shielded.state.coins.firstOrNull()?.spentEntries)
        assertEquals(10L, reopened.shielded.nullifiersHeld)
        assertEquals("the height stored with the files", 5L, reopened.shielded.state.filesHeight)

        // Nothing new: a 416 of the size held for each file, checked; nothing gained.
        val before = module.count
        val again = wallet.update(readFiles = true)
        assertEquals(0L, again.shielded)
        assertEquals(
            listOf("shielded/5/file/commitments bytes=396- 416", "shielded/5/file/nullifiers bytes=70- 416", probe),
            module.lines(from = before).sorted(),
        )
        assertFalse(module.lines().any { it.contains("manifest") || it.contains("/masks/") || it.contains("/query/") })
    }

    /**
     * An update at a missed height (the topic message that showed the gap): every file as of that height, no request for
     * the server's height, no manifest, mask or call; the files then at that height, in step.
     */
    @Test
    fun testAnUpdateAtAMissedHeightReadsEveryFileAsOfItAndNoManifest(): Unit = runBlocking {
        val module = StandInShielded(height = 6)
        val wallet = wallet(module, at = 3)
        val outcome = wallet.update(readFiles = true, height = 5)
        assertFalse(outcome.privateRead)
        assertEquals(5L, wallet.filesAt.shielded)
        assertEquals(5L, wallet.shielded.state.filesHeight)
        assertEquals(listOf("shielded/5/file/commitments bytes=252- 206", "shielded/5/file/nullifiers bytes=42- 206"), module.lines().sorted())
        assertArrayEquals("as of 5, though the server holds 6", module.file("commitments", 5), wallet.shielded.commitments)
        assertTrue(module.transport.sent.all { it.headers["If-Match"] == null })
        assertEquals(listOf(7L), wallet.shielded.state.coins[0].spentEntries)
        assertEquals("update", wallet.lastUpdate?.kind)
        assertEquals(0, wallet.lastUpdate?.totals?.calls)
    }

    /**
     * A target height the module has not published yet (the server's committed height is above it): each file read as of
     * it is answered `409 height-ahead`, asked again after the wait, and served once published; every file then at it.
     */
    @Test
    fun testAHeightAheadIsAskedAgainUntilServed(): Unit = runBlocking {
        val module = StandInShielded(height = 6)
        module.published = 5
        val wallet = wallet(module, at = 3)
        val publish = launch(Dispatchers.Default) {
            delay(150)
            module.published = null
        }
        val outcome = wallet.update(readFiles = true)
        publish.join()
        assertNull(wallet.lastUpdate?.error)
        assertEquals(
            "the entries of heights 4 to 6",
            (module.file("commitments", 6).size - 252L) / commitmentEntryBytes + 6, outcome.shielded,
        )
        assertEquals(6L, wallet.shielded.state.filesHeight)
        assertArrayEquals(module.file("commitments", 6), wallet.shielded.commitments)
        val lines = module.lines()
        assertEquals(probe, lines.firstOrNull())
        assertTrue(lines.joinToString("\n"), lines.count { it == "shielded/6/file/commitments bytes=252- 409" } >= 2)
        assertEquals(1, lines.count { it == "shielded/6/file/commitments bytes=252- 206" })
        assertEquals(1, lines.count { it == "shielded/6/file/nullifiers bytes=42- 206" })
        assertTrue(wallet.lastUpdate?.log?.any { it.contains("409 height-ahead") } == true)
        assertEquals("each refusal counted", lines.count { it.endsWith(" 409") }, wallet.lastUpdate?.requests?.count { it.status == 409 })
    }

    /**
     * A missed height that no server reached (a frame 1,000 heights ahead, as the stand-in server's made-up frames send):
     * the first read as of it is refused `409` with the server's committed height below it, and the update takes that
     * height at once, not waiting; a later update's target is the server's height, not the frame's, which raised
     * `heightSeen`.
     */
    @Test
    fun testAMissedHeightAheadOfTheServerTakesTheServersHeight(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val wallet = wallet(module, at = 3)
        wallet.see(1005)
        val started = System.nanoTime()
        val outcome = wallet.update(readFiles = true, height = 1005)
        assertTrue("no wait for a height the server did not commit", (System.nanoTime() - started) / 1e9 < 5)
        assertNull(wallet.lastUpdate?.error)
        assertFalse(outcome.privateRead)
        assertEquals(5L, wallet.shielded.state.filesHeight)
        assertEquals(5L, wallet.filesAt.shielded)
        val lines = module.lines()
        assertTrue(lines.joinToString("\n"), lines.any { it.startsWith("shielded/1005/file/") && it.endsWith(" 409") })
        assertEquals(
            listOf("shielded/5/file/commitments bytes=252- 206", "shielded/5/file/nullifiers bytes=42- 206"),
            lines.filter { it.endsWith(" 206") }.sorted(),
        )
        assertFalse("the refusal's own X-Umbra-Height: no request for the server's height", lines.contains(probe))
        module.height = 6
        val before = module.count
        wallet.update(readFiles = true)
        assertNull(wallet.lastUpdate?.error)
        assertEquals("the server's height, not the frame's 1005", 6L, wallet.shielded.state.filesHeight)
        assertFalse(module.lines(from = before).any { it.contains("/1005/") })
    }

    /**
     * A wallet whose scan finds coins at the server's 5, its delay 3 blocks: a frame of 1005, a height no server reached,
     * is a gap; the update it asks for is refused at 1005 and reads every file as of 5. Neither the frame's height nor the
     * refused target counts as seen, so what was found waits for its delay (spec 00105, B1).
     */
    @Test
    fun testAFrameOfAHeightNoServerReachedDoesNotHastenThePrivateRead(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val wallet = wallet(module, at = 2, finds = true, delay = 3)
        wallet.filesAt = FilesAt(2, null)
        val follow = wallet.follow()
        val owner = TopicOwner(wallet, follow, this)
        val loop = launch { owner.run(tailReadSeconds = 5.0) }
        val socket = follow(owner)
        socket.yield(TopicSocketEvent.message(frame(module, 1005)))
        until("the files at the server's height") { owner.filesAt == 5L }
        sleep(0.3)
        val lines = module.lines()
        assertTrue(lines.joinToString("\n"), lines.any { it.startsWith("shielded/1005/file/") && it.endsWith(" 409") })
        assertFalse("no private read: ${lines.joinToString("\n")}", lines.any { it.endsWith("/manifest 200") })
        assertEquals(listOf(6L, 8L, 9L), owner.pending)
        assertEquals(5L, owner.heightSeen)
        assertEquals(3L, owner.readIn)
        owner.stop()
        loop.join()
        until("no work running") { !owner.busy }
    }

    /**
     * A sync whose shielded half read privately at 5 and whose Dust half's private read was refused `410` (the target
     * moves to 7): both halves read their files as of 7, and the shielded half reads privately again at 7, so it ends at
     * the height its files are at (spec 00105, B3, Decision 2). Dust, answered `404` from then on, is left out.
     */
    @Test
    fun testATargetMovedAfterAHalfsPrivateReadReadsThatHalfAgain(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        var refused by Guarded(false)
        val transport = RoutedTransport(module) { request ->
            val path = request.url.path
            if (!path.startsWith("/dust/")) return@RoutedTransport null
            if (refused) return@RoutedTransport StandInUnshielded.notFound(path)
            if (path.endsWith("/manifest")) {
                refused = true
                module.height = 7
                val body = "{\"code\":\"height-gone\",\"message\":\"refused by the stand-in\",\"latest\":7,\"manifest\":\"/dust/7/manifest\"}"
                return@RoutedTransport HTTPResponse(
                    status = 410, headers = mapOf("content-type" to "application/json", "x-umbra-height" to "7"), body = body.toByteArray(Charsets.UTF_8),
                )
            }
            HTTPResponse(status = 416, headers = mapOf("content-range" to "bytes */0", "x-umbra-height" to module.height.toString()), body = ByteArray(0))
        }
        val options = WalletOptions(sync = SyncOptions(expectedGenesis = StandInShielded.genesis, heightAheadSeconds = 0.02))
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keysFromSecret(followPhrase), options = options, storage = MemoryStorage(), transport = transport,
            scanner = CoreScanner(threads = 2),
        )
        assertNotNull(wallet.dust)
        val w = wallet.shielded
        w.commitments = module.file("commitments", 2)
        w.nullifiers = module.file("nullifiers", 2)
        w.state = w.state.copy(genesis = StandInShielded.genesis, manifest = module.manifest(2), scanned = w.commitmentsHeld, filesHeight = 2)
        val report = wallet.sync()
        assertNull(report.error ?: "", report.error)
        val paths = transport.paths
        assertTrue(paths.joinToString("\n"), paths.contains("/shielded/5/manifest"))
        assertTrue(paths.joinToString("\n"), paths.contains("/dust/5/manifest"))
        assertTrue("a second private read at the new target: ${paths.joinToString("\n")}", paths.contains("/shielded/7/manifest"))
        assertEquals("the shielded half at the height its files are at", 7L, w.state.manifest?.height)
        assertEquals(7L, w.state.filesHeight)
        assertArrayEquals(module.file("commitments", 7), w.commitments)
    }

    /**
     * A target height that left the server's window (`410 height-gone`): the update moves to the latest height the
     * refusal names and reads every file as of it.
     */
    @Test
    fun testATargetGoneMovesEveryFileToTheLatestHeight(): Unit = runBlocking {
        val module = StandInShielded(height = 7)
        module.oldest = 6
        val wallet = wallet(module, at = 3)
        val outcome = wallet.update(readFiles = true, height = 5)
        assertNull(wallet.lastUpdate?.error)
        assertFalse(outcome.privateRead)
        assertEquals(7L, wallet.shielded.state.filesHeight)
        assertEquals(7L, wallet.filesAt.shielded)
        assertArrayEquals(module.file("commitments", 7), wallet.shielded.commitments)
        val lines = module.lines()
        assertTrue(lines.joinToString("\n"), lines.any { it.startsWith("shielded/5/file/") && it.endsWith(" 410") })
        assertEquals(
            listOf("shielded/7/file/commitments bytes=252- 206", "shielded/7/file/nullifiers bytes=42- 206"),
            lines.filter { it.endsWith(" 206") }.sorted(),
        )
        assertTrue(
            wallet.lastUpdate?.log?.joinToString("") ?: "",
            wallet.lastUpdate?.log?.any { it.contains("every file read again as of height 7") } == true,
        )
        assertFalse(latestManifest(lines))
    }

    /**
     * A server that refuses every target height (`410 file-changed`, naming a later one): the update moves five times,
     * then ends with the refusal as its error, the files as they were.
     */
    @Test
    fun testAnUpdateMovesItsTargetFiveTimesAtMost(): Unit = runBlocking {
        fun heightOf(request: HTTPRequest): Long? {
            val parts = request.url.path.split("/").filter { it.isNotEmpty() }
            return if (parts.size >= 2) parts[1].toLongOrNull() else null
        }
        val transport = StandInTransport { request, _ ->
            val h = heightOf(request)
            if (h != null) {
                val body = "{\"code\":\"file-changed\",\"message\":\"rewritten since\",\"latest\":${h + 1},\"manifest\":\"/shielded/${h + 1}/manifest\"}"
                HTTPResponse(
                    status = 410, headers = mapOf("content-type" to "application/json", "x-umbra-height" to (h + 1).toString()),
                    body = body.toByteArray(Charsets.UTF_8),
                )
            } else {
                HTTPResponse(status = 416, headers = mapOf("content-range" to "bytes */0", "x-umbra-height" to "5"), body = ByteArray(0))
            }
        }
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keysFromSecret(followPhrase), options = WalletOptions(dust = false), storage = MemoryStorage(),
            transport = transport, scanner = CoreScanner(threads = 2),
        )
        val w = wallet.shielded
        val module = StandInShielded(height = 2)
        w.commitments = module.file("commitments", 2)
        w.nullifiers = module.file("nullifiers", 2)
        w.state = w.state.copy(genesis = StandInShielded.genesis, manifest = module.manifest(2), filesHeight = 2)
        val outcome = wallet.update(readFiles = true)
        assertEquals(0L, outcome.shielded)
        val error = unwrap(wallet.lastUpdate?.error)
        assertTrue(error, error.contains("file-changed") && error.contains("the target height moved 5 times"))
        val heights = transport.sent.mapNotNull { heightOf(it) }.toSet()
        assertEquals("the server's height, then five moves", setOf(5L, 6L, 7L, 8L, 9L, 10L), heights)
        assertEquals("the files as they were", 2L, w.state.filesHeight)
        assertEquals("the topic's next message is the one after the files' own height", 2L, wallet.filesAt.shielded)
        assertArrayEquals(module.file("commitments", 2), w.commitments)
    }

    /**
     * Range reads that find something: at a delay of 0 the update reads it privately at once (the manifest of the
     * update's height, the masks: a sync's requests); at a delay of 3 not until 3 heights have passed since it was found,
     * the heights counted by the update's target heights.
     */
    @Test
    fun testARangeHitIsReadAfterTheDelay(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val now = wallet(module, at = 2, finds = true, delay = 0)
        val atOnce = now.update(readFiles = true)
        assertTrue(atOnce.privateRead)
        assertTrue(module.lines().joinToString("\n"), privateRead(module.lines(), at = 5))
        assertEquals("found at the height every file was read as of", listOf<Long?>(5, 5, 5), now.shielded.state.candidates.map { it.foundHeight })
        assertFalse(latestManifest(module.lines()))

        val later = StandInShielded(height = 5)
        val wallet = wallet(later, at = 2, finds = true, delay = 3)
        var outcome = wallet.update(readFiles = true)
        assertFalse("found at 5, the delay not passed", outcome.privateRead)
        assertEquals("incoming", listOf(6L, 8L, 9L), pending(wallet))
        assertEquals(3L, wallet.readIn)
        assertFalse(later.lines().any { it.contains("manifest") || it.contains("/masks/") })
        later.height = 7
        outcome = wallet.update(readFiles = true)
        assertFalse("2 heights since 5", outcome.privateRead)
        assertEquals(1L, wallet.readIn)
        assertFalse(later.lines().any { it.contains("manifest") || it.contains("/masks/") })
        later.height = 8
        val before = later.count
        outcome = wallet.update(readFiles = true)
        assertTrue("3 heights since 5", outcome.privateRead)
        assertTrue(later.lines(from = before).joinToString("\n"), privateRead(later.lines(from = before), at = 8))
        assertFalse(latestManifest(later.lines()))
    }

    /**
     * The owner of the follower in the test, as the app's model (every call on the test's one thread): it opens stand-in
     * sockets (closed at once while `refusing`), runs the follower's work in turn (held while `paused`).
     */
    class TopicOwner(val wallet: Wallet, val follow: Follow, private val scope: CoroutineScope) {
        val sockets = ArrayList<FollowTests.StandInSocket>()
        var refusing = false
        var paused = false
        var busy = false
        var works = 0

        suspend fun run(tailReadSeconds: Double) {
            follow.run(
                open = {
                    val socket = FollowTests.StandInSocket()
                    sockets.add(socket)
                    if (refusing) socket.close()
                    socket
                },
                reconnectSeconds = 0.015, tailReadSeconds = tailReadSeconds, due = { scope.launch { work() } }, changed = {},
            )
        }

        suspend fun work() {
            while (busy || paused) delay(5)
            busy = true
            works += 1
            follow.work()
            busy = false
        }

        /** Refuses no more socket; returns how many were opened so far (the next one is not refused). */
        fun stopRefusing(): Int {
            refusing = false
            return sockets.size
        }

        fun set(refusing: Boolean? = null, paused: Boolean? = null) {
            if (refusing != null) this.refusing = refusing
            if (paused != null) this.paused = paused
        }

        fun socket(i: Int): FollowTests.StandInSocket? = sockets.getOrNull(i)
        val socketCount: Int get() = sockets.size
        fun sent(i: Int): List<String> = sockets[i].sent
        val view: SocketView get() = follow.socketView
        val filesAt: Long? get() = wallet.filesAt.shielded
        val pending: List<Long> get() = wallet.shielded.state.candidates.map { it.position }
        val spent: List<Long> get() = wallet.shielded.state.coins[0].spentEntries
        val commitments: ByteArray get() = wallet.shielded.commitments
        val lastOutcome: SocketOutcome? get() = follow.socketView.log.lastOrNull()?.messages?.firstOrNull()?.outcome
        val frames: Long get() = follow.socketView.frames
        val reportKinds: List<String> get() = wallet.reports.map { it.kind }
        val heightSeen: Long? get() = wallet.heightSeen
        val readIn: Long? get() = wallet.readIn
        fun stop() = follow.stop()
    }

    /** A height's message of `shielded.generations`, as the topic sends it: the height's new bytes of each file. */
    private fun frame(module: StandInShielded, h: Long): String {
        fun grown(name: String): String {
            val now = module.file(name, h)
            return Bytes.hex(now.copyOfRange(module.file(name, h - 1).size, now.size))
        }
        return "{\"type\":\"height\",\"messages\":[{\"topic\":\"shielded.generations\",\"value\":{\"height\":$h,\"entries\":" +
            "{\"commitments\":\"${grown("commitments")}\",\"nullifiers\":\"${grown("nullifiers")}\"}}}]}"
    }

    private suspend fun until(what: String, seconds: Double = 8.0, condition: () -> Boolean) {
        val end = System.nanoTime() + (seconds * 1e9).toLong()
        while (System.nanoTime() < end) {
            if (condition()) return
            delay(10)
        }
        fail("waited for: $what")
    }

    private suspend fun sleep(seconds: Double) {
        delay((seconds * 1000).toLong())
    }

    /** Opens a follower's socket and takes the subscription (its work held meanwhile). */
    private suspend fun follow(owner: TopicOwner): FollowTests.StandInSocket {
        until("a socket") { owner.socket(0) != null }
        val first = unwrap(owner.socket(0))
        first.yield(TopicSocketEvent.opened)
        until("the subscription sent") { owner.sent(0).size == 1 }
        first.yield(TopicSocketEvent.message("{\"type\":\"subscribed\",\"topics\":[\"shielded.generations\"]}"))
        until("connected") { owner.view.state == SocketState.connected }
        return first
    }

    /**
     * The web wallet's `test/follow.test.ts`, with a wallet whose scan finds nothing: in step nothing is sent; the next
     * height applies; a gap, then one update: every file as of the message's height, no manifest; the socket cut (every
     * new one refused): the server's height and every file as of it, about every interval; back (connected again, a
     * missed height): the server's height and every file as of it, then nothing. No manifest, mask or call, no sync at
     * any point.
     */
    @Test
    fun testInStepNothingAfterAMissedHeightTheFilesAsOfItWhileTheSocketIsDownTheServersHeight(): Unit = runBlocking {
        val module = StandInShielded(height = 2)
        val wallet = wallet(module, at = 2)
        wallet.filesAt = FilesAt(2, null)
        val follow = wallet.follow()
        val owner = TopicOwner(wallet, follow, this)
        owner.set(paused = true)
        val interval = 0.25
        val loop = launch { owner.run(tailReadSeconds = interval) }
        val first = follow(owner)
        assertEquals(listOf("{\"type\":\"subscribe\",\"topics\":[\"shielded.generations\"]}"), owner.sent(0))
        owner.set(paused = false)
        sleep(0.3)
        assertEquals("in step: nothing sent", emptyList<String>(), module.lines())

        // Height 3 follows 2: applied, nothing sent.
        first.yield(TopicSocketEvent.message(frame(module, 3)))
        until("height 3") { owner.frames == 1L }
        assertEquals(SocketOutcome.applied, owner.lastOutcome)
        assertEquals(3L, owner.filesAt)
        sleep(0.3)
        assertEquals(emptyList<String>(), module.lines())

        // Height 5 after 3: a gap; one update: every file as of 5, the message's height; no manifest, mask or call.
        module.height = 6
        module.published = 5
        first.yield(TopicSocketEvent.message(frame(module, 5)))
        until("height 5") { owner.frames == 2L }
        assertEquals(SocketOutcome.gap, owner.lastOutcome)
        until("in step at 5") { owner.filesAt == 5L }
        assertEquals(
            "as of the message's height: no request for the server's, which is ahead",
            listOf("shielded/5/file/commitments bytes=252- 206", "shielded/5/file/nullifiers bytes=42- 206"), module.lines().sorted(),
        )
        assertArrayEquals(module.file("commitments", 5), owner.commitments)
        assertEquals("the coin's spend, from the update's nullifier entries", listOf(7L), owner.spent)
        sleep(0.3)
        assertEquals(2, module.count)

        // The socket cut: every new one refused; the updates go on: the server's height, every file as of it.
        module.published = null
        module.height = 6
        val cut = module.count
        owner.set(refusing = true)
        val refusedFrom = owner.socketCount
        first.yield(TopicSocketEvent.closed)
        first.finish()
        until("the cut's bytes") { owner.commitments.size == module.file("commitments", 6).size }
        sleep(interval + 0.1)
        owner.set(paused = true)
        until("no work running") { !owner.busy }
        val opened = owner.stopRefusing()
        assertTrue("sockets opened and refused during the cut", owner.socketCount - refusedFrom > 5)
        val during = module.lines(from = cut)
        assertTrue(during.joinToString("\n"), during.size >= 6)
        val tail = Regex("^shielded/6/file/(commitments|nullifiers) bytes=\\d+- (206|416)$")
        assertTrue(during.joinToString("\n"), during.all { it == probe || tail.matches(it) })
        assertTrue("the server's height asked at each round", during.count { it == probe } >= 2)
        assertEquals("every file at the height of the last round", 6L, owner.filesAt)
        assertTrue(owner.view.tailReads >= 2)

        // Back, connected again: a missed height; the tails and one manifest, then nothing.
        until("a socket not refused") { owner.socketCount > opened }
        module.height = 7
        val second = unwrap(owner.socket(owner.socketCount - 1))
        second.yield(TopicSocketEvent.opened)
        val back = module.count
        second.yield(TopicSocketEvent.message("{\"type\":\"subscribed\",\"topics\":[\"shielded.generations\"]}"))
        until("connected again") { owner.view.state == SocketState.connected }
        owner.set(paused = false)
        until("in step at 7") { owner.filesAt == 7L }
        assertEquals(
            listOf("shielded/7/file/commitments bytes=504- 206", "shielded/7/file/nullifiers bytes=84- 206", probe),
            module.lines(from = back).sorted(),
        )
        second.yield(TopicSocketEvent.message(frame(module, 7)))
        until("height 7's message") { owner.frames == 3L }
        assertEquals(SocketOutcome.alreadyHeld, owner.lastOutcome)
        val settled = module.count
        sleep(0.4)
        assertEquals("in step: nothing more is sent", settled, module.count)
        assertFalse(
            "nothing found: no manifest, mask or call",
            module.lines().any { it.contains("manifest") || it.contains("/masks/") || it.contains("/query/") },
        )
        assertTrue(owner.reportKinds.joinToString(", "), owner.reportKinds.all { it == "update" })
        owner.stop()
        loop.join()
    }

    /**
     * A topic message in step that holds something of the wallet's: shown as incoming at once; read privately (the
     * manifest, the masks: a sync's requests) at once at a delay of 0, and at a delay of 2 once two more heights came,
     * the heights counted by the topic's frames. A message with nothing of the wallet's sends nothing.
     */
    @Test
    fun testATopicHitIsReadAfterTheDelay(): Unit = runBlocking {
        for (blocks in listOf(0L, 2L)) {
            val module = StandInShielded(height = 2)
            val wallet = wallet(module, at = 2, finds = true, delay = blocks)
            wallet.filesAt = FilesAt(2, null)
            val follow = wallet.follow()
            val owner = TopicOwner(wallet, follow, this)
            val loop = launch { owner.run(tailReadSeconds = 5.0) }
            val socket = follow(owner)
            sleep(0.2)
            assertEquals("delay $blocks: in step, nothing found: nothing sent", emptyList<String>(), module.lines())
            module.height = 3
            socket.yield(TopicSocketEvent.message(frame(module, 3)))
            until("height 3") { owner.frames == 1L }
            assertEquals("delay $blocks: incoming at once", listOf(6L), owner.pending)
            if (blocks == 0L) {
                until("the private read") { privateRead(module.lines(), at = 3) }
            } else {
                sleep(0.3)
                assertEquals("delay 2: nothing before 2 more heights", emptyList<String>(), module.lines())
                module.height = 4
                socket.yield(TopicSocketEvent.message(frame(module, 4)))
                until("height 4") { owner.frames == 2L }
                sleep(0.3)
                assertEquals("delay 2: one height since 3", emptyList<String>(), module.lines())
                module.height = 5
                socket.yield(TopicSocketEvent.message(frame(module, 5)))
                until("the private read after 2 heights") { privateRead(module.lines(), at = 5) }
            }
            assertFalse("the masks answered 404 here: the read stops before its calls", module.lines().any { it.contains("/query/") })
            assertFalse("delay $blocks: the files came by the topic, at the read's height", module.lines().any { it.contains("/file/") })
            assertFalse(latestManifest(module.lines()))
            owner.stop()
            loop.join()
        }
    }

    /** A message's spend entries a read of the file already holds are skipped; an entry past the next one is a gap. */
    @Test
    fun testASpendChunkOfEntriesHeldIsSkippedAndOnePastTheNextIsAGap() {
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())
        val follow = wallet.follow()
        val d = unwrap(wallet.dust)
        val chunks = unwrap(Vectors.json("dust-spends/chunks.json")["chunks"]?.array)
        val chunk = unwrap(chunks.firstOrNull { it["first"]?.int == 4093L })
        val count = unwrap(chunk["count"]?.int)
        fun dustFrame(h: Long, spends: String): String =
            "{\"type\":\"height\",\"messages\":[{\"topic\":\"dust.generations\",\"value\":{\"height\":$h,\"entries\":" +
                "{\"first-coins\":\"\",\"first-coins-changes\":\"\",\"spends\":\"$spends\"}}}]}"
        // The file read past the files' height holds the chunk's first entry: it is skipped, the others appended.
        d.spends = SpendColumns(first = 4094)
        wallet.filesAt = FilesAt(100, 100)
        follow.received(dustFrame(101, chunk["bytes"]!!.string!!))
        assertEquals(SocketOutcome.applied, follow.socketView.log.lastOrNull()?.messages?.firstOrNull()?.outcome)
        assertEquals(4093L + count, d.spendsHeld)
        assertEquals(101L, wallet.filesAt.dust)
        // Entries past the next one: a gap, nothing appended, out of step.
        d.spends = SpendColumns(first = 4000)
        follow.received(dustFrame(102, chunk["bytes"]!!.string!!))
        assertEquals(SocketOutcome.gap, follow.socketView.log.lastOrNull()?.messages?.firstOrNull()?.outcome)
        assertEquals(4000L, d.spendsHeld)
        assertNull(wallet.filesAt.dust)
        assertFalse(follow.inStep)
    }

    /**
     * The bytes a message brings for the append-only files reach the stored files (with the state) within 30 seconds,
     * never while the wallet works; Stop saves what waits.
     */
    @Test
    fun testAMessagesBytesAreSavedWithin30Seconds() {
        val module = StandInShielded(height = 3)
        val storage = MemoryStorage()
        val wallet = wallet(module, at = 2, finds = true, delay = 100, storage = storage)
        wallet.saveFiles()
        wallet.filesAt = FilesAt(2, null)
        val follow = wallet.follow()
        var now = 1000.0
        follow.clock = { now }
        val key = "${wallet.storagePrefix}/shielded/commitments"
        assertFalse("found, and the delay of 100 blocks not passed", follow.received(frame(module, 3)))
        assertEquals(SocketOutcome.applied, follow.socketView.log.lastOrNull()?.messages?.firstOrNull()?.outcome)
        assertArrayEquals("not yet", module.file("commitments", 2), storage.read(key))
        now += 29
        follow.tick {}
        assertArrayEquals("not before 30 seconds", module.file("commitments", 2), storage.read(key))
        follow.holdFrames()
        now += 2
        follow.tick {}
        assertArrayEquals("not while the wallet works", module.file("commitments", 2), storage.read(key))
        follow.releaseFrames()
        follow.tick {}
        assertArrayEquals(module.file("commitments", 3), storage.read(key))
        val reopened = Wallet.withKeys(server = "http://stand-in", keys = wallet.keys, storage = storage, transport = module.transport)
        assertEquals("the state with it", listOf(6L), reopened.shielded.state.candidates.map { it.position })
        assertEquals("found at the message's height", 3L, reopened.shielded.state.candidates.firstOrNull()?.foundHeight)
        assertEquals(7L, reopened.shielded.state.scanned)
        // Stop saves what waits.
        wallet.filesAt = FilesAt(3, null)
        module.height = 4
        follow.received(frame(module, 4))
        wallet.stopFollowing()
        assertArrayEquals(module.file("commitments", 4), storage.read(key))
        assertEquals("nothing sent", 0, module.count)
    }

    /**
     * The ledger parameters read at one sync, then answered `503` at the next: the wallet holds none after it, so a
     * draft refuses and a transfer syncs first (spec 00105, B4).
     */
    @Test
    fun testAFailedParameterReadLeavesNoParameters(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        var reads by Guarded(0)
        val transport = RoutedTransport(module) { request ->
            if (request.url.path != "/chain/parameters") return@RoutedTransport null
            reads += 1
            if (reads == 1) {
                HTTPResponse(
                    status = 200, headers = mapOf("content-type" to "application/json"),
                    body = "{\"parameters\":\"00\",\"shieldedRootTtl\":3600}".toByteArray(Charsets.UTF_8),
                )
            } else {
                HTTPResponse(
                    status = 503, headers = mapOf("content-type" to "application/json"),
                    body = "{\"error\":{\"code\":\"unavailable\",\"message\":\"the node is not reachable\"}}".toByteArray(Charsets.UTF_8),
                )
            }
        }
        val wallet = wallet(module, at = 2, transport = transport)
        wallet.sync()
        assertEquals("00", wallet.parameters?.get("parameters")?.string)
        module.height = 6
        val second = wallet.sync()
        assertNull("a note, not the sync's error", second.error)
        assertEquals(2, reads)
        assertNull("none held after the failed read", wallet.parameters)
        val error = assertThrowsError<WalletError>("a draft without parameters") {
            wallet.transferInputs(TransferRequest(tokenType = ByteArray(32), amount = "1", to = "x"), now = 0uL)
        }
        assertEquals("the server gave no ledger parameters: the fee cannot be priced", errorMessage(error))
    }

    /**
     * A private read that fails (the stand-in serves no masks) is not made again before a new height arrives: the
     * follower runs a due read at once, and would otherwise send them back to back. At the next height it is made once
     * more (spec 00105, B6).
     */
    @Test
    fun testAPrivateReadThatFailedWaitsForANewHeight(): Unit = runBlocking {
        val module = StandInShielded(height = 2)
        val wallet = wallet(module, at = 2, finds = true, delay = 0)
        wallet.filesAt = FilesAt(2, null)
        val follow = wallet.follow()
        val owner = TopicOwner(wallet, follow, this)
        val loop = launch { owner.run(tailReadSeconds = 5.0) }
        val socket = follow(owner)
        for (h in listOf(3L, 4L)) {
            module.height = h
            socket.yield(TopicSocketEvent.message(frame(module, h)))
            until("the private read at $h") { privateRead(module.lines(), at = h) }
            sleep(0.5)
            val lines = module.lines()
            assertEquals(lines.joinToString("\n"), 1, lines.count { it == "shielded/$h/manifest 200" })
            assertEquals("the read waits for a new height", 1L, owner.readIn)
        }
        owner.stop()
        loop.join()
        until("no work running") { !owner.busy }
    }

    /**
     * A pass that fails before its private read (the store full: the files' save refused) is not run again before a new
     * height arrives either: one update a height, not updates back to back (spec 00105, B6).
     */
    @Test
    fun testAPassThatFailedBeforeItsPrivateReadWaitsForANewHeight(): Unit = runBlocking {
        val module = StandInShielded(height = 2)
        val storage = FailingStorage()
        val wallet = wallet(module, at = 2, finds = true, delay = 0, storage = storage)
        wallet.filesAt = FilesAt(2, null)
        storage.failingSuffix = "/commitments"
        val follow = wallet.follow()
        val owner = TopicOwner(wallet, follow, this)
        val loop = launch { owner.run(tailReadSeconds = 5.0) }
        val socket = follow(owner)
        for ((i, h) in listOf(3L, 4L).withIndex()) {
            module.height = h
            socket.yield(TopicSocketEvent.message(frame(module, h)))
            until("the update at $h") { owner.reportKinds.count { it == "update" } > i }
            sleep(0.5)
            assertEquals("one update at $h", i + 1, owner.reportKinds.count { it == "update" })
        }
        val lines = module.lines()
        assertFalse("no private read: ${lines.joinToString("\n")}", lines.any { it.endsWith("/manifest 200") })
        owner.stop()
        loop.join()
        until("no work running") { !owner.busy }
    }

    /**
     * A stored commitments file and a stored Dust map, each with one byte changed: an update at the files' height reads
     * each whole again in place of the copy, of the same length, and saves it, so the next launch loads the repaired
     * files (spec 00105, B7).
     */
    @Test
    fun testARepairOfTheSameLengthIsSaved(): Unit = runBlocking {
        val module = StandInShielded(height = 5)
        val era = 0L
        val map = ByteArray(4 * 6) { (it * 37 + 11).toByte() }
        val mapTag = fileEtag(genesis = StandInShielded.genesis, era = era, module = SyncModule.dust.rawValue, name = "first-coins", bytes = map)
        val example = parseManifest(SyncModule.dust, Vectors.text("manifest/dust-mainnet.json"))
        val dustManifest = Manifest(
            module = SyncModule.dust, format = example.format, genesis = StandInShielded.genesis, height = 5, blockHash = example.blockHash,
            blockTime = example.blockTime, oldestHeight = 5, globalTtl = example.globalTtl, eraFirstHeight = era,
            parameters = example.parameters, profile = example.profile,
            names = example.names.mapValues { (_, entry) -> entry.copy(changed = entry.changed?.map { row -> row.map { 5L } }) },
        )
        val transport = RoutedTransport(module) { request ->
            val path = request.url.path
            if (!path.startsWith("/dust/")) return@RoutedTransport null
            val headers = linkedMapOf("x-umbra-height" to "5")
            if (path == "/dust/5/manifest") {
                headers["content-type"] = "application/json"
                return@RoutedTransport HTTPResponse(status = 200, headers = headers.toMap(), body = writeManifest(dustManifest).toByteArray(Charsets.UTF_8))
            }
            val from = request.headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
            if (path != "/dust/5/file/first-coins" || from == null) {
                headers["content-range"] = "bytes */0"
                return@RoutedTransport HTTPResponse(status = 416, headers = headers.toMap(), body = ByteArray(0))
            }
            headers["etag"] = "\"$mapTag\""
            if (from >= map.size) {
                headers["content-range"] = "bytes */${map.size}"
                return@RoutedTransport HTTPResponse(status = 416, headers = headers.toMap(), body = ByteArray(0))
            }
            headers["content-range"] = "bytes $from-${map.size - 1}/${map.size}"
            HTTPResponse(status = 206, headers = headers.toMap(), body = map.copyOfRange(from, map.size))
        }
        val options = WalletOptions(sync = SyncOptions(expectedGenesis = StandInShielded.genesis))
        val storage = MemoryStorage()
        val keys = keysFromSecret(followPhrase)
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keys, options = options, storage = storage, transport = transport, scanner = CoreScanner(threads = 2),
        )
        val w = wallet.shielded
        w.commitments = module.file("commitments", 5).also { it[40] = (it[40].toInt() xor 0xff).toByte() }
        w.nullifiers = module.file("nullifiers", 5)
        w.state = w.state.copy(genesis = StandInShielded.genesis, manifest = module.manifest(5), scanned = w.commitmentsHeld, filesHeight = 5)
        val d = unwrap(wallet.dust)
        d.map = map.copyOf().also { it[5] = (it[5].toInt() xor 0xff).toByte() }
        d.state = d.state.copy(genesis = StandInShielded.genesis, eraFirstHeight = era, scanned = d.mapHeld, filesHeight = 5)
        wallet.saveFiles()
        wallet.see(5)

        wallet.update(readFiles = true, height = 5)
        assertNull(wallet.lastUpdate?.error ?: "", wallet.lastUpdate?.error)
        assertArrayEquals("repaired in memory", module.file("commitments", 5), w.commitments)
        assertArrayEquals(map, d.map)
        val reopened = Wallet.withKeys(server = "http://stand-in", keys = keys, options = options, storage = storage, transport = transport)
        assertArrayEquals("the repaired commitments saved", module.file("commitments", 5), reopened.shielded.commitments)
        assertArrayEquals("the repaired map saved", map, reopened.dust?.map)
    }
}

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}
