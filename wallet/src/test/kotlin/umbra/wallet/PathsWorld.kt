// A stand-in UmbraDB server whose PIR tables answer real records, for the syncs a spend runs before its draft (spec
// 00105, Decision 8). The shielded commitment tree, the Dust commitment tree and the generation tree are built with the
// ledger's hash (`RustTreeHash`), with the wallet's own coins and Night records in them; a call to `paths`,
// `generation-paths`, `first-coins` or `commitments` gives each request the cells of its row. The PIR client is a plain
// one (`PlainPirTable`): a request carries its row in the clear and an answer its cells, so the stand-in serves what a
// real server's tables hold without the protocol's keys. Files, manifests and masks are served as the core serves them,
// at each height the world was frozen at. A coin the wallet's scan finds (`receive`) serves the case of B3.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/PathsWorld.swift` (itself from the web wallet's
// `test/paths-world.ts`).

package umbra.wallet

import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import umbra.client.Bytes
import umbra.client.DustParameters
import umbra.client.FirstCoinValues
import umbra.client.GroupRoots
import umbra.client.Layout
import umbra.client.Manifest
import umbra.client.MasksFile
import umbra.client.NameEntry
import umbra.client.Profile
import umbra.client.RouteRefusalCode
import umbra.client.SyncModule
import umbra.client.Unsigned128
import umbra.client.Vectors
import umbra.client.commitmentEntryBytes
import umbra.client.commitmentPointBytes
import umbra.client.fileEtag
import umbra.client.firstCoinChange
import umbra.client.firstCoinChangeBytes
import umbra.client.firstCoinMapEntry
import umbra.client.firstCoinMapEntryBytes
import umbra.client.firstCoinRecord
import umbra.client.groupRootOf
import umbra.client.groupSize
import umbra.client.manifestFormat
import umbra.client.merkleGroupRecordBytes
import umbra.client.nodeBytes
import umbra.client.placeRecord
import umbra.client.readRecord
import umbra.client.recordCells
import umbra.client.requestsPerTable
import umbra.client.rootFromGroups
import umbra.client.scalarFieldPrime
import umbra.client.writeManifest
import umbra.client.zeroNode
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.WalletKeys

/**
 * A table's PIR client replaced by a plain one: a request is its row as 4 bytes little-endian, in a request's length,
 * and an answer's cells follow its header, whose first 4 bytes name the row answered. The web wallet's `plainIpir`. As
 * with the real client, an answer is decoded with the state of its own request: one decoded with another's is refused.
 */
internal class PlainPirTable(private val rows: Long, private val cols: Long) : PirTable {
    /** What a request keeps for its answer: its row. */
    class Asked(val row: Long) : AutoCloseable {
        override fun close() {}
    }

    override fun request(row: Long): Pair<ByteArray, AutoCloseable> {
        val bytes = ByteArray(Profile.ipirSp1.requestBytes(rows = rows).toInt())
        for (i in 0 until 4) bytes[i] = (row shr (8 * i)).toByte()
        return Pair(bytes, Asked(row))
    }

    override fun decode(state: AutoCloseable, answer: ByteArray): ByteArray {
        val asked = state as? Asked ?: throw WalletError("not a request of this table")
        val row = (0 until 4).fold(0L) { r, i -> r or ((answer[i].toLong() and 0xff) shl (8 * i)) }
        if (row != asked.row) throw WalletError("the answer to row $row decoded with the request of row ${asked.row}")
        val start = (Profile.ipirSp1.headerBytes + Profile.ipirSp1.answerDigestBytes).toInt()
        return answer.copyOfRange(start, start + 2 * cols.toInt())
    }

    override fun close() {}
}

internal val plainPirTables: PirTables = { rows, cols, _ -> PlainPirTable(rows, cols) }

/**
 * The stand-in server, frozen at the heights a test moves it to. Every request is answered from the last height frozen
 * at or below the one it names; the latest routes and `X-Umbra-Height` give the served height.
 */
