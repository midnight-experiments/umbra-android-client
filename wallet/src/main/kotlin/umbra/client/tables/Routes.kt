// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// A sync module's routes as a wallet names them: the manifests, the files, the masks route and the query route, and
// the checks the server makes of a route's parameters. Ported from UmbraDB's `src/private-sync/tables/routes.ts` (the
// routes' inputs; the handlers are the server's) and the paths of the web wallet's `src/net/http.ts`.
//
// A module's routes are served under its area (`SyncModule.area`): `/shielded/…` for `mod-shielded`, `/dust/…` for
// `mod-dust`. The module's name is not part of a path.
//
// - `GET /<area>/manifest`, `GET /<area>/<height>/manifest[?genesis=…]`: the latest manifest, one of the window.
// - `GET /<area>/<height>/file/<name>`, by `Range`: a public file as it was published at a height of the window, read
//   by its tail (`bytes=<held>-`, no precondition) or by a closed range (`common/public-files.md`, "Every file at one
//   height"). `GET /<area>/file/<name>` is the file at the latest height: a wallet asks it only for the server's
//   height, from a range no file reaches.
// - `POST /<area>/<height>/query/<name>?genesis=…[&counts=…]`: one call, full or short; the answer is the call's
//   answers, `application/octet-stream`.
// - `GET /<area>/<height>/masks/<name>/<table>/<block>?genesis=…`: one column block's masks at that height.
// - Both the query and the masks route require `genesis`, the genesis the wallet's files are of.
// - `GET /chain/parameters`: the ledger parameters, of the chain area.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Routes.swift`.

package umbra.client

/** The type of every answer of the query and masks routes, and of a call's body. */
const val octetStream: String = "application/octet-stream"

/** The most bytes a file route of a sync module answers at once (`FILE_READ_BYTES`). */
const val fileReadBytes: Long = 8L * 1024 * 1024

/** The routes of one sync module, as paths after the server's address (no leading slash), under the module's area. */
object ModuleRoutes {
    /** The latest manifest: never read by an update or a sync (their manifest is of the height their files are at). */
    fun latestManifest(module: SyncModule): String = "${module.area}/manifest"

    /** The manifest of a height of the window; `genesis` when the wallet knows it. */
    fun manifest(module: SyncModule, height: Long, genesis: String? = null): String =
        "${module.area}/$height/manifest" + (genesis?.let { "?genesis=$it" } ?: "")

    /** A public file, read by `Range`: as of `height` when given, else at the latest height. */
    fun file(module: SyncModule, name: String, height: Long? = null): String =
        height?.let { "${module.area}/$it/file/$name" } ?: "${module.area}/file/$name"

    /** A range no file reaches (2^50 bytes on): what the latest file route answers `416` to, with the server's height. */
    val beyondEveryFile: String = "bytes=${1L shl 50}-"

    /** One column block's masks at a height. */
    fun masks(module: SyncModule, height: Long, name: String, table: Long, block: Long, genesis: String): String =
        "${module.area}/${maskRoute(height = height, name = name, table = table, block = block)}?genesis=$genesis"

    /** A call to a name's tables at a height; a short call names its `counts` (`countsParameter`). */
    fun query(module: SyncModule, height: Long, name: String, genesis: String, counts: String? = null): String =
        "${module.area}/$height/query/$name?genesis=$genesis" + (counts?.let { "&counts=$it" } ?: "")

    /** The ledger parameters route, `GET /chain/parameters` (`common/parameters.md`). */
    const val parameters: String = "chain/parameters"

    /** The `Range` header of bytes [start, end). */
    fun range(bytes: LongRange): String = "bytes=${bytes.lowerBound}-${bytes.upperBound - 1}"

    /** The `Range` header of the bytes from `start` to the file's end: a tail read (Swift's `range(from:)`). */
    fun range(from: Long): String = "bytes=$from-"

    /** The `If-Match` header of an etag. */
    fun ifMatch(etag: String): String = "\"$etag\""
}

// A `Content-Range` header of a byte range (RFC 9110, 14.4): `bytes <first>-<last>/<size>` on a `206`, or
// `bytes */<size>` on a `416`. The size is null when the server wrote `*` (unknown). (Line comments: the text holds the
// sequence that ends a KDoc comment.)
data class ContentRange(
    // The first and last byte the answer holds; null for `bytes */<size>`.
    val first: Long?,
    val last: Long?,
    val size: Long?,
) {
    companion object {
        /**
         * Reads a header's value; null for one that is not a byte range of this form (Swift's failable
         * `init?(_ text:)`, called the same way: `ContentRange(header)`).
         */
        operator fun invoke(text: String?): ContentRange? {
            if (text == null) return null
            val value = trimmingWhitespaces(text)
            if (!value.lowercase().startsWith("bytes ")) return null
            val rest = trimmingWhitespaces(value.substring("bytes ".length))
            val parts = rest.split("/")
            if (parts.size != 2) return null
            fun number(s: String): Long? {
                if (s.isEmpty() || s.toByteArray(Charsets.UTF_8).size > 16 || !s.all { it in '0'..'9' }) return null
                return s.toLong()
            }
            val size: Long?
            if (parts[1] == "*") {
                size = null
            } else {
                size = number(parts[1]) ?: return null
            }
            if (parts[0] == "*") {
                if (size == null) return null
                return ContentRange(first = null, last = null, size = size)
            }
            val ends = parts[0].split("-")
            if (ends.size != 2) return null
            val a = number(ends[0]) ?: return null
            val b = number(ends[1]) ?: return null
            if (a > b) return null
            if (size != null && b >= size) return null
            return ContentRange(first = a, last = b, size = size)
        }
    }
}

/**
 * The opaque tag of a strong `ETag` header, without its quotes; null for no header, a weak tag (`W/"…"`), which a
 * file's `etag` never is, or a value that is not one tag (a quote inside: `"a", "b"`; spec 00105, C1).
 */
fun entityTag(header: String?): String? {
    if (header == null) return null
    val value = trimmingWhitespaces(header)
    if (value.length < 2 || !value.startsWith("\"") || !value.endsWith("\"")) return null
    val tag = value.substring(1, value.length - 1)
    return if (tag.contains('"')) null else tag
}

/** The inputs of the query and masks routes, checked as the server's schema checks them. */
object RouteInput {
    /** Why a `genesis` parameter is refused (64 lower-case hex digits), or null. */
    fun genesisProblem(genesis: String): String? = if (Bytes.isLowerHex(genesis, bytes = 32)) null else "64 lower-case hex digits"

    /** Why a name is refused (1 to 64 characters), or null. */
    fun nameProblem(name: String): String? = if (name.length in 1..64) null else "a name of 1 to 64 characters"

    /**
     * The counts a short call's `counts` parameter names: whole numbers without leading zeros, at most 9 digits each,
     * between commas, at most 64 of them and 512 characters; null for a text the route refuses.
     */
    fun counts(text: String): List<Long>? {
        if (text.toByteArray(Charsets.UTF_8).size > 512) return null
        val parts = text.split(",")
        if (parts.size !in 1..64) return null
        val counts = mutableListOf<Long>()
        for (part in parts) {
            val digits = part.toByteArray(Charsets.UTF_8)
            if (digits.size !in 1..9 || !digits.all { it >= '0'.code.toByte() && it <= '9'.code.toByte() } ||
                (digits.size != 1 && digits[0] == '0'.code.toByte())
            ) {
                return null
            }
            counts.add(part.toLong())
        }
        return counts.toList()
    }
}
