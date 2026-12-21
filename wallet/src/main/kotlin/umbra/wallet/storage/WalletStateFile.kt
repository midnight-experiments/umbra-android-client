// A wallet's state on one server as one JSON file under the key the wallet gives (`<prefix>/wallet.plist` on iOS, a
// property list there): what the syncs found (the shielded half, the Dust half, and the unshielded outputs of a wallet
// that reads them), never a secret. The public files and the masks are files of their own beside it (`sync/Shielded.kt`,
// `sync/Dust.kt`). The state file is written last
// at a save, so a save cut short leaves the last whole state. The two halves sync at the same time and each saves its
// part: a change is made under a lock, so neither half's write loses the other's.
// Ported from the iOS wallet's `Sources/UmbraWallet/Storage/WalletStateFile.swift`.

package umbra.wallet

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** What a wallet keeps of each half. */
@Serializable
data class WalletRecord(
    val shielded: ShieldedStored? = null,
    val dust: DustStored? = null,
    /**
     * The unshielded outputs (`sync/Unshielded.kt`); absent in a record written before the wallet read them, and for a
     * wallet that does not.
     */
    val unshielded: UnshieldedStored? = null,
)

/**
 * The JSON of the state file, read and written as Swift's `Codable` does: a nil value left out, every other value
 * written, a key this build does not know ignored, a missing optional read as nil.
 */
private val stateJson = Json {
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

/** The state file of one wallet on one server. */
class WalletStateFile(val storage: Storage, val key: String) {
    private val lock = ReentrantLock()
    private var held: WalletRecord
    val record: WalletRecord get() = lock.withLock { held }

    init {
        val data = storage.read(key)
        held = if (data != null) stateJson.decodeFromString(WalletRecord.serializer(), data.decodeToString()) else WalletRecord()
    }

    /** Changes the record (`change` gives the new one from the one held) and writes it. */
    fun update(change: (WalletRecord) -> WalletRecord) {
        lock.withLock {
            val next = change(held)
            storage.write(key, stateJson.encodeToString(WalletRecord.serializer(), next).encodeToByteArray())
            held = next
        }
    }

    /** Removes the state file. */
    fun delete() {
        lock.withLock {
            storage.delete(key)
            held = WalletRecord()
        }
    }

    /** Puts back the record held in memory, after a sync that failed (storage is put back by `SyncJournal`). */
    internal fun restore(previous: WalletRecord) {
        lock.withLock { held = previous }
    }
}
