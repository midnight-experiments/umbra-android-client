// A public file read by its tail as of the update's target height T and checked against the `ETag` of the answer that
// reached its end, T's (UmbraDB's `docs/private-sync/common/public-files.md`, "Every file at one height", "Reading a
// file's tail" and "Checking a copy against the `ETag`"):
//
// - A copy held from the file's first byte has its content hash kept running beside it (`RunningHash`), so a tail costs
//   a hash of its own bytes; the hash is rebuilt from the stored copy once a session, at its first check.
// - After the answer that reaches the file's end, or a `416` of the size held, the wallet computes the file's `etag`
//   over its copy and the tail (the chain's genesis and the ledger era of the first manifest it read, the module, the
//   name) and compares it with the answer's `ETag`.
// - Equal: the tail is appended. Different: nothing is appended and the copy is kept; the manifest of T says whether
//   the chain or the era changed (the update starts again, as at a refusal), else the file is read whole again as of T
//   and must hash to its own answer's `ETag`, and it takes the copy's place.
// - A `416` of a size below the bytes held: the manifest of T, as above; if neither changed, the copy is not the file
//   and nothing new is read.
// - A copy held from a date's pointer, not from byte 0, is not checked; nor is any copy before the wallet knows its
//   chain (a first sync: its update's manifest gives the genesis and era, and the files are checked against it).
// Ported from the iOS wallet's Sources/UmbraWallet/Sync/FileCheck.swift.

package umbra.wallet

import umbra.client.ContentHash
import umbra.client.FileEtagContext
import umbra.client.Manifest
import umbra.client.fileEtag

/**
 * A copy's content hash kept running: the bytes appended since the last digest are hashed, and the digest is read
 * without ending the hash. The Swift's is a struct, copied on assignment: `copy()` gives an independent one.
 */
class RunningHash private constructor(private var hash: ContentHash) {
    constructor() : this(ContentHash())

    /** Bytes hashed so far. */
    val count: Long get() = hash.count

    /** An independent copy (the Swift struct's assignment). */
    fun copy(): RunningHash = RunningHash(hash)

    /**
     * The SHA-256 of `bytes[0..<end]` followed by `tail`. The running hash is caught up to `end` (bytes before it never
     * change: an append-only copy, or the spend file's full chunks); one past `end` (a copy put back or read again) is
     * hashed again from the start. `tail` is hashed on a copy of the state.
     */
    fun digest(bytes: ByteArray, upTo: Long, then: ByteArray): ByteArray {
        if (hash.count > upTo) hash = ContentHash()
        if (hash.count < upTo) hash = hash.append(bytes, hash.count.toInt(), upTo.toInt())
        return hash.append(then).digest
    }

    /** The SHA-256 of `bytes`, all of which are hashed into the running hash. */
    fun digest(bytes: ByteArray): ByteArray = digest(bytes, upTo = bytes.size.toLong(), then = ByteArray(0))
}

/** What a checked tail read did. */
class TailRead(
    val kind: Kind,
    val bytes: ByteArray,
    /** The copy's running hash, caught up to what it held. */
    val hash: RunningHash,
    /** The answer's `ETag`, when the read checked it. */
    val etag: String?,
    /** Whether the copy and the tail were compared with the answer's `ETag` and found equal. */
    val checked: Boolean,
    /** For the sync's note: what the check found. */
    val word: String,
) {
    enum class Kind {
        /** Append `bytes` (none when nothing is new). */
        append,

        /** The copy did not hash to the answer's `ETag` and the file was read whole again: `bytes` take its place. */
        replace,

        /** The server's file is shorter than the copy (a server behind another): nothing is appended. */
        behind,
    }
}

/**
 * Reads the tail of `file/<name>` as of `height` (the latest state when null) after a copy of `held` bytes that begins at
 * the file's byte `heldFrom`, in entries of `align` bytes, and checks it when `context` is given (a copy held from byte
 * 0, of a chain the wallet knows). `identity` reads the manifest of that height and throws `SyncRestart` when its chain
 * or era is not the wallet's; it is called only on a difference or a file shorter than held. Nothing of the wallet is
 * changed: the caller applies what the result says.
 */