class PathsWorld(shape: Shape) : HTTPTransport {
    /** A shielded coin of the wallet, at its position in the commitment tree. */
    data class Coin(val position: Int, val value: ULong)

    /** A Dust chain of the wallet: its first coin at `position` of the Dust commitment tree, its Night record at `index`. */
    data class Chain(
        val index: Int,
        val position: Int,
        /** Stars. */
        val nightValue: ULong,
        /** Seconds since 1970; null while the Night is unspent. */
        var spentTime: ULong? = null,
    )

    data class Shape(
        var height: Int,
        var coins: List<Coin>,
        /** The shielded tree's size: past the last coin. */
        var shieldedSize: Int,
        var chains: List<Chain>,
        /** The Dust commitment tree's size. */
        var dustSize: Int,
        /** First coins in the map, the wallet's among them: the generation tree's size. */
        var firstCoins: Int,
        /** Tables of `generation-paths`: a call reads ⌈32 / tables⌉ rows of each. */
        var generationTables: Int = 1,
        /** Tables of Dust's `paths`, as `generationTables`. */
        var dustTables: Int = 1,
    )

    /** A call the stand-in answered: the module's area, the height, the name, the requests of the call, the status. */
    data class Query(val area: String, val height: Long, val name: String, val requests: Int, val status: Int)

    /** An output the wallet's scan finds: its entry of `file/commitments`, its read record, its commitment. */
    private class Output(val entry: ByteArray, val record: ByteArray, val commitment: ByteArray)

    private class ModuleAt(
        val files: Map<String, ByteArray>,
        val etags: Map<String, String>,
        val manifest: Manifest,
        /** Each PIR name's records by key (a key not listed holds zeros), and the keys of each `table/row`. */
        val records: Map<String, Map<Long, ByteArray>>,
        val rows: Map<String, Map<String, List<Long>>>,
    )

    private class Snapshot(val shielded: ModuleAt, val dust: ModuleAt)

    private class Tree(val records: Map<Long, ByteArray>, val closedRoots: ByteArray, val openRoot: ByteArray, val root: ByteArray)

    companion object {
        val genesis: String = "c3".repeat(32)
        const val era: Long = 50

        /** A shielded token type. */
        const val token: String = "a5c902be8fff1a0c3f10a926b24c3eaa8a93215535915b5af47d2c6a59febab5"

        /** Mainnet's Dust parameters, as its manifest gives them. */
        val dustParameters = DustParameters(nightDustRatio = 5_000_000_000uL, generationDecayRate = 8267uL, dustGracePeriodSeconds = 10800uL)
        const val day: ULong = 86_400uL

        /** Real ciphertext entries of the fixture chain's commitments file, repeated: what a wallet scans, never its own. */
        val fixtureEntries: ByteArray by lazy {
            Bytes.fromHex(Vectors.json("commitments-file/fixture-chain.json")["heights"]!!.array!![7]["file"]!!.string!!)
        }

        /** The synthetic chain's network: its ledger parameters, its recipient and its dApp's deploy are of it. */
        val network: String get() = SentTransferTests.fixture["network"]!!.string!!

        /** A shielded address of that network, to send to. */
        val recipient: String get() = SentTransferTests.fixture["recipient"]!!.string!!

        /** (a + b) mod p for a below p and b below 2^248, 32 bytes little-endian. */
        private fun addModPrime(a: ByteArray, b: ByteArray): ByteArray {
            val sum = IntArray(33)
            var carry = 0
            for (i in 0 until 32) {
                val s = (a[i].toInt() and 0xff) + (b[i].toInt() and 0xff) + carry
                sum[i] = s and 0xff
                carry = s shr 8
            }
            sum[32] = carry
            val prime = scalarFieldPrime.map { it.toInt() and 0xff } + 0
            val top = (32 downTo 0).firstOrNull { sum[it] != prime[it] }
            val below = top?.let { sum[it] < prime[it] } ?: false
            if (!below) {
                var borrow = 0
                for (i in 0 until 33) {
                    val d = sum[i] - prime[i] - borrow
                    sum[i] = (d + 256) and 0xff
                    borrow = if (d < 0) 1 else 0
                }
            }
            return ByteArray(32) { sum[it].toByte() }
        }
    }

