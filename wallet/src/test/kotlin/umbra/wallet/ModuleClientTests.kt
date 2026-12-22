// The wallet's requests (`net/ModuleClient.kt`, `net/Meter.kt`) and its storage (`storage/`), against a stand-in
// transport and a temporary folder: the ranges and headers of a file read, `412` as "moved on", a refusal read, the
// retry on a connection the server closed, the meter's phases, and the stores. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/ModuleClientTests.swift`.

package umbra.wallet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.ContentRange
import umbra.client.JSON
import umbra.client.ModuleRoutes
import umbra.client.RouteAnswerError
import umbra.client.RouteRefusalCode
import umbra.client.SyncModule
import umbra.client.Vectors
import umbra.client.assertThrowsError
import umbra.client.entityTag
import umbra.client.fileReadBytes
import umbra.client.unwrap
import java.net.SocketException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A transport that answers from a closure and records what it was sent. */
class StandInTransport(val answer: (HTTPRequest, Int) -> HTTPResponse) : HTTPTransport {
    private val lock = ReentrantLock()
    private val sentList = ArrayList<HTTPRequest>()

    val sent: List<HTTPRequest> get() = lock.withLock { sentList.toList() }

    override suspend fun send(request: HTTPRequest): HTTPResponse {
        val n = lock.withLock {
            sentList.add(request)
            sentList.size
        }
        return answer(request, n)
    }
}

class ModuleClientTests {
    @Test
    fun testAFileReadInRangesWithIfMatchAndTheMeter(): Unit = runBlocking {
        val file = ByteArray(Math.toIntExact(3 * fileReadBytes + 100)) { (it * 7).toByte() }
        val transport = StandInTransport { request, _ ->
            val range = request.headers["Range"]!!.substring("bytes=".length).split("-").map { it.toInt() }
            HTTPResponse(status = 206, headers = mapOf("content-range" to "bytes ${range[0]}-${range[1]}/${file.size}"), body = file.copyOfRange(range[0], range[1] + 1))
        }
        val meter = Meter()
        val client = ModuleClient(base = "http://stand-in/", module = SyncModule.shielded, transport = transport, meter = meter)
        // Ranges of at most 8 MiB that end on a multiple of 36, each with the manifest's etag.
        val end = file.size / 36 * 36
        val read = meter.phase("files") { _ ->
            client.fileRange("commitments", start = 36, end = end.toLong(), etag = "ab", align = 36)
        }
        assertArrayEquals(file.copyOfRange(36, end), read)
        assertEquals(List(4) { "http://stand-in/shielded/file/commitments" }, transport.sent.map { it.url.toString() })
        assertTrue(transport.sent.all { it.headers["If-Match"] == "\"ab\"" })
        val step = fileReadBytes / 36 * 36
        assertEquals("bytes=36-${36 + step - 1}", transport.sent.firstOrNull()?.headers?.get("Range"))
        assertEquals(listOf("files"), meter.phases.map { it.phase })
        assertEquals(4, meter.phases[0].requests)
        assertEquals(read.size.toLong(), meter.phases[0].bytesDown)
        assertEquals(listOf(206, 206, 206, 206), meter.requests.map { it.status })
        // Nothing to read: no request.
        val nothing = client.fileRange("commitments", start = 72, end = 72, etag = "ab")
        assertArrayEquals(ByteArray(0), nothing)
        assertEquals(4, transport.sent.size)
    }

    // The tail read

    /**
     * A stand-in file route: a file that the test may grow or change between two answers, answered as the server
     * answers a tail (`206` with at most `limit` bytes and `Content-Range`, `416` with the size alone in `Content-Range`,
     * the `ETag` of the file as it is), or with `200` and the whole file when `ignoreRange`.
     */
    class TailServer(var file: ByteArray, var limit: Long) {
        var ignoreRange = false

        /** The `ETag` of the file's bytes: their SHA-256 unless a test gives the file's etag. */
        var etagOf: (ByteArray) -> String = { tag(it) }

        /** Called after each answer, with the number of answers so far: a block may land. */
        var after: ((TailServer, Int) -> Unit)? = null

        var answers = 0
            private set

        companion object {
            fun tag(bytes: ByteArray): String = Bytes.sha256Hex(bytes)
        }

