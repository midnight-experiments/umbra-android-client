// The stand-in `mod-shielded` of the iOS wallet's `TopicTests.swift` (the rest of those tests is ported with the
// following): its files grow with the fixture chain's heights (the commitments file of
// `commitments-file/fixture-chain.json`, two made-up nullifier entries a height), it serves every file and the manifest
// as of each height published, names its height in `X-Umbra-Height`, and serves no masks and no calls (`404`); and a
// transport in front of it that answers the routes a test names (`RoutedTransport`).
// Ported from the iOS wallet's `Tests/UmbraWalletTests/TopicTests.swift`.

package umbra.wallet

import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.NameEntry
import umbra.client.SyncModule
import umbra.client.Vectors
import umbra.client.commitmentEntryBytes
import umbra.client.fileEtag
import umbra.client.nullifierEntryBytes
import umbra.client.parseManifest
import umbra.client.writeManifest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A stand-in `mod-shielded` at a height the test moves: as of each height of its window, its manifest (Mainnet's example
 * manifest given the stand-in's genesis, height, counts and etags, `commitments` and `nullifiers` only) and its files'
 * tails as the core answers them (`206` with `Content-Range` and that height's `ETag`, `416` with the size alone in
 * `Content-Range`; a closed range too); a height above the one published `409 height-ahead`, one below the window
 * `410 height-gone`; the latest file route answers a range past the file `416` with the server's height. Every answer
 * names the committed height in `X-Umbra-Height`. Every request is a line: `<path> <range> <status>`.
 */
class StandInShielded(height: Long) {
    companion object {
        val genesis: String = "a1".repeat(32)
    }

    private val lock = ReentrantLock()
    private var heightNow: Long = height
    private var publishedNow: Long? = null
    private var oldestNow: Long = 0
    private val linesNow = ArrayList<String>()

    /** The commitments file at each height of the fixture chain (0 to 7). */
    val chain: List<ByteArray>

    /** Two entries a height, made up. */
    val nullifierFile: ByteArray = ByteArray(7 * 2 * 40) { (it * 13 + 5).toByte() }
    val example: Manifest
    val transport: StandInTransport by lazy { StandInTransport { request, _ -> answer(request) } }

    init {
        val vector = Vectors.json("commitments-file/fixture-chain.json")
        chain = (vector["heights"]?.array ?: emptyList()).map { hexBytes(it["file"]) }
        example = parseManifest(SyncModule.shielded, Vectors.text("manifest/shielded-mainnet.json"))
    }

    /** The committed height: the one `X-Umbra-Height` names. */
    var height: Long
        get() = lock.withLock { heightNow }
        set(value) = lock.withLock { heightNow = value }

    /** The height the module published, when below the committed one (null: the same). */
    var published: Long?
        get() = lock.withLock { publishedNow }
        set(value) = lock.withLock { publishedNow = value }

    /** The lowest height of the window. */
    var oldest: Long
        get() = lock.withLock { oldestNow }
        set(value) = lock.withLock { oldestNow = value }

    /** The requests received, from the `from`-th on. */
    fun lines(from: Int = 0): List<String> = lock.withLock { linesNow.subList(from, linesNow.size).toList() }

    val count: Int get() = lock.withLock { linesNow.size }

    fun file(name: String, at: Long): ByteArray = when (name) {
        "commitments" -> chain[minOf(at, (chain.size - 1).toLong()).toInt()].copyOf()
        "nullifiers" -> nullifierFile.copyOf(minOf(nullifierFile.size.toLong(), 7L * 2 * at).toInt())
        else -> ByteArray(0)
    }

    fun etag(name: String, at: Long): String =
        fileEtag(genesis = genesis, era = 0, module = SyncModule.shielded.rawValue, name = name, bytes = file(name, at))

    fun manifest(at: Long): Manifest {
        val names = LinkedHashMap<String, NameEntry>()
        for (name in listOf("commitments", "nullifiers")) {
            val entry = example.names[name]!!
            val entryBytes = if (name == "commitments") commitmentEntryBytes else nullifierEntryBytes
            names[name] = entry.copy(entries = file(name, at).size.toLong() / entryBytes, etag = etag(name, at))
        }
        return Manifest(
            module = SyncModule.shielded, format = example.format, genesis = genesis, height = at, blockHash = example.blockHash,
            blockTime = example.blockTime, oldestHeight = at, globalTtl = example.globalTtl, eraFirstHeight = null, parameters = null,
            profile = example.profile, names = names,
        )
    }

    private fun answer(request: HTTPRequest): HTTPResponse {
        val (committed, published, oldest) = lock.withLock { Triple(heightNow, publishedNow ?: heightNow, oldestNow) }
        val path = request.url.path.removePrefix("/")
        val range = request.headers["Range"]
        fun log(status: Int): Int {
            lock.withLock { linesNow.add("$path${range?.let { " $it" } ?: ""} $status") }
            return status
        }
        val named = mapOf("x-umbra-height" to committed.toString())
        fun refusal(status: Int, code: String): HTTPResponse {
            val body = """{"code":"$code","message":"refused by the stand-in","latest":$published,"manifest":"/shielded/$published/manifest"}"""
            return HTTPResponse(
                status = log(status), headers = named + mapOf("content-type" to "application/json", "retry-after" to "1"),
                body = body.toByteArray(Charsets.UTF_8),
            )
        }
        val parts = path.split("/").filter { it.isNotEmpty() }
        // The height a route names: the published one for the latest file route.
        var h = published
        val asked = if (parts.size >= 3 && parts[0] == "shielded") parts[1].toLongOrNull() else null
        if (asked != null) {
            if (asked > published) return refusal(409, "height-ahead")
            if (asked < oldest) return refusal(410, "height-gone")
            h = asked
            if (parts.size == 3 && parts[2] == "manifest") {
                return HTTPResponse(
                    status = log(200), headers = named + ("content-type" to "application/json"),
                    body = writeManifest(manifest(asked)).toByteArray(Charsets.UTF_8),
                )
            }
        }
        val name = path.substringAfterLast('/')
        val asFile = path == "shielded/file/$name" || path == "shielded/$h/file/$name"
        if (!asFile || range == null || name !in listOf("commitments", "nullifiers")) {
            return HTTPResponse(status = log(404), headers = named, body = ByteArray(0))
        }
        val bytes = file(name, h)
        val headers = linkedMapOf("etag" to "\"${etag(name, h)}\"", "x-umbra-height" to committed.toString())
        val ends = range.removePrefix("bytes=").split("-")
        val first = ends[0].toLong()
        if (first >= bytes.size) {
            headers["content-range"] = "bytes */${bytes.size}"
            return HTTPResponse(status = log(416), headers = headers.toMap(), body = ByteArray(0))
        }
        val last = if (ends[1].isEmpty()) bytes.size - 1L else minOf(ends[1].toLong(), bytes.size - 1L)
        headers["content-range"] = "bytes $first-$last/${bytes.size}"
        return HTTPResponse(status = log(206), headers = headers.toMap(), body = bytes.copyOfRange(first.toInt(), last.toInt() + 1))
    }
}

/**
 * In front of `ShieldedWithTables`: `answer` answers the requests it takes (null passes one on); `/shielded/…` goes to
 * the stand-in module, any other path is answered `404` in the core's envelope. Every request's path is kept.
 */
class RoutedTransport(module: StandInShielded, val answer: (HTTPRequest) -> HTTPResponse?) : HTTPTransport {
    val shielded = ShieldedWithTables(module)
    private val lock = ReentrantLock()
    private val pathsNow = ArrayList<String>()

    val paths: List<String> get() = lock.withLock { pathsNow.toList() }

    override suspend fun send(request: HTTPRequest): HTTPResponse {
        lock.withLock { pathsNow.add(request.url.path) }
        return answer(request) ?: shielded.send(request)
    }
}

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}