    val keys: WalletKeys = keysFromSecret(followPhrase)
    val owner: ByteArray = keys.dustPublicKey()!!

    /** Every height's block time, seconds since 1970: now. */
    val time: ULong = (System.currentTimeMillis() / 1000).toULong()
    private val parametersText: String = SentTransferTests.fixture["sync"]!!["parameters"]!!.compactText
    private val lock = ReentrantLock()
    private val first: Int = shape.height
    private var shapeNow: Shape = shape.copy(chains = shape.chains.map { it.copy() })
    private var heightNow: Int = shape.height
    private var dustOldestNow: Int = shape.height
    private var changes = ByteArray(0)
    private val outputs = HashMap<Int, Output>()
    private val snapshots = HashMap<Int, Snapshot>()
    private val queriesNow = ArrayList<Query>()
    private var failingNow: ((String, String) -> Boolean)? = null
    private var busyNow: ((String, String, Int) -> RouteRefusalCode?)? = null
    private var wrongNow: ((String, String) -> Boolean)? = null
    private var dustGoneNow = false
    private var moveOnNow: Pair<String, Int>? = null

    /** The wallet's coins, as an earlier sync settled them, with no path read yet. */
    val coins: List<WalletCoin>

    init {
        val type = Bytes.fromHex(token, length = 32)
        coins = shape.coins.map { c ->
            val nonce = drawnBytes(500 + c.position, 32)
            WalletCoin(
                position = c.position.toLong(),
                commitment = Bytes.hex(RustLibrary.coinCommitment(nonce = nonce, type = type, value = c.value.toString(), coinPublicKey = keys.coinPublicKey())),
                nonce = Bytes.hex(nonce), type = token, value = c.value.toString(),
                nullifier = Bytes.hex(RustLibrary.coinNullifier(nonce = nonce, type = type, value = c.value.toString(), keys = keys)),
                foundAt = shape.height.toLong(), spentEntries = emptyList(), spend = null, cleanReads = emptyList(), pathHeight = null, sentIn = null,
            )
        }
        freeze()
    }

    // What a test sets and reads.

    /** The served height: the latest routes' and `X-Umbra-Height`'s. */
    var height: Int
        get() = lock.withLock { heightNow }
        set(value) = lock.withLock { heightNow = value }

    /** Calls answered `500` while this says so for the area and the name. */
    var failing: ((String, String) -> Boolean)?
        get() = lock.withLock { failingNow }
        set(value) = lock.withLock { failingNow = value }

    /**
     * Calls refused `503` with the code this gives for the area, the name and the height, `server-busy` or `height-busy`,
     * and a `Retry-After` of 10 ms.
     */
    var busy: ((String, String, Int) -> RouteRefusalCode?)?
        get() = lock.withLock { busyNow }
        set(value) = lock.withLock { busyNow = value }

    /** Calls answered with cells of zeros (records that fail their check) while this says so. */
    var wrong: ((String, String) -> Boolean)?
        get() = lock.withLock { wrongNow }
        set(value) = lock.withLock { wrongNow = value }

    /** Every route of `mod-dust` answered `404` while set: the server no longer serves it. */
    var dustGone: Boolean
        get() = lock.withLock { dustGoneNow }
        set(value) = lock.withLock { dustGoneNow = value }

    /**
     * At the first request whose path starts with the prefix, the served height becomes the height given and Dust's
     * window starts there: a Dust read of an older height is refused `410 height-gone`.
     */
    var moveOn: Pair<String, Int>?
        get() = lock.withLock { moveOnNow }
        set(value) = lock.withLock { moveOnNow = value }

    val queries: List<Query> get() = lock.withLock { queriesNow.toList() }

    /** The calls to `name` of `area` answered so far, from the `from`-th query on. */
    fun calls(area: String, name: String, from: Int = 0): List<Query> = queries.drop(from).filter { it.area == area && it.name == name }

