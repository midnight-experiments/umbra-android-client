// The node's runtime metadata (`state_getMetadata`), read as far as a transaction's submission needs: the type
// registry's variants, each pallet's name, index and calls type, and the extrinsic versions the runtime takes. What the
// web wallet takes from `@polkadot-api/substrate-bindings` 0.21.2 (`decAnyMetadata`, then `unifyMetadata`) for
// `extrinsicFor` (`src/send/node.ts`), for metadata of versions 14 and 15, in the same SCALE layout
// (`dist/codecs/metadata/lookup.js`, `pallets.js`, `v14.js`, `v15.js`). A version 16 metadata, or any other, is
// refused with its version named. The Preprod node answers version 14 (2026-12-01).
//
// What is read and dropped: the docs, the storage entries, the constants, the events and errors; the rest of a version
// 15 metadata after its extrinsic (runtime APIs, outer enums, custom values) is not read at all.
// Ported from the iOS wallet's `Sources/UmbraWallet/Send/Metadata.swift`.

package umbra.wallet

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.CancellationException

/** A type of the registry, as far as `extrinsicFor` looks at it: a variant type's variants, or another kind. */
sealed class MetadataType {
    data class variant(val variants: List<MetadataVariant>) : MetadataType()

    data object other : MetadataType()
}

/** One variant of a variant type: its name, its fields' count and its index. */
data class MetadataVariant(val name: String, val fields: Int, val index: UByte)

/** A pallet: its name, its index, and the registry's type of its calls (null: no calls). */
data class MetadataPallet(val name: String, val index: UByte, val calls: Long?)

/** The metadata as far as it is read. */
data class RuntimeMetadata(
    /** 14 or 15. */
    val version: Int,
    /** The registry's types by position (`lookup[id]`, as `unifyMetadata`'s array; the registry numbers them in order). */
    val lookup: List<MetadataType>,
    val pallets: List<MetadataPallet>,
    /** The extrinsic versions the runtime takes (`unifyMetadata`'s `extrinsic.version`). */
    val extrinsicVersions: List<UByte>,
)

/** The indexes of the call a Midnight transaction travels in (Swift's `(pallet:call:)`). */
data class MidnightTransactionCall(val pallet: UByte, val call: UByte)

/** A SCALE reader over the metadata's bytes. */
internal class ScaleReader(val bytes: ByteArray, var at: Int = 0) {
    /** Texts are UTF-8, strictly: a text that is not is refused, not repaired. */
    private val utf8 = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)

    /** One byte, 0 to 255. */
    fun u8(): Int {
        if (at >= bytes.size) throw WalletError("the metadata ends at byte $at, inside a value")
        val byte = bytes[at].toInt() and 0xff
        at += 1
        return byte
    }

    fun u32(): UInt {
        val b = take(4)
        return (b[0].toUInt() and 0xffu) or ((b[1].toUInt() and 0xffu) shl 8) or ((b[2].toUInt() and 0xffu) shl 16) or
            ((b[3].toUInt() and 0xffu) shl 24)
    }

    fun take(n: Long): ByteArray {
        if (n < 0 || at + n > bytes.size) throw WalletError("the metadata ends at byte ${bytes.size}, inside a value of $n bytes at $at")
        val out = bytes.copyOfRange(at, at + n.toInt())
        at += n.toInt()
        return out
    }

    /** A SCALE compact integer that fits in 53 bits (a length or a type's number), as the bindings' `compactNumber`. */
    fun compact(): Long {
        val first = u8()
        return when (first and 3) {
            0 -> (first ushr 2).toLong()
            1 -> ((first or (u8() shl 8)) ushr 2).toLong()
            2 -> (first.toLong() or (u8().toLong() shl 8) or (u8().toLong() shl 16) or (u8().toLong() shl 24)) ushr 2
            else -> {
                val length = (first ushr 2) + 4
                val value = take(length.toLong())
                if ((7 until value.size).any { value[it] != 0.toByte() } || (value.size > 6 && (value[6].toInt() and 0xff) > 0x1f)) {
                    throw WalletError("a compact integer of the metadata is past 2^53")
                }
                var result = 0L
                for (i in 0 until minOf(7, value.size)) result = result or ((value[i].toLong() and 0xff) shl (8 * i))
                result
            }
        }
    }

    fun str(): String {
        val n = compact()
        val raw = take(n)
        return try {
            utf8.decode(ByteBuffer.wrap(raw)).toString()
        } catch (e: CharacterCodingException) {
            throw WalletError("a text of the metadata is not UTF-8")
        }
    }

    fun skipBytes() {
        take(compact())
    }

    fun <T> option(read: (ScaleReader) -> T): T? = when (val b = u8()) {
        0 -> null
        1 -> read(this)
        else -> throw WalletError("an option of the metadata starts with $b")
    }

    fun <T> vector(read: (ScaleReader) -> T): List<T> {
        val n = compact()
        val out = ArrayList<T>(minOf(n, 1L shl 16).toInt())
        for (i in 0L until n) out.add(read(this))
        return out
    }

    fun docs() {
        vector { it.str() }
    }
}

