// A transfer's proofs made at a proof server of the chain's ledger release (`midnightntwrk/proof-server`, for example
// `midnightntwrk/proof-server:9.0.0` run on the user's own machine), in place of the prover in the app: the web
// wallet's `prover` setting (`umbra-web-client`, `src/send/prove.ts`, `proofServer`), with the same requests.
//
// - **The address**: the base URL as given (the caller trims it), its trailing slashes dropped; one that holds a space
//   or a control character, or is not an `http://` or `https://` address, is refused before any request. `proveUrl`
//   is the address the requests go to, for the caller's own checks (the app's: plain `http://` only to a local
//   address).
// - **The requests**: one `POST <base>/prove` a proof, `Content-Type: application/octet-stream`, whose body is the
//   proof's input as the ledger package's `createProvingPayload` makes it for a circuit the server holds; all sent at
//   once, as the ledger's walk starts them in the web wallet. The Rust library makes the bodies and binds the answers
//   (`ProofServerRequests`). A shielded transfer with its Dust fee sends one a coin spent, one a new coin and one for the
//   Dust spend, and no `/check` (the ledger checks only a contract call's proof input).
// - **Each request is sent once**, whatever client is given: no redirect is followed, and its body is one OkHttp may
//   not send again, so neither a dropped connection nor a `503` with `Retry-After: 0` repeats it. A plain `http://`
//   request goes to its address directly, through no proxy.
// - **An answer** is the server's 200 response: a proof, at most 1 MiB (a proof is about 5 kB). Any other status
//   refuses the transfer with the status and the start of the server's text, as the web wallet's does, but only when
//   the answer is text: one that is not is named by its size, so a server that echoes a body shows none of it. The
//   other requests are then cancelled, and none is sent after a failure.
// - **Cancelling** (`cancel`) cancels the requests under way, and `prove` throws.
// - **No memory rule**: the proofs are the server's work, so the prover does not read the room the system leaves the app
//   before them (`Prover`).
// - **A dApp's checks and proofs** (spec 00104, Part 4, Decision 1): `check` posts one body to `<base>/check` and
//   `proveBodies` posts bodies to `<base>/prove`, and each gives the answers' bytes back; the Rust library makes the
//   bodies and reads the answers (`circuitCheckBody` and `circuitCheckAnswer`, `circuitProveBody` and
//   `circuitProofAnswer`, a fee intent's `ProofServerRequests` and `unsealed`). The same client, limits, refusals and
//   cancelling as `prove`.
//
// **The bodies are secrets**: a proof's input holds the coins' secret keys and the Dust secret key, which is why the
// server must be the user's own. They are zeroed once every request has ended, and the Rust library's own copies when
// its requests are closed; the copies made on the way, in the buffers of the Rust library's bindings and of OkHttp,
// are not. An error holds no byte of a body.
//
// Android's own, as the web wallet's: the iOS wallet proves on the device only.

package umbra.wallet

