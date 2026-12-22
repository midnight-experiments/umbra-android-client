// The web wallet's `test/dust.test.ts`, case for case, with the Rust library's ledger functions and tree hash in place
// of the ledger package and the scan kernel; then the Dust vectors that waited for the ledger's functions (task 2.4 of
// the plan) as far as they hold what the derivations take, and the pieces the Dust sync adds (the walk, the check of
// the chains, the journal a failed sync rolls back, the view's numbers). Needs no server.
//
// What the vectors `dust-spends/walk.json` and `dust-commitment-path/check.json` do not hold: the keys of their test
// wallets (UmbraDB's test chains make them from fixed Dust seeds, `DustSecretKey.fromSeed`, which the Rust library does
// not take: a wallet's keys come from a mnemonic or a Zswap seed) and, for `check.json`, the coins and spend entries
// of its chain. Their derivations (a coin's nullifier, the coin a spend makes, its commitment) are therefore taken
// from the vectors themselves, through `DustDerivation`, and what is checked is the walk and the check: which entries
// each coin's search looks at and matches, which coins one call reads, where each chain ends and its status. The
// ledger's own derivations are checked by phase 1's cross-check against the ledger package and by every comparison
// with the web wallet on the test wallets' real chains.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/DustTests.swift`.

package umbra.wallet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.FirstCoinMatch
import umbra.client.GroupRoots
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.PathOptions
import umbra.client.TreeId
import umbra.client.Unsigned128
import umbra.client.Vectors
import umbra.client.decodeSpendChunk
import umbra.client.firstCoinChange
import umbra.client.firstCoinChangesOf
import umbra.client.firstCoinMatches
import umbra.client.groupSize
import umbra.client.ints
import umbra.client.merklePath
import umbra.client.nodeBytes
import umbra.client.unwrap
import umbra.client.withSpentTime

class DustTests {
    // test/dust.test.ts, "the Dust steps against the vectors"

    /** "computes a first coin's nonce, commitment and generation leaf from its record and the owner's key". */
    @Test
    fun testComputesAFirstCoinsNonceCommitmentAndGenerationLeafFromItsRecordAndTheOwnersKey() {
        val vector = Vectors.json("first-coins/records.json")
        val firsts = unwrap(vector["firstCoins"]?.array)
        assertTrue(firsts.isNotEmpty())
        for (first in firsts) {
            val owner = hexBytes(first["owner"])
            val record = hexBytes(first["record"])
            val at = "first coin ${first["index"]!!.int!!}"
            assertEquals(at, listOf(FirstCoinMatch(index = 0, key = 0)), firstCoinMatches(hexBytes(first["mapEntry"]), keys = listOf(owner)))
            val coin = firstCoinOf(owner = owner, record = record)
            assertEquals(at, first["nonce"]?.string, Bytes.hex(coin.nonce))
            assertEquals(at, first["commitment"]?.string, Bytes.hex(RustDust.commitment(qualified(coin, owner = owner))))
            assertEquals(at, first["generationLeaf"]?.string, Bytes.hex(RustDust.generationValue(generationInfo(owner = owner, record = record))))
        }
        // A Night spent: the change log's entry rewrites the record's spent time, and the leaf follows.
        val s = unwrap(vector["spentInPlace"])
        val owner = hexBytes(s["owner"])
        val changes = firstCoinChangesOf(hexBytes(s["change"]), indexes = setOf(s["index"]!!.int!!))
        assertEquals(1, changes.size)
        val before = hexBytes(s["before"])
        val after = withSpentTime(before, spentTime = changes[0].spentTime)
        assertEquals(s["after"]?.string, Bytes.hex(after))
        for ((record, leaf) in listOf(before to s["leafBefore"], after to s["leafAfter"])) {
            assertEquals(leaf?.string, Bytes.hex(RustDust.generationValue(generationInfo(owner = owner, record = record))))
        }
    }

    /** "decodes the spend file's chunks". */
    @Test
    fun testDecodesTheSpendFilesChunks() {
        val vector = Vectors.json("dust-spends/chunks.json")
        for (chunk in unwrap(vector["chunks"]?.array)) {
            val decoded = decodeSpendChunk(hexBytes(chunk["bytes"]))
            assertEquals(chunk["first"]?.int, decoded.first)
            assertEquals(chunk["count"]?.int, decoded.count)
            assertEquals(chunk["firstHeight"]?.int, decoded.firstHeight)
        }
    }

