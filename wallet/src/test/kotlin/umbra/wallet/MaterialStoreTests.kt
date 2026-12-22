// The proving material's store (`MaterialStore`) and the prover with the Rust library's own `prove`, on the JVM.
//
// - `MaterialStoreTests` (no server): the 12 files the Rust library lists, none held in an empty folder, the material
//   refused with the first file named, a source that is not an address refused.
// - `MaterialStoreLiveTests`, against the stand-in source (`MaterialStandIn`, the port of
//   `scripts/stand-in-material.mjs`: a MockWebServer on 127.0.0.1 serving the material of the folder the system property
//   `umbra.material` names, set from the environment variable UMBRA_MATERIAL; skipped without it): a full download,
//   checked and recorded, then a second store on the same folder (a second launch) that downloads nothing; a file
//   missing at the source, cut short, shorter, or with another hash, each named and none of it kept, the files before it
//   kept; a file changed on the device after it was downloaded, refused at use, deleted and downloaded again alone.
// - `ProverLiveTests`, with the same stand-in: the material downloaded, then the two synthetic test transactions proved
//   by the Rust library's prover through `Prover`, each proved transaction's hash the SHA-256 of its bytes; with
//   UMBRA_PROVED_OUT the proved bytes are written there (`jvm-<kind>.proved.bin`) for a verifier outside this package.
//   The test transactions are made-up keys' (public).
//
// - `MaterialStoreTwoDownloadsTests`, against a source that holds its answers until two requests arrive: two downloads
//   of one file at once through one store, each under a temporary name of its own.
//
// The folders are made under the temporary folder and deleted at the end.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/MaterialStoreTests.swift`.

package umbra.wallet

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import uniffi.ps_client.ExpectedMaterialFile
import uniffi.ps_client.prove
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A new empty folder under the temporary folder. */
fun temporaryFolder(name: String): File {
    val folder = File(System.getProperty("java.io.tmpdir"), "$name-${UUID.randomUUID()}")
    Files.createDirectories(folder.toPath())
    return folder
}

private fun hexOfSha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