    /** The first-coin record of a chain as it is now. */
    fun record(chain: Chain): ByteArray = firstCoinRecord(
        FirstCoinValues(
            initialNonce = drawnBytes(900 + chain.index, 32), initialValue = Unsigned128(0uL), creationTime = time - 7uL * day,
            position = chain.position.toULong(), nightValue = chain.nightValue, spentTime = chain.spentTime,
        ),
    )

    /** The next height: the Night of chain `index` spent at `spentTime`, its record changed in place and logged. Returns the log's entry. */
    fun spendNight(index: Int, spentTime: ULong): ByteArray = lock.withLock {
        val i = shapeNow.chains.indexOfFirst { it.index == index }
        check(i >= 0) { "no chain $index" }
        shapeNow.chains[i].spentTime = spentTime
        val change = firstCoinChange(index = index.toLong(), spentTime = spentTime)
        changes += change
        heightNow += 1
        freeze()
        change
    }

    /**
     * The next height: an output to the wallet of `value` appended to the shielded tree, found by the wallet's scan (its
     * entry's first pad is the wallet's) and settled by its record. Returns its position.
     */
    fun receive(value: ULong): Int = lock.withLock {
        val position = shapeNow.shieldedSize
        outputs[position] = output(value = value, seed = 700 + position)
        shapeNow.shieldedSize += 1
        heightNow += 1
        freeze()
        position
    }

    /**
     * The wallet of `followPhrase` against this world, holding the world's shielded coins as settled by an earlier sync
     * with no path read yet, and no Dust yet; of the synthetic chain's network, its PIR client the plain one.
     */
    fun wallet(): Wallet {
        val options = WalletOptions(
            network = network, dust = true, sync = SyncOptions(expectedGenesis = genesis, heightAheadSeconds = 0.02),
        )
        val wallet = Wallet.withKeys(
            server = "http://stand-in", keys = keys, options = options, storage = MemoryStorage(), transport = this, scanner = CoreScanner(threads = 2),
        )
        wallet.pirTables = plainPirTables
        wallet.shielded.state = wallet.shielded.state.copy(coins = coins)
        return wallet
    }

    /** A transfer of `amount` of the world's token to the synthetic chain's recipient. */
    fun request(amount: String): TransferRequest =
        TransferRequest(tokenType = Bytes.fromHex(token, length = 32), amount = amount, to = recipient)

    // The chain at a height.

    /**
     * An output to the wallet: a ciphertext whose point is a real one (the fixture's first entry's), whose element 0 is
     * the wallet's first pad of it and whose elements 1 to 5 are the coin's fields plus the other pads, in the field.
     */
    private fun output(value: ULong, seed: Int): Output {
        val point = fixtureEntries.copyOfRange(0, commitmentPointBytes)
        val pads = RustLibrary.pads(point, keys) ?: throw WalletError("no pads for the fixture's point")
        fun pad(i: Int): ByteArray = pads.copyOfRange(32 * i, 32 * i + 32)
        val nonce = drawnBytes(seed, 32)
        val type = Bytes.fromHex(token, length = 32)
        fun low(bytes: ByteArray): ByteArray = bytes + ByteArray(32 - bytes.size)
        val amount = ByteArray(16)
        for (i in 0 until 8) amount[i] = (value shr (8 * i)).toByte()
        val messages = listOf(
            low(byteArrayOf(nonce[31])), low(nonce.copyOfRange(0, 31)), low(byteArrayOf(type[31])), low(type.copyOfRange(0, 31)), low(amount),
        )
        var ciphertext = point + pad(0)
        for ((i, m) in messages.withIndex()) ciphertext += addModPrime(pad(i + 1), m)
        val commitment = RustLibrary.coinCommitment(nonce = nonce, type = type, value = value.toString(), coinPublicKey = keys.coinPublicKey())
        return Output(
            entry = ciphertext.copyOfRange(0, commitmentEntryBytes), record = readRecord(commitment = commitment, ciphertext = ciphertext),
            commitment = commitment,
        )
    }

