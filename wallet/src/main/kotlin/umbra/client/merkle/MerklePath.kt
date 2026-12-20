// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The wallet's half of the Merkle library: a position's path, from what layout C′ serves, with no hash but the one
// given. Ported from UmbraDB's `src/private-sync/merkle/path.ts`.
//
// A path is the leaf and 32 siblings, each with a direction bit: the sibling at level l is the root of the 2^l
// positions next to the path's node there (the neighbouring leaf at level 0), and `goesLeft[l]` says the path's node is
// the left child (bit l of the position is 0). Hashing the leaf up through the siblings gives the root.
//
// - The lower 8 siblings come from the position's group record (256 values, zero where a position is not filled),
//   hashed with the tree's size, which says which positions are filled.
// - The upper 24 come from the groups' roots: the full groups' roots (the public file), the open group's root
//   (`openRoot`) where the open group is, and 0 for an empty subtree.
// - The root is checked against the root the server published for that height.
//
// In the two commitment trees a sibling to the left of the path is a subtree of full groups, whose root never changes:
// `UpperMemo` keeps those between calls. A memo belongs to one such tree of one chain and era, named when it is made
// (`TreeId`). In the generation tree a full group's root changes when one of its leaves is rewritten: that tree takes
// no memo. A memo keeps only the nodes of a path (or root) that led to the expected root.
// Ported from the iOS wallet's `Sources/UmbraClient/Merkle/MerklePath.swift`.

package umbra.client

/** What the server publishes for a height, besides a group's record. */
class GroupRoots(
    /** The tree's size: its first free position. */
    val size: Long,
    /** The full groups' roots, 32 bytes each: at least ⌊size / 256⌋ of them (more are not read). */
    val closedRoots: ByteArray,
    /** The root of the group still filling, group ⌊size / 256⌋ (zero when the size is a multiple of 256). */
    val openRoot: ByteArray,
)

/** A position's path. Equal by value, its bytes compared. */
class MerklePath(
    val position: Long,
    /** The position's leaf (the leaf of its stored value). */
    val leaf: ByteArray,
    /** The 32 siblings, from the leaf's level up. */
    val siblings: List<ByteArray>,
    /** `goesLeft[l]`: the path's node at level l is a left child (bit l of the position is 0). */
    val goesLeft: List<Boolean>,
    /** The root the path leads to. */
    val root: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is MerklePath && position == other.position && leaf.contentEquals(other.leaf) &&
            siblings.size == other.siblings.size && siblings.indices.all { siblings[it].contentEquals(other.siblings[it]) } &&
            goesLeft == other.goesLeft && root.contentEquals(other.root)

    override fun hashCode(): Int =
        listOf(position.hashCode(), leaf.contentHashCode(), siblings.map { it.contentHashCode() }.hashCode(), goesLeft.hashCode(), root.contentHashCode())
            .hashCode()

    override fun toString(): String = "MerklePath(position=$position, leaf=${Bytes.hex(leaf)}, root=${Bytes.hex(root)})"
}

/** The tree a call is for, as a wallet tells its trees apart. */
data class TreeId(
    /** A name for the tree, its chain and its era, compared as given. */
    val name: String,
    /**
     * The tree's leaves are rewritten in place (the generation tree), so its full groups' roots change: it takes no
     * memo.
     */
    val inPlace: Boolean = false,
) {
    companion object {
        /** The Zswap commitment tree of the chain of `genesis`, as the web wallet names it: `<genesis>/zswap-commitments`. */
        fun zswapCommitments(genesis: String): TreeId = TreeId(name = "$genesis/zswap-commitments")

        /** The Dust commitment tree of an era: `<genesis>/era-<first height>/dust-commitments`. */
        fun dustCommitments(genesis: String, eraFirstHeight: Long): TreeId = TreeId(name = "$genesis/era-$eraFirstHeight/dust-commitments")

        /** The Dust generation tree of an era, whose leaves change in place: `<genesis>/era-<first height>/dust-generations`. */
        fun dustGenerations(genesis: String, eraFirstHeight: Long): TreeId =
            TreeId(name = "$genesis/era-$eraFirstHeight/dust-generations", inPlace = true)
    }
}

/** What a call of the wallet's half takes besides the roots. Swift's `var`s: change one with `copy(…)`. */
data class PathOptions(
    /** The root the path, the siblings or the groups' roots must lead to: the root published for the height. */
    val expectedRoot: ByteArray? = null,
    /** Nodes kept from earlier calls for this tree; needs `tree`. */
    val memo: UpperMemo? = null,
    /** The tree this call is for: needed with a memo, which must be this tree's. */
    val tree: TreeId? = null,
)

/**
 * Roots of subtrees of full groups of one append-only tree (the Zswap or the Dust commitment tree) of one chain and
 * era, by level and index, kept between calls.
 */
class UpperMemo(tree: TreeId) {
    /** The name of the tree it belongs to. */
    val tree: String

    internal val kept: MutableMap<String, ByteArray> = HashMap()