/** The fields of a composite type or a variant: their count (the names, types and docs are read and dropped). */
private fun fieldCount(r: ScaleReader): Int =
    r.vector { f ->
        f.option { it.str() }
        f.compact()
        f.option { it.str() }
        f.docs()
    }.size

/** One entry of the type registry (Swift's `(id:type:)`). */
private data class RegistryEntry(val id: Long, val type: MetadataType)

/** One entry of the type registry (`lookup.js`): its number, path, parameters, definition and docs. */
private fun registryEntry(r: ScaleReader): RegistryEntry {
    val id = r.compact()
    r.docs() // the path: a list of texts
    r.vector { p ->
        p.str()
        p.option { it.compact() }
    }
    val type: MetadataType = when (val d = r.u8()) {
        0 -> { // composite
            fieldCount(r)
            MetadataType.other
        }
        1 -> MetadataType.variant( // variant
            r.vector { v ->
                val name = v.str()
                val fields = fieldCount(v)
                val index = v.u8().toUByte()
                v.docs()
                MetadataVariant(name = name, fields = fields, index = index)
            },
        )
        2 -> { // sequence
            r.compact()
            MetadataType.other
        }
        3 -> { // array
            r.u32()
            r.compact()
            MetadataType.other
        }
        4 -> { // tuple
            r.vector { it.compact() }
            MetadataType.other
        }
        5 -> { // primitive
            val p = r.u8()
            if (p > 14) throw WalletError("a primitive type $p of the metadata is unknown")
            MetadataType.other
        }
        6 -> { // compact
            r.compact()
            MetadataType.other
        }
        7 -> { // bit sequence
            r.compact()
            r.compact()
            MetadataType.other
        }
        else -> throw WalletError("a type definition $d of the metadata is unknown")
    }
    r.docs()
    return RegistryEntry(id, type)
}

/** One pallet of a version 14 or 15 metadata (`pallets.js`: `v14Pallet`, `v15Pallet`). */
private fun pallet(r: ScaleReader, version: Int): MetadataPallet {
    val name = r.str()
    r.option { s -> // storage
        s.str()
        s.vector { e ->
            e.str()
            e.u8()
            when (val k = e.u8()) {
                0 -> e.compact()
                1 -> {
                    e.vector { h ->
                        val hasher = h.u8()
                        if (hasher > 6) throw WalletError("a storage hasher $hasher of the metadata is unknown")
                    }
                    e.compact()
                    e.compact()
                }
                else -> throw WalletError("a storage entry's kind $k of the metadata is unknown")
            }
            e.skipBytes() // the default value
            e.docs()
        }
    }
    val calls = r.option { it.compact() }
    r.option { it.compact() } // events
    r.vector { c -> // constants
        c.str()
        c.compact()
        c.skipBytes()
        c.docs()
    }
    r.option { it.compact() } // errors
    val index = r.u8().toUByte()
    if (version >= 15) r.docs()
    return MetadataPallet(name = name, index = index, calls = calls)
}

