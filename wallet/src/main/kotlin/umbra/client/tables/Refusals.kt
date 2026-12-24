// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The refusals of a sync module's query and masks routes: each a standard HTTP status whose JSON body says where the
// latest setup data is, `{ code, message, latest, manifest }`. Ported from UmbraDB's
// `src/private-sync/tables/refusals.ts` (the rules, the bodies and their messages, the order a height is checked in),
// with the wallet's reading of an answer that refuses (`RouteAnswerError`, from the web wallet's `src/net/http.ts`).
//
// | Order | Status | `code` | Kind | Header | When |
// |---|---|---|---|---|---|
// | 1 | 503 | `not-ready` | `unavailable` | `Retry-After` | No height published since the server started |
// | 2 | 410 | `chain-changed` | `failed-precondition` | | The request names another genesis |
// | 3 | 410 | `era-changed` | `failed-precondition` | | `mod-dust` only: the height is below the era's first |
// | 4 | 410 | `height-gone` | `out-of-range` | | The height is below the window's oldest |
// | 5 | 409 | `height-ahead` | `unavailable` | `Retry-After` | The height is above the latest |
// | 6 | 404 | `not-found` | `not-found` | | A name, table or block the module does not serve at that height |
// | 7 | 400 | `bad-call` | `invalid-argument` | | Counts or a body that are not a call at that height |
// | 8 | 503 | `server-busy` | `unavailable` | `Retry-After` | A call at any height, while the server makes as many answers as it takes at a time |
// | 9 | 503 | `height-busy` | `unavailable` | `Retry-After` | A call at an older height whose tables must be prepared again, while the server prepares as many as it does at a time |
//
// `not-found` is answered in the core's own envelope `{ "error": { "code", "message" } }`, so its refusal has no body.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Refusals.swift`.

package umbra.client

import java.text.BreakIterator

/** The refusals' codes. */
enum class RouteRefusalCode(val rawValue: String) {
    notReady("not-ready"),
    chainChanged("chain-changed"),
    eraChanged("era-changed"),
    heightGone("height-gone"),
    heightAhead("height-ahead"),
    notFound("not-found"),
    badCall("bad-call"),
    serverBusy("server-busy"),
    heightBusy("height-busy"),
    ;

