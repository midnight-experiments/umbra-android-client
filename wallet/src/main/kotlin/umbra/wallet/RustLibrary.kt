// The Rust library's free functions the wallet calls (the scan, the pads, the coin's commitment and nullifier, the tree
// hash), under names of their own: the bindings' functions are imported under other names, so a member of the same name
// never calls itself. Bytes cross as `ByteArray`; field elements are 32 bytes little-endian; a coin's value is a decimal
// string.
// Ported from the iOS wallet's `Sources/UmbraWallet/RustLibrary.swift`.

package umbra.wallet

import umbra.client.TreeHash
import uniffi.ps_client.ShieldedCoin
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.coinCommitment as commitmentOf
import uniffi.ps_client.coinNullifier as nullifierOf
import uniffi.ps_client.pads as padsOf
import uniffi.ps_client.scan as scanEntries
import uniffi.ps_client.treeLeaf as leafOf
import uniffi.ps_client.treeNode as nodeOf

internal object RustLibrary {
    /** The indexes, relative to `entries`, of the entries whose pad 0 matches the wallet's key (one thread). */
    fun scan(entries: ByteArray, keys: WalletKeys): List<UInt> = scanEntries(entries = entries, keys = keys)

    /** The six pads of a ciphertext's point (6 × 32 bytes); null for a point the ledger refuses. */
    fun pads(point: ByteArray, keys: WalletKeys): ByteArray? = padsOf(point = point, keys = keys)

    /** A shielded coin's commitment for a coin public key. */
    fun coinCommitment(nonce: ByteArray, type: ByteArray, value: String, coinPublicKey: ByteArray): ByteArray =
        commitmentOf(coin = ShieldedCoin(nonce = nonce, tokenType = type, value = value), coinPublicKey = coinPublicKey)

    /** A shielded coin's nullifier with the wallet's coin secret key. */
    fun coinNullifier(nonce: ByteArray, type: ByteArray, value: String, keys: WalletKeys): ByteArray =
        nullifierOf(coin = ShieldedCoin(nonce = nonce, tokenType = type, value = value), keys = keys)
}

/** The ledger's tree hash: a leaf as the ledger makes it from a stored value, a node as Poseidon of two. */
class RustTreeHash : TreeHash {
    override fun leaf(value: ByteArray): ByteArray = leafOf(value = value)

    override fun node(left: ByteArray, right: ByteArray): ByteArray = nodeOf(left = left, right = right)
}