/** The metadata from `bytes` that begin with its magic number and version (`metadata.js`'s `metadata`). */
private fun metadataAt(bytes: ByteArray, from: Int): RuntimeMetadata {
    val r = ScaleReader(bytes, at = from)
    if (r.u32() != 0x6174_656du) throw WalletError("the metadata does not start with its magic number (\"meta\")")
    val version = r.u8()
    if (!(version == 14 || version == 15)) throw WalletError("the node's metadata is of version $version; this client reads versions 14 and 15")
    val entries = r.vector { registryEntry(it) }
    for ((position, entry) in entries.withIndex()) {
        if (entry.id != position.toLong()) throw WalletError("the metadata's type $position is numbered ${entry.id}")
    }
    val pallets = r.vector { pallet(it, version = version) }
    val extrinsicVersion: Int
    if (version == 14) {
        r.compact()
        extrinsicVersion = r.u8()
    } else {
        extrinsicVersion = r.u8()
        repeat(4) { r.compact() }
    }
    r.vector { s -> // signed extensions
        s.str()
        s.compact()
        s.compact()
    }
    return RuntimeMetadata(
        version = version,
        lookup = entries.map { it.type },
        pallets = pallets,
        extrinsicVersions = listOf(extrinsicVersion.toUByte()),
    )
}

/**
 * The metadata of `state_getMetadata`'s bytes, as `decAnyMetadata` reads them: the metadata itself, or wrapped as an
 * `Option<Vec<u8>>`, a `Vec<u8>`, or a compact length followed by a `Vec<u8>` (the runtime API's forms), the first
 * that reads.
 */
fun decodeMetadata(bytes: ByteArray): RuntimeMetadata {
    val errors = ArrayList<String>()
    fun attempt(start: () -> Int): RuntimeMetadata? =
        try {
            metadataAt(bytes, from = start())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors.add(errorMessage(e))
            null
        }
    attempt { 0 }?.let { return it }
    attempt {
        val r = ScaleReader(bytes)
        if (r.u8() != 1) throw WalletError("not an option")
        r.compact()
        r.at
    }?.let { return it }
    attempt {
        val r = ScaleReader(bytes)
        r.compact()
        r.at
    }?.let { return it }
    attempt {
        val r = ScaleReader(bytes)
        r.compact()
        r.compact()
        r.at
    }?.let { return it }
    throw WalletError("the node's metadata does not read: ${errors.firstOrNull() ?: ""}")
}

/**
 * The indexes of `Midnight.send_mn_transaction(bytes)`, the call a Midnight transaction travels in, from the metadata,
 * and the check that the runtime takes extrinsics of version 4; refused in the web wallet's words.
 */
fun midnightTransactionCall(metadata: RuntimeMetadata): MidnightTransactionCall {
    if (!metadata.extrinsicVersions.contains(4.toUByte())) {
        throw WalletError("the node takes extrinsics of version ${metadata.extrinsicVersions.joinToString(", ") { it.toString() }}, not 4")
    }
    val pallet = metadata.pallets.firstOrNull { it.name == "Midnight" }
    val calls = pallet?.calls
    if (pallet == null || calls == null) throw WalletError("the node's runtime has no Midnight pallet with calls")
    val variants = if (calls < metadata.lookup.size) (metadata.lookup[calls.toInt()] as? MetadataType.variant)?.variants else null
    val call = variants?.firstOrNull { it.name == "send_mn_transaction" }
    if (call == null || call.fields != 1) throw WalletError("the node's Midnight pallet has no send_mn_transaction(bytes) call")
    return MidnightTransactionCall(pallet = pallet.index, call = call.index)
}
