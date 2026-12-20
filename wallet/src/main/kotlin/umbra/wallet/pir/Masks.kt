// The masks a wallet keeps of a module's tables, by name, table and column block, between syncs: the masks cache. A
// table's masks file is put together from them when a call needs it (`MasksFile.file` of the client library). Ported
// from the web wallet's `MaskStore` (`src/pir/reader.ts`); the masks file itself is the client library's
// `ipirsp/MasksFile.kt`.
// Ported from the iOS wallet's `Sources/UmbraWallet/Pir/Masks.swift`.

package umbra.wallet

import umbra.client.MasksFile

/**
 * The masks a wallet holds of one module's tables, by `name/table/block`. A value, as the Swift's dictionary: a change
 * is a new map (`downloadMasks` returns one), never a change to a map another holder can reach.
 */
typealias MaskStore = Map<String, ByteArray>

/** The key of one column block's masks in a `MaskStore`. */
fun maskKey(name: String, table: Long, block: Long): String = "$name/$table/$block"

/** Bytes of one column block's masks under `ipir-sp-1`: two masks of 2,048 words of 29 bits. */
const val blockMasksBytes: Int = MasksFile.blockMasksBytes

/** Bytes held in all. */
internal val MaskStore.heldBytes: Long get() = values.sumOf { it.size.toLong() }
