// The wallet's requests to one sync module of an UmbraDB server: the manifest of a height, the file routes as of a
// height by their tails (`Range: bytes=<held>-`, no precondition) or by closed ranges, the server's height (the latest
// file route's answer to a range no file reaches), the masks route and the query route, with the refusals each gives;
// and the core's ledger parameters route. A read as of a height the server has not reached (`409 height-ahead`) is
// asked again until it is served, and a call the server has no room for (`503 server-busy`) is sent again a bounded
// number of times. Every request is counted by the meter. Ported from the web wallet's `src/net/http.ts`, over OkHttp.
//
// No request carries a key, a position or an index: a route names a module, a height, a name, a table and a block, and
// a file read names a byte range that depends on the files held alone.
// Ported from the iOS wallet's `Sources/UmbraWallet/Net/ModuleClient.swift`.

package umbra.wallet

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import umbra.client.Bytes
import umbra.client.ContentRange
import umbra.client.Failure
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.ManifestError
import umbra.client.ModuleRoutes
import umbra.client.Profile
import umbra.client.RangeError
import umbra.client.RouteAnswerError
import umbra.client.RouteRefusalCode
import umbra.client.SyncModule
import umbra.client.entityTag
import umbra.client.fileReadBytes
import umbra.client.octetStream
import umbra.client.parseManifest
import umbra.client.swiftDescription
import umbra.client.swiftInt
import java.io.IOException
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlin.random.Random
import kotlin.time.Duration.Companion.nanoseconds

/** One HTTP request as the wallet sends it. */
class HTTPRequest(
    val method: String,
    val url: URI,
    val headers: Map<String, String>,
    val body: ByteArray?,
)

/** One HTTP answer: its status, its headers by lower-case name, and its body. */
class HTTPResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

/**
 * Where the wallet's requests go: OkHttp (`OkHttpTransport`), or a stand-in in tests. A failure to reach the server
 * throws an `IOException` (OkHttp's, Swift's `URLError`); a request whose coroutine is cancelled throws its
 * `CancellationException`.
 */
interface HTTPTransport {
    suspend fun send(request: HTTPRequest): HTTPResponse
}

/**
 * OkHttp with no cache, no cookies and no credentials stored, and connections of its own (the Swift's ephemeral
 * URLSession, one a transport), with URLSession's default timeouts: 60 seconds without a byte while connecting,
 * sending or receiving, and 7 days for a whole request. The request of a cancelled coroutine is cancelled.
 * No redirect is followed: the app checks every address it is given before a request (plain HTTP only to a local
 * address), and a redirect would take a request to an address it never checked, where iOS's App Transport Security
 * applies its rule to every connection, a redirect's included. A redirect is an answer like any other.
 */
class OkHttpTransport : HTTPTransport {
    private val client: OkHttpClient = shared.newBuilder().connectionPool(ConnectionPool()).build()

    override suspend fun send(request: HTTPRequest): HTTPResponse {
        val url = request.url.toString().toHttpUrlOrNull() ?: throw MalformedURLException("not an http or https address: ${request.url}")
        val builder = Request.Builder().url(url)
        // The headers as given: a body carries no type of its own, so OkHttp adds no `Content-Type` beside the request's.
        for ((name, value) in request.headers) builder.header(name, value)
        val body = request.body?.toRequestBody(null)
            ?: if (request.method == "POST" || request.method == "PUT" || request.method == "PATCH") ByteArray(0).toRequestBody(null) else null
        builder.method(request.method, body)
        return try {
            client.newCall(builder.build()).await()
        } catch (e: IOException) {
            // A connection the server closed while it sat idle fails the first request sent on it (OkHttp checks an idle
            // connection before a GET only by its own state), and the pool may hold more like it: they are closed now, so
            // that the wallet's next attempt opens a new connection rather than failing on the next of them.
            client.connectionPool.evictAll()
            throw e
        }
    }