    companion object {
        /** Every code, in order (Swift's `allCases`). */
        val allCases: List<RouteRefusalCode> get() = enumValues<RouteRefusalCode>().toList()

        /** The code of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): RouteRefusalCode? = enumValues<RouteRefusalCode>().firstOrNull { it.rawValue == rawValue }
    }
}

/** The core's `RouteError` kind of each refusal: what a transport other than HTTP writes. */
enum class RouteRefusalKind(val rawValue: String) {
    unavailable("unavailable"),
    failedPrecondition("failed-precondition"),
    outOfRange("out-of-range"),
    invalidArgument("invalid-argument"),
    notFound("not-found"),
    ;

    companion object {
        /** The kind of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): RouteRefusalKind? = enumValues<RouteRefusalKind>().firstOrNull { it.rawValue == rawValue }
    }
}

/** One refusal's status, kind and header, as data. */
data class RouteRefusalRule(
    val code: RouteRefusalCode,
    val status: Int,
    val kind: RouteRefusalKind,
    /** The header it carries besides the core's: `retry-after`, or none. */
    val header: String?,
    /** Whether its body is the refusals' JSON body; `not-found` is answered in the core's envelope. */
    val body: Boolean,
)

/** Every refusal, in the order a request is checked. */
val routeRefusals: List<RouteRefusalRule> = listOf(
    RouteRefusalRule(code = RouteRefusalCode.notReady, status = 503, kind = RouteRefusalKind.unavailable, header = "retry-after", body = true),
    RouteRefusalRule(code = RouteRefusalCode.chainChanged, status = 410, kind = RouteRefusalKind.failedPrecondition, header = null, body = true),
    RouteRefusalRule(code = RouteRefusalCode.eraChanged, status = 410, kind = RouteRefusalKind.failedPrecondition, header = null, body = true),
    RouteRefusalRule(code = RouteRefusalCode.heightGone, status = 410, kind = RouteRefusalKind.outOfRange, header = null, body = true),
    RouteRefusalRule(code = RouteRefusalCode.heightAhead, status = 409, kind = RouteRefusalKind.unavailable, header = "retry-after", body = true),
    RouteRefusalRule(code = RouteRefusalCode.notFound, status = 404, kind = RouteRefusalKind.notFound, header = null, body = false),
    RouteRefusalRule(code = RouteRefusalCode.badCall, status = 400, kind = RouteRefusalKind.invalidArgument, header = null, body = true),
    RouteRefusalRule(code = RouteRefusalCode.serverBusy, status = 503, kind = RouteRefusalKind.unavailable, header = "retry-after", body = true),
    RouteRefusalRule(code = RouteRefusalCode.heightBusy, status = 503, kind = RouteRefusalKind.unavailable, header = "retry-after", body = true),
)

/** The rule of a refusal's code. */
fun refusalRule(code: RouteRefusalCode): RouteRefusalRule = routeRefusals.first { it.code == code }

/** The JSON body of a refusal. */
data class RouteRefusalBody(
    val code: RouteRefusalCode,
    val message: String,
    /** The newest height served; null before the first height is published. */
    val latest: Long?,
    /** The route of the manifest to read, with the module's prefix. */
    val manifest: String,
) {
    /** The body as the server writes it: `{ code, message, latest, manifest }` in that order. */
    val json: JSONValue
        get() = JSONValue.`object`(
            listOf(
                "code" to JSONValue.string(code.rawValue), "message" to JSONValue.string(message),
                "latest" to (latest?.let { JSONValue.number(JSONNumber(it)) } ?: JSONValue.`null`), "manifest" to JSONValue.string(manifest),
            ),
        )
}

/** A refusal: what an HTTP answer carries, and the kind another transport writes. */
data class RouteRefusal(
    val status: Int,
    val code: RouteRefusalCode,
    val kind: RouteRefusalKind,
    val message: String,
    /** Headers besides the core's, names in lowercase: `retry-after` for `not-ready` and `height-ahead`. */
    val headers: Map<String, String>,
    /** The JSON body; null for `not-found`, which the core answers in its own envelope. */
    val body: RouteRefusalBody?,
)

/** A refusal thrown by `resolveHeight`. */
class RouteRefused(val refusal: RouteRefusal) : Exception(refusal.message) {
    val description: String get() = refusal.message

    override fun toString(): String = description

    override fun equals(other: Any?): Boolean = other is RouteRefused && refusal == other.refusal

    override fun hashCode(): Int = refusal.hashCode()
}

/**
 * What a sync module serves at one moment: the module, its genesis, the window of heights published since the server
 * started (`oldest` to `latest`, both null before the first), the Dust era's first height, and each height's manifest.
 */
class ServedState(
    val module: SyncModule,
    /** The chain's genesis hash: 64 lower-case hex digits. */
    val genesis: String,
    /** The newest height published; null until the first height is published since a start. */
    val latest: Long?,
    /** The oldest height of the window; null with `latest`. */
    val oldest: Long?,
    /** `mod-dust`: the first height of the ledger era served. */
    val eraFirstHeight: Long?,
    /** The route prefix of the module, its area: `/shielded`. */
    val prefix: String,
    manifests: Map<Long, Manifest> = emptyMap(),
) {
    private val manifests: Map<Long, Manifest> = manifests.toMap()

    /** The manifest of a height of the window; null for one outside it. */
    fun manifest(height: Long): Manifest? = manifests[height]

    /** The route of a height's manifest with the module's prefix, or of the latest without one. */
    fun manifestRoute(height: Long? = null): String = height?.let { "$prefix/$it/manifest" } ?: "$prefix/manifest"
}

/** Whole seconds a client waits before asking again, sent as `Retry-After`. */
data class RetryAfter(
    /** After `409 height-ahead`; 2 by default. */
    val heightAhead: Long = 2,
    /** After `503 not-ready`; 5 by default. */
    val notReady: Long = 5,
)

/**
 * What a route does not serve at the height: a name with no table, a table, or a column block. (A sealed class of
 * objects, not an enum: an enum entry may not be called `name`.)
 */
sealed class NotServed {
    object name : NotServed()

    object table : NotServed()

    object block : NotServed()
}

private fun latestOf(state: ServedState): Long =
    state.latest ?: throw Failure("${state.module.rawValue} has no height published: only not-ready can be answered")

private fun refusal(code: RouteRefusalCode, state: ServedState, message: String, headers: Map<String, String> = emptyMap()): RouteRefusal {
    val rule = refusalRule(code)
    val body = if (rule.body) {
        RouteRefusalBody(code = code, message = message, latest = state.latest, manifest = state.manifestRoute(state.latest))
    } else {
        null
    }
    return RouteRefusal(status = rule.status, code = code, kind = rule.kind, message = message, headers = headers, body = body)
}

/** `503 not-ready`: no height is published since the server started. */
fun notReady(state: ServedState, retry: RetryAfter = RetryAfter()): RouteRefusal {
    checkCount(retry.notReady, "the Retry-After of not-ready")
    return refusal(
        RouteRefusalCode.notReady, state, "no height is published yet since the server started: ask again later",
        mapOf("retry-after" to retry.notReady.toString()),
    )
}

/** `410 chain-changed`: the request names another genesis than the server's chain. */
fun chainChanged(state: ServedState): RouteRefusal {
    val latest = latestOf(state)
    return refusal(
        RouteRefusalCode.chainChanged, state, "this server serves another chain: drop every file and sync again from the manifest of height $latest",
    )
}

/** `410 era-changed`: a `mod-dust` height below the first height of the ledger era served. */
fun eraChanged(state: ServedState): RouteRefusal {
    val latest = latestOf(state)
    val era = state.eraFirstHeight?.toString() ?: "undefined"
    return refusal(
        RouteRefusalCode.eraChanged, state,
        "the height is before the ledger era this server serves, which starts at $era: drop the Dust files and sync again from the manifest of height $latest",
    )
}

/** `410 height-gone`: the height is below the window's oldest. */
fun heightGone(state: ServedState): RouteRefusal {
    val latest = latestOf(state)
    val oldest = state.oldest?.toString() ?: "undefined"
    return refusal(
        RouteRefusalCode.heightGone, state,
        "the height has left this server's window, $oldest to $latest: read the manifest of height $latest and ask again",
    )
}

/** `409 height-ahead`: the height is above the latest. */
fun heightAhead(state: ServedState, retry: RetryAfter = RetryAfter()): RouteRefusal {
    val latest = latestOf(state)
    checkCount(retry.heightAhead, "the Retry-After of height-ahead")
    return refusal(
        RouteRefusalCode.heightAhead, state, "the height is not served yet; the latest is $latest: ask again later",
        mapOf("retry-after" to retry.heightAhead.toString()),
    )
}

/**
 * `400 bad-call`: a call that is not one of the name at the height (`layout`, the full call's, given: the message
 * states the height's calls, never what was sent), or one holding a request the scheme refuses.
 */
fun badCall(state: ServedState, layout: CallLayout? = null): RouteRefusal {
    val latest = latestOf(state)
    val why = if (layout != null) {
        val tables = "${layout.tables} table${if (layout.tables == 1L) "" else "s"}"
        "the body is not a call of this name at this height: requests of ${layout.requestBytes} bytes, ${layout.requestsPerTable} to each of its $tables in the full call (${layout.requestsPerTable * layout.tables * layout.requestBytes} bytes), or in a short call as many as its counts name, from 0 to ${layout.requestsPerTable} a table and one at least"
    } else {
        "a request of the call is not one the scheme answers at this height"
    }
    return refusal(RouteRefusalCode.badCall, state, "$why; the latest height is $latest")
}

/** `404 not-found`, in the core's envelope: a name, table or block the module does not serve at the height. */
fun notFound(state: ServedState, what: NotServed): RouteRefusal {
    val message = when (what) {
        NotServed.name -> "this module serves no table of that name at this height"
        NotServed.table -> "that name has no such table at this height"
        NotServed.block -> "that table serves no such column block at this height"
    }
    return refusal(RouteRefusalCode.notFound, state, message)
}

/**
 * The manifest of the height asked, or a `RouteRefused` with the first refusal that holds, in the order of the table
 * above. `genesis` is the one a query or masks request names (null for a manifest read).
 */
fun resolveHeight(state: ServedState, height: Long, genesis: String? = null, retry: RetryAfter = RetryAfter()): Manifest {
    checkCount(height, "a height")
    val latest = state.latest ?: throw RouteRefused(refusal = notReady(state, retry = retry))
    if (genesis != null && genesis != state.genesis) throw RouteRefused(refusal = chainChanged(state))
    val era = state.eraFirstHeight
    if (state.module == SyncModule.dust && era != null && height < era) throw RouteRefused(refusal = eraChanged(state))
    if (height < (state.oldest ?: latest)) throw RouteRefused(refusal = heightGone(state))
    if (height > latest) throw RouteRefused(refusal = heightAhead(state, retry = retry))
    val manifest = state.manifest(height)
    if (manifest == null || manifest.height != height || manifest.module != state.module) {
        throw Failure(
            "${state.module.rawValue} has no manifest of height $height, inside its window ${state.oldest?.toString() ?: "undefined"} to $latest",
        )
    }
    return manifest
}

/**
 * A state of the manifests of a window: `latest` and `oldest` their highest and lowest heights. Throws a `RangeError`
 * for a manifest of another module or genesis, two of one height, or one that splits a name into more tables than
 * `maxTables`.
 */
fun servedState(
    module: SyncModule,
    genesis: String,
    prefix: String,
    manifests: List<Manifest>,
    eraFirstHeight: Long? = null,
    maxTables: Long = maxCallTables,
): ServedState {
    checkCount(maxTables, "the most tables", min = 1)
    val byHeight = HashMap<Long, Manifest>()
    for (m in manifests) {
        if (m.module != module) throw RangeError("a manifest of ${m.module.rawValue} is not one of ${module.rawValue}")
        if (m.genesis != genesis) throw RangeError("the manifest of height ${m.height} is of another genesis")
        if (byHeight[m.height] != null) throw RangeError("two manifests of height ${m.height}")
        for (name in m.queryNames) {
            val tables = m.tablesOf(name).tables
            if (tables > maxTables) {
                throw RangeError(
                    "the manifest of height ${m.height} splits $name into $tables tables, more than the $maxTables its query route is declared for",
                )
            }
        }
        byHeight[m.height] = m
    }
    val latest = byHeight.keys.maxOrNull()
    val oldest = byHeight.keys.minOrNull()
    val era = eraFirstHeight ?: latest?.let { byHeight[it]?.eraFirstHeight }
    return ServedState(
        module = module, genesis = genesis, latest = latest, oldest = oldest, eraFirstHeight = if (module == SyncModule.dust) era else null,
        prefix = prefix, manifests = byHeight,
    )
}

/** A window of heights, `oldest` to `latest` (Swift's `(oldest:latest:)`). */
data class Window(val oldest: Long, val latest: Long)

/**
 * The window of a sync module's heights: every height published since the server started (`first`), up to the last
 * `heights` (the latest and the ones before it). Ported from `src/private-sync/tables/follow/window.ts`.
 */
fun windowOf(first: Long, latest: Long, heights: Long): Window = Window(oldest = maxOf(first, latest - heights + 1), latest = latest)

/** The heights a server keeps in its window unless told otherwise: 20. */
const val defaultWindowHeights: Long = 20

// MARK: - The wallet's reading of a refusal

/**
 * An answer of a sync module that is not what the wallet asked for, as the wallet reads it: a refusal with the body
 * above, an error in the core's envelope `{ "error": { "code", "message" } }`, or an answer it cannot read.
 */
sealed class RouteAnswerError(text: String) : Exception(text) {
    /**
     * `{ code, message, latest, manifest }` with its status, and the `Retry-After` seconds when the answer gives a
     * number above 0.
     */
    data class refusal(
        val status: Int,
        val code: String,
        override val message: String,
        val latest: Long?,
        val manifest: String?,
        val retryAfterSeconds: Double?,
    ) : RouteAnswerError("$status $code: $message") {
        override fun toString(): String = description
    }

    /** An error of UmbraDB's own, or an answer the wallet cannot read (`unreadable`). */
    data class server(val status: Int, val code: String, override val message: String) : RouteAnswerError("$status $code: $message") {
        override fun toString(): String = description
    }

    /** The refusal's code as one of the routes', when it is one. */
    val refusalCode: RouteRefusalCode?
        get() = if (this is refusal) RouteRefusalCode.fromRawValue(code) else null

    val description: String
        get() = when (this) {
            is refusal -> "$status $code: $message"
            is server -> "$status $code: $message"
        }

    companion object {
        /** Reads an answer's status, its `Retry-After` header (when it has one) and its body; `what` names the request. */
        fun read(status: Int, retryAfter: String?, body: ByteArray, what: String): RouteAnswerError {
            val text = String(body, Charsets.UTF_8)
            val json = runCatching { JSON.value(text) }.getOrNull()
                ?: return server(status = status, code = "unreadable", message = "$what: ${prefixCharacters(text, 200)}")
            val code = json["code"]?.string
            if (code != null) {
                val retry = retryAfter?.let { swiftDouble(trimmingWhitespaces(it)) }
                val seconds = retry?.let { if (it.isFinite() && it > 0) it else null }
                return refusal(
                    status = status, code = code, message = json["message"]?.string ?: "", latest = json["latest"]?.int,
                    manifest = json["manifest"]?.string, retryAfterSeconds = seconds,
                )
            }
            val error = json["error"]
            val errorCode = error?.get("code")?.string ?: "unknown"
            val message = error?.get("message")?.string ?: prefixCharacters(text, 200)
            return server(status = status, code = errorCode, message = "$what: $message")
        }
    }
}

/** The first `count` characters of `text`, a character being a grapheme cluster as Swift's `String.prefix` counts them. */
internal fun prefixCharacters(text: String, count: Int): String {
    val characters = BreakIterator.getCharacterInstance()
    characters.setText(text)
    var end = 0
    for (i in 0 until count) {
        val next = characters.next()
        if (next == BreakIterator.DONE) return text
        end = next
    }
    return text.substring(0, end)
}
