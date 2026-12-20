// The Dust spend file as the wallet keeps it (`sync/Dust.kt`): its bytes as read from the server, decoded into columns
// at each start and after each read, never stored decoded; read from the start of the chunk holding the copy's next
// entry through the index `spends-chunks`, by tail, the further ranges naming the first answer's `ETag`; a store of an
// earlier layout dropped. Against a stand-in file route and spend files made here by a test encoder of the chunk format
// (`dust/spend-file.md`; fees written in full, which the decoder takes). Needs no server.
//
// With `UMBRA_SPENDS_FILE` naming a spend file (Mainnet's, 1,264,762 entries, made with UmbraDB's encoder), the time to
// decode it and to hash it is printed (`SPENDS-TIMING`).
// Ported from the iOS wallet's `Tests/UmbraWalletTests/SpendFileTests.swift`.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.ContentHash
import umbra.client.SyncModule
import umbra.client.Unsigned128
import umbra.client.decodeSpendChunk
import umbra.client.decodeSpendChunks
import umbra.client.encodeLEB128
import umbra.client.fileEtag
import umbra.client.spendChunkEntries
import umbra.client.spendIndexStarts
import umbra.client.spendMagic
import umbra.client.spendPrefixBytes
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** The stand-in file route of `ModuleClientTests`, as the file check's and the spend file's tests name it. */
typealias TailServer = ModuleClientTests.TailServer

/** One entry for the test encoder. */
class TestSpend(val prefix: ByteArray, val declaredTime: Long, val fee: ULong, val position: Long)

/** A chunk of the spend file's format holding `entries`, the first being entry `first` of the file. */
fun encodeTestSpendChunk(first: Long, firstHeight: Long, entries: List<TestSpend>): ByteArray {
    fun uint(v: Long): ByteArray = encodeLEB128(v.toULong())
    val out = ByteArrayOutputStream()
    out.write(spendMagic.toByteArray(Charsets.UTF_8))
    out.write(uint(first))
    out.write(uint(entries.size.toLong()))
    out.write(spendPrefixBytes)
    out.write(uint(firstHeight))
    out.write(uint(entries[0].declaredTime))
    out.write(uint(entries[0].position))
    for (e in entries) out.write(e.prefix)
    out.write(uint(0))
    val times = ByteArrayOutputStream()
    val fees = ByteArrayOutputStream()
    val positions = ByteArrayOutputStream()
    for ((i, e) in entries.withIndex()) {
        val step = if (i == 0) 0 else e.declaredTime - entries[i - 1].declaredTime
        times.write(uint(if (step >= 0) 2 * step else 2 * -step - 1))
        fees.write(uint(0))
        fees.write(encodeLEB128(e.fee))
        positions.write(uint(if (i == 0) 0 else e.position - entries[i - 1].position - 1))
    }
    for (column in listOf(times, fees, positions)) {
        val bytes = column.toByteArray()
        out.write(uint(bytes.size.toLong()))
        out.write(bytes)
    }
    return out.toByteArray()
}

/** Made-up spends of the entries of `range`: prefixes, times, fees and rising positions drawn from the entry's number. */
fun testSpends(range: LongRange, seed: Long = 0): List<TestSpend> = range.map { i ->
    val x = ((i + seed) * 2_654_435_761L).toULong()
    TestSpend(
        prefix = Bytes.littleEndian(x, count = 4), declaredTime = 1_794_000_000 + i * 6 - (x % 5uL).toLong(), fee = x % 1_000_000_000_000uL,
        position = 3 * i + 1,
    )
}

/** A spend file and its index. */
class TestSpendFile(val file: ByteArray, val index: ByteArray)

/** The spend file of `entries` entries, in chunks of 4,096, and its index. */
fun testSpendFile(entries: Long, seed: Long = 0): TestSpendFile {
    val file = ByteArrayOutputStream()
    val index = ByteArrayOutputStream()
    var first = 0L
    while (first < entries) {
        val count = minOf(spendChunkEntries, entries - first)
        index.write(Bytes.littleEndian(file.size().toULong(), count = 8))
        file.write(encodeTestSpendChunk(first = first, firstHeight = 100 + first, testSpends(first until first + count, seed = seed)))
        first += count
    }
    return TestSpendFile(file.toByteArray(), index.toByteArray())
}