class MaterialStoreTests {
    @Test
    fun testAnEmptyStoreHoldsNoneOfTheTwelveFiles() {
        val folder = temporaryFolder("material-empty")
        try {
            val store = MaterialStore(folder)
            assertEquals(12, store.files.size)
            assertEquals(29_947_618uL, store.totalSize)
            assertEquals("zswap/10/spend.prover", store.files.firstOrNull()?.name)
            assertEquals("bls_midnight_2p15", store.files.lastOrNull()?.name)
            assertFalse(store.complete)
            assertTrue(store.states().all { !it.held && it.origin == null })
            try {
                store.material().close()
                fail("the material of an empty store was taken")
            } catch (e: Exception) {
                assertEquals("the proving material lacks zswap/10/spend.prover: download it first", Prover.reason(e))
            }
            assertEquals("https://srs.midnight.network/", MaterialStore.defaultSource)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun testASourceThatIsNotAnHttpAddressIsRefused(): Unit = runBlocking {
        val folder = temporaryFolder("material-source")
        try {
            val store = MaterialStore(folder)
            for (source in listOf("", "srs.midnight.network", "file:///tmp/", "ftp://example.org/")) {
                try {
                    store.download(from = source)
                    fail("$source was taken")
                } catch (e: Exception) {
                    assertTrue("$e", Prover.reason(e).startsWith("the proving material's source is not an http or https address"))
                }
            }
        } finally {
            folder.deleteRecursively()
        }
    }
}

/**
 * A source on 127.0.0.1 (a MockWebServer) whose answers are held until two requests have arrived, then both answered
 * `200` with `bytes`. `together`: every request was held until the second arrived (false once a wait timed out).
 */
class HeldSource(private val bytes: ByteArray) : Closeable {
    private val server = MockWebServer()
    private val arrived = CountDownLatch(2)

    @Volatile
    var together = true
        private set

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrived.countDown()
                if (!arrived.await(20, TimeUnit.SECONDS)) together = false
                return MockResponse().setResponseCode(200).setBody(Buffer().write(bytes))
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    val address: String get() = server.url("/").toString()

    override fun close() {
        server.shutdown()
    }
}

class MaterialStoreTwoDownloadsTests {
    /**
     * Two downloads of a missing file at once through one store, the source holding the first answer until the second
     * request arrives: each writes a temporary file of its own name, both end with the file's hash in place, and nothing
     * is left under a temporary name (spec 00105, C4).
     */
    @Test
    fun testTwoDownloadsAtOnceEachWriteATemporaryFileOfTheirOwn(): Unit = runBlocking(Dispatchers.Default) {
        val folder = temporaryFolder("material-twice")
        val bytes = ByteArray(8 shl 20) { (it * 31 + (it shr 9)).toByte() }
        try {
            HeldSource(bytes).use { source ->
                val name = "zswap/10/test.prover"
                val store = MaterialStore(
                    folder,
                    files = listOf(ExpectedMaterialFile(name = name, sha256 = hexOfSha256(bytes), size = bytes.size.toULong(), what = "a test file")),
                )
                val (a, b) = coroutineScope {
                    val first = async { store.download(from = source.address) }
                    val second = async { store.download(from = source.address) }
                    Pair(first.await(), second.await())
                }
                assertTrue("both requests held until the second arrived", source.together)
                assertEquals(listOf(name), a)
                assertEquals(listOf(name), b)
                assertTrue(store.complete)
                assertArrayEquals(bytes, File(folder, name).readBytes())
                val left = folder.walk().map { it.name }.toList()
                assertFalse(left.joinToString(", "), left.any { it.endsWith(".download") })
            }
        } finally {
            folder.deleteRecursively()
        }
    }
}

/**
 * The stand-in source (the port of `scripts/stand-in-material.mjs`): a MockWebServer on 127.0.0.1 serving the files of
 * `folder`, which holds the material under the data provider's names. The first part of the path chooses how it
 * answers; the rest is the file's name:
 *
 * - `/good/<name>`: the file as it is;
 * - `/missing/<name>`: 404 for `dust/10/spend.prover`, the others as they are;
 * - `/cut/<name>`: for `zswap/10/output.prover`, the headers give the whole length, half the bytes are sent, then the
 *   connection is closed; the others as they are;
 * - `/short/<name>`: for `zswap/10/output.prover`, its first half, with that length in the headers; the others as they
 *   are;
 * - `/other/<name>`: for `bls_midnight_2p13`, one byte changed, the same length; the others as they are.
 */
class MaterialStandIn(private val folder: File) : Closeable {
    private val server = MockWebServer()
    private val lock = ReentrantLock()

    /** The number of file requests answered so far, by way. */
    private val counts = HashMap<String, Int>()
    private val read = HashMap<String, ByteArray>()

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    /** Its address, with no `/` at the end. */
    val address: String get() = server.url("/").toString().removeSuffix("/")

    /** The stand-in's `GET /__requests`: the file requests answered so far, by way. */
    fun requests(): Map<String, Int> = lock.withLock { counts.toMap() }

    override fun close() {
        server.shutdown()
    }

    private fun answer(request: RecordedRequest): MockResponse {
        val path = request.requestUrl?.encodedPath ?: "/"
        val parts = path.split("/")
        val way = parts.getOrElse(1) { "" }
        val name = parts.drop(2).joinToString("/")
        val file = File(folder, name).normalize()
        val inside = file.path.startsWith(folder.normalize().path + File.separator)
        if (way !in ways || name.isEmpty() || !inside || request.method != "GET") return MockResponse().setResponseCode(404)
        lock.withLock { counts[way] = (counts[way] ?: 0) + 1 }
        var bytes = bytesOf(file, name) ?: return MockResponse().setResponseCode(404)
        if (way == "missing" && name == "dust/10/spend.prover") return MockResponse().setResponseCode(404)
        val response = MockResponse().setResponseCode(200).setHeader("content-type", "application/octet-stream")
        if (way == "cut" && name == "zswap/10/output.prover") {
            return response.setBody(Buffer().write(bytes)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        if (way == "short" && name == "zswap/10/output.prover") bytes = bytes.copyOf(bytes.size / 2)
        if (way == "other" && name == "bls_midnight_2p13") {
            bytes = bytes.copyOf()
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x01).toByte()
        }
        return response.setBody(Buffer().write(bytes))
    }

    private fun bytesOf(file: File, name: String): ByteArray? = lock.withLock {
        read[name] ?: (if (file.isFile) file.readBytes() else null)?.also { read[name] = it }
    }

    companion object {
        private val ways = setOf("good", "missing", "cut", "short", "other")
    }
}

/** The stand-in source over the material the system property `umbra.material` names, or a skip. */
fun materialStandIn(): MaterialStandIn {
    val folder = System.getProperty("umbra.material")?.takeIf { it.isNotEmpty() }
    assumeTrue("umbra.material is not set: set UMBRA_MATERIAL to a folder of the 12 files to run these against the stand-in source", folder != null)
    return MaterialStandIn(File(folder!!))
}

/** The stand-in's count of file requests answered, by way. */
fun standInRequests(standIn: MaterialStandIn): Map<String, Int> = standIn.requests()

class MaterialStoreLiveTests {
    private val folders = ArrayList<File>()
    private val standIns = ArrayList<MaterialStandIn>()

    @After
    fun tearDown() {
        for (f in folders) f.deleteRecursively()
        for (s in standIns) s.close()
    }

    private fun store(): MaterialStore {
        val folder = temporaryFolder("material")
        folders.add(folder)
        return MaterialStore(folder)
    }

    private fun standIn(): MaterialStandIn = materialStandIn().also { standIns.add(it) }

    /** The files under the store's folder, relative, sorted. */
    private fun filesIn(store: MaterialStore): List<String> =
        store.folder.walkTopDown().filter { it.isFile }.map { it.relativeTo(store.folder).invariantSeparatorsPath }.toList().sorted()

    @Test
    fun testAFullDownloadThenASecondLaunchDownloadsNothing(): Unit = runBlocking {
        val standIn = standIn()
        val store = store()
        val lock = ReentrantLock()
        val seen = ArrayList<Pair<ULong, ULong>>()
        val downloaded = store.download(from = "${standIn.address}/good/") { received, total ->
            lock.withLock { seen.add(received to total) }
        }
        assertEquals(store.files.map { it.name }, downloaded)
        assertTrue(store.complete)
        for (s in store.states()) {
            assertTrue(s.name, s.held)
            assertEquals("${standIn.address}/good/${s.name}", s.origin)
        }
        // Every file in place, the record beside them, nothing left under a temporary name.
        assertEquals((store.files.map { it.name } + "origins.json").sorted(), filesIn(store))
        // The progress only grows, and ends at the total.
        val progress = lock.withLock { seen.toList() }
        assertEquals(store.totalSize, progress.lastOrNull()?.first)
        assertTrue(progress.zipWithNext().all { (a, b) -> a.first <= b.first && b.second == store.totalSize })
        // The material the prover takes: 12 files, each checked again by the Rust library.
        store.material().use { assertEquals(store.files.map { f -> f.name }.sorted(), it.names()) }

        // A second launch: a new store on the same folder downloads nothing.
        val before = standInRequests(standIn)
        val again = MaterialStore(store.folder)
        assertTrue(again.complete)
        val none = again.download(from = "${standIn.address}/good/")
        assertEquals(emptyList<String>(), none)
        val after = standInRequests(standIn)
        assertEquals("no request at the second launch", before, after)
    }

    /**
     * Downloads from `way`, expects an error naming `name` with `words`, then checks that `name` is not held, nothing is
     * under a temporary name, and the files before it are held; then the good source fetches only what is missing.
     */
    private suspend fun refused(way: String, name: String, words: String) {
        val standIn = standIn()
        val store = store()
        try {
            store.download(from = "${standIn.address}/$way/")
            fail("the download from /$way/ was taken")
        } catch (e: Exception) {
            val reason = Prover.reason(e)
            assertTrue(reason, reason.contains(name) && reason.contains(words))
        }
        val states = store.states()
        val at = states.indexOfFirst { it.name == name }
        assertTrue("$name is one of the files", at >= 0)
        assertFalse(states[at].held)
        assertTrue("the files before it are kept", states.subList(0, at).all { it.held })
        assertTrue("nothing after it was fetched", states.subList(at + 1, states.size).all { !it.held })
        assertFalse(filesIn(store).any { it.endsWith(".download") })
        assertFalse("nothing of it was kept", filesIn(store).contains(name))
        try {
            store.material().close()
            fail("the material was taken without $name")
        } catch (e: Exception) {
            // Expected.
        }
        val fetched = store.download(from = "${standIn.address}/good/")
        assertEquals(states.subList(at, states.size).map { it.name }, fetched)
        assertTrue(store.complete)
    }

    @Test
    fun testAFileMissingAtTheSourceIsNamed(): Unit = runBlocking {
        refused(way = "missing", name = "dust/10/spend.prover", words = "HTTP 404")
    }

    @Test
    fun testAFileCutShortIsNamed(): Unit = runBlocking {
        refused(way = "cut", name = "zswap/10/output.prover", words = "cut short")
    }

    @Test
    fun testAShorterFileIsNamed(): Unit = runBlocking {
        refused(way = "short", name = "zswap/10/output.prover", words = "came as 2865091 bytes, not the 5730182")
    }

    @Test
    fun testAFileWithAnotherHashIsNamed(): Unit = runBlocking {
        refused(way = "other", name = "bls_midnight_2p13", words = "SHA-256 differs")
    }

    @Test
    fun testAFileChangedOnTheDeviceIsRefusedAtUseAndDownloadedAgain(): Unit = runBlocking {
        val standIn = standIn()
        val store = store()
        store.download(from = "${standIn.address}/good/")
        val file = File(store.folder, "dust/10/spend.verifier")
        val bytes = file.readBytes()
        bytes[10] = (bytes[10].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        try {
            store.material().close()
            fail("a changed file was taken")
        } catch (e: Exception) {
            assertEquals(
                "dust/10/spend.verifier on this device is not the file the ledger expects (its SHA-256 differs): it was deleted, download it again",
                Prover.reason(e),
            )
        }
        assertFalse(file.exists())
        assertEquals(listOf("dust/10/spend.verifier"), store.states().filter { !it.held }.map { it.name })
        val fetched = store.download(from = "${standIn.address}/good")
        assertEquals(listOf("dust/10/spend.verifier"), fetched)
        store.material().use { assertEquals(12, it.names().size) }
    }
}

class ProverLiveTests {
    @Test
    fun testTheTestTransactionsProvedByTheRustLibrarysProver(): Unit = runBlocking {
        val standIn = materialStandIn()
        val folder = temporaryFolder("material-prover")
        try {
            val store = MaterialStore(folder)
            store.download(from = "${standIn.address}/good/")
            store.material().use { material ->
                val prover = Prover(neededMemory = 570uL shl 20, prove = { unproven, threads -> prove(unproven, material, threads) }) // the JVM reports no room: not used
                val out = System.getenv("UMBRA_PROVED_OUT")?.takeIf { it.isNotEmpty() }?.let(::File)
                if (out != null) Files.createDirectories(out.toPath())
                for ((kind, label) in TestTransaction.kinds) {
                    val transaction = TestTransaction(kind)
                    val r = awaited(prover.ended(prover.submit(transaction, label = label, threads = 4).id))
                    assertEquals(r.error ?: "", ProvingState.done, r.state)
                    val proved = awaited(r.proved)
                    assertEquals(hexOfSha256(proved), r.hash)
                    try {
                        transaction.withTransaction { }
                        fail("cleared once proved")
                    } catch (e: Exception) {
                        // Expected.
                    }
                    println(
                        "PROVED $kind: ${proved.size} bytes in ${"%.2f".format(r.seconds ?: 0.0)} s with ${r.threads} threads, " +
                            "peak ${(r.peakFootprint ?: 0uL) shr 20} MiB, hash ${r.hash ?: ""}",
                    )
                    if (out != null) File(out, "jvm-$kind.proved.bin").writeBytes(proved)
                }
            }
        } finally {
            folder.deleteRecursively()
            standIn.close()
        }
    }
}
