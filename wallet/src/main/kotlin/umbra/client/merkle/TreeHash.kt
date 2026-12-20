// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The shape of a ledger Merkle tree and the hash it is built with. The library takes the hash from its caller (a
// `TreeHash`) and computes none itself, so the same code runs in the wallet with the Rust library's hash and in tests
// with a stand-in. Ported from UmbraDB's `src/private-sync/merkle/hash.ts`.
//
// What the ledger does, for the Zswap commitment tree, the Dust commitment tree and the Dust generation tree alike:
// - the tree has height 32, and leaves fill its positions in order from 0;
// - a position holds a 32-byte value; its leaf is that value's bytes 0 to 30 read as a field element: `TreeHash.leaf`;
// - an inner node is Poseidon of its two children (`transient_hash(&[left, right])`): `TreeHash.node`;
// - a subtree that holds no filled position is 0 at every height and is never hashed; a node with one such child is
//   hashed with 0 in its place; so a blank tree's root is 0.
//
// Every node, leaf and root is a field element as 32 bytes, little-endian.
// Ported from the iOS wallet's `Sources/UmbraClient/Merkle/TreeHash.swift`.

package umbra.client

/** Bytes of a node, a leaf, a root and a stored value. */
const val nodeBytes: Int = 32

/** The height of every ledger tree: 2^32 positions. */
const val treeDepth: Int = 32

/** The levels inside a group: a group holds 2^8 positions. */
const val groupDepth: Int = 8

/** Positions in a group. */
const val groupSize: Int = 1 shl groupDepth

/** The levels above a group's root, up to the tree's root. */
const val upperDepth: Int = treeDepth - groupDepth

/** Bytes of a group record: the 256 stored values of a group, zero where a position is not filled yet. */
const val merkleGroupRecordBytes: Int = groupSize * nodeBytes

/** The positions a tree can hold. */
const val treeCapacity: Long = 1L shl treeDepth

/** The hash a tree is built with. Both functions take and give 32-byte little-endian field elements. */
interface TreeHash {
    /** The leaf of a stored 32-byte value: in every ledger tree, its bytes 0 to 30 as a field element. */
    fun leaf(value: ByteArray): ByteArray

    /** Poseidon of two field elements, `transient_hash(&[left, right])`. */
    fun node(left: ByteArray, right: ByteArray): ByteArray
}

/** A new zero node: the value of an empty subtree at every height. */
fun zeroNode(): ByteArray = ByteArray(nodeBytes)

/** The ledger's leaf rule without the ledger: a copy of `value` with its byte 31 cleared. */
fun degrade(value: ByteArray): ByteArray {
    if (value.size != nodeBytes) throw RangeError("a stored value has $nodeBytes bytes, not ${value.size}")
    val leaf = value.copyOf()
    leaf[nodeBytes - 1] = 0
    return leaf
}

internal fun checkIndex(what: String, index: Long, limit: Long) {
    if (index < 0 || index >= limit) throw RangeError("$what $index is outside 0 to ${limit - 1}")
}

internal fun checkNode(what: String, bytes: ByteArray) {
    if (bytes.size != nodeBytes) throw RangeError("$what has $nodeBytes bytes, not ${bytes.size}")
}