    companion object {
        /** The settings every transport starts from; each gets a connection pool of its own. */
        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .cache(null)
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .callTimeout(7, TimeUnit.DAYS)
                .followRedirects(false)
                .followSslRedirects(false)
                // The wallet sends a request again itself (`ModuleClient`, three attempts at most); OkHttp's own resend
                // of a request whose connection failed would add requests the wallet neither counts nor bounds. A failed
                // request empties the pool of idle connections (`send`), so a resend opens a new one.
                .retryOnConnectionFailure(false)
                .build()
        }
    }
}

/** Sends the call and reads its whole answer; the coroutine cancelled, the call is cancelled. */
private suspend fun Call.await(): HTTPResponse = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching { response.use { answerOf(it) } })
            }
        },
    )
}

/** An OkHttp answer as the wallet reads one: headers by lower-case name, a name given twice joined by `, `. */
private fun answerOf(response: Response): HTTPResponse {
    val headers = HashMap<String, String>()
    for (name in response.headers.names()) headers[name.lowercase()] = response.headers.values(name).joinToString(", ")
    return HTTPResponse(status = response.code, headers = headers.toMap(), body = response.body?.bytes() ?: ByteArray(0))
}

/** The most bytes a file route of a sync module answers at once (`FILE_READ_BYTES`). */
const val fileReadLimit: Long = fileReadBytes

/**
 * A file read answered `412`: the file moved on since the `etag` the read named (a manifest's, or a tail's first
 * answer's).
 */
