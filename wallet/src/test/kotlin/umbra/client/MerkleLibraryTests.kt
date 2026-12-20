// The Merkle library with a stand-in hash (a leaf is its value's bytes 0 to 30, a node the SHA-256 of its two
// children), as UmbraDB's `test/private-sync/merkle/path.test.ts` tests it with its own stand-in: every position's path,
// from its group's record and the groups' roots, leads to the root of the whole tree computed apart; the memo keeps
// nodes only for its own tree and only from a checked path; a stale open root or a wrong sibling is found. The ledger's
// own hash joins in phase 3, where the vectors' roots are checked with it.
// Ported from the iOS wallet's `Tests/UmbraClientTests/MerkleLibraryTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The stand-in tree hash: the ledger's leaf rule, and SHA-256 of the two children for a node. */
class StandInTreeHash : TreeHash {
    override fun leaf(value: ByteArray): ByteArray = degrade(value)

    override fun node(left: ByteArray, right: ByteArray): ByteArray = Bytes.sha256(left + right)
}

/** The bytes of small integers, for comparing with a test's expected bytes. */
fun bytesOf(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

/** Byte arrays as lists, compared by content. */
fun contents(arrays: List<ByteArray>): List<List<Byte>> = arrays.map { it.toList() }

class MerkleLibraryTests {
    private val tree = StandInTreeHash()

    /** The value stored at position i of a test tree. */
    private fun value(i: Long): ByteArray = Bytes.sha256(Bytes.ascii("value $i"))

    /** The root of the subtree at `level` and `index` of a tree of `n` positions, computed whole, apart from the library. */
    private fun naive(level: Int, index: Long, n: Long): ByteArray {
        if ((index shl level) >= n) return zeroNode()
        if (level == 0) return tree.leaf(value(index))
        return tree.node(naive(level - 1, 2 * index, n), naive(level - 1, 2 * index + 1, n))
    }

    private fun roots(n: Long): GroupRoots {
        val full = n / groupSize
        val closed = Bytes.concat((0 until full).map { naive(groupDepth, it, n) })
        return GroupRoots(size = n, closedRoots = closed, openRoot = if (n % groupSize == 0L) zeroNode() else naive(groupDepth, full, n))
    }

    private fun record(group: Long, n: Long): ByteArray =
        Bytes.concat(
            (0 until groupSize).map { s ->
                val p = group * groupSize + s
                if (p < n) value(p) else zeroNode()
            },
        )

    @Test
    fun testEveryPositionsPathLeadsToTheRoot() {
        for (n in listOf(1L, 255, 256, 257, 511, 512, 700)) {
            val root = naive(treeDepth, 0, n)
            val given = roots(n)
            assertArrayEquals("$n", root, rootFromGroups(tree, roots = given))
            val id = TreeId(name = "test $n")
            val memo = UpperMemo(tree = id)
            for (position in 0 until n) {
                val path = merklePath(
                    tree, roots = given, position = position, record = record(position / groupSize, n),
                    options = PathOptions(expectedRoot = root, memo = memo, tree = id),
                )
                assertArrayEquals(root, path.root)
                assertEquals(directions(position), path.goesLeft)
                assertArrayEquals(root, rootFromPath(tree, leaf = path.leaf, position = position, siblings = path.siblings))
                assertArrayEquals(if ((position xor 1) < n) tree.leaf(value(position xor 1)) else zeroNode(), path.siblings[0])
            }
        }
    }

    @Test
    fun testTheGroupsRootAndLowerSiblingsFromItsRecord() {
        val n = 300L
        val given = roots(n)
        for (group in 0L until 2) {
            val filled = minOf(groupSize.toLong(), n - group * groupSize).toInt()
            val root = groupRootOf(tree, record = record(group, n), filled = filled)
            assertArrayEquals(if (group == 0L) given.closedRoots.copyOfRange(0, nodeBytes) else given.openRoot, root)
            val lower = lowerSiblings(tree, record = record(group, n), slot = 3, filled = filled)
            assertArrayEquals(root, lower.root)
            assertEquals(groupDepth, lower.siblings.size)
        }
        assertArrayEquals(zeroNode(), rootFromGroups(tree, roots = GroupRoots(size = 0, closedRoots = ByteArray(0), openRoot = zeroNode())))
    }

    @Test
    fun testTheMemoKeepsNodesOnlyForItsTreeAndOnlyFromACheckedPath() {
        val n = 1200L
        val root = naive(treeDepth, 0, n)
        val given = roots(n)
        val id = TreeId.dustCommitments(genesis = "ab".repeat(32), eraFirstHeight = 3)
        val memo = UpperMemo(tree = id)
        // With no expected root, the memo is read and nothing is added to it.
        merklePath(tree, roots = given, position = 1100, record = record(4, n), options = PathOptions(memo = memo, tree = id))
        assertEquals(0, memo.size)
        val path = merklePath(tree, roots = given, position = 1100, record = record(4, n), options = PathOptions(expectedRoot = root, memo = memo, tree = id))
        assertTrue(memo.size > 0)
        // A refreshed path reads its kept nodes and gives the same siblings.
        val again = merklePath(tree, roots = given, position = 1100, record = record(4, n), options = PathOptions(expectedRoot = root, memo = memo, tree = id))
        assertEquals(path, again)
        // A memo given for another tree, or with no tree named, or for a tree whose leaves change in place, is refused.
        val other = TreeId.zswapCommitments(genesis = "ab".repeat(32))
        assertThrowsError<Exception> { merklePath(tree, roots = given, position = 1100, record = record(4, n), options = PathOptions(memo = memo, tree = other)) }
        assertThrowsError<Exception> { merklePath(tree, roots = given, position = 1100, record = record(4, n), options = PathOptions(memo = memo)) }
        val generations = TreeId.dustGenerations(genesis = "ab".repeat(32), eraFirstHeight = 3)
        assertThrowsError<Exception> { UpperMemo(tree = generations) }
        assertThrowsError<Exception> {
            merklePath(tree, roots = given, position = 1100, record = record(4, n), options = PathOptions(memo = memo, tree = generations))
        }
    }

    @Test
    fun testAStaleOpenRootAWrongSiblingAndAWrongRecordAreFound() {
        val n = 700L
        val root = naive(treeDepth, 0, n)
        val given = roots(n)
        val stale = roots(n - 1)
        assertThrowsError<Exception> {
            merklePath(
                tree, roots = GroupRoots(size = n, closedRoots = given.closedRoots, openRoot = stale.openRoot), position = 600,
                record = record(2, n), options = PathOptions(expectedRoot = root),
            )
        }
        assertThrowsError<Exception> { merklePath(tree, roots = given, position = 600, record = record(1, n)) }
        val path = merklePath(tree, roots = given, position = 600, record = record(2, n), options = PathOptions(expectedRoot = root))
        for (level in listOf(0, 7, 8, 9, 31)) {
            // A copy of the siblings, as Swift's `var siblings = path.siblings` is.
            val siblings = path.siblings.map { it.copyOf() }
            siblings[level][0] = (siblings[level][0].toInt() xor 1).toByte()
            assertFalse("level $level", rootFromPath(tree, leaf = path.leaf, position = 600, siblings = siblings).contentEquals(root))
        }
        assertThrowsError<Exception> { merklePath(tree, roots = given, position = n, record = record(2, n)) }
    }

    @Test
    fun testTheThreeTreesIdentifiers() {
        val genesis = "ab".repeat(32)
        assertEquals(TreeId(name = "$genesis/zswap-commitments"), TreeId.zswapCommitments(genesis = genesis))
        assertEquals(TreeId(name = "$genesis/era-3348434/dust-commitments"), TreeId.dustCommitments(genesis = genesis, eraFirstHeight = 3348434))
        assertEquals(TreeId(name = "$genesis/era-3348434/dust-generations", inPlace = true), TreeId.dustGenerations(genesis = genesis, eraFirstHeight = 3348434))
    }

    /** A stand-in of the ledger's functions that keeps the atoms it was given. */
    private class Recording : LedgerHashFunctions {
        var atoms: List<ByteArray> = emptyList()

        override fun transientHash(atoms: List<ByteArray>): ByteArray {
            this.atoms = atoms
            return fieldAtomOf(Bytes.sha256(Bytes.concat(atoms)))
        }

        override fun degradeToTransient(value: ByteArray): ByteArray = fieldAtomOf(value.copyOfRange(0, 31))

        private fun fieldAtomOf(bytes: ByteArray): ByteArray {
            var out = bytes.copyOfRange(0, minOf(31, bytes.size))
            while (out.isNotEmpty() && out.last() == 0.toByte()) out = out.copyOfRange(0, out.size - 1)
            return out
        }
    }

    @Test
    fun testTheLedgerHashShapesItsInputsAsTheTypeScriptDoes() {
        val ledger = Recording()
        val tree = LedgerTreeHash(ledger = ledger)
        val left = zeroNode()
        val right = zeroNode()
        left[0] = 5
        right[3] = 7
        tree.node(left, right)
        assertEquals("a node hashes two field atoms, trailing zeros trimmed", contents(listOf(bytesOf(5), bytesOf(0, 0, 0, 7))), contents(ledger.atoms))
        val value = Bytes.sha256(Bytes.ascii("a stored value"))
        value[31] = 0xff.toByte()
        assertArrayEquals("a leaf is the value's bytes 0 to 30", degrade(value), tree.leaf(value))
        val nonce = ByteArray(32) { (it + 1).toByte() }
        val owner = zeroNode()
        owner[0] = 9
        val stored = generationValue(ledger, record = GenerationRecord(value = Unsigned128(256uL), owner = owner, nonce = nonce, dtime = null))
        assertEquals(
            "value, owner, the nonce's byte 31, its bytes 0 to 30, dtime (u64 max while unspent)",
            contents(listOf(bytesOf(0, 1), bytesOf(9), bytesOf(32), nonce.copyOfRange(0, 31), ByteArray(8) { 0xff.toByte() })),
            contents(ledger.atoms),
        )
        assertEquals(0.toByte(), stored[31])
        assertThrowsError<Exception> {
            generationValue(ledger, record = GenerationRecord(value = Unsigned128(1uL), owner = ByteArray(32) { 0xff.toByte() }, nonce = nonce, dtime = 1uL))
        }
    }
}