suspend fun readTail(
    client: ModuleClient,
    name: String,
    held: ByteArray,
    heldFrom: Long = 0,
    align: Int,
    context: FileEtagContext?,
    hash: RunningHash,
    height: Long? = null,
    unchecked: String = "held from a date",
    identity: suspend () -> Unit,
): TailRead {
    val hash = hash.copy()
    val tail: FileTail
    try {
        tail = client.fileTail(name, from = heldFrom + held.size, align = align.toLong(), height = height)
    } catch (error: FileShorterThanHeld) {
        identity()
        return TailRead(
            kind = TailRead.Kind.behind, bytes = ByteArray(0), hash = hash, etag = null, checked = false,
            word = "$name not read: the server's file is ${error.size} bytes, fewer than held",
        )
    }
    if (context == null) {
        return TailRead(kind = TailRead.Kind.append, bytes = tail.bytes, hash = hash, etag = tail.etag, checked = false, word = "$name not checked ($unchecked)")
    }
    val etag = tail.etag
        ?: return TailRead(kind = TailRead.Kind.append, bytes = tail.bytes, hash = hash, etag = null, checked = false, word = "$name not checked (no ETag)")
    if (fileEtag(context, contentHash = hash.digest(held, upTo = held.size.toLong(), then = tail.bytes)) == etag) {
        return TailRead(kind = TailRead.Kind.append, bytes = tail.bytes, hash = hash, etag = etag, checked = true, word = name)
    }
    // A difference: nothing is appended. Another chain or era starts the sync again; else the file is read whole again.
    identity()
    val whole = client.fileTail(name, from = 0, align = align.toLong(), height = height)
    val wholeEtag = whole.etag
    if (wholeEtag == null || fileEtag(context, bytes = whole.bytes) != wholeEtag) {
        throw WalletError("file/$name read whole does not hash to its ETag")
    }
    if (whole.bytes.size < held.size) {
        throw WalletError("file/$name read whole is ${whole.bytes.size} bytes, fewer than the ${held.size} the wallet held")
    }
    val fresh = RunningHash()
    fresh.digest(whole.bytes)
    return TailRead(
        kind = TailRead.Kind.replace, bytes = whole.bytes, hash = fresh, etag = wholeEtag, checked = true,
        word = "$name read whole again (the copy did not hash to the ETag)",
    )
}

/** `readTail` when `read`, else null: a file an update reads only when the server serves it. */
suspend fun readTailIf(
    read: Boolean,
    client: ModuleClient,
    name: String,
    held: ByteArray,
    heldFrom: Long = 0,
    align: Int,
    context: FileEtagContext?,
    hash: RunningHash,
    height: Long? = null,
    unchecked: String = "held from a date",
    identity: suspend () -> Unit,
): TailRead? {
    if (!read) return null
    return readTail(
        client, name, held = held, heldFrom = heldFrom, align = align, context = context, hash = hash, height = height,
        unchecked = unchecked, identity = identity,
    )
}

/**
 * Checks a copy held from byte 0 against the `etag` the manifest of its height names, with its running hash: the
 * files an update read as of T, against the manifest of T. Throws on a difference; returns the name for the note.
 * `hash` is the caller's own (the Swift's `inout`): it is caught up to `bytes`.
 */
internal fun checkAgainstManifest(name: String, bytes: ByteArray, context: FileEtagContext, hash: RunningHash, manifest: Manifest): String {
    val etag = manifest.names[name]?.etag ?: throw WalletError("the manifest of height ${manifest.height} names no etag of $name")
    val computed = fileEtag(context, contentHash = hash.digest(bytes))
    if (computed != etag) {
        throw WalletError("file/$name as held at height ${manifest.height} does not hash to the etag of its manifest ($computed against $etag)")
    }
    return name
}