class MovedOn(val file: String) : Exception() {
    val description: String get() = "$file moved on since the etag the read named"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * A tail read answered `416` with a size below the bytes the wallet holds: the server's file is not the one the wallet
 * holds (another chain, a new ledger era, a server behind another). Nothing of the read is appended; the wallet reads
 * the manifest.
 */
class FileShorterThanHeld(
    val file: String,
    /** The byte the read asked from. */
    val held: Long,
    /** The file's size, as the `416` gives it. */
    val size: Long,
) : Exception() {
    val description: String get() = "$file is $size bytes on the server, fewer than the $held the wallet holds"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * A read as of a height that the server answering has not even committed (`409 height-ahead` whose `X-Umbra-Height` is
 * below it), when the client does not wait beyond the server's committed height: the height came from elsewhere (a
 * topic message of another server behind the same address, or a frame that names a height no server reached).
 */
class TargetAhead(
    val target: Long,
    /** The server's committed height, from the refusal's `X-Umbra-Height`. */
    val served: Long,
) : Exception() {
    val description: String get() = "height $target is ahead of the server's committed height $served"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * A call the server refused `503 server-busy` every time it was sent: once, then `busyRetries` times more. No other
 * height would be answered sooner, so nothing is read again for it: the update ends with it.
 */
class ServerBusy(
    /** What was asked: "a call to commitments". */
    val what: String,
    val refusals: Int,
) : Exception() {
    val description: String get() = "the server is busy: it refused $what $refusals times (503 server-busy); try again later"
    override val message: String get() = description
    override fun toString(): String = description
}

/**
 * What a tail read brought: the file's bytes from the byte it began at to the file's end, as the last answer gives
 * it, the file's size, and the last answer's `ETag` (the file's, at that size). Equal by value, its bytes compared.
 */
class FileTail(
    val bytes: ByteArray,
    val size: Long,
    /** The opaque tag, unquoted; null when the answer had none. */
    val etag: String?,
    /** The first answer's `ETag`: the one a pinned read names in `If-Match` on its further ranges. */
    val firstEtag: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is FileTail && bytes.contentEquals(other.bytes) && size == other.size && etag == other.etag && firstEtag == other.firstEtag

    override fun hashCode(): Int = listOf(bytes.contentHashCode(), size, etag, firstEtag).hashCode()

    override fun toString(): String = "FileTail(bytes=${bytes.size} bytes, size=$size, etag=$etag, firstEtag=$firstEtag)"
}

/** An error of the wallet's own, with its message (the web wallet's plain `Error`). */
class WalletError(override val message: String) : Exception(message) {
    val description: String get() = message
    override fun toString(): String = message
}

/**
 * An error as a report names it: `<kind>: <message>`, as the web wallet writes `${e.name}: ${e.message}`. An
 * `IOException` is a request that reached no answer (Swift's `URLError`): its message and its class.
 */
fun describeError(error: Throwable): String = when (error) {
    is RouteAnswerError -> if (error is RouteAnswerError.refusal) "Refusal: ${error.description}" else "ServerError: ${error.description}"
    is MovedOn -> "MovedOn: ${error.description}"
    is FileShorterThanHeld -> "FileShorterThanHeld: ${error.description}"
    is ServerBusy -> "ServerBusy: ${error.description}"
    is SyncRestart -> "Restart: ${error.message}"
    is WalletError -> "Error: ${error.message}"
    is IOException -> "NetworkError: ${error.message ?: "no description"} (${error.javaClass.simpleName})"
    is RangeError -> "RangeError: ${error.message}"
    is Failure -> "Error: ${error.message}"
    is ManifestError -> "ManifestError: ${error.description}"
    is NotSynced -> "NotSynced: ${error.message}"
    else -> "Error: $error"
}

/**
 * The waits before a read as of a height the server has not reached (`409 height-ahead`) is asked again, as multiples
 * of the first: 1, 2, 4, 8, then 10 for every later one, with no bound.
 */
internal val heightAheadSteps: List<Double> = listOf(1.0, 2.0, 4.0, 8.0, 10.0)

/** The times a call refused `503 server-busy` is sent again: 20 to 40 seconds of waits at the server's 2 seconds. */
internal const val busyRetries = 10

/**
 * The wait before a call refused `503 server-busy` is sent again, in seconds: the answer's `Retry-After` (2 without one,
 * 10 at most) and up to as much again at random, so wallets refused at one moment do not all come back at one.
 */
internal fun busyWait(retryAfterSeconds: Double?, random: Double = Random.nextDouble()): Double =
    minOf(10.0, retryAfterSeconds ?: 2.0) * (1 + random)

/** The requests to one sync module. */
class ModuleClient internal constructor(
    base: String,
    val module: SyncModule,
    private val transport: HTTPTransport,
    private val meter: Meter,
    /** The first wait, in seconds, before a read refused `409 height-ahead` is asked again (`heightAheadSteps`). */
    private val heightAheadWait: Double = 1.0,
    /**
     * Whether a read as of a height above the server's committed height is waited for too (a height the server itself
     * gave, or the files' own); else such a `409` throws `TargetAhead` at once.
     */
    private val waitsBeyondCommitted: Boolean = true,
    /** Told of each such wait, and of each wait of a call refused `503 server-busy`, for the sync's log. */
    private val onWait: ((String) -> Unit)? = null,
    /** The PIR clients of the tables this module's calls read (the Rust library's; a test's stand-in). */
    internal val pirTables: PirTables,
) {
    constructor(
        base: String,
        module: SyncModule,
        transport: HTTPTransport,
        meter: Meter,
        heightAheadWait: Double = 1.0,
        waitsBeyondCommitted: Boolean = true,
        onWait: ((String) -> Unit)? = null,
    ) : this(base, module, transport, meter, heightAheadWait, waitsBeyondCommitted, onWait, rustPirTables)

    private val base: String = base.trimEnd('/')

    private suspend fun send(method: String, path: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null): Pair<HTTPResponse, Double> {
        val started = monotonicMilliseconds()
        val url = try {
            URI("$base/$path")
        } catch (e: URISyntaxException) {
            throw WalletError("not a URL: $base/$path")
        }
        var attempt = 0
        while (true) {
            try {
                val response = transport.send(HTTPRequest(method = method, url = url, headers = headers, body = body))
                response.headers["x-umbra-height"]?.let { swiftInt(it) }?.let { meter.saw(height = it) }
                return response to started
            } catch (e: IOException) {
                // A request of a cancelled coroutine is not sent again.
                currentCoroutineContext().ensureActive()
                // A connection the server closed while it sat idle fails the first request sent on it: sent again, twice
                // at most.
                if (attempt >= 2) throw e
                attempt += 1
                delay(150L * attempt)
            }
        }
    }

    private fun count(method: String, path: String, status: Int, up: Long, down: Long, started: Double) {
        meter.record(
            method = method, path = redactGenesis(path), status = status, bytesUp = up, bytesDown = down,
            ms = monotonicMilliseconds() - started,
        )
    }

    private fun failure(response: HTTPResponse, what: String): RouteAnswerError =
        RouteAnswerError.read(status = response.status, retryAfter = response.headers["retry-after"], body = response.body, what = what)

    /**
     * Sends a read as of `height` until it is not refused `409 height-ahead` (a height published by the server that
     * answered, not yet by this one, or not yet by the module): each refusal is counted, then the same request is sent
     * again after the next wait of `heightAheadSteps`, with no bound. A client that does not wait beyond the server's
     * committed height throws `TargetAhead` for a refusal whose `X-Umbra-Height` is below `height`.
     */
    private suspend fun sendAsOf(method: String, path: String, height: Long, headers: Map<String, String>, what: String): Pair<HTTPResponse, Double> {
        var waits = 0
        while (true) {
            val (response, started) = send(method, path, headers = headers)
            if (response.status != 409) return response to started
            val refusal = failure(response, what) as? RouteAnswerError.refusal
            if (refusal == null || refusal.code != RouteRefusalCode.heightAhead.rawValue) return response to started
            count(method, path, status = 409, up = 0, down = 0, started = started)
            if (!waitsBeyondCommitted) {
                val served = response.headers["x-umbra-height"]?.let { swiftInt(it) }
                if (served != null && served < height) throw TargetAhead(target = height, served = served)
            }
            val wait = heightAheadWait * heightAheadSteps[minOf(waits, heightAheadSteps.size - 1)]
            waits += 1
            onWait?.invoke("$what: 409 height-ahead${refusal.latest?.let { ", the module at $it" } ?: ""}; asked again in ${swiftDescription(wait)} s")
            delay((wait * 1_000_000_000).toLong().nanoseconds)
        }
    }

    private suspend fun bytes(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        ok: List<Int>,
        what: String,
        asOf: Long? = null,
    ): ByteArray = answer(method, path, headers = headers, body = body, ok = ok, what = what, asOf = asOf).body

    /** `bytes`, the whole answer. */
    private suspend fun answer(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        ok: List<Int>,
        what: String,
        asOf: Long? = null,
    ): HTTPResponse {
        val (response, started) = if (asOf != null) {
            sendAsOf(method, path, height = asOf, headers = headers, what = what)
        } else {
            send(method, path, headers = headers, body = body)
        }
        val up = body?.size?.toLong() ?: 0L
        if (response.status !in ok) {
            val error: Exception = if (response.status == 412) MovedOn(file = what) else failure(response, what)
            count(method, path, status = response.status, up = up, down = 0, started = started)
            throw error
        }
        count(method, path, status = response.status, up = up, down = response.body.size.toLong(), started = started)
        return response
    }

    private fun manifest(bytes: ByteArray): Manifest = parseManifest(module, String(bytes, Charsets.UTF_8), profiles = listOf(Profile.ipirSp1))

    /**
     * The latest manifest, parsed and checked (`parseManifest`). An update or a sync never reads it: their manifest is
     * the one of the height their files are at. Only the read of where coins were spent, on demand, does.
     */
    suspend fun latestManifest(): Manifest =
        manifest(bytes("GET", ModuleRoutes.latestManifest(module), ok = listOf(200), what = "${module.rawValue}'s manifest"))

    /**
     * The manifest of a height of the window: an update's, of the height its files were read as of. A height the server
     * has not reached is asked again until it is served (`409 height-ahead`); one that left the window is refused
     * `410 height-gone`.
     */
    suspend fun manifestAt(height: Long, genesis: String? = null): Manifest = manifest(
        bytes(
            "GET", ModuleRoutes.manifest(module, height = height, genesis = genesis), ok = listOf(200),
            what = "${module.rawValue}'s manifest of $height", asOf = height,
        ),
    )

    /**
     * The server's height now: the `X-Umbra-Height` of the latest route of `file/<name>` answering a range no file
     * reaches (`416`, no byte of the file). It is the height of the database the server answered from, its committed
     * height, which can be above the height the module published: an update with no topic message to give it one takes
     * it as its target height, and reads every file as of it.
     */
    suspend fun serverHeight(name: String): Long {
        val path = ModuleRoutes.file(module, name = name)
        val (response, started) = send("GET", path, headers = mapOf("Range" to ModuleRoutes.beyondEveryFile))
        count("GET", path, status = response.status, up = 0, down = 0, started = started)
        val height = response.headers["x-umbra-height"]?.let { swiftInt(it) }
        if (height == null || height < 0) {
            if (response.status !in listOf(200, 206, 416)) throw failure(response, "the server's height")
            throw RouteAnswerError.server(status = response.status, code = "no-height", message = "$path: the answer names no X-Umbra-Height")
        }
        return height
    }

    /**
     * Bytes [start, end) of `file/<name>` as of `height`, in ranges of at most 8 MiB that end on a multiple of `align`:
     * `generation-paths`, changed in place, with the manifest's `etag` in `If-Match` (a `412` throws `MovedOn`; as of a
     * height its bytes of that height are fixed, or refused `410 file-changed`).
     */
    suspend fun fileRange(
        name: String,
        start: Long,
        end: Long,
        etag: String?,
        align: Long = 1,
        height: Long? = null,
        progress: ((Long, Long) -> Unit)? = null,
    ): ByteArray {
        if (end <= start) return ByteArray(0)
        val out = ByteArray(Math.toIntExact(end - start))
        val step = maxOf(align, fileReadLimit / align * align)
        var at = start
        while (at < end) {
            val last = minOf(end, at + step)
            val headers = LinkedHashMap<String, String>()
            headers["Range"] = ModuleRoutes.range(at until last)
            if (etag != null) headers["If-Match"] = ModuleRoutes.ifMatch(etag)
            val response = answer(
                "GET", ModuleRoutes.file(module, name = name, height = height), headers = headers.toMap(), ok = listOf(206, 200),
                what = "file/$name${height?.let { " of height $it" } ?: ""}", asOf = height,
            )
            val bytes = response.body
            // A `206` is taken only for the range asked: a cache may answer another range of the same length. A `200` is
            // the whole file, taken only for a range from its first byte (spec 00105, C1).
            val range = ContentRange(response.headers["content-range"])
            if (if (response.status == 206) range?.first != at || range?.last != last - 1 else at != 0L) {
                val got = if (response.status == 206) "a 206 whose Content-Range is ${response.headers["content-range"] ?: "missing"}" else "the whole file"
                throw RouteAnswerError.server(status = response.status, code = "wrong-range", message = "file/$name: asked bytes $at to ${last - 1}, got $got")
            }
            // A whole file answered `200` to a range that covers it is the same bytes; any other length is not this range.
            if (bytes.size.toLong() != last - at) {
                throw RouteAnswerError.server(
                    status = 200, code = "wrong-length",
                    message = "file/$name: asked bytes $at to ${last - 1}, got ${bytes.size} bytes",
                )
            }
            System.arraycopy(bytes, 0, out, (at - start).toInt(), bytes.size)
            progress?.invoke(last - start, end - start)
            at = last
        }
        return out
    }

    /**
     * The tail of `file/<name>`, as of `height` when given (`GET /<area>/<height>/file/<name>`: the size and `ETag` that
     * height's manifest names, whatever is published meanwhile; a height not reached yet asked again until served), else
     * at the latest height: its bytes from `from` to its end, with no manifest (`common/public-files.md`, "Reading a
     * file's tail"). `Range: bytes=<from>-` with no `If-Match`; each `206`'s `Content-Range` gives what it holds and
     * the file's size, and the read goes on from the byte after the last received until an answer ends at the file's
     * last byte (the server sends at most its limit, 8 MiB, an answer). A `200` (a range ignored) is the whole file:
     * its bytes from `from` on. A `416` whose size is the byte asked from is nothing new; of a smaller size it throws
     * `FileShorterThanHeld`. The bytes of all answers together must be whole entries of `align` bytes, else nothing is
     * returned. `pinned` (the spend file, whose last chunk a block rewrites): every range after the first names the
     * first answer's `ETag` in `If-Match`, and a `412` throws `MovedOn`.
     */
    suspend fun fileTail(
        name: String,
        from: Long,
        align: Long = 1,
        pinned: Boolean = false,
        height: Long? = null,
        progress: ((Long, Long) -> Unit)? = null,
    ): FileTail {
        require(from >= 0 && align >= 1) { "a tail read from a byte, in entries of at least one byte" }
        val path = ModuleRoutes.file(module, name = name, height = height)
        val what = "file/$name${height?.let { " of height $it" } ?: ""}"
        // The answers' bytes in order, `received` of them in all.
        val out = ArrayList<ByteArray>()
        var received = 0L
        var at = from
        var size = from
        var etag: String? = null
        var firstEtag: String? = null
        var answers = 0
        fun done(): FileTail {
            if (received % align != 0L) {
                throw RouteAnswerError.server(
                    status = 206, code = "partial-entry",
                    message = "$what: a tail of $received bytes from byte $from is not whole entries of $align bytes",
                )
            }
            return FileTail(bytes = Bytes.concat(out), size = size, etag = etag, firstEtag = firstEtag)
        }
        fun malformed(response: HTTPResponse, why: String): Exception =
            RouteAnswerError.server(status = response.status, code = "wrong-range", message = "$what: asked bytes from $at, $why")
        while (true) {
            val headers = LinkedHashMap<String, String>()
            headers["Range"] = ModuleRoutes.range(from = at)
            val first = firstEtag
            if (pinned && answers > 0 && first != null) headers["If-Match"] = ModuleRoutes.ifMatch(first)
            val (response, started) = if (height != null) {
                sendAsOf("GET", path, height = height, headers = headers.toMap(), what = what)
            } else {
                send("GET", path, headers = headers.toMap())
            }
            answers += 1
            val down = if (response.status == 206 || response.status == 200) response.body.size.toLong() else 0L
            count("GET", path, status = response.status, up = 0, down = down, started = started)
            val tag = entityTag(response.headers["etag"])
            if (answers == 1) firstEtag = tag
            when (response.status) {
                206 -> {
                    val header = response.headers["content-range"]
                    val range = ContentRange(header)
                    val firstByte = range?.first
                    val lastByte = range?.last
                    val total = range?.size
                    if (firstByte == null || lastByte == null || total == null) {
                        throw malformed(response, "got a 206 whose Content-Range is ${header ?: "missing"}")
                    }
                    if (firstByte != at) throw malformed(response, "got bytes $firstByte to $lastByte")
                    if (response.body.size.toLong() != lastByte - firstByte + 1) {
                        throw malformed(response, "got ${response.body.size} bytes for the range $firstByte to $lastByte")
                    }
                    // A pinned read joins its answers only under one strong `ETag`: the first answer's, when more follow, and
                    // each later one's the same (spec 00105, C1).
                    if (pinned && answers == 1 && lastByte != total - 1 && tag == null) {
                        throw malformed(response, "got a first answer of a pinned read with no strong ETag")
                    }
                    if (pinned && answers > 1 && tag != firstEtag) {
                        throw malformed(response, "got an answer whose ETag is ${tag ?: "missing"}, not the first answer's")
                    }
                    out.add(response.body)
                    received += response.body.size
                    size = total
                    etag = tag
                    progress?.invoke(received, total - from)
                    if (lastByte == total - 1) return done()
                    at = lastByte + 1
                }
                200 -> {
                    // A range ignored: the whole file, which replaces what earlier answers brought.
                    val body = response.body
                    if (body.size < from) throw FileShorterThanHeld(file = what, held = from, size = body.size.toLong())
                    out.clear()
                    out.add(body.copyOfRange(from.toInt(), body.size))
                    received = body.size - from
                    size = body.size.toLong()
                    etag = tag
                    return done()
                }
                416 -> {
                    val header = response.headers["content-range"]
                    val range = ContentRange(header)
                    val total = range?.size
                    if (range == null || range.first != null || total == null) {
                        throw malformed(response, "got a 416 whose Content-Range is ${header ?: "missing"}")
                    }
                    if (total < at) throw FileShorterThanHeld(file = what, held = at, size = total)
                    if (total > at) throw malformed(response, "got a 416 for a file of $total bytes")
                    size = total
                    etag = tag
                    return done()
                }
                412 -> throw MovedOn(file = what)
                else -> throw failure(response, what)
            }
        }
    }

    /** One column block's masks at a height (no `If-Match`: the route has no `ETag`). */
    suspend fun masks(height: Long, name: String, table: Long, block: Long, genesis: String): ByteArray = bytes(
        "GET", ModuleRoutes.masks(module, height = height, name = name, table = table, block = block, genesis = genesis), ok = listOf(200),
        what = "masks of $name $table/$block",
    )

    /**
     * A call to a name's tables at a height: the body is the requests, the answer one answer a request. A call refused
     * `503 server-busy` (the server is making as many answers as it takes at a time) was not answered at all: the same
     * bytes are sent again at the same height after `busyWait`, `busyRetries` times at most, then `ServerBusy` is thrown.
     */
    suspend fun query(height: Long, name: String, genesis: String, body: ByteArray, counts: String?): ByteArray {
        val path = ModuleRoutes.query(module, height = height, name = name, genesis = genesis, counts = counts)
        val what = "a call to $name"
        var refusals = 0
        while (true) {
            try {
                return bytes("POST", path, headers = mapOf("Content-Type" to octetStream), body = body, ok = listOf(200), what = what)
            } catch (error: RouteAnswerError.refusal) {
                if (error.refusalCode != RouteRefusalCode.serverBusy) throw error
                refusals += 1
                if (refusals > busyRetries) throw ServerBusy(what = what, refusals = refusals)
                val wait = busyWait(error.retryAfterSeconds)
                onWait?.invoke("$what: 503 server-busy; sent again in ${String.format(Locale.ROOT, "%.1f", wait)} s")
                delay((wait * 1_000_000_000).toLong().nanoseconds)
            }
        }
    }

    /** The core's ledger parameters route (`common/parameters.md`), as JSON. */
    suspend fun parameters(): JSONValue {
        val bytes = this.bytes("GET", ModuleRoutes.parameters, ok = listOf(200), what = "the ledger parameters")
        return JSON.value(String(bytes, Charsets.UTF_8))
    }
}

/** A route with its `genesis` parameter's value written `…`, as the meter keeps it. */
internal fun redactGenesis(path: String): String {
    val found = path.indexOf("genesis=")
    if (found < 0) return path
    val start = found + "genesis=".length
    var end = start
    while (end < path.length && (path[end] in '0'..'9' || path[end] in 'a'..'f')) end += 1
    if (end == start) return path
    return path.substring(0, start) + "…" + path.substring(end)
}