    // test/dust.test.ts, "Merkle paths with the kernel's hash" (here the ledger's, from the Rust library)

    /** "assembles the Mainnet Zswap vectors' paths to their roots". */
    @Test
    fun testAssemblesTheMainnetZswapVectorsPathsToTheirRoots() {
        val hash = RustTreeHash()
        for (file in listOf("merkle-path/full-group.json", "merkle-path/open-group.json")) {
            val v = Vectors.json(file)
            val given = unwrap(v["given"])
            val computed = unwrap(v["computed"])
            val roots = GroupRoots(size = given["size"]!!.int!!, closedRoots = hexBytes(given["closedRoots"]), openRoot = hexBytes(given["openRoot"]))
            val path = merklePath(
                hash, roots = roots, position = given["position"]!!.int!!, record = hexBytes(given["record"]),
                options = PathOptions(expectedRoot = hexBytes(given["root"])),
            )
            assertEquals(file, computed["leaf"]?.string, Bytes.hex(path.leaf))
            assertEquals(file, computed["siblings"]?.array?.mapNotNull { it.string }, path.siblings.map { Bytes.hex(it) })
            assertEquals(file, computed["goesLeft"]?.array?.mapNotNull { (it as? JSONValue.Bool)?.value }, path.goesLeft)
            assertEquals(file, computed["root"]?.string, Bytes.hex(path.root))
        }
    }

    /** "assembles the generation tree's paths, whose leaves change in place". */
    @Test
    fun testAssemblesTheGenerationTreesPathsWhoseLeavesChangeInPlace() {
        val hash = RustTreeHash()
        val vector = Vectors.json("dust-generation-path/groups.json")
        var checked = 0
        for (height in unwrap(vector["heights"]?.array)) {
            val manifest = height["manifest"]!!.string?.let { JSON.value(it) } ?: height["manifest"]!!
            val size = unwrap(manifest["first-coins"]?.get("entries")?.int)
            val generation = unwrap(manifest["generation-paths"])
            val roots = GroupRoots(size = size, closedRoots = hexBytes(height["fileGenerationPaths"]), openRoot = hexBytes(generation["openRoot"]))
            for (read in unwrap(height["reads"]?.array)) {
                val owner = hexBytes(read["owner"])
                val at = "index ${read["index"]!!.int!!} at ${height["height"]!!.int!!}"
                val leaf = RustDust.generationValue(generationInfo(owner = owner, record = hexBytes(read["firstCoinRecord"])))
                assertEquals(at, read["leaf"]?.string, Bytes.hex(leaf))
                val record = hexBytes(read["record"])
                val slot = read["slot"]!!.int!!.toInt()
                assertEquals(at, read["leaf"]?.string, Bytes.hex(record.copyOfRange(32 * slot, 32 * slot + 32)))
                val path = merklePath(
                    hash, roots = roots, position = read["index"]!!.int!!, record = record,
                    options = PathOptions(expectedRoot = hexBytes(generation["root"]), tree = TreeId(name = "test/dust-generations", inPlace = true)),
                )
                assertEquals(at, read["siblings"]?.array?.mapNotNull { it.string }, path.siblings.map { Bytes.hex(it) })
                checked += 1
            }
        }
        assertTrue(checked > 5)
    }

    // The vectors left for this phase (task 2.4 of the plan)

    /**
     * `first-coins/records.json`'s Night updates: each change log entry, and the generation leaf of the record it
     * rewrites.
     */
    @Test
    fun testTheFirstCoinsVectorsNightUpdates() {
        val vector = Vectors.json("first-coins/records.json")
        val updates = unwrap(vector["updates"]?.array)
        assertTrue(updates.isNotEmpty())
        for (u in updates) {
            val index = u["index"]!!.int!!
            val spent = (u["spentTime"]!!.string ?: jsString(u["spentTime"]!!)).toULong()
            assertEquals("update of $index", u["change"]?.string, Bytes.hex(firstCoinChange(index = index, spentTime = spent)))
            val generation = LedgerGenerationInfo(
                value = u["nightValue"]!!.let { jsString(it) }, owner = hexBytes(u["owner"]), nonce = hexBytes(u["initialNonce"]), dtime = spent,
            )
            assertEquals("update of $index", u["generationLeaf"]?.string, Bytes.hex(RustDust.generationValue(generation)))
        }
    }

