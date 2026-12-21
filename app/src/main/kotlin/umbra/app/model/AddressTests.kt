// The Test buttons of the Config screen: each asks the address as typed, saved or not, whether it answers as what it
// should be, and sends nothing of the wallet. Ported from the web wallet's page (`testServer`, `testNode` and
// `testProver` in `src/ui/main.ts`):
//
// - the UmbraDB server: the ledger parameters, each sync module's manifest with its genesis against the one expected,
//   the unshielded outputs' route asked with no address (a served module refuses that `400`, so no address is named),
//   and a subscription to the topics over its WebSocket, closed once the server takes it. A module the server does not
//   serve (`404`) is named as absent and is not a failure, unless it serves none of the three;
// - the node: its chain's name, its genesis against the one expected and its finalized height, over JSON-RPC on a
//   WebSocket (nothing is submitted);
// - the proof server (Android's own, as the web wallet's: the iOS app has none): its version and whether it takes jobs
//   (`GET /version`, `GET /ready`); nothing is proved.
//
// Each gives up after 8 seconds. The requests use a client of their own: no cache, no cookies, no stored credentials.
// Plain `http://` and `ws://` go only to a local address (`plainTextRefusal`), checked before each request. The proof
// server's address is read as its client reads it (`ProofServer.proveUrl`), and no redirect is followed there, as none
// is for its proofs.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/AddressTests.swift.