    /**
     * A tree of `size` positions, `value(i)` stored at position i: its group records, its full groups' roots, its open
     * group's root and its root.
     */
    private fun tree(size: Int, value: (Int) -> ByteArray): Tree {
        val hash = RustTreeHash()
        val records = HashMap<Long, ByteArray>()
        var closed = ByteArray(0)
        var open = zeroNode()
        for (g in 0 until (size + groupSize - 1) / groupSize) {
            val filled = minOf(groupSize, size - g * groupSize)
            val record = ByteArray(merkleGroupRecordBytes)
            for (s in 0 until filled) value(g * groupSize + s).copyInto(record, s * nodeBytes)
            records[g.toLong()] = record
            val root = groupRootOf(hash, record = record, filled = filled)
            if (filled == groupSize) closed += root else open = root
        }
        val root = rootFromGroups(hash, roots = GroupRoots(size = size.toLong(), closedRoots = closed, openRoot = open))
        return Tree(records = records, closedRoots = closed, openRoot = open, root = root)
    }

    /** Where each record of each name lies: the keys of each `table/row`. */
    private fun rowsOf(records: Map<String, Map<Long, ByteArray>>, manifest: Manifest): Map<String, Map<String, List<Long>>> =
        records.mapValues { (name, list) ->
            val entry = manifest.names[name]!!
            val rows = LinkedHashMap<String, MutableList<Long>>()
            for (key in list.keys.sorted()) {
                val place = Profile.ipirSp1.placeRecord(recordBytes = entry.tableBytes!!, layout = Layout(rows = entry.rows!!, tables = entry.tables!!), key = key)
                rows.getOrPut("${place.table}/${place.row}") { ArrayList() }.add(key)
            }
            rows
        }