    /**
     * `dust-spends/walk.json`: the walk of each chain through the fixture world's spend file, its coins' nullifiers' 4
     * bytes given by the vector (`searches`), and the check confirming the kept entries' coins alone.
     */
    @Test
    fun testWalksTheSpendFileAndKeepsTheCandidatesTheCheckConfirms() {
        val vector = Vectors.json("dust-spends/walk.json")
        val chunk = decodeSpendChunk(hexBytes(vector["file"]))
        assertEquals(vector["entries"]?.int, chunk.count)
        val spends = SpendColumns(first = chunk.first)
        spends.append(
            prefixes = (0 until chunk.count.toInt()).map { word(chunk.prefixes.copyOfRange(4 * it, 4 * it + 4)) },
            declaredTimes = chunk.declaredTimes, positions = chunk.positions, fees = chunk.fees,
        )
        assertEquals(
            unwrap(vector["prefixes"]?.array).map { it.string },
            (0 until spends.count).map { Bytes.hex(Bytes.littleEndian(spends.prefixes[it].toULong(), count = 4)) },
        )
        val allDropped = HashSet<Long>()
        for (chain in unwrap(vector["chains"]?.array)) {
            val name = chain["name"]!!.string!!
            val searches = unwrap(chain["searches"]?.array).map { Search(prefix = it["prefix"]!!.string!!, from = it["from"]!!.int!!) }
            val kept = unwrap(chain["kept"]?.array).map { Pair(it["entry"]!!.int!!, it["position"]!!.int!!) }
            val keptEntries = kept.map { it.first }
            val dropped = ints(chain["dropped"]).toSet()
            allDropped.addAll(dropped)
            val derive = VectorWalk(spends = spends, searches = searches, kept = keptEntries.toSet())
            val seen = ArrayList<Search>()
            val start = VectorWalk.coin(position = chain["firstCoinPosition"]!!.int!!, entry = null)
            val root = walk(spends, from = start, derive = derive) { _, word, from ->
                seen.add(Search(prefix = Bytes.hex(Bytes.littleEndian(word.toULong(), count = 4)), from = from.toLong()))
            }
            // Each coin's search: its 4 bytes and the first entry looked at, in the vector's order.
            assertEquals(name, searches.map { it.prefix }, seen.map { it.prefix })
            assertEquals(name, searches.map { it.from }, seen.map { it.from })
            // Every entry that matched, kept or dropped.
            val matched = root.inOrder.drop(1).mapNotNull { VectorWalk.entry(of = it.coin) }.toSet()
            assertEquals(name, keptEntries.toSet() + dropped, matched)
            // The check: every coin read, the kept entries' coins pass; the chain ends at the last kept coin.
            for (coin in root.inOrder) coin.record = derive.groupRecord(holding = coin)
            val (at, status) = chainEnd(root, leaves = Long.MAX_VALUE)
            assertEquals(name, kept.size, at.depth)
            assertEquals(name, kept.lastOrNull()?.second ?: chain["firstCoinPosition"]!!.int!!, at.coin.mtIndex)
            assertEquals(name, DustChainStatus.checked, status)
            val path = ArrayList<Long>()
            var node = root
            while (true) {
                val next = node.next.firstOrNull { passed(it) } ?: break
                path.add(VectorWalk.entry(of = next.coin)!!)
                assertEquals(name, spends.positions[path.last().toInt()], next.coin.mtIndex)
                node = next
            }
            assertEquals(name, keptEntries, path)
        }
        // The dropped entries are the other owners' entries sharing a wallet coin's 4 bytes.
        assertEquals(unwrap(vector["falseMatches"]?.array).map { it["entry"]!!.int!! }.toSet(), allDropped)
    }

