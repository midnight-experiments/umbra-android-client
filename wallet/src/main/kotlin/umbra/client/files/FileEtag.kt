// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The `etag` of a public file: what the manifest names for the file and the file route sends as `ETag`. It hashes the
// file's identity with its content hash (the SHA-256 of its bytes), so a wallet holding the file from its first byte
// computes it again over its own copy, and a copy of another chain, another ledger era, another module or another file
// gives another value. Ported from UmbraDB's `src/private-sync/tables/files/etag.ts` (`docs/private-sync/common/
// public-files.md`, "The `etag`"):
//
// ```
// etag = hex( SHA-256( "umbradb-file-etag-1"      19 ASCII bytes
//                    ‖ 0x00
//                    ‖ genesis                    32 bytes
//                    ‖ era                        8 bytes, unsigned, little-endian
//                    ‖ length(module) ‖ module    unsigned LEB128, then ASCII
//                    ‖ length(name)   ‖ name      unsigned LEB128, then ASCII
//                    ‖ content hash ) )           32 bytes
// ```
//
// `era` is the manifest's `eraFirstHeight`, and 0 for a module whose manifest has none (`mod-shielded`). A length is
// unsigned LEB128, which under 128 is one byte holding the length; a name is at most 64 characters (`isName`), so each
// length is written here as that one byte. Only the content hash depends on the file's size: `ContentHash` keeps it
// running, so a wallet that appends a tail hashes the tail's bytes alone, then about a hundred bytes around the hash.
// Ported from the iOS wallet's `Sources/UmbraClient/Files/FileEtag.swift`.

package umbra.client

import java.security.MessageDigest

/** The bytes the hash begins with, before a zero byte. */
const val fileEtagDomain: String = "umbradb-file-etag-1"

/** Who a file is: what its `etag` hashes beside its content hash. */
data class FileEtagContext(
    /** The chain's genesis hash, 64 lower-case hex digits: the manifest's `genesis`. */
    val genesis: String,
    /** The manifest's `eraFirstHeight`; 0 for a module whose manifest has none. */
    val era: Long,
    /** The module's name: `mod-shielded`, `mod-dust`. */
    val module: String,
    /** The file's name, as the file route names it: `commitments`, `spends-chunks`, … */
    val name: String,
)

/**
 * A file's SHA-256 kept running: bytes appended are hashed once, and the digest so far is read without ending it.
 *
 * A value, as the Swift struct is: `append` returns the hash with the bytes appended and leaves this one as it was
 * (Swift's `hash.append(bytes)` is `hash = hash.append(bytes)`, and `var copy = hash; copy.append(tail)` is
 * `hash.append(tail)`).
 */
class ContentHash private constructor(private val hasher: MessageDigest, count: Long) {
    /** The bytes hashed so far. */
    val count: Long = count

    constructor() : this(MessageDigest.getInstance("SHA-256"), 0)

    /** The running hash of `bytes`. */
    constructor(of: ByteArray) : this(sha256Of(of), of.size.toLong())

    /** The hash with `bytes` appended at the end. */
    fun append(bytes: ByteArray): ContentHash = append(bytes, 0, bytes.size)

    /** The hash with the bytes of `bytes` from `from` up to `to` appended at the end (Swift's `append(bytes[from..<to])`). */
    fun append(bytes: ByteArray, from: Int, to: Int): ContentHash {
        require(from in 0..to && to <= bytes.size) { "a range of the bytes" }
        val next = hasher.clone() as MessageDigest
        next.update(bytes, from, to - from)
        return ContentHash(next, count + (to - from))
    }

    /** The SHA-256 of every byte appended so far; the hash goes on. */
    val digest: ByteArray get() = (hasher.clone() as MessageDigest).digest()

    private companion object {
        fun sha256Of(bytes: ByteArray): MessageDigest = MessageDigest.getInstance("SHA-256").apply { update(bytes) }
    }
}

/** A module's or a file's name: lower-case letters, digits and dashes, at most 64, not beginning with a dash. */
private fun isName(text: String): Boolean {
    val bytes = text.toByteArray(Charsets.UTF_8)
    if (bytes.isEmpty() || bytes.size > 64 || bytes[0] == '-'.code.toByte()) return false
    return bytes.all { (it >= 'a'.code.toByte() && it <= 'z'.code.toByte()) || (it >= '0'.code.toByte() && it <= '9'.code.toByte()) || it == '-'.code.toByte() }
}

/**
 * The bytes the `etag` of a file of `context` whose bytes hash to `contentHash` is the SHA-256 of. Throws a `RangeError`
 * for a context or a hash the server's function refuses.
 */
fun fileEtagInput(context: FileEtagContext, contentHash: ByteArray): ByteArray {
    if (!Bytes.isLowerHex(context.genesis, bytes = 32)) throw RangeError("a file etag's genesis is 64 lower-case hex digits")
    if (context.era < 0 || context.era > maxSafeInteger) throw RangeError("a file etag's era is a whole number, not ${context.era}")
    if (!isName(context.module)) throw RangeError("a file etag's module is lower-case letters, digits and dashes, not \"${context.module}\"")
    if (!isName(context.name)) throw RangeError("a file etag's name is lower-case letters, digits and dashes, not \"${context.name}\"")
    if (contentHash.size != 32) throw RangeError("a file's content hash is 32 bytes, got ${contentHash.size}")
    val module = Bytes.ascii(context.module)
    val name = Bytes.ascii(context.name)
    return Bytes.concat(
        listOf(
            Bytes.ascii(fileEtagDomain),
            byteArrayOf(0),
            Bytes.fromHex(context.genesis, length = 32),
            Bytes.littleEndian(context.era.toULong(), count = 8),
            byteArrayOf(module.size.toByte()),
            module,
            byteArrayOf(name.size.toByte()),
            name,
            contentHash,
        ),
    )
}

/** The `etag` of a file of `context` whose bytes hash to `contentHash`, lower-case hex. */
fun fileEtag(context: FileEtagContext, contentHash: ByteArray): String =
    Bytes.sha256Hex(fileEtagInput(context, contentHash = contentHash))

/** The `etag` of a file of `context` whose content hash runs in `hash`. */
fun fileEtag(context: FileEtagContext, hash: ContentHash): String =
    fileEtag(context, contentHash = hash.digest)

/**
 * The `etag` of a file of `context` holding `bytes` (from `from` up to `to`: the whole array by default). Call it with
 * the label, `fileEtag(context, bytes = …)`: Kotlin takes a byte array given without one as the `contentHash`.
 */
fun fileEtag(context: FileEtagContext, bytes: ByteArray, from: Int = 0, to: Int = bytes.size): String =
    fileEtag(context, contentHash = ContentHash().append(bytes, from, to).digest)

/** The `etag` of the file `name` of `module` holding `bytes`, on the chain of `genesis` in the era from `era`. */
fun fileEtag(genesis: String, era: Long, module: String, name: String, bytes: ByteArray): String =
    fileEtag(FileEtagContext(genesis = genesis, era = era, module = module, name = name), bytes = bytes)

/** The `etag` of the file `name` of `module` whose content hash runs in `hash`. */
fun fileEtag(genesis: String, era: Long, module: String, name: String, hash: ContentHash): String =
    fileEtag(FileEtagContext(genesis = genesis, era = era, module = module, name = name), hash = hash)