    private fun freeze() {
        val h = heightNow
        val shape = shapeNow
        val blockTime = Instant.ofEpochSecond(time.toLong()).toString()
        val blockHash = Bytes.hex(drawnBytes(h + 7, 32))
        fun etag(module: SyncModule, era: Long, name: String, bytes: ByteArray): String =
            fileEtag(genesis = genesis, era = era, module = module.rawValue, name = name, bytes = bytes)

        // The shielded half: the coins' commitments in the tree, the fixture's entries in the file but where an output to
        // the wallet lies.
        val coinAt = HashMap<Int, ByteArray>()
        for (c in coins) coinAt[c.position.toInt()] = Bytes.fromHex(c.commitment, length = 32)
        for ((p, o) in outputs) coinAt[p] = o.commitment
        val shieldedTree = tree(shape.shieldedSize) { coinAt[it] ?: drawnBytes(10_000 + it, 32) }
        val commitments = ByteArray(shape.shieldedSize * commitmentEntryBytes)
        for (i in 0 until shape.shieldedSize) {
            val entry = outputs[i]?.entry ?: fixtureEntries.copyOfRange((i % 15) * 36, (i % 15) * 36 + 36)
            entry.copyInto(commitments, i * 36)
        }
        val shieldedFiles = mapOf("commitments" to commitments, "nullifiers" to drawnBytes(77, 7 * 4), "paths" to shieldedTree.closedRoots)
        val se = shieldedFiles.mapValues { (name, bytes) -> etag(SyncModule.shielded, 0, name, bytes) }
        val shieldedManifest = Manifest(
            module = SyncModule.shielded, format = manifestFormat, genesis = genesis, height = h.toLong(), blockHash = blockHash, blockTime = blockTime,
            oldestHeight = h.toLong(), globalTtl = 1_209_600, eraFirstHeight = null, parameters = null, profile = Profile.ipirSp1,
            names = mapOf(
                "commitments" to NameEntry(
                    fileBytes = 36, tableBytes = 98, entries = shape.shieldedSize.toLong(), tables = 1, rows = 2048, cols = 2048, etag = se["commitments"]!!,
                ),
                "nullifiers" to NameEntry(fileBytes = 7, tableBytes = 33, entries = 4, tables = 1, rows = 2048, cols = 2048, etag = se["nullifiers"]!!),
                "paths" to NameEntry(
                    fileBytes = 32, tableBytes = 8192, tables = 1, rows = 2048, cols = 4096, root = Bytes.hex(shieldedTree.root),
                    openRoot = Bytes.hex(shieldedTree.openRoot), etag = se["paths"]!!,
                ),
            ),
        )
        val shieldedRecords = mapOf("paths" to shieldedTree.records, "commitments" to outputs.entries.associate { it.key.toLong() to it.value.record })

        // The Dust half: each chain's first coin in the commitment tree, its Night record in the generation tree and the
        // first-coins table, its owner's 4 bytes in the map.
        val ownerEntry = firstCoinMapEntry(owner = owner)
        val map = ByteArray(shape.firstCoins * firstCoinMapEntryBytes)
        for (i in 0 until shape.firstCoins) {
            val other = drawnBytes(20_000 + i, 4)
            if (other.contentEquals(ownerEntry)) other[0] = (other[0].toInt() xor 1).toByte()
            other.copyInto(map, i * 4)
        }
        val firstCoins = HashMap<Long, ByteArray>()
        val commitmentAt = HashMap<Int, ByteArray>()
        val generationAt = HashMap<Int, ByteArray>()
        for (chain in shape.chains) {
            val record = record(chain)
            firstCoins[chain.index.toLong()] = record
            ownerEntry.copyInto(map, chain.index * 4)
            commitmentAt[chain.position] = RustDust.commitment(qualified(firstCoinOf(owner = owner, record = record), owner = owner))
            generationAt[chain.index] = RustDust.generationValue(generationInfo(owner = owner, record = record))
        }
        val dustTree = tree(shape.dustSize) { commitmentAt[it] ?: drawnBytes(30_000 + it, 32) }
        val generationTree = tree(shape.firstCoins) { generationAt[it] ?: drawnBytes(40_000 + it, 32) }
        val dustFiles = mapOf(
            "first-coins" to map, "first-coins-changes" to changes.copyOf(), "paths" to dustTree.closedRoots,
            "generation-paths" to generationTree.closedRoots, "spends" to ByteArray(0), "spends-chunks" to ByteArray(0),
        )
        val de = dustFiles.mapValues { (name, bytes) -> etag(SyncModule.dust, era, name, bytes) }
        val g = shape.generationTables
        val dustManifest = Manifest(
            module = SyncModule.dust, format = manifestFormat, genesis = genesis, height = h.toLong(), blockHash = blockHash, blockTime = blockTime,
            oldestHeight = h.toLong(), globalTtl = 3600, eraFirstHeight = era, parameters = dustParameters, profile = Profile.ipirSp1,
            names = mapOf(
                "spends" to NameEntry(chunkEntries = 4096, entries = 0, etag = de["spends"]!!),
                "paths" to NameEntry(
                    fileBytes = 32, tableBytes = 8192, leaves = shape.dustSize.toLong(), tables = shape.dustTables.toLong(), rows = 2048, cols = 4096,
                    root = Bytes.hex(dustTree.root), openRoot = Bytes.hex(dustTree.openRoot), etag = de["paths"]!!,
                ),
                "first-coins" to NameEntry(
                    fileBytes = 4, tableBytes = 64, entries = shape.firstCoins.toLong(), tables = 1, rows = 2048, cols = 2048, changed = listOf(listOf(h.toLong())),
                    etag = de["first-coins"]!!,
                ),
                "first-coins-changes" to NameEntry(
                    fileBytes = 8, entries = (changes.size / firstCoinChangeBytes).toLong(), etag = de["first-coins-changes"]!!,
                ),
                "generation-paths" to NameEntry(
                    fileBytes = 32, tableBytes = 8192, tables = g.toLong(), rows = 2048, cols = 4096, root = Bytes.hex(generationTree.root),
                    openRoot = Bytes.hex(generationTree.openRoot), changed = List(g) { listOf(h.toLong(), h.toLong()) }, etag = de["generation-paths"]!!,
                ),
            ),
        )
        val dustRecords = mapOf("paths" to dustTree.records, "generation-paths" to generationTree.records, "first-coins" to firstCoins)
        snapshots[h] = Snapshot(
            shielded = ModuleAt(shieldedFiles, se, shieldedManifest, shieldedRecords, rowsOf(shieldedRecords, shieldedManifest)),
            dust = ModuleAt(dustFiles, de, dustManifest, dustRecords, rowsOf(dustRecords, dustManifest)),
        )
    }