    /**
     * `dust-commitment-path/check.json`: the coins of every walk read in one call (breadth first, the coins past the
     * tree's size left out), and where each chain ends with its status, at the head and with the paths of an older
     * height. The walks' trees are the vector's (its `about` names the parent of each dropped coin); a coin passes when
     * its slot holds its commitment, which here is the vector's for the chain's coins and another for a dropped one.
     */
    @Test
    fun testChecksTheTestChainsDustChainsInOneCall() {
        val vector = Vectors.json("dust-commitment-path/check.json")
        // Each chain's coins in order, and where each dropped coin came from (the vector's `about`: 200 and 773 from
        // another owner's entries sharing A's and A2's 4 bytes, 422 sharing C's).
        val steps: Map<String, List<Long>> = mapOf("A" to listOf(10L, 261L, 523L), "B" to listOf(50L, 524L, 774L), "C" to listOf(90L), "D" to listOf(771L))
        val droppedFrom: Map<Long, Long> = mapOf(200L to 10L, 773L to 523L, 422L to 90L)
        for (walkName in listOf("headWalk", "pastLeaves")) {
            val w = unwrap(vector[walkName])
            val leaves = w["leaves"]!!.int!!
            val held = HashMap<Long, ByteArray>()
            for (read in unwrap(w["reads"]?.array)) held[read["position"]!!.int!!] = hexBytes(read["held"])
            val chains = unwrap(w["chains"]?.array)
            // The trees: a chain's coins, and the dropped coins hung under their parents, children in position order.
            val roots = ArrayList<Reached>()
            for (chain in chains) {
                val name = chain["name"]!!.string!!
                val coins = steps[name]!!
                fun node(position: Long, depth: Int): Reached {
                    val i = coins.indexOf(position)
                    val children = ArrayList<Long>()
                    if (i >= 0 && i + 1 < coins.size) children.add(coins[i + 1])
                    children.addAll(droppedFrom.filter { it.value == position }.map { it.key })
                    val commitment = if (droppedFrom[position] == null) held[position] ?: ByteArray(32) { 7 } else ByteArray(32) { 0xff.toByte() }
                    return Reached(
                        coin = VectorWalk.coin(position = position, entry = null), commitment = commitment,
                        next = children.sorted().map { node(it, depth = depth + 1) }, depth = depth,
                    )
                }
                assertEquals(walkName, coins[0], chain["first"]?.int)
                roots.add(node(coins[0], depth = 0))
            }
            // One table, a group a row, as at these trees' sizes (`dust-commitment-path/groups.json`).
            val (coins, groups) = coinsForCall(roots, leaves = leaves, room = 32) { GroupPlace(group = it / groupSize, table = 0, row = it / groupSize) }
            assertEquals(walkName, unwrap(w["calls"]?.array).map { ints(it) }, listOf(coins.map { it.coin.mtIndex }))
            assertEquals(walkName, coins.map { it.coin.mtIndex / groupSize }.toSet().sorted(), groups)
            for (coin in coins) {
                val record = ByteArray(groupSize * nodeBytes)
                val slot = (coin.coin.mtIndex % groupSize).toInt()
                unwrap(held[coin.coin.mtIndex], "$walkName read ${coin.coin.mtIndex}").copyInto(record, destinationOffset = slot * nodeBytes)
                coin.record = record
            }
            for ((chain, root) in chains.zip(roots)) {
                val at = "$walkName ${chain["name"]!!.string!!}"
                val (end, status) = chainEnd(root, leaves = leaves)
                assertEquals(at, chain["position"]?.int, end.coin.mtIndex)
                assertEquals(at, chain["status"]?.string, status.rawValue)
                assertEquals(at, ints(chain["steps"]), steps[chain["name"]!!.string!!]!!.drop(1).take(end.depth))
                val dropped = root.inOrder.filter { it.record != null && !passed(it) }.map { it.coin.mtIndex }
                assertEquals(at, ints(chain["dropped"]), dropped)
                // The chain's last coin's commitment is the one its slot held.
                assertEquals(at, chain["commitment"]?.string, held[end.coin.mtIndex]?.let { Bytes.hex(it) })
            }
        }
    }

    // What the Dust sync adds

