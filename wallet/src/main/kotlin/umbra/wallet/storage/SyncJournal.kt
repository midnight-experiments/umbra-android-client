// A store in front of the wallet's store that, while a sync runs, remembers what each key held before the sync first
// wrote or deleted it, so a sync that fails puts storage back byte for byte: all of it, or the keys of the half whose
// sync failed (the shielded and the Dust syncs run at the same time, and one's failure leaves the other's result).
// Outside a sync it only passes every call through.
// Ported from the iOS wallet's `Sources/UmbraWallet/Storage/SyncJournal.swift`.

package umbra.wallet

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class SyncJournal(val base: Storage) : Storage {
    private val lock = ReentrantLock()

    /** While recording: the bytes each key held before the sync's first write or delete of it. */
    private var held: HashMap<String, ByteArray>? = null

    /** While recording: the keys that held nothing before the sync wrote them. */
    private var absent = HashSet<String>()

    /** Starts recording. */
    internal fun begin() {
        lock.withLock {
            held = HashMap()
            absent = HashSet()
        }
    }

    /** Keeps what the sync wrote, and stops recording. */
    internal fun commit() {
        lock.withLock {
            held = null
            absent = HashSet()
        }
    }

    /**
     * Puts back the keys under `prefix` the sync wrote or deleted, and goes on recording the others: one half's sync
     * failed, the other's stands.
     */
    internal fun rollback(prefix: String) {
        val values: Map<String, ByteArray>
        val missing: Set<String>
        lock.withLock {
            values = (held ?: emptyMap()).filterKeys { it.startsWith(prefix) }
            missing = absent.filter { it.startsWith(prefix) }.toSet()
            for (key in values.keys) held?.remove(key)
            absent.removeAll(missing)
        }
        for (key in missing.sorted()) base.delete(key)
        for (key in values.keys.sorted()) base.write(key, values.getValue(key))
    }

    /** Puts back every key the sync wrote or deleted, and stops recording. */
    internal fun rollback() {
        val values: Map<String, ByteArray>
        val missing: Set<String>
        lock.withLock {
            values = held ?: emptyMap()
            missing = absent
            held = null
            absent = HashSet()
        }
        for (key in missing.sorted()) base.delete(key)
        for (key in values.keys.sorted()) base.write(key, values.getValue(key))
    }

    private fun remember(key: String) {
        val recording = lock.withLock { held != null && held!![key] == null && !absent.contains(key) }
        if (!recording) return
        val previous = base.read(key)
        lock.withLock {
            if (previous != null) held?.put(key, previous) else absent.add(key)
        }
    }

    override fun read(key: String): ByteArray? = base.read(key)

    override fun write(key: String, value: ByteArray) {
        remember(key)
        base.write(key, value)
    }

    override fun delete(key: String) {
        remember(key)
        base.delete(key)
    }

    override fun keys(prefix: String): List<String> = base.keys(prefix)
}