    init {
        if (tree.name.isEmpty()) throw Failure("a memo's tree needs a name")
        if (tree.inPlace) throw Failure("the tree ${tree.name} changes its leaves in place, so its full groups' roots change: it takes no memo")
        this.tree = tree.name
    }

    /** How many nodes it keeps. */
    val size: Int get() = kept.size

    /** The subtrees it keeps, as `level:index` (level 1 is two groups). */
    val keys: List<String> get() = kept.keys.toList()
}

/** A memo's nodes, read by a call, and what the call hashed that a memo keeps, added once the call is checked. */
private class Kept(val memo: UpperMemo) {
    val added: MutableMap<String, ByteArray> = HashMap()
}

private fun keptFor(options: PathOptions): Kept? {
    val memo = options.memo ?: return null
    val tree = options.tree ?: throw Failure("a memo is used with the tree it belongs to: name the tree (this memo is ${memo.tree}'s)")
    if (tree.inPlace) throw Failure("the tree ${tree.name} changes its leaves in place, so its full groups' roots change: it takes no memo")
    if (tree.name != memo.tree) throw Failure("this memo belongs to the tree ${memo.tree}, not ${tree.name}")
    return Kept(memo)
}

private fun keep(kept: Kept?, options: PathOptions) {
    if (kept == null || options.expectedRoot == null) return
    for ((key, node) in kept.added) kept.memo.kept[key] = node
}

/** The direction bits of `position`: true where the path's node is a left child. */
fun directions(position: Long): List<Boolean> {
    checkIndex("position", position, treeCapacity)
    return (0 until treeDepth).map { (position shr it) and 1L == 0L }
}

/** The root `leaf` at `position` leads to through `siblings` (32 of them, leaf level first). */
fun rootFromPath(hash: TreeHash, leaf: ByteArray, position: Long, siblings: List<ByteArray>): ByteArray {
    checkNode("a leaf", leaf)
    if (siblings.size != treeDepth) throw RangeError("a path has $treeDepth siblings, not ${siblings.size}")
    val left = directions(position)
    var node = leaf
    for (l in 0 until treeDepth) {
        val sibling = siblings[l]
        checkNode("sibling $l", sibling)
        node = if (left[l]) hash.node(node, sibling) else hash.node(sibling, node)
    }
    return node
}

/**
 * The levels of a group from its record, `filled` of its positions filled: level 0 its 256 leaves (zero where not
 * filled), level 8 its root. `filled` leaves and at most 255 node hashes.
 */
fun groupLevels(hash: TreeHash, record: ByteArray, filled: Int): List<List<ByteArray>> {
    if (record.size != merkleGroupRecordBytes) throw RangeError("a group record has $merkleGroupRecordBytes bytes, not ${record.size}")
    if (filled < 0 || filled > groupSize) throw RangeError("a group holds 0 to $groupSize positions, not $filled")
    val levels = mutableListOf<List<ByteArray>>(
        (0 until groupSize).map { s -> if (s < filled) hash.leaf(record.copyOfRange(s * nodeBytes, (s + 1) * nodeBytes)) else zeroNode() },
    )
    for (l in 1..groupDepth) {
        val below = levels[l - 1]
        val width = 1 shl l
        levels.add((0 until below.size / 2).map { j -> if (j * width >= filled) zeroNode() else hash.node(below[2 * j], below[2 * j + 1]) })
    }
    return levels.toList()
}

/** The root of a group from its record, `filled` of its positions filled (an empty group's root is zero). */
fun groupRootOf(hash: TreeHash, record: ByteArray, filled: Int): ByteArray = groupLevels(hash, record = record, filled = filled)[groupDepth][0]

/** The lower 8 siblings of slot `slot`, from its group's levels. */
fun siblingsInGroup(levels: List<List<ByteArray>>, slot: Int): List<ByteArray> {
    checkIndex("slot", slot.toLong(), groupSize.toLong())
    if (levels.size != groupDepth + 1) throw RangeError("a group has ${groupDepth + 1} levels, not ${levels.size}")
    return (0 until groupDepth).map { l -> levels[l][(slot shr l) xor 1] }
}

/** The lower siblings of a slot and its group's root (Swift's `(siblings:root:)`). */
data class LowerSiblings(val siblings: List<ByteArray>, val root: ByteArray)

/** The lower 8 siblings of slot `slot` of a group from its record, `filled` of its positions filled, and its root. */
fun lowerSiblings(hash: TreeHash, record: ByteArray, slot: Int, filled: Int): LowerSiblings {
    checkIndex("slot", slot.toLong(), groupSize.toLong())
    val levels = groupLevels(hash, record = record, filled = filled)
    return LowerSiblings(siblingsInGroup(levels, slot = slot), levels[groupDepth][0])
}