    /** A walk deeper than a thread's stack: a chain of 20,000 spends, each matching the coin before. */
    @Test
    fun testWalksAChainDeeperThanAThreadsStack() {
        val n = 20_000
        val spends = SpendColumns()
        spends.append(
            prefixes = (0 until n).map { (it + 1).toUInt() }, declaredTimes = List(n) { 0L }, positions = (0 until n).map { it + 1L },
            fees = List(n) { Unsigned128.zero },
        )
        val chain = object : DustDerivation {
            override fun nullifierWord(coin: DustCoin): UInt = (coin.mtIndex + 1).toUInt()

            override fun successor(coin: DustCoin, declaredTime: Long, fee: Unsigned128, position: Long): DustCoin =
                VectorWalk.coin(position = position, entry = null)

            override fun commitment(coin: DustCoin): ByteArray = ByteArray(0)
        }
        var node = walk(spends, from = VectorWalk.coin(position = 0, entry = null), derive = chain)
        var depth = 0
        while (true) {
            val next = node.next.firstOrNull() ?: break
            assertEquals(1, node.next.size)
            node = next
            depth += 1
        }
        assertEquals(n, depth)
        assertEquals(n, node.depth)
    }

    /**
     * A chain moves on to its next coin only when that coin's path leads to the manifest's root: with the path failed it
     * stays where it was, its sent mark and last path kept, and waits; with the path, it moves (spec 00105, B2).
     */
    @Test
    fun testAChainMovesOnOnlyWhenItsNextCoinsPathLeadsToTheRoot() {
        val first = VectorWalk.coin(position = 3, entry = null)
        val next = Reached(coin = VectorWalk.coin(position = 9, entry = 0), commitment = ByteArray(0), next = emptyList(), depth = 1)
        val held = listOf(ByteArray(32) { 1 })
        val chain = DustChain(
            index = 0, record = ByteArray(64), first = first, last = first, steps = 0, status = DustChainStatus.checked, commitmentPathHeight = 5,
            generationPathHeight = null, commitmentPath = held, generationPath = null, sentIn = "aa",
        )
        val (failed, failedMoved) = stepChain(chain, at = next, status = DustChainStatus.checked, path = null, height = 6)
        assertFalse(failedMoved)
        assertEquals("not moved on", first, failed.last)
        assertEquals(0, failed.steps)
        assertEquals("its sent mark kept", "aa", failed.sentIn)
        assertTrue(sameByteLists(held, failed.commitmentPath))
        assertEquals(5L, failed.commitmentPathHeight)
        assertEquals("checked again at the next sync", DustChainStatus.waiting, failed.status)

        val path = listOf(ByteArray(32) { 2 })
        val (passed, passedMoved) = stepChain(chain, at = next, status = DustChainStatus.checked, path = path, height = 6)
        assertTrue(passedMoved)
        assertEquals(next.coin, passed.last)
        assertEquals(1, passed.steps)
        assertNull(passed.sentIn)
        assertTrue(sameByteLists(path, passed.commitmentPath))
        assertEquals(6L, passed.commitmentPathHeight)
        assertEquals(DustChainStatus.checked, passed.status)
    }

    /** The Dust half's snapshot holds the height a chain waits from: a pass that fails and goes back keeps it (spec 00105, B6). */
    @Test
    fun testTheSnapshotKeepsTheHeightAChainWaitsFrom() {
        val wallet = Wallet.open(server = followServer, secret = followPhrase, storage = MemoryStorage())
        val d = unwrap(wallet.dust)
        d.toCheckSince = 100
        val before = d.snapshot()
        // What a private read does before its save, which then fails.
        d.toCheckSince = null
        d.restore(before)
        assertEquals(100L, d.toCheckSince)
    }

    /** The journal puts back every key a sync wrote or deleted, byte for byte, and nothing after a commit. */
    @Test
    fun testTheJournalPutsStorageBackAfterAFailedSync() {
        val base = MemoryStorage()
        base.write("w/a", byteArrayOf(1, 2, 3))
        base.write("w/b", byteArrayOf(4))
        val journal = SyncJournal(base = base)
        journal.begin()
        journal.write("w/a", byteArrayOf(9))
        journal.write("w/a", byteArrayOf(8, 8))
        journal.delete("w/b")
        journal.write("w/c", byteArrayOf(5))
        journal.rollback()
        assertEquals(listOf("w/a", "w/b"), base.keys("w/"))
        assertArrayEquals(byteArrayOf(1, 2, 3), base.read("w/a"))
        assertArrayEquals(byteArrayOf(4), base.read("w/b"))
        journal.begin()
        journal.write("w/a", byteArrayOf(9))
        journal.commit()
        journal.rollback()
        assertArrayEquals(byteArrayOf(9), base.read("w/a"))
    }

