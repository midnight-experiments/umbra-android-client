// Where a wallet keeps what it synced, between sessions: a flat store of named byte values. On the device the values are
// files under one folder the app gives, which the app keeps out of device backups (`FileStorage`); tests and the command
// line's default run use a store in memory (`MemoryStorage`). Ported from the web wallet's `src/storage/`.
//
// Nothing secret is stored: no mnemonic, seed or secret key. What is stored is the public files (as files), the masks,
// and the wallet's state (what the sync found: coins, records, positions), one state file a wallet, under a prefix made
// from the wallet identifier (a digest of its public keys) and the server.
// Ported from the iOS wallet's `Sources/UmbraWallet/Storage/Storage.swift`.

package umbra.wallet

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A flat store of named values. A key is a path of names joined by `/`, none empty, `.` or `..`. A value read is the
 * reader's own: changing it changes nothing stored.
 */
interface Storage {
    fun read(key: String): ByteArray?
    fun write(key: String, value: ByteArray)
    fun delete(key: String)

    /** Every key that starts with `prefix`, sorted. */
    fun keys(prefix: String): List<String>
}

/** Refuses a key with an empty part, `.` or `..`. */
internal fun checkStorageKey(key: String) {
    val parts = key.split("/")
    if (parts.isEmpty() || parts.any { it.isEmpty() || it == "." || it == ".." }) throw WalletError("not a storage key: $key")
}

/** A store in memory: tests, and a command-line run that keeps nothing. */
class MemoryStorage : Storage {
    private val values = HashMap<String, ByteArray>()
    private val lock = ReentrantLock()

    override fun read(key: String): ByteArray? = lock.withLock { values[key]?.copyOf() }

    override fun write(key: String, value: ByteArray) {
        checkStorageKey(key)
        val copy = value.copyOf()
        lock.withLock { values[key] = copy }
    }

    override fun delete(key: String) {
        lock.withLock { values.remove(key) }
    }

    override fun keys(prefix: String): List<String> = lock.withLock { values.keys.filter { it.startsWith(prefix) }.sorted() }
}

/**
 * A store of files under `root`: a key `a/b/c` is the file `<root>/a/b/c`. Each value is written whole, atomically.
 * The app gives a root it keeps out of device backups (a folder under its no-backup files folder, `UmbraWallet/`).
 */
class FileStorage(val root: File) : Storage {
    init {
        Files.createDirectories(root.toPath())
    }

    private fun file(key: String): File {
        checkStorageKey(key)
        return key.split("/").fold(root) { folder, name -> File(folder, name) }
    }

    override fun read(key: String): ByteArray? {
        val file = file(key)
        if (!file.exists()) return null
        return file.readBytes()
    }

    override fun write(key: String, value: ByteArray) {
        val file = file(key)
        Files.createDirectories(file.absoluteFile.parentFile!!.toPath())
        writeAtomically(file, value)
    }

    override fun delete(key: String) {
        val file = file(key)
        if (file.exists()) remove(file)
    }

    /** Removes the folder of the keys under `key/`, with whatever it still holds; nothing when there is none. */
    fun deleteFolder(key: String) {
        val folder = file(key)
        if (folder.exists()) remove(folder)
    }

    override fun keys(prefix: String): List<String> {
        if (!root.isDirectory) return emptyList()
        return root.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(root).invariantSeparatorsPath }
            .filter { it.startsWith(prefix) }
            .toList()
            .sorted()
    }

    private fun remove(file: File) {
        if (!file.deleteRecursively()) throw IOException("could not remove ${file.path}")
    }
}

/**
 * Writes `bytes` under a temporary name beside `file`, then moves it into place in one step (Foundation's `.atomic`
 * write): a reader finds the whole old value or the whole new one.
 */
internal fun writeAtomically(file: File, bytes: ByteArray) {
    val temporary = File.createTempFile(".${file.name}.", ".tmp", file.absoluteFile.parentFile!!)
    try {
        temporary.writeBytes(bytes)
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