/** Group `g`'s root in `roots`: a full group's from the file, or the open root. */
private fun groupRootAt(roots: GroupRoots, g: Long): ByteArray =
    if (g < roots.size / groupSize) roots.closedRoots.copyOfRange((g * nodeBytes).toInt(), ((g + 1) * nodeBytes).toInt()) else roots.openRoot

private fun checkRoots(roots: GroupRoots) {
    if (roots.size < 0 || roots.size > treeCapacity) throw RangeError("a tree's size ${roots.size} is out of range")
    val full = roots.size / groupSize
    if (roots.closedRoots.size % nodeBytes != 0 || roots.closedRoots.size < full * nodeBytes) {
        throw RangeError("a tree of ${roots.size} positions needs $full full groups' roots; ${roots.closedRoots.size} bytes were given")
    }
    checkNode("the open root", roots.openRoot)
    if (roots.size % groupSize == 0L && !roots.openRoot.contentEquals(zeroNode())) throw Failure("a tree with no open group has a non-zero open root")
}

/**
 * The root of the subtree at upper level `u`, index `s` (groups s·2^u to (s + 1)·2^u − 1). A subtree of full groups
 * only is read from the memo's nodes, or hashed and set aside for it.
 */
private fun upperNode(hash: TreeHash, roots: GroupRoots, u: Int, s: Long, kept: Kept?): ByteArray {
    val first = s shl u
    if (first * groupSize >= roots.size) return zeroNode()
    if (u == 0) return groupRootAt(roots, s)
    val closed = (first + (1L shl u)) * groupSize <= roots.size
    val key = "$u:$s"
    if (closed) kept?.memo?.kept?.get(key)?.let { return it }
    val node = hash.node(upperNode(hash, roots, u - 1, 2 * s, kept), upperNode(hash, roots, u - 1, 2 * s + 1, kept))
    if (closed) kept?.added?.set(key, node)
    return node
}

private fun upperOf(hash: TreeHash, roots: GroupRoots, group: Long, kept: Kept?): List<ByteArray> =
    (0 until upperDepth).map { u -> upperNode(hash, roots, u, (group shr u) xor 1L, kept) }

/**
 * The upper 24 siblings of group `group` (levels 8 to 31 of its positions' paths), from the groups' roots. With
 * `expectedRoot`, the group's root hashed up through them must lead to it.
 */
fun upperSiblings(hash: TreeHash, roots: GroupRoots, group: Long, options: PathOptions = PathOptions()): List<ByteArray> {
    checkRoots(roots)
    checkIndex("group", group, maxOf(1L, (roots.size + groupSize - 1) / groupSize))
    val kept = keptFor(options)
    val siblings = upperOf(hash, roots, group, kept)
    val expected = options.expectedRoot
    if (expected != null) {
        // An empty tree's root is zero; any other is the group's root hashed up through its siblings.
        var node = groupRootAt(roots, group)
        if (roots.size > 0) {
            for (u in 0 until upperDepth) {
                node = if ((group shr u) and 1L == 0L) hash.node(node, siblings[u]) else hash.node(siblings[u], node)
            }
        }
        if (!node.contentEquals(expected)) throw Failure("group $group's upper siblings do not lead to the expected root")
    }
    keep(kept, options)
    return siblings
}

/** The tree's root from the groups' roots alone (zero for an empty tree), checked against `expectedRoot` if given. */
fun rootFromGroups(hash: TreeHash, roots: GroupRoots, options: PathOptions = PathOptions()): ByteArray {
    checkRoots(roots)
    val kept = keptFor(options)
    val root = upperNode(hash, roots, upperDepth, 0, kept)
    val expected = options.expectedRoot
    if (expected != null && !root.contentEquals(expected)) throw Failure("the groups' roots do not lead to the expected root")
    keep(kept, options)
    return root
}

/**
 * The path of `position`, from its group's record and the groups' roots. Refuses a record that does not hash to its
 * group's published root, and, when `expectedRoot` is given, a path that does not lead to it.
 */
fun merklePath(hash: TreeHash, roots: GroupRoots, position: Long, record: ByteArray, options: PathOptions = PathOptions()): MerklePath {
    checkRoots(roots)
    checkIndex("position", position, roots.size)
    val kept = keptFor(options)
    val group = position / groupSize
    val slot = (position % groupSize).toInt()
    val filled = minOf(groupSize.toLong(), roots.size - group * groupSize).toInt()
    val lower = lowerSiblings(hash, record = record, slot = slot, filled = filled)
    if (!lower.root.contentEquals(groupRootAt(roots, group))) throw Failure("group $group's record does not hash to its published root")
    val siblings = lower.siblings + upperOf(hash, roots, group, kept)
    val leaf = hash.leaf(record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes))
    val root = rootFromPath(hash, leaf = leaf, position = position, siblings = siblings)
    val expected = options.expectedRoot
    if (expected != null && !root.contentEquals(expected)) {
        throw Failure("the path of position $position does not lead to the expected root")
    }
    keep(kept, options)
    return MerklePath(position = position, leaf = leaf, siblings = siblings, goesLeft = directions(position), root = root)
}