    /** The view's numbers as the web wallet writes them: a field element in decimal, a time as `toISOString`. */
    @Test
    fun testWritesFieldElementsAndTimesAsTheWebWallet() {
        assertEquals("0", decimalOfLittleEndian(ByteArray(32)))
        assertEquals("1", decimalOfLittleEndian(byteArrayOf(1) + ByteArray(31)))
        assertEquals("256", decimalOfLittleEndian(byteArrayOf(0, 1)))
        assertEquals(
            "115792089237316195423570985008687907853269984665640564039457584007913129639935",
            decimalOfLittleEndian(ByteArray(32) { 0xff.toByte() }),
        )
        assertEquals("1970-01-01T00:00:00.000Z", isoString(milliseconds = 0))
        assertEquals("2025-12-01T01:42:30.123Z", isoString(milliseconds = 1_764_553_350_123))
        assertEquals(1_764_553_350_000L, millisecondsOf(iso = "2025-12-01T01:42:30Z"))
        assertEquals(1_764_553_350_123L, millisecondsOf(iso = "2025-12-01T01:42:30.123Z"))
        assertEquals(1, compareDecimal("25005000000000000000", "24995000000000000000"))
        assertEquals(-1, compareDecimal("9", "10"))
    }
}

/** A little-endian word of 4 bytes. */
private fun word(b: ByteArray): UInt =
    (b[0].toUInt() and 0xffu) or ((b[1].toUInt() and 0xffu) shl 8) or ((b[2].toUInt() and 0xffu) shl 16) or ((b[3].toUInt() and 0xffu) shl 24)

/** One search of `dust-spends/walk.json`: a coin's 4 bytes and the first entry looked at. */
private data class Search(val prefix: String, val from: Long)

/**
 * The derivations of `dust-spends/walk.json`'s chains, from the vector: a coin is marked with the spend entry that made
 * it (in its nonce); its 4 bytes are those of the search that starts at the entry after it (the first coin's, the first
 * search's); a coin passes the check when the entry that made it is kept.
 */
private class VectorWalk(val spends: SpendColumns, val searches: List<Search>, val kept: Set<Long>) : DustDerivation {
    companion object {
        fun coin(position: Long, entry: Long?): DustCoin = DustCoin(
            initialValue = "0", nonce = entry?.let { Bytes.littleEndian((it + 1).toULong()) } ?: byteArrayOf(0), seq = 0u, ctime = 0uL,
            backingNight = "", mtIndex = position,
        )

        fun entry(of: DustCoin): Long? =
            if (of.nonce.size == 8) Bytes.readLittleEndian(of.nonce, at = 0, count = 8).toLong() - 1 else null
    }

    override fun nullifierWord(coin: DustCoin): UInt {
        val search = entry(of = coin)?.let { e -> searches.firstOrNull { it.from == e + 1 } } ?: searches.firstOrNull()
        return word(Bytes.fromHex(unwrap(search, "no search for the coin of entry ${entry(of = coin)}").prefix))
    }

    override fun successor(coin: DustCoin, declaredTime: Long, fee: Unsigned128, position: Long): DustCoin =
        coin(position = position, entry = unwrap(spends.positions.indexOf(position).takeIf { it >= 0 }?.toLong()))

    override fun commitment(coin: DustCoin): ByteArray = Bytes.littleEndian(coin.mtIndex.toULong()) + ByteArray(24) { 1 }

    /** A group record whose slot holds the coin's commitment when the coin passes, zeros otherwise. */
    fun groupRecord(holding: Reached): ByteArray {
        val record = ByteArray(groupSize * nodeBytes)
        val passes = entry(of = holding.coin)?.let { kept.contains(it) } ?: true
        if (passes) {
            val slot = (holding.coin.mtIndex % groupSize).toInt()
            holding.commitment.copyInto(record, destinationOffset = slot * nodeBytes)
        }
        return record
    }
}

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}