        fun answer(request: HTTPRequest): HTTPResponse {
            try {
                val tag = etagOf(file)
                val headers = linkedMapOf("etag" to "\"$tag\"")
                val match = request.headers["If-Match"]
                if (match != null && match != "\"$tag\"") return HTTPResponse(status = 412, headers = headers.toMap(), body = ByteArray(0))
                if (ignoreRange) return HTTPResponse(status = 200, headers = headers.toMap(), body = file.copyOf())
                val spec = request.headers["Range"]!!.substring("bytes=".length)
                val ends = spec.split("-")
                val first = ends[0].toLong()
                val size = file.size.toLong()
                if (first >= size) {
                    headers["content-range"] = "bytes */$size"
                    return HTTPResponse(status = 416, headers = headers.toMap(), body = ByteArray(0))
                }
                var last = if (ends[1].isEmpty()) size - 1 else minOf(ends[1].toLong(), size - 1)
                last = minOf(last, first + limit - 1)
                headers["content-range"] = "bytes $first-$last/$size"
                return HTTPResponse(status = 206, headers = headers.toMap(), body = file.copyOfRange(first.toInt(), last.toInt() + 1))
            } finally {
                answers += 1
                after?.invoke(this, answers)
            }
        }
    }

    private fun bytes(n: Int, seed: Int = 1): ByteArray = ByteArray(n) { ((it + seed) * 31).toByte() }