class SpendFileTests {
    /** A stand-in of `mod-dust`'s `spends` and `spends-chunks` routes. */
    class SpendRoutes(entries: Long, limit: Long = 1L shl 20) {
        val spends: TailServer
        val index: TailServer

        init {
            val made = testSpendFile(entries = entries)
            spends = TailServer(file = made.file, limit = limit)
            spends.etagOf = { spendsEtag(it) }
            index = TailServer(file = made.index, limit = limit)
        }

        /** The file grows to `entries`: its last chunk rewritten, new chunks after it. */
        fun grow(to: Long) {
            val made = testSpendFile(entries = to)
            spends.file = made.file
            index.file = made.index
        }

        val transport: StandInTransport
            get() = StandInTransport { request, _ ->
                if (request.url.path.endsWith("/file/spends-chunks")) index.answer(request) else spends.answer(request)
            }
    }

    companion object {
        /** The test chain's genesis and era, which the wallet's copy is of. */
        val genesis: String = "0d".repeat(32)
        const val era: Long = 2

        /** The spend file's etag on the test chain. */
        fun spendsEtag(bytes: ByteArray): String = fileEtag(genesis = genesis, era = era, module = "mod-dust", name = "spends", bytes = bytes)
    }

    private fun dustWallet(storage: Storage = MemoryStorage()): DustWallet {
        val file = WalletStateFile(storage = storage, key = "wallet/w/s/wallet.json")
        val wallet = DustWallet(storage = storage, prefix = "wallet/w/s/dust", stateFile = file)
        wallet.state = wallet.state.copy(genesis = genesis, eraFirstHeight = era)
        return wallet
    }

    /** A read of the spend file, applied; the manifest is never asked (no difference expected). */
    private suspend fun readSpends(client: ModuleClient, wallet: DustWallet): SpendsRead? {
        val read = umbra.wallet.readSpends(client, wallet, identity = { fail("no manifest expected") })
        if (read != null) wallet.apply(read)
        return read
    }

    private fun sentLines(transport: StandInTransport): List<String> =
        transport.sent.map { "${it.url.path.substringAfterLast('/')} ${it.headers["Range"]!!}" }

    @Test
    fun testTheTestEncoderWritesChunksTheDecoderReads() {
        val entries = testSpends(4093L until 4098L)
        val chunk = decodeSpendChunk(encodeTestSpendChunk(first = 4093, firstHeight = 7, entries))
        assertEquals(4093L, chunk.first)
        assertEquals(7L, chunk.firstHeight)
        assertEquals(entries.map { it.declaredTime }, chunk.declaredTimes)
        assertEquals(entries.map { it.position }, chunk.positions)
        assertEquals(entries.map { Unsigned128(it.fee) }, chunk.fees)
        assertArrayEquals(entries.flatMap { it.prefix.toList() }.toByteArray(), chunk.prefixes)
        val made = testSpendFile(entries = 9000)
        assertEquals(listOf(4096L, 4096L, 808L), decodeSpendChunks(made.file).map { it.count })
        assertEquals(3, spendIndexStarts(made.index).size)
    }

    @Test
    fun testTheColumnsLookups() {
        val spends = SpendColumns(first = 4096)
        spends.append(
            prefixes = listOf(7u, 9u, 7u, 0xffff_ffffu), declaredTimes = listOf(1_794_000_000L, 1_793_999_990L, 1_794_000_100L, 0L),
            positions = listOf(7L, 8L, 20L, 21L), fees = listOf(Unsigned128(5000uL), Unsigned128(1uL, 1uL), Unsigned128.max, Unsigned128.zero),
        )
        assertEquals(4L * 36, spends.heldBytes)
        assertEquals(listOf(0, 0, 1, 2, 3, 4), listOf(0L, 6L, 7L, 8L, 20L, 21L).map { spends.firstAbove(it) })
        assertEquals(0, spends.index(of = 7u, from = 0))
        assertEquals(2, spends.index(of = 7u, from = 1))
        assertNull(spends.index(of = 7u, from = 3))
        assertNull(spends.index(of = 9u, from = 9))
        spends.keep(2)
        assertEquals(listOf(7L, 8L), spends.positions)
    }

