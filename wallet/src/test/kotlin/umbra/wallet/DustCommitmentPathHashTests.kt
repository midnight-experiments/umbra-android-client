// The assertions of `dust-commitment-path/groups.json` that wait for the ledger's tree hash (task 2.4 of the plan),
// with the Rust library's `treeLeaf` and `treeNode` (`RustTreeHash`), for each of the vector's 4 reads: (1) the group's
// root from its record is the group's closed root in `file/paths`, or `openRoot` for the open group; (2) `merklePath`,
// checked against the manifest's root, gives the vector's 32 siblings; (3) the path's root is the vector's and the
// ledger's; (4) `rootFromPath` of the leaf and the siblings gives that root; (5) the refreshed read: the earlier path's
// siblings do not lead to the later root. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/DustCommitmentPathHashTests.swift`.

package umbra.wallet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.GroupRoots
import umbra.client.JSONValue
import umbra.client.PathOptions
import umbra.client.SyncModule
import umbra.client.Vectors
import umbra.client.groupRootOf
import umbra.client.groupSize
import umbra.client.merklePath
import umbra.client.nodeBytes
import umbra.client.parseManifest
import umbra.client.rootFromPath
import umbra.client.treeSize
import umbra.client.unwrap

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}

/** A path kept for the refreshed read of its position. */
private class KeptPath(val siblings: List<ByteArray>, val root: ByteArray, val leaf: ByteArray)

class DustCommitmentPathHashTests {
    @Test
    fun testEachReadsGroupRootPathAndRootWithTheLedgersHash() {
        val v = Vectors.json("dust-commitment-path/groups.json")
        val hash = RustTreeHash()
        var checked = 0
        val paths = HashMap<Long, KeptPath>()
        for (h in unwrap(v["heights"]?.array)) {
            val height = h["height"]!!.int!!
            val manifest = parseManifest(SyncModule.dust, h["manifest"]!!.string!!)
            val entry = unwrap(manifest.names["paths"])
            val size = manifest.treeSize("paths")
            val closedRoots = hexBytes(h["filePaths"])
            val openRoot = Bytes.fromHex(entry.openRoot!!)
            val root = Bytes.fromHex(entry.root!!)
            val roots = GroupRoots(size = size, closedRoots = closedRoots, openRoot = openRoot)
            for (read in unwrap(h["reads"]?.array)) {
                val position = read["position"]!!.int!!
                val at = "position $position at $height"
                val group = position / groupSize
                val record = hexBytes(read["record"])
                val filled = minOf(groupSize.toLong(), size - group * groupSize).toInt()
                // (1) The group's root from its record.
                val groupRoot = groupRootOf(hash, record = record, filled = filled)
                val expected = if (group < size / groupSize) {
                    closedRoots.copyOfRange((group * nodeBytes).toInt(), ((group + 1) * nodeBytes).toInt())
                } else {
                    openRoot
                }
                assertArrayEquals("$at: the group's root", expected, groupRoot)
                // (2) The path, checked against the manifest's root, and its siblings.
                val path = merklePath(hash, roots = roots, position = position, record = record, options = PathOptions(expectedRoot = root))
                val siblings = read["siblings"]!!.array!!.map { Bytes.fromHex(it.string!!) }
                assertEquals("$at: the 32 siblings", siblings.map { Bytes.hex(it) }, path.siblings.map { Bytes.hex(it) })
                assertEquals(at, read["goesLeft"]!!.array!!.map { it.bool!! }, path.goesLeft)
                // (3) Its root: the vector's and the ledger's.
                assertEquals(at, read["root"]?.string, Bytes.hex(path.root))
                assertEquals(at, h["ledgerRoot"]?.string, Bytes.hex(path.root))
                // (4) From the leaf and the siblings alone.
                assertArrayEquals(at, path.root, rootFromPath(hash, leaf = path.leaf, position = position, siblings = siblings))
                val slot = (position % groupSize).toInt()
                assertArrayEquals(at, hash.leaf(record.copyOfRange(slot * nodeBytes, (slot + 1) * nodeBytes)), path.leaf)
                val earlier = paths[position]
                if (earlier != null) {
                    // (5) The refreshed read: the earlier siblings do not lead to the later root.
                    assertFalse("$at: the root moved", earlier.root.contentEquals(path.root))
                    assertFalse(
                        "$at: the earlier path does not lead to the later root",
                        rootFromPath(hash, leaf = earlier.leaf, position = position, siblings = earlier.siblings).contentEquals(path.root),
                    )
                }
                paths[position] = KeptPath(siblings = path.siblings, root = path.root, leaf = path.leaf)
                checked += 1
            }
        }
        assertEquals(4, checked)
    }
}