    @Test
    fun testATailGrowingBetweenTwoAnswers(): Unit = runBlocking {
        val server = TailServer(file = bytes(36 * 60), limit = 1000)
        // A block lands after the first answer: 72 bytes more.
        server.after = { s, n -> if (n == 1) s.file = s.file + bytes(72, seed = 9) }
        val transport = StandInTransport { request, _ -> server.answer(request) }
        val meter = Meter()
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = meter)
        val tail = client.fileTail("commitments", from = 36, align = 36)
        assertArrayEquals(server.file.copyOfRange(36, server.file.size), tail.bytes)
        assertEquals(server.file.size.toLong(), tail.size)
        assertEquals(TailServer.tag(server.file), tail.etag)
        assertEquals(listOf("bytes=36-", "bytes=1036-", "bytes=2036-"), transport.sent.map { it.headers["Range"]!! })
        assertTrue("no precondition on an append-only file", transport.sent.all { it.headers["If-Match"] == null })
        assertEquals(listOf(206, 206, 206), meter.requests.map { it.status })
        assertEquals(tail.bytes.size.toLong(), meter.requests.sumOf { it.bytesDown })
    }

    @Test
    fun testATailInOneAnswerAndNothingNew(): Unit = runBlocking {
        val server = TailServer(file = bytes(36 * 5), limit = 1L shl 20)
        val transport = StandInTransport { request, _ -> server.answer(request) }
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = Meter())
        val all = client.fileTail("commitments", from = 0, align = 36)
        assertEquals(FileTail(bytes = server.file, size = 180, etag = TailServer.tag(server.file), firstEtag = TailServer.tag(server.file)), all)
        // A 416 whose size is the byte asked from: nothing new, with the file's etag.
        val none = client.fileTail("commitments", from = 180, align = 36)
        assertEquals(FileTail(bytes = ByteArray(0), size = 180, etag = TailServer.tag(server.file), firstEtag = TailServer.tag(server.file)), none)
        assertEquals(listOf("bytes=0-", "bytes=180-"), transport.sent.map { it.headers["Range"]!! })
    }

    @Test
    fun testA416OfASmallerSizeIsAnErrorOfItsOwn(): Unit = runBlocking {
        val server = TailServer(file = bytes(36 * 5), limit = 1L shl 20)
        val transport = StandInTransport { request, _ -> server.answer(request) }
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = Meter())
        val error = assertThrowsError<FileShorterThanHeld>("a file shorter than held") {
            client.fileTail("commitments", from = 216, align = 36)
        }
        assertEquals(216L, error.held)
        assertEquals(180L, error.size)
        assertEquals(
            "FileShorterThanHeld: file/commitments is 180 bytes on the server, fewer than the 216 the wallet holds",
            describeError(error),
        )
    }

    @Test
    fun testA200ForARangeIsTheWholeFile(): Unit = runBlocking {
        val server = TailServer(file = bytes(36 * 40), limit = 100)
        server.ignoreRange = true
        val transport = StandInTransport { request, _ -> server.answer(request) }
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = Meter())
        val tail = client.fileTail("commitments", from = 360, align = 36)
        assertArrayEquals(server.file.copyOfRange(360, server.file.size), tail.bytes)
        assertEquals(server.file.size.toLong(), tail.size)
        assertEquals(1, transport.sent.size)
        // The whole file, shorter than the bytes held.
        val error = assertThrowsError<FileShorterThanHeld>("a whole file shorter than held") {
            client.fileTail("commitments", from = 36L * 41, align = 36)
        }
        assertEquals(36L * 40, error.size)
    }

    @Test
    fun testAShortAnswerAndAnAnswerThatIsNotWholeEntries(): Unit = runBlocking {
        // A 206 whose body is shorter than its Content-Range.
        val short = StandInTransport { _, _ ->
            HTTPResponse(status = 206, headers = mapOf("content-range" to "bytes 0-99/100", "etag" to "\"ab\""), body = ByteArray(60))
        }
        val shortError = assertThrowsError<RouteAnswerError>("a short answer") {
            ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = short, meter = Meter()).fileTail("nullifiers", from = 0)
        }
        assertTrue(shortError.description, shortError.description.contains("got 60 bytes for the range 0 to 99"))
        // A 206 of other bytes than asked.
        val elsewhere = StandInTransport { _, _ ->
            HTTPResponse(status = 206, headers = mapOf("content-range" to "bytes 0-9/100", "etag" to "\"ab\""), body = ByteArray(10))
        }
        val elsewhereError = assertThrowsError<RouteAnswerError>("another range") {
            ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = elsewhere, meter = Meter()).fileTail("nullifiers", from = 7)
        }
        assertTrue(elsewhereError.description, elsewhereError.description.contains("got bytes 0 to 9"))
        // 50 bytes of a file of 36-byte entries: nothing is returned.
        val server = TailServer(file = bytes(36 + 50), limit = 1L shl 20)
        val transport = StandInTransport { request, _ -> server.answer(request) }
        val partError = assertThrowsError<RouteAnswerError>("not whole entries") {
            ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = Meter())
                .fileTail("commitments", from = 36, align = 36)
        }
        assertTrue(partError.description, partError.description.contains("is not whole entries of 36 bytes"))
    }

    @Test
    fun testThePinnedFormNamesTheFirstAnswersEtagAndReportsA412(): Unit = runBlocking {
        val server = TailServer(file = bytes(2500), limit = 1000)
        val transport = StandInTransport { request, _ -> server.answer(request) }
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter())
        val tail = client.fileTail("spends", from = 100, pinned = true)
        assertArrayEquals(server.file.copyOfRange(100, server.file.size), tail.bytes)
        assertEquals(tail.firstEtag, tail.etag)
        val tag = "\"${TailServer.tag(server.file)}\""
        assertEquals(listOf(null, tag, tag), transport.sent.map { it.headers["If-Match"] })
        // The last chunk rewritten between two answers: the next range's If-Match fails.
        server.after = { s, n -> if (n == 4) s.file[2400] = (s.file[2400].toInt() xor 0xff).toByte() }
        val error = assertThrowsError<MovedOn>("a 412") { client.fileTail("spends", from = 100, pinned = true) }
        assertEquals("file/spends", error.file)
        assertEquals(5, transport.sent.size)
    }

    /** The code of a `RouteAnswerError.server`, or the error described. */
    private fun code(error: Throwable): String = (error as? RouteAnswerError.server)?.code ?: error.toString()

    /**
     * A fixed range is taken only as asked: a `206` of another range of the same length, or with no `Content-Range`, and
     * a `200` (the whole file) for a range that does not start at byte 0, are refused; a `200` for a range from byte 0
     * that is the whole file is taken (spec 00105, C1).
     */
    @Test
    fun testAFixedRangeAnsweredWithAnotherRangeIsRefused(): Unit = runBlocking {
        val file = bytes(200)
        val answers = listOf(
            "another range" to HTTPResponse(status = 206, headers = mapOf("content-range" to "bytes 0-35/200"), body = file.copyOfRange(0, 36)),
            "no Content-Range" to HTTPResponse(status = 206, headers = emptyMap(), body = file.copyOfRange(36, 72)),
            "the whole file" to HTTPResponse(status = 200, headers = emptyMap(), body = file.copyOfRange(0, 36)),
        )
        for ((what, answer) in answers) {
            val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = StandInTransport { _, _ -> answer }, meter = Meter())
            val error = try {
                client.fileRange("generation-paths", start = 36, end = 72, etag = "ab")
                null
            } catch (error: Exception) {
                error
            }
            assertNotNull("$what was taken", error)
            assertEquals(what, "wrong-range", code(error!!))
        }
        val whole = ModuleClient(
            base = "http://stand-in", module = SyncModule.dust,
            transport = StandInTransport { _, _ -> HTTPResponse(status = 200, headers = emptyMap(), body = file.copyOfRange(0, 36)) }, meter = Meter(),
        )
        val read = whole.fileRange("generation-paths", start = 0, end = 36, etag = "ab")
        assertArrayEquals(file.copyOfRange(0, 36), read)
    }

    /**
     * A pinned tail that needs more than one range joins its answers only under one strong `ETag`: a first `206` with
     * none, or a weak one, is refused, as is a later `206` whose `ETag` is missing or another; a tail in one answer needs
     * none (spec 00105, C1). Answer 0 stands for every answer.
     */
    @Test
    fun testAPinnedTailJoinsItsAnswersOnlyUnderTheFirstStrongEtag(): Unit = runBlocking {
        suspend fun tail(size: Int, answer: Int, etag: String?): FileTail {
            val server = TailServer(file = bytes(size), limit = 1000)
            val transport = StandInTransport { request, n ->
                val a = server.answer(request)
                if (!(answer == 0 || n == answer)) return@StandInTransport a
                val headers = a.headers.toMutableMap()
                if (etag == null) headers.remove("etag") else headers["etag"] = etag
                HTTPResponse(status = a.status, headers = headers.toMap(), body = a.body)
            }
            return ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter()).fileTail("spends", from = 100, pinned = true)
        }
        val cases = listOf<Pair<Int, String?>>(1 to null, 1 to "W/\"ab\"", 0 to "\"ab\", \"cd\"", 2 to null, 2 to "\"other\"", 3 to "\"other\"")
        for ((answer, etag) in cases) {
            val error = try {
                tail(2500, answer, etag)
                null
            } catch (error: Exception) {
                error
            }
            assertNotNull("answer $answer with the ETag ${etag ?: "missing"} was taken", error)
            assertEquals("answer $answer, ETag ${etag ?: "missing"}", "wrong-range", code(error!!))
        }
        val one = tail(900, answer = 1, etag = null)
        assertArrayEquals("one answer: nothing to join", bytes(900).copyOfRange(100, 900), one.bytes)
    }

    @Test
    fun testContentRangeAndEntityTag() {
        assertEquals(ContentRange("bytes 0-9/10"), ContentRange("bytes 0-9/10"))
        val r = ContentRange("bytes 2700000-2739887/2739888")
        assertEquals(2_700_000L, r?.first)
        assertEquals(2_739_887L, r?.last)
        assertEquals(2_739_888L, r?.size)
        val none = ContentRange("bytes */2739888")
        assertNull(none?.first)
        assertEquals(2_739_888L, none?.size)
        assertEquals(null, ContentRange("bytes 0-9/*")?.size)
        assertNotNull(ContentRange("bytes 0-9/*"))
        for (bad in listOf(null, "", "bytes 9-0/10", "bytes 0-10/10", "items 0-9/10", "bytes */*", "bytes 0-/10", "bytes -1-9/10", "bytes 0-9")) {
            assertNull(bad ?: "nil", ContentRange(bad))
        }
        assertEquals("ab12", entityTag("\"ab12\""))
        assertNull(entityTag("W/\"ab12\""))
        assertNull(entityTag("ab12"))
        assertNull("two tags are not one strong tag", entityTag("\"ab\", \"cd\""))
        assertNull(entityTag(null))
        assertEquals("bytes=36-", ModuleRoutes.range(from = 36))
    }

    /** A transport that answers `200` after a pause, so requests of two coroutines interleave. */
    class SlowTransport : HTTPTransport {
        override suspend fun send(request: HTTPRequest): HTTPResponse {
            delay(15)
            return HTTPResponse(status = 200, headers = emptyMap(), body = byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun testTwoPhasesAtOnceCountTheirOwnRequests(): Unit = runBlocking(Dispatchers.Default) {
        val meter = Meter()
        val transport = SlowTransport()
        val genesis = "ab".repeat(32)
        suspend fun reads(module: SyncModule, phase: String) {
            val client = ModuleClient(base = "http://stand-in", module = module, transport = transport, meter = meter)
            meter.phase(phase) { _ ->
                // Two requests at once inside the phase, then one more.
                coroutineScope {
                    val a = async { client.masks(height = 1, name = "paths", table = 0, block = 0, genesis = genesis) }
                    val b = async { client.masks(height = 1, name = "paths", table = 0, block = 1, genesis = genesis) }
                    a.await()
                    b.await()
                }
                client.masks(height = 1, name = "paths", table = 0, block = 2, genesis = genesis)
            }
        }
        coroutineScope {
            val shielded = async { reads(SyncModule.shielded, "shielded · files") }
            val dust = async { reads(SyncModule.dust, "dust · files") }
            shielded.await()
            dust.await()
        }
        assertEquals(listOf(3, 3), meter.phases.map { it.requests })
        assertEquals(listOf(9L, 9L), meter.phases.map { it.bytesDown })
        for (request in meter.requests) {
            assertEquals("${request.phase}: ${request.path}", request.path.startsWith("shielded/"), request.phase == "shielded · files")
        }
        // A request outside every phase is counted to none.
        ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = meter)
            .masks(height = 1, name = "paths", table = 0, block = 0, genesis = genesis)
        assertEquals("(none)", meter.requests.lastOrNull()?.phase)
        assertEquals(6, meter.totals().requests)
    }

    @Test
    fun testMovedOnARefusalAndTheRetry(): Unit = runBlocking {
        val transport = StandInTransport { request, n ->
            val path = request.url.path
            when {
                path.endsWith("/file/nullifiers") -> HTTPResponse(status = 412, headers = emptyMap(), body = ByteArray(0))
                path.contains("/query/") -> {
                    val body = """{"code":"height-gone","message":"gone","latest":12,"manifest":"shielded/12/manifest"}"""
                    HTTPResponse(status = 410, headers = emptyMap(), body = body.toByteArray())
                }
                // The first two requests for the manifest meet a connection the server closed.
                n <= 4 && path.endsWith("/manifest") -> throw SocketException("Connection reset")
                else -> HTTPResponse(status = 500, headers = emptyMap(), body = """{"error":{"code":"internal","message":"no"}}""".toByteArray())
            }
        }
        val meter = Meter()
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = meter)
        val moved = assertThrowsError<MovedOn>("a 412 is moved on") {
            client.fileRange("nullifiers", start = 0, end = 7, etag = "ab", align = 7)
        }
        assertEquals("file/nullifiers", moved.file)
        val refused = assertThrowsError<RouteAnswerError>("a refusal") {
            client.query(height = 3, name = "commitments", genesis = "ab".repeat(32), body = byteArrayOf(1), counts = "1")
        }
        assertEquals(
            RouteAnswerError.refusal(
                status = 410, code = "height-gone", message = "gone", latest = 12, manifest = "shielded/12/manifest", retryAfterSeconds = null,
            ),
            refused,
        )
        assertEquals("shielded/3/query/commitments?genesis=…&counts=1", meter.requests.lastOrNull()?.path)
        assertEquals(1L, meter.requests.lastOrNull()?.bytesUp)
        // Two lost connections, then the third attempt is answered (500, an error in the core's envelope).
        val failed = assertThrowsError<RouteAnswerError>("a server error") { client.latestManifest() }
        assertEquals(RouteAnswerError.server(status = 500, code = "internal", message = "mod-shielded's manifest: no"), failed)
        assertEquals(List(3) { "/shielded/manifest" }, transport.sent.takeLast(3).map { it.url.path })
        assertEquals(1, meter.requests.count { it.path == "shielded/manifest" })
    }

    @Test
    fun testTheStores() {
        val root = temporaryFolder("umbra-wallet-tests")
        try {
            for (storage in listOf<Storage>(MemoryStorage(), FileStorage(root = root))) {
                storage.write("wallet/a/b/shielded/commitments", byteArrayOf(1, 2, 3))
                storage.write("wallet/a/b/shielded/masks/paths/0/1", byteArrayOf(4))
                storage.write("wallet/a/c/wallet.plist", byteArrayOf(5))
                assertArrayEquals(byteArrayOf(1, 2, 3), storage.read("wallet/a/b/shielded/commitments"))
                assertNull(storage.read("wallet/a/b/nothing"))
                assertEquals(listOf("wallet/a/b/shielded/commitments", "wallet/a/b/shielded/masks/paths/0/1"), storage.keys(prefix = "wallet/a/b/"))
                storage.delete("wallet/a/b/shielded/commitments")
                assertEquals(listOf("wallet/a/b/shielded/masks/paths/0/1", "wallet/a/c/wallet.plist"), storage.keys(prefix = "wallet/a/"))
                assertThrowsError<Exception>(storage.javaClass.simpleName) { storage.write("wallet/../x", ByteArray(0)) }
            }
            // A wallet's state file, written and read again.
            val storage = MemoryStorage()
            val file = WalletStateFile(storage = storage, key = "wallet/x/y/wallet.plist")
            val coin = WalletCoin(
                position = 7, commitment = "aa", nonce = "bb", type = "cc", value = "340282366920938463463374607431768211455", nullifier = "dd",
                foundAt = 9, spentEntries = listOf(3), spend = SpendPlace.placed(height = 4, transactionIndex = 1, entry = 3), cleanReads = emptyList(),
                pathHeight = 9, sentIn = null,
            )
            file.update {
                it.copy(
                    shielded = ShieldedStored(
                        genesis = "g", manifest = null, start = listOf(0, 0), scanned = 8, candidates = emptyList(), coins = listOf(coin),
                        groups = mapOf(0L to GroupRecord(record = byteArrayOf(1), full = true, height = 9)),
                    ),
                )
            }
            val again = WalletStateFile(storage = storage, key = "wallet/x/y/wallet.plist")
            assertEquals(listOf(coin), again.record.shielded?.coins)
            assertEquals(true, again.record.shielded?.groups?.get(0L)?.full)
        } finally {
            root.deleteRecursively()
        }
    }

    /** A refusal of a sync module's route, as the server writes it. */
    private fun refusal(status: Int, code: String, latest: Long, height: Long): HTTPResponse {
        val body = """{"code":"$code","message":"refused","latest":$latest,"manifest":"/shielded/$latest/manifest"}"""
        return HTTPResponse(
            status = status,
            headers = mapOf("content-type" to "application/json", "retry-after" to "2", "x-umbra-height" to height.toString()),
            body = body.toByteArray(),
        )
    }

    /**
     * A file read as of a height: `GET /<area>/<height>/file/<name>`; `409 height-ahead` is asked again after 1, 2, 4,
     * 8, then 10 times the first wait, each refusal counted, until served; a `410` is thrown as the refusal.
     */
    @Test
    fun testAFileAsOfAHeightAskedAgainWhileAheadAndRefusedWhenGone(): Unit = runBlocking {
        val server = TailServer(file = bytes(36 * 10), limit = 1L shl 20)
        val started = ArrayList<Double>()
        val transport = StandInTransport { request, n ->
            synchronized(started) { started.add(monotonicMilliseconds()) }
            if (request.url.path == "/shielded/9/file/commitments") return@StandInTransport refusal(410, "height-gone", latest = 12, height = 12)
            assertEquals("/shielded/7/file/commitments", request.url.path)
            if (n <= 6) refusal(409, "height-ahead", latest = 6, height = 7) else server.answer(request)
        }
        val meter = Meter()
        val lines = LogLines()
        val client = ModuleClient(
            base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = meter, heightAheadWait = 0.01,
            onWait = { lines.add(it) },
        )
        val tail = client.fileTail("commitments", from = 72, align = 36, height = 7)
        assertArrayEquals(server.file.copyOfRange(72, server.file.size), tail.bytes)
        assertEquals(7, transport.sent.size)
        assertTrue(transport.sent.all { it.headers["Range"] == "bytes=72-" && it.headers["If-Match"] == null })
        assertEquals("each refusal counted", listOf(409, 409, 409, 409, 409, 409, 206), meter.requests.map { it.status })
        assertEquals("shielded/7/file/commitments", meter.requests.firstOrNull()?.path)
        val waits = lines.all
        assertEquals(6, waits.size)
        assertTrue(waits[0], waits[0].contains("file/commitments of height 7: 409 height-ahead, the module at 6"))
        // The waits: 1, 2, 4, 8, 10, 10 times the first (10 ms), at least.
        val gaps = synchronized(started) { started.zipWithNext { a, b -> b - a } }
        for ((gap, least) in gaps.zip(listOf(10.0, 20.0, 40.0, 80.0, 100.0, 100.0))) assertTrue("$gaps", gap >= least * 0.9)
        val error = assertThrowsError<RouteAnswerError>("a height gone") { client.fileTail("commitments", from = 0, height = 9) }
        assertEquals(RouteRefusalCode.heightGone, error.refusalCode)
        val gone = unwrap(targetGone(error, target = 9))
        assertEquals(12L, gone.latest)
        // Which refusals mean the target height is gone: not a height ahead nor a new chain; a file rewritten since, and a
        // 412 of a read as of a height, are.
        assertNull(
            targetGone(
                RouteAnswerError.refusal(status = 409, code = "height-ahead", message = "", latest = 5, manifest = null, retryAfterSeconds = null),
                target = 6,
            ),
        )
        assertNotNull(
            targetGone(
                RouteAnswerError.refusal(status = 410, code = "file-changed", message = "", latest = 8, manifest = null, retryAfterSeconds = null),
                target = 6,
            ),
        )
        assertNull(
            targetGone(
                RouteAnswerError.refusal(status = 410, code = "chain-changed", message = "", latest = 8, manifest = null, retryAfterSeconds = null),
                target = 6,
            ),
        )
        assertNotNull(targetGone(MovedOn(file = "file/spends of height 6"), target = 6))
    }

    /** The manifest of a height, asked again while ahead; a closed range as of a height with its If-Match. */
    @Test
    fun testTheManifestAndAClosedRangeAsOfAHeight(): Unit = runBlocking {
        val manifest = Vectors.data("manifest/shielded-mainnet.json")
        val height = unwrap(JSON.value(String(manifest, Charsets.UTF_8))["height"]?.int)
        val server = TailServer(file = bytes(32 * 4), limit = 1L shl 20)
        val transport = StandInTransport { request, n ->
            if (request.url.path.endsWith("/manifest")) {
                if (n == 1) {
                    refusal(409, "height-ahead", latest = height - 1, height = height)
                } else {
                    HTTPResponse(status = 200, headers = mapOf("x-umbra-height" to height.toString()), body = manifest)
                }
            } else {
                server.answer(request)
            }
        }
        val meter = Meter()
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = meter, heightAheadWait = 0.01)
        val m = client.manifestAt(height)
        assertEquals(height, m.height)
        assertEquals(listOf("/shielded/$height/manifest", "/shielded/$height/manifest"), transport.sent.map { it.url.path })
        server.etagOf = { "ab" }
        val read = client.fileRange("paths", start = 32, end = 96, etag = "ab", align = 32, height = height)
        assertArrayEquals(server.file.copyOfRange(32, 96), read)
        assertEquals("/shielded/$height/file/paths", transport.sent.lastOrNull()?.url?.path)
        assertEquals("\"ab\"", transport.sent.lastOrNull()?.headers?.get("If-Match"))
    }

    /** The server's height: the latest route's `416` to a range no file reaches, its `X-Umbra-Height`; none is an error. */
    @Test
    fun testTheServersHeight(): Unit = runBlocking {
        var named: String? = "3668201"
        val transport = StandInTransport { request, _ ->
            assertEquals("/shielded/file/commitments", request.url.path)
            assertEquals("bytes=1125899906842624-", request.headers["Range"])
            val headers = linkedMapOf("content-range" to "bytes */2700036")
            named?.let { headers["x-umbra-height"] = it }
            HTTPResponse(status = 416, headers = headers.toMap(), body = """{"error":{"code":"range-not-satisfiable","message":"no byte"}}""".toByteArray())
        }
        val meter = Meter()
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = transport, meter = meter)
        val height = client.serverHeight("commitments")
        assertEquals(3_668_201L, height)
        assertEquals(listOf(416), meter.requests.map { it.status })
        assertEquals(0L, meter.requests.firstOrNull()?.bytesDown)
        named = null
        val error = assertThrowsError<RouteAnswerError>("no height") { client.serverHeight("commitments") }
        assertEquals(
            RouteAnswerError.server(status = 416, code = "no-height", message = "shielded/file/commitments: the answer names no X-Umbra-Height"),
            error,
        )
    }

    @Test
    fun testTheGenesisInARouteIsWrittenAsAnEllipsis() {
        assertEquals("shielded/3/masks/paths/0/1?genesis=…", redactGenesis("shielded/3/masks/paths/0/1?genesis=df831b09"))
        assertEquals("shielded/3/query/paths?genesis=…&counts=2", redactGenesis("shielded/3/query/paths?genesis=00ff&counts=2"))
        assertEquals("shielded/manifest", redactGenesis("shielded/manifest"))
    }
}