    @Test
    fun testAFirstReadThenTheChunkStillFillingAndANewChunk(): Unit = runBlocking {
        val routes = SpendRoutes(entries = 9000)
        val transport = routes.transport
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter())
        val wallet = dustWallet()
        val read = readSpends(client, wallet)
        assertArrayEquals(routes.spends.file, wallet.spendsFile)
        assertEquals("held from the first entry: checked against the ETag", true, read?.checked)
        assertEquals(9000L, wallet.spendsFileHeld)
        assertEquals(testSpends(0L until 9000L).map { it.position }, wallet.spends.positions)
        assertEquals(listOf("spends-chunks bytes=0-", "spends bytes=0-"), sentLines(transport))
        // A block: chunk 2 fills to 4,096 and chunk 3 opens. The read goes on from chunk 2's start, its 808 entries skipped.
        routes.grow(to = 12_500)
        val starts = spendIndexStarts(routes.index.file)
        readSpends(client, wallet)
        assertEquals(listOf("spends-chunks bytes=16-", "spends bytes=${starts[2]}-"), sentLines(transport).takeLast(2))
        assertArrayEquals(routes.spends.file, wallet.spendsFile)
        assertEquals(12_500L, wallet.spendsFileHeld)
        assertEquals(testSpends(0L until 12_500L).map { it.position }, wallet.spends.positions)
        assertEquals(testSpends(0L until 12_500L).map { Unsigned128(it.fee) }, wallet.spends.fees)
    }

    @Test
    fun testAWalletHolding5000EntriesReadsFromChunkOne(): Unit = runBlocking {
        val routes = SpendRoutes(entries = 5000)
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = routes.transport, meter = Meter())
        val wallet = dustWallet()
        readSpends(client, wallet)
        routes.grow(to = 6000)
        val transport = routes.transport
        val again = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter())
        readSpends(again, wallet)
        assertEquals(listOf("spends-chunks bytes=8-", "spends bytes=${spendIndexStarts(routes.index.file)[1]}-"), sentLines(transport))
        assertEquals(6000, wallet.spends.count)
        assertEquals(testSpends(5000L until 6000L).map { it.position }, wallet.spends.positions.takeLast(1000))
    }

    @Test
    fun testAWalletHolding8192EntriesAndNoNewSpendGetsA416(): Unit = runBlocking {
        val routes = SpendRoutes(entries = 8192)
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = routes.transport, meter = Meter())
        val wallet = dustWallet()
        readSpends(client, wallet)
        val transport = routes.transport
        val tail = readSpends(ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter()), wallet)
        assertNull("no chunk past the copy's", tail)
        assertEquals("the index alone: a 416", listOf("bytes=16-"), transport.sent.map { it.headers["Range"]!! })
        assertEquals(8192L, wallet.spendsFileHeld)
    }

    @Test
    fun testATailOfTwoAnswersAndABlockBetweenThemReadsTheChunkAgain(): Unit = runBlocking {
        val routes = SpendRoutes(entries = 6000, limit = 20_000)
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = routes.transport, meter = Meter())
        val wallet = dustWallet()
        readSpends(client, wallet)
        // Next read: from chunk 1's start; a block lands after its first answer.
        routes.grow(to = 7000)
        val chunkOne = spendIndexStarts(routes.index.file)[1]
        val fresh = TailServer(file = routes.spends.file, limit = 20_000)
        fresh.etagOf = { spendsEtag(it) }
        fresh.after = { s, n -> if (n == 1) s.file = testSpendFile(entries = 7100).file }
        val index = routes.index
        val transport = StandInTransport { request, _ ->
            if (request.url.path.endsWith("/file/spends-chunks")) index.answer(request) else fresh.answer(request)
        }
        readSpends(ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter()), wallet)
        val spends = transport.sent.filter { it.url.path.substringAfterLast('/') == "spends" }
        assertEquals("bytes=$chunkOne-", spends.firstOrNull()?.headers?.get("Range"))
        assertNull(spends.firstOrNull()?.headers?.get("If-Match"))
        assertNotNull("the further range names the first answer's ETag", spends[1].headers["If-Match"])
        assertEquals("the 412 reads again from the chunk", "bytes=$chunkOne-", spends[2].headers["Range"])
        assertNull(spends[2].headers["If-Match"])
        assertArrayEquals(fresh.file, wallet.spendsFile)
        assertEquals(7100, wallet.spends.count)
    }

    @Test
    fun testTheStoreKeepsTheBytesAndAStoreOfAnEarlierLayoutIsDropped(): Unit = runBlocking {
        val storage = MemoryStorage()
        val routes = SpendRoutes(entries = 5000)
        val wallet = dustWallet(storage)
        readSpends(ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = routes.transport, meter = Meter()), wallet)
        // An entry a topic message brought, in memory only.
        wallet.spends.append(prefixes = listOf(1u), declaredTimes = listOf(1L), positions = listOf(20_000L), fees = listOf(Unsigned128.zero))
        wallet.save()
        assertArrayEquals(routes.spends.file, storage.read("wallet/w/s/dust/spends-file"))
        assertNull("no decoded copy is stored", storage.read("wallet/w/s/dust/spends"))
        val again = dustWallet(storage)
        again.load()
        assertArrayEquals(routes.spends.file, again.spendsFile)
        assertEquals("decoded from the bytes; the message's entry was not stored", 5000, again.spends.count)
        assertEquals(testSpends(0L until 5000L).map { it.position }, again.spends.positions)
        // A store written by an earlier build (no format, the entries decoded under `spends`): dropped at the load.
        val old = MemoryStorage()
        val oldFile = WalletStateFile(storage = old, key = "wallet/w/s/wallet.json")
        oldFile.update {
            it.copy(
                dust = DustStored(
                    format = null, genesis = "g", eraFirstHeight = 2, manifest = null, start = listOf(0L, 0L), scanned = 3, changesHeld = null,
                    candidates = emptyList(), chains = emptyList(), spendsFileStart = null,
                ),
            )
        }
        old.write("wallet/w/s/dust/spends", byteArrayOf(1, 2, 3))
        old.write("wallet/w/s/dust/map", byteArrayOf(4, 5, 6, 7))
        val dropped = dustWallet(old)
        dropped.load()
        assertEquals(0L, dropped.state.scanned)
        assertTrue(dropped.map.isEmpty())
        assertEquals(emptyList<String>(), old.keys("wallet/w/s/dust/"))
        assertNull(WalletStateFile(storage = old, key = "wallet/w/s/wallet.json").record.dust)
    }

    /** The time to decode and to hash a spend file of Mainnet's size, with `UMBRA_SPENDS_FILE`. */
    @Test
    fun testTheTimeToDecodeAndHashAFileOfMainnetsSize() {
        val path = System.getenv("UMBRA_SPENDS_FILE")
        assumeTrue("UMBRA_SPENDS_FILE names the file", path != null)
        val bytes = File(path!!).readBytes()
        val decode = ArrayList<Double>()
        val hash = ArrayList<Double>()
        var count = 0
        repeat(5) {
            var t = monotonicMilliseconds()
            count = spendColumns(file = bytes, first = 0).count
            decode.add(monotonicMilliseconds() - t)
            t = monotonicMilliseconds()
            ContentHash(of = bytes).digest
            hash.add(monotonicMilliseconds() - t)
        }
        fun text(ms: List<Double>): String =
            "median ${String.format(Locale.ROOT, "%.1f", ms.sorted()[2])} ms (${ms.joinToString(", ") { String.format(Locale.ROOT, "%.1f", it) }})"
        println("SPENDS-TIMING entries $count bytes ${bytes.size} decode ${text(decode)} sha256 ${text(hash)}")
        assertEquals(1_264_762, count)
    }
}