package umbra.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import umbra.wallet.ProofServer
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object AddressTests {
    const val timeoutSeconds = 8L

    class Failure(val description: String) : Exception(description) {
        override fun toString(): String = description
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
    }

    /** The proof server's: no redirect followed. */
    private val noRedirects: OkHttpClient by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    private fun root(base: String): String = trimmingSpacesAndNewlines(base).trimEnd('/')

    /** The status and the body of a `GET` (Swift's named tuple). */
    private data class StatusText(val status: Int, val text: String)

    /** The body of a `GET`, as text; a status outside 200–299 is a failure. */
    private suspend fun getText(address: String, redirects: Boolean = true): String {
        val answer = getStatus(address, redirects)
        if (answer.status !in 200 until 300) throw Failure("HTTP ${answer.status}")
        return answer.text
    }

    /** The status and the body of a `GET`, whatever the status. */
    private suspend fun getStatus(address: String, redirects: Boolean = true): StatusText {
        val url = address.toHttpUrlOrNull() ?: throw Failure("not an HTTP address (http:// or https://)")
        plainTextRefusal(address)?.let { throw Failure(it) }
        val response = try {
            call(Request.Builder().url(url).header("Cache-Control", "no-cache").build(), if (redirects) client else noRedirects)
        } catch (e: InterruptedIOException) {
            throw Failure("no answer in $timeoutSeconds s")
        } catch (e: IOException) {
            throw Failure("unreachable: ${e.message ?: e.javaClass.simpleName}")
        }
        response.use { r ->
            return try {
                StatusText(r.code, r.body?.bytes()?.decodeToString() ?: "")
            } catch (e: InterruptedIOException) {
                throw Failure("no answer in $timeoutSeconds s")
            } catch (e: IOException) {
                throw Failure("unreachable: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** One HTTP call, cancelled with its caller. */
    private suspend fun call(request: Request, through: OkHttpClient = client): Response = suspendCancellableCoroutine { continuation ->
        val call = through.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response)
            }

            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }
        })
    }

    private fun json(text: String, what: String): JsonObject =
        (try {
            Json.parseToJsonElement(text)
        } catch (e: Exception) {
            null
        }) as? JsonObject ?: throw Failure("$what: the address answers, but not as an UmbraDB server")

    private fun sameGenesis(found: String, expected: String): String {
        if (expected.isEmpty()) return "genesis ${found.take(12)}…"
        if (found != expected) throw Failure("its genesis ${found.take(12)}… is not the one expected (${expected.take(12)}…)")
        return "genesis as expected"
    }

    /** A WebSocket opened for one exchange, as the exchange sees it: it sends texts and reads them. */
    class Socket internal constructor(
        private val socket: WebSocket,
        private val frames: Channel<Result<String>>,
        private val open: CompletableDeferred<Unit>,
    ) {
        fun send(text: String) {
            if (!socket.send(text)) throw IOException("the socket is closed")
        }

        suspend fun receiveText(): String = frames.receive().getOrThrow()

        /** Returns once the server has taken the socket (its upgrade answered); throws if it failed or closed first. */
        suspend fun opened() = open.await()
    }

    /**
     * A WebSocket opened for one exchange: `exchange` sends and reads; the socket is closed in every case. The exchange
     * gives up after the timeout.
     */
    private suspend fun <T> withSocket(address: String, exchange: suspend (Socket) -> T): T {
        val scheme = address.substringBefore("://", "").lowercase()
        val url: HttpUrl = when (scheme) {
            "ws" -> ("http" + address.substring(2)).toHttpUrlOrNull()
            "wss" -> ("https" + address.substring(3)).toHttpUrlOrNull()
            else -> null
        } ?: throw Failure("not a WebSocket address (ws:// or wss://)")
        plainTextRefusal(address)?.let { throw Failure(it) }
        val frames = Channel<Result<String>>(Channel.UNLIMITED)
        val open = CompletableDeferred<Unit>()
        val socket = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    open.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    frames.trySend(Result.success(text))
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    frames.trySend(Result.success(bytes.utf8()))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    val closed = IOException("the socket was closed ($code)")
                    frames.trySend(Result.failure(closed))
                    open.completeExceptionally(closed)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    frames.trySend(Result.failure(t))
                    open.completeExceptionally(t)
                }
            },
        )
        try {
            return withTimeout(timeoutSeconds * 1000) { exchange(Socket(socket, frames, open)) }
        } catch (e: TimeoutCancellationException) {
            socket.cancel()
            throw Failure("no answer in $timeoutSeconds s")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Failure) {
            throw e
        } catch (e: Exception) {
            throw Failure("the connection failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (!socket.close(1000, null)) socket.cancel()
            frames.close()
        }
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * The UmbraDB server: the ledger parameters (`/chain/parameters`), each sync module's manifest under its area
     * (`/shielded/manifest`, `/dust/manifest`), the unshielded outputs' route with no address (`/unshielded/outputs`),
     * and a subscription to a topic of a module it serves. What it reports names the modules; one that answers `404` is
     * reported as absent, and the test fails only when all three are.
     */
    suspend fun server(base: String, genesis: String): String {
        val r = root(base)
        val parameters = json(getText("$r/chain/parameters"), "the ledger parameters")

        /**
         * A module's answer: null when it is not served (`404`); any other status but those `served` names is the test's
         * failure. A served module's `200` is read as JSON; another status it is known by gives an empty object.
         */
        suspend fun module(path: String, what: String, served: Set<Int> = setOf(200)): JsonObject? {
            val answer = getStatus("$r/$path")
            if (answer.status == 404) return null
            if (answer.status !in served) throw Failure("$what: HTTP ${answer.status}")
            return if (answer.status == 200) json(answer.text, what) else JsonObject(emptyMap())
        }
        val shielded = module("shielded/manifest", "mod-shielded")
        val parts = ArrayList<String>()
        val height = parameters["height"].text()?.toLongOrNull()
            ?: (shielded?.get("height") as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        if (height != null) parts.add("height ${int(height)}")
        if (shielded != null) {
            parts += listOf(sameGenesis(shielded["genesis"].text() ?: "", genesis), "mod-shielded answers")
        } else {
            parts.add("no mod-shielded (shielded tokens unavailable)")
        }
        val dust = module("dust/manifest", "mod-dust")
        parts.add(if (dust == null) "no mod-dust (Dust unavailable)" else "mod-dust answers")
        // A request with no address: the module refuses it `400`, which says it is served, and names no address.
        val unshielded = module("unshielded/outputs", "mod-unshielded", served = setOf(200, 400))
        parts.add(if (unshielded == null) "no mod-unshielded" else "mod-unshielded answers")
        if (shielded == null && dust == null && unshielded == null) {
            throw Failure("${parts.joinToString("; ")}: it serves none of the wallet's modules")
        }
        // The WebSocket: a topic of a module it serves, or, with `mod-unshielded` alone, the socket's opening (its topic
        // takes the wallet's address, which this test does not have).
        val topic = if (shielded != null) "shielded.generations" else if (dust != null) "dust.generations" else null
        val socketAddress = r.replace(Regex("^http"), "ws")
        try {
            withSocket(socketAddress) { socket ->
                if (topic == null) {
                    // Opened when the server answers the upgrade (`onOpen`): OkHttp sends no ping on demand, the iOS
                    // app's sign that the socket is open.
                    socket.opened()
                    return@withSocket
                }
                socket.send("{\"type\":\"subscribe\",\"topics\":[\"$topic\"]}")
                while (true) {
                    val text = socket.receiveText()
                    val frame = (try {
                        Json.parseToJsonElement(text)
                    } catch (e: Exception) {
                        null
                    }) as? JsonObject ?: throw Failure("answered, but not as the topics")
                    if (frame["type"].text() == "subscribed") return@withSocket
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw Failure("${parts.joinToString("; ")}; but the topics' WebSocket at $socketAddress: $e")
        }
        parts.add(if (topic == null) "the topics' WebSocket opens" else "the topics' WebSocket subscribes")
        return parts.joinToString("; ")
    }

    private class Facts {
        var chain = ""
        var genesis = ""
        var height = 0L
    }

    /** The node: its chain's name, its genesis against the one expected, and its finalized height. Nothing is submitted. */
    suspend fun node(address: String, genesis: String): String {
        val facts = withSocket(trimmingSpacesAndNewlines(address)) { socket ->
            fun call(id: Int, method: String, params: List<JsonElement> = emptyList()) {
                val body = buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", JsonArray(params))
                }
                socket.send(body.toString())
            }
            call(1, "system_chain")
            call(2, "chain_getBlockHash", listOf(JsonPrimitive(0)))
            call(3, "chain_getFinalizedHead")
            val facts = Facts()
            val answered = HashSet<Int>()
            while (!answered.containsAll(listOf(1, 2, 4))) {
                val text = socket.receiveText()
                val m = (try {
                    Json.parseToJsonElement(text)
                } catch (e: Exception) {
                    null
                }) as? JsonObject ?: throw Failure("the address answers, but not as a node")
                val id = (m["id"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: continue
                (m["error"] as? JsonObject)?.let { error ->
                    throw Failure("the node refused a call: ${error["message"].text() ?: "no reason given"}")
                }
                answered.add(id)
                when (id) {
                    1 -> facts.chain = m["result"].text() ?: "?"
                    2 -> facts.genesis = (m["result"].text() ?: "").replace("0x", "")
                    3 -> {
                        val head = m["result"].text() ?: throw Failure("the node gave no finalized head")
                        call(4, "chain_getHeader", listOf(JsonPrimitive(head)))
                    }
                    else -> {
                        val number = (m["result"] as? JsonObject)?.get("number").text()
                        facts.height = number?.replace("0x", "")?.toLongOrNull(16) ?: throw Failure("the node's header has no height")
                    }
                }
            }
            facts
        }
        return "${facts.chain}; ${sameGenesis(facts.genesis, genesis)}; finalized height ${int(facts.height)}"
    }

    /** The proof server: its version and whether it takes jobs. Nothing is proved. */
    suspend fun prover(base: String): String {
        val root = root(base)
        // The address as the proof server's client reads it (one with a control character is none).
        val prove = ProofServer.proveUrl(root) ?: throw Failure("not an HTTP address (http:// or https://)")
        val at = prove.toString().removeSuffix("/prove")
        val version = getText("$at/version", redirects = false).trim()
        if (!Regex("^\\d+\\.\\d+").containsMatchIn(version) || version.length > 40) {
            throw Failure("the address answers, but not as a proof server")
        }
        val text = try {
            getText("$at/ready", redirects = false)
        } catch (e: Failure) {
            throw Failure("version $version, but not ready: ${e.description}")
        }
        val ready = try {
            Json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw Failure("version $version, but not ready: its readiness is not JSON")
        } as? JsonObject ?: throw Failure("version $version, but not ready: its readiness is not a JSON object")
        fun count(name: String): Long = (ready[name] as? JsonPrimitive)?.longOrNull ?: 0L
        val status = (ready["status"] as? JsonPrimitive)?.content
        val state = if (status == "ok") "ready" else "status ${status ?: "not given"}"
        return "version $version; $state, ${int(count("jobsProcessing") + count("jobsPending"))} of ${int(count("jobCapacity"))} jobs in use"
    }
}