    /** What a module serves as of height `h`: the last height frozen at or below it. */
    private fun at(h: Int, area: String): ModuleAt {
        val s = (h downTo first).firstNotNullOf { snapshots[it] }
        return if (area == "shielded") s.shielded else s.dust
    }

    // The routes.

    override suspend fun send(request: HTTPRequest): HTTPResponse = lock.withLock { answer(request) }

    private fun json(status: Int, body: String, named: Map<String, String>): HTTPResponse =
        HTTPResponse(status = status, headers = mapOf("content-type" to "application/json") + named, body = body.toByteArray(Charsets.UTF_8))

    private fun answer(request: HTTPRequest): HTTPResponse {
        val path = request.url.path
        val move = moveOnNow
        if (move != null && path.startsWith(move.first)) {
            moveOnNow = null
            heightNow = move.second
            dustOldestNow = move.second
        }
        val named = mapOf("x-umbra-height" to "$heightNow")
        if (path == "/chain/parameters") return json(200, parametersText, named)
        // A route of no module served: the server's own `404`, not a module's refusal.
        if (dustGoneNow && path.startsWith("/dust/")) return StandInUnshielded.notFound(path)
        val parts = path.split("/").filter { it.isNotEmpty() }
        if (parts.size < 2 || (parts[0] != "shielded" && parts[0] != "dust")) return StandInUnshielded.notFound(path)
        val area = parts[0]
        if (parts.size == 2 && parts[1] == "manifest") return json(200, writeManifest(at(heightNow, area).manifest), named)
        if (parts.size == 3 && parts[1] == "file") return file(at(heightNow, area), parts[2], request, named)
        val h = parts[1].toIntOrNull()
        if (parts.size < 3 || h == null) return StandInUnshielded.notFound(path)
        fun refusal(status: Int, code: String): HTTPResponse = json(
            status, """{"code":"$code","message":"height $h: refused by the stand-in","latest":$heightNow,"manifest":"/$area/manifest"}""",
            named + ("retry-after" to "1"),
        )
        if (h > heightNow) return refusal(409, "height-ahead")
        if (h < (if (area == "dust") dustOldestNow else first)) return refusal(410, "height-gone")
        val module = at(h, area)
        return when {
            parts[2] == "manifest" && parts.size == 3 -> json(200, writeManifest(module.manifest), named)
            parts[2] == "file" && parts.size == 4 -> file(module, parts[3], request, named)
            parts[2] == "masks" -> HTTPResponse(status = 200, headers = named, body = ByteArray(MasksFile.blockMasksBytes))
            parts[2] == "query" && parts.size == 4 -> query(module, area, h, parts[3], request, named)
            else -> StandInUnshielded.notFound(path)
        }
    }

