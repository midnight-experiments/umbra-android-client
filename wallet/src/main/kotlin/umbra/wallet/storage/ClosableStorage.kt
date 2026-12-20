// A store in front of a wallet's store that can be closed for good: from `close()` on, every read, write and delete is
// refused, and `close()` returns only once no call that started before it is still under way. The app's Logout closes
// the store of the wallet it logs out of before it deletes that wallet's files, so a sync or an update that is still
// stopping (its requests cancelled, its scan ending its piece, a half going back to what it held) cannot write a file of
// the wallet again after the deletion.
// Ported from the iOS wallet's `Sources/UmbraWallet/Storage/ClosableStorage.swift`.

package umbra.wallet

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Why a call to a closed store was refused. */
class StorageClosed : Exception() {
    override val message: String get() = "the wallet's storage is closed"
    val description: String get() = message
    override fun toString(): String = message
}

class ClosableStorage(val base: Storage) : Storage {
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private var closed = false

    /** Calls under way. */
    private var active = 0

    val isClosed: Boolean get() = lock.withLock { closed }

    /** Refuses every call from now on, and waits for the calls under way to end (a file's write, milliseconds). */
    fun close() {
        lock.withLock {
            closed = true
            while (active > 0) condition.awaitUninterruptibly()
        }
    }

    private fun <T> pass(body: () -> T): T {
        lock.withLock {
            if (closed) throw StorageClosed()
            active += 1
        }
        try {
            return body()
        } finally {
            lock.withLock {
                active -= 1
                if (active == 0) condition.signalAll()
            }
        }
    }

    override fun read(key: String): ByteArray? = pass { base.read(key) }

    override fun write(key: String, value: ByteArray) = pass { base.write(key, value) }

    override fun delete(key: String) = pass { base.delete(key) }

    override fun keys(prefix: String): List<String> = pass { base.keys(prefix) }
}