import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink
import uniffi.ps_client.ProofServerRequests
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A proof server at `base` (see the file's description); one a transfer. */
class ProofServer(base: String, client: OkHttpClient = shared) {
    /** The base URL as given, without its trailing slashes. */
    val base: String = base.trimEnd('/')

    /** Where the requests go (`<base>/prove`); null for an address that is refused. */
    val proveUrl: HttpUrl? = proveUrl(this.base)

    /** Where a dApp circuit's checks go (`<base>/check`); null for an address that is refused. */
    val checkUrl: HttpUrl? = checkUrl(this.base)

    /** One request the server answered: the circuit proved, the bytes sent and received, and its time in milliseconds. */
    data class ProofCall(val circuit: String, val up: Int, val down: Int, val ms: Double)

    /**
     * The client given, with what a request with a secret body needs, whatever it was set to: no cache, cookies or
     * credentials, no redirect followed, no resend; connections of its own, so none left idle by an earlier transfer is
     * reused; and no proxy for a plain `http://` address.
     */
    private val client: OkHttpClient = client.newBuilder()
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool())
        .apply { if (proveUrl?.isHttps == false) proxy(Proxy.NO_PROXY) }
        .build()
    private val lock = ReentrantLock()
    private val running = ArrayList<Call>()
    private var cancelled = false

    /** The requests the server answered in the last `prove`, `check` or `proveBodies`, in the order they were made. */
    @Volatile
    var calls: List<ProofCall> = emptyList()
        private set

    companion object {
        private val octetStream = "application/octet-stream".toMediaType()

        /** The most a proof's answer may hold: a proof is about 5 kB. */
        const val answerLimit: Long = 1L shl 20

        /** The most of a refusal's answer read, for its text. */
        private const val textLimit: Long = 4096

        /**
         * The address `POST /prove` goes to at `base` (trailing slashes dropped): null when `base` holds a space or a
         * control character anywhere, or is not an `http://` or `https://` address.
         */
        fun proveUrl(base: String): HttpUrl? {
            val root = base.trimEnd('/')
            if (root.any { it.isWhitespace() || it.isISOControl() }) return null
            return "$root/prove".toHttpUrlOrNull()
        }

        /** The address `POST /check` goes to at `base`, read as `proveUrl` reads it. */
        fun checkUrl(base: String): HttpUrl? {
            val root = base.trimEnd('/')
            if (root.any { it.isWhitespace() || it.isISOControl() }) return null
            return "$root/check".toHttpUrlOrNull()
        }

        /**
         * The timeouts: a proof waits up to 10 minutes (the proof server's own time for a job) without a byte of its
         * answer. The rest is set for every client a `ProofServer` is given.
         */
        val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .readTimeout(600, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.MINUTES)
                .build()
        }

        /**
         * The start of a refusal's answer (`bytes`, its first bytes when `cut`), on one line, as the web wallet shows it
         * (300 characters), when it is text: UTF-8 with no control character but tabs and line ends. Otherwise its size.
         */
        internal fun text(bytes: ByteArray, cut: Boolean): String {
            // An answer read in part may end inside a character: up to 3 of its last bytes are dropped.
            val decoded = (0..(if (cut) minOf(3, bytes.size) else 0)).firstNotNullOfOrNull { drop ->
                runCatching { bytes.decodeToString(0, bytes.size - drop, throwOnInvalidSequence = true) }.getOrNull()
            }
            if (decoded == null || decoded.any { it.isISOControl() && it != '\t' && it != '\n' && it != '\r' }) {
                return "an answer of ${if (cut) "more than " else ""}${bytes.size} bytes that is not text"
            }
            return decoded.take(300).map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        }

        /** At most `limit` bytes of a body, and whether it holds more. */
        private fun read(body: ResponseBody?, limit: Long): Pair<ByteArray, Boolean> {
            if (body == null) return ByteArray(0) to false
            val source = body.source()
            val more = source.request(limit + 1)
            return source.buffer.readByteArray(minOf(source.buffer.size, limit)) to more
        }
    }

    /** A request's body, which OkHttp may not send again. */
    private class OneShotBody(private val bytes: ByteArray) : RequestBody() {
        override fun contentType(): MediaType = octetStream

        override fun contentLength(): Long = bytes.size.toLong()

        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    /**
     * Proves `unproven` (an unproved transaction's bytes, a secret) at the server and binds it: the proved, bound
     * transaction's bytes, ready to submit. Blocks until every request has ended. Throws a `WalletError` (the address,
     * a refusal, an unreachable server, a cancellation) or the Rust library's refusal (an answer that is not a proof).
     */
    fun prove(unproven: ByteArray): ByteArray {
        val url = proveUrl ?: throw WalletError("the proof server's address is not an http:// or https:// address")
        val requests = ProofServerRequests(unproven)
        try {
            val n = requests.count().toInt()
            val circuits = List(n) { requests.keyLocation(it.toUInt()) }
            val bodies = ArrayList<ByteArray>(n)
            try {
                for (i in 0 until n) bodies.add(requests.body(i.toUInt()))
                return requests.bind(unproven, send(url, circuits, bodies))
            } finally {
                for (b in bodies) b.fill(0)
            }
        } finally {
            requests.close()
        }
    }

    /**
     * A dApp circuit's transcript checks at the server (spec 00104, Part 4): `body`, the Rust library's
     * `circuitCheckBody` for the key location `circuit`, posted to `<base>/check`; the answer's bytes, which the library's
     * `circuitCheckAnswer` reads. Blocks until the request ends, and throws as `prove` does. The body is the caller's,
     * who zeroes it.
     */
    fun check(body: ByteArray, circuit: String): ByteArray {
        val url = checkUrl ?: throw WalletError("the proof server's address is not an http:// or https:// address")
        return send(url, listOf(circuit), listOf(body), verb = "check").single()
    }

    /**
     * Proofs at the server from bodies the caller made (spec 00104, Part 4): each of `bodies` (the Rust library's
     * `circuitProveBody`, or a body of a fee intent's `ProofServerRequests`), for the key location at the same place in
     * `circuits`, posted to `<base>/prove`, all at once; the answers' bytes in the same order, which the library reads
     * (`circuitProofAnswer`, `ProofServerRequests.unsealed`). Blocks until every request has ended, and throws as `prove`
     * does. The bodies are the caller's, who zeroes them.
     */
    fun proveBodies(bodies: List<ByteArray>, circuits: List<String>): List<ByteArray> {
        require(bodies.size == circuits.size) { "one key location a body" }
        val url = proveUrl ?: throw WalletError("the proof server's address is not an http:// or https:// address")
        return send(url, circuits, bodies)
    }

    /** Cancels the requests under way, and those not sent yet: `prove`, `check` and `proveBodies` throw. */
    fun cancel() {
        val calls = lock.withLock {
            cancelled = true
            running.toList()
        }
        for (c in calls) c.cancel()
    }

    /**
     * Sends every request at once and waits for them all: the answers in the requests' order, or the first failure. It
     * returns only once no request is under way, as the bodies are read while they are sent. `verb` names what a refusal
     * was asked to do.
     */
    private fun send(url: HttpUrl, circuits: List<String>, bodies: List<ByteArray>, verb: String = "prove"): List<ByteArray> {
        val n = bodies.size
        val answers = arrayOfNulls<ByteArray>(n)
        val failures = arrayOfNulls<WalletError>(n)
        val made = arrayOfNulls<ProofCall>(n)
        val ended = CountDownLatch(n)
        val cancelledError = WalletError("the requests to the proof server were cancelled")
        // Set by the first request that fails: none is sent after it.
        var failed = false
        for (i in 0 until n) {
            val call = client.newCall(Request.Builder().url(url).post(OneShotBody(bodies[i])).build())
            val refused = lock.withLock {
                val stop = cancelled || failed
                if (!stop) running.add(call)
                stop
            }
            if (refused) {
                for (j in i until n) ended.countDown()
                break
            }
            val started = System.nanoTime()
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    failures[i] = if (call.isCanceled()) cancelledError else WalletError("the proof server at $url is unreachable")
                    finished()
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        try {
                            if (r.code == 200) {
                                val (bytes, more) = read(r.body, answerLimit)
                                if (more) {
                                    failures[i] = WalletError("the proof server's answer for ${circuits[i]} is over ${answerLimit shr 20} MiB")
                                } else {
                                    answers[i] = bytes
                                    made[i] = ProofCall(circuits[i], up = bodies[i].size, down = bytes.size, ms = (System.nanoTime() - started) / 1e6)
                                }
                            } else {
                                val (bytes, more) = read(r.body, textLimit)
                                failures[i] = WalletError("the proof server refused to $verb ${circuits[i]} (${r.code}): ${text(bytes, cut = more)}")
                            }
                        } catch (e: IOException) {
                            failures[i] = if (call.isCanceled()) cancelledError else WalletError("the proof server at $url is unreachable")
                        }
                    }
                    finished()
                }

                /** One request ended: on a failure, the others are cancelled, as their answers can no longer be used. */
                private fun finished() {
                    if (failures[i] != null) {
                        lock.withLock {
                            failed = true
                            running.toList()
                        }.forEach { if (it !== call) it.cancel() }
                    }
                    ended.countDown()
                }
            })
        }
        try {
            ended.await()
        } catch (e: InterruptedException) {
            // The waiting thread was interrupted: the requests are cancelled and waited for, before the bodies they read
            // are zeroed.
            cancel()
            while (true) {
                try {
                    ended.await()
                    break
                } catch (_: InterruptedException) {
                }
            }
            Thread.currentThread().interrupt()
            throw cancelledError
        }
        val wasCancelled = lock.withLock {
            running.clear()
            cancelled
        }
        calls = made.filterNotNull()
        if (wasCancelled) throw cancelledError
        // The first failure in the requests' order that is not a request cancelled because another failed.
        failures.firstOrNull { it != null && it !== cancelledError }?.let { throw it }
        failures.firstOrNull { it != null }?.let { throw it }
        return answers.map { it ?: throw cancelledError }
    }
}