    private fun query(module: ModuleAt, area: String, h: Int, name: String, request: HTTPRequest, named: Map<String, String>): HTTPResponse {
        val entry = module.manifest.names[name]
        val rows = entry?.rows
        val cols = entry?.cols
        val tables = entry?.tables
        if (entry == null || rows == null || cols == null || tables == null) return StandInUnshielded.notFound(request.url.path)
        val body = request.body ?: ByteArray(0)
        val per = Profile.ipirSp1.requestBytes(rows = rows).toInt()
        val requests = body.size / per
        val code = busyNow?.invoke(area, name, h)
        if (code != null) {
            queriesNow.add(Query(area, h.toLong(), name, requests, 503))
            return json(
                503, """{"code":"${code.rawValue}","message":"the stand-in is busy","latest":$heightNow,"manifest":"/$area/$heightNow/manifest"}""",
                mapOf("x-umbra-height" to "$heightNow", "retry-after" to "0.01"),
            )
        }
        if (failingNow?.invoke(area, name) == true) {
            queriesNow.add(Query(area, h.toLong(), name, requests, 500))
            return json(500, """{"code":"internal","message":"the stand-in fails this call"}""", named)
        }
        queriesNow.add(Query(area, h.toLong(), name, requests, 200))
        val size = Profile.ipirSp1.answerBytes(cols = cols).toInt()
        // A wrong answer: the right cells, but the first cell of each record changed (in a group record, leaf 0's), so
        // that what fails is the record's own check (a group's root), not the place of a coin of the wallet's.
        val wrong = wrongNow?.invoke(area, name) == true
        val header = (Profile.ipirSp1.headerBytes + Profile.ipirSp1.answerDigestBytes).toInt()
        val counts = request.url.rawQuery?.split("&")?.firstOrNull { it.startsWith("counts=") }
            ?.removePrefix("counts=")?.split(",")?.map { it.toInt() }
        val each = counts ?: List(tables.toInt()) { Profile.ipirSp1.requestsPerTable(tables = tables).toInt() }
        val tableOf = each.withIndex().flatMap { (t, count) -> List(count) { t } }
        val out = ByteArray(requests * size)
        for (i in 0 until requests) {
            val row = (0 until 4).fold(0L) { r, b -> r or ((body[i * per + b].toLong() and 0xff) shl (8 * b)) }
            for (b in 0 until 4) out[i * size + b] = (row shr (8 * b)).toByte()
            for (key in module.rows[name]?.get("${tableOf[i]}/$row") ?: emptyList()) {
                val place = Profile.ipirSp1.placeRecord(recordBytes = entry.tableBytes!!, layout = Layout(rows = rows, tables = tables), key = key)
                for ((c, right) in recordCells(module.records[name]!![key]!!).withIndex()) {
                    val cell = if (wrong && c == 0) right.toInt() xor 1 else right.toInt()
                    val o = i * size + header + 2 * (place.firstColumn.toInt() + c)
                    out[o] = (cell and 0xff).toByte()
                    out[o + 1] = (cell shr 8).toByte()
                }
            }
        }
        return HTTPResponse(status = 200, headers = named, body = out)
    }

    /**
     * A file route's answer, as the core's binary routes give it: a range from its first byte on with the
     * `Content-Range` of what is sent, `416` with the file's size for a range past its end, `412` for an `If-Match`
     * that is not the file's `ETag`.
     */
    private fun file(module: ModuleAt, name: String, request: HTTPRequest, named: Map<String, String>): HTTPResponse {
        val bytes = module.files[name]
        val etag = module.etags[name]
        if (bytes == null || etag == null) return StandInUnshielded.notFound(request.url.path)
        val headers = HashMap(named)
        headers["etag"] = "\"$etag\""
        val ifMatch = request.headers["If-Match"]
        val range = request.headers["Range"]
        if (range == null || !range.startsWith("bytes=")) {
            if (ifMatch != null && ifMatch != headers["etag"]) return HTTPResponse(status = 412, headers = headers, body = ByteArray(0))
            return HTTPResponse(status = 200, headers = headers, body = bytes)
        }
        val ends = range.removePrefix("bytes=").split("-")
        val start = ends[0].toLong()
        if (start >= bytes.size) {
            headers["content-range"] = "bytes */${bytes.size}"
            return HTTPResponse(status = 416, headers = headers, body = ByteArray(0))
        }
        if (ifMatch != null && ifMatch != headers["etag"]) return HTTPResponse(status = 412, headers = headers, body = ByteArray(0))
        val last = if (ends.getOrNull(1).isNullOrEmpty()) bytes.size - 1 else minOf(ends[1].toLong(), bytes.size - 1L).toInt()
        headers["content-range"] = "bytes $start-$last/${bytes.size}"
        return HTTPResponse(status = 206, headers = headers, body = bytes.copyOfRange(start.toInt(), last + 1))
    }
}
