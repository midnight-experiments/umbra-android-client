// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// Deriving the rest: every rule that turns a manifest into what a wallet reads, on top of the table layout. The server
// and a wallet run the same functions, so they agree on every place, size and route. Ported from UmbraDB's
// `src/private-sync/tables/derive.ts`, as far as a wallet calls it.
//
// - Records of a name. `commitments`, `nullifiers` and `first-coins`: `entries`, by key. A group table (`paths`,
//   `generation-paths`): the groups of its tree, ⌈tree size / 256⌉.
// - Masks. At a sync a wallet downloads the masks of every block the masks route serves, blocks 0 to `cols` / `ring`
//   − 1, in every table of every name it queries at a sync that holds records. The list depends on the manifest alone,
//   never on a key. The nullifier table is not queried at a sync; a wallet that shows where a coin was spent downloads
//   then the masks of every block of its tables, at the height it reads, and keeps none of them after the read.
// - Files. Entry i of a file of fixed-size entries is bytes [i × `fileBytes`, (i + 1) × `fileBytes`). A group-roots
//   file holds the full groups; the group still filling has its root in `openRoot`.
// - A nullifier's entry and record. Entry i of `file/nullifiers` is the nullifier's bytes 0 to 6; record i of its
//   table, 33 bytes, is its bytes 7 to 31, the height it was spent at and the transaction's index in that block, both
//   u32 little-endian. A wallet shows a coin unspent only after two reads at different heights in which no record
//   completes its nullifier and none is unreadable.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Derive.swift`.

package umbra.client

/** Bytes of the seed and of the snapshot of every table: 32 zero bytes each. */
const val setupSeedBytes: Int = 32

/** Seconds of one day of the date map. */
const val daySeconds: Long = 86_400

/** Bytes of one entry of `spends-chunks`: where a chunk starts in `spends`, as a little-endian u64. */
const val spendIndexEntryBytes: Int = 8

/** A name's tables as the manifest publishes them, with its records' geometry. */
data class NameTables(
    val name: String,
    val recordBytes: Long,
    val layout: TableLayout,
    /** N. */
    val tables: Long,
    val rows: Long,
    val cols: Long,
    val geometry: RecordGeometry,
    /** P: the records of one unit of S column blocks. */
    val recordsPerBlock: Long,
    /** The records by key in all tables: `entries`, or the tree's groups. */
    val records: Long,
) {
    val shape: Shape get() = Shape(rows = rows, cols = cols)
    val placement: Layout get() = Layout(rows = rows, tables = tables)
}

/** One column block's masks to download. */
data class MaskPart(
    val name: String,
    val table: Long,
    val block: Long,
    /** The route's parts after the module's prefix: `<height>/masks/<name>/<table>/<block>`. */
    val route: String,
)

/** The route of one column block's masks at `height`. */
fun maskRoute(height: Long, name: String, table: Long, block: Long): String = "$height/masks/$name/$table/$block"

/** One padded call to a name: ⌈`callRequests` / N⌉ requests to each of its N tables. */
data class PaddedCall(val tables: Long, val requestsPerTable: Long, val requests: Long)

/** What identifies the setup of table k: the profile, the rows, the seed and the snapshot. Equal by value, its bytes compared. */
class SetupInputs(val profile: Profile, val rows: Long, val seed: ByteArray, val snapshot: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is SetupInputs && profile == other.profile && rows == other.rows && seed.contentEquals(other.seed) && snapshot.contentEquals(other.snapshot)

    override fun hashCode(): Int = listOf(profile.hashCode(), rows.hashCode(), seed.contentHashCode(), snapshot.contentHashCode()).hashCode()

    override fun toString(): String = "SetupInputs(profile=${profile.name}, rows=$rows, seed=${Bytes.hex(seed)}, snapshot=${Bytes.hex(snapshot)})"
}

/** A group table's tree: its groups, the full ones (the file's entries) and the one still filling. */
data class Groups(
    val treeSize: Long,
    /** ⌈tree size / 256⌉: the records of the table. */
    val groups: Long,
    /** ⌊tree size / 256⌋: the group roots in the file. */
    val fullGroups: Long,
    /** The group still filling, whose root is `openRoot`; null when every group is full. */
    val openGroup: Long?,
)

/** Where a tree position's path comes from: its group's record in the table, and the group roots above it. */
data class PathPlace(
    val position: Long,
    val group: Long,
    /** Its leaf's slot in the group, and the leaf's bytes in the 8 KB record. */
    val offset: Long,
    val leafBytes: LongRange,
    /** The group's record in the table. */
    val place: RecordPlace,
    /** The column block holding its leaf: the record's first block for offsets 0 to 127, its second for 128 to 255. */
    val leafBlock: Long,
    /** Whether its group is the one still filling, whose root is `openRoot` rather than a file entry. */
    val open: Boolean,
    /** The upper siblings: group roots 0 to `fileEntries` − 1 of the file, and `openRoot` when a group is filling. */
    val fileEntries: Long,
    val openGroup: Long?,
)

/** The Dust spend file's chunks and its index, `spends-chunks`. */
data class SpendChunks(
    val entries: Long,
    /** ⌈entries / 4,096⌉ chunks, the index's entries. */
    val chunks: Long,
    val fullChunks: Long,
    /** Entries in the chunk still filling; 0 when every chunk is full. */
    val openEntries: Long,
    /** Bytes of `spends-chunks`: 8 per chunk. */
    val indexBytes: Long,
)

/** Where entry e of the Dust spend file is read from. */
data class SpendEntry(
    val entry: Long,
    /** k = ⌊e / 4,096⌋. */
    val chunk: Long,
    /** Index entry k: bytes [8k, 8k + 8) of `spends-chunks`, the byte where chunk k starts in `spends`. */
    val indexBytes: LongRange,
    /** The entries of chunk k before e, decoded and skipped. */
    val skip: Long,
)

/** Where a wallet of a known date starts: the day's index in the date map, and the position in each of the two files. */
data class DateStart(
    /** The day it starts from: its date's day, less the step back, never below 0. */
    val day: Long,
    /** The sum of the pairs 0 to `day`. */
    val positions: List<Long>,
)

/** A step back of up to this many days is what the client document suggests a wallet draw at each first sync. */
const val suggestedStepBackDays: Long = 30

/** A name's description and its entry in a manifest (Swift's `(description:entry:)`). */
private data class DescribedEntry(val description: NameDescription, val entry: NameEntry)

private fun Manifest.entryOf(name: String): DescribedEntry {
    val entry = names[name] ?: throw RangeError("the ${module.rawValue} manifest at $height has no name $name")
    return DescribedEntry(describeName(module, name), entry)
}

/**
 * The size of the tree behind a group table: the shielded `commitments.entries`, the Dust `paths.leaves` or
 * `first-coins.entries`.
 */
fun Manifest.treeSize(name: String): Long {
    val (description, _) = entryOf(name)
    val tree = description.tree ?: throw RangeError("$name is not a group table")
    return entryOf(tree.name).entry.int(tree.field) ?: throw RangeError("${tree.name} has no ${tree.field.rawValue}")
}

/** The tables of `name`; throws for a name with no table, or whose table the manifest does not serve. */
fun Manifest.tablesOf(name: String): NameTables {
    val (description, entry) = entryOf(name)
    val table = tableOfName(description) ?: throw RangeError("$name has no table")
    if (!servesTable(name)) throw RangeError("$name's table is not served at height $height")
    val geometry = profile.recordGeometry(recordBytes = table.recordBytes)
    val records = if (table.layout == TableLayout.groups) groupCount(treeSize = treeSize(name)) else entry.entries!!
    return NameTables(
        name = name, recordBytes = table.recordBytes, layout = table.layout, tables = entry.tables!!, rows = entry.rows!!,
        cols = entry.cols!!, geometry = geometry, recordsPerBlock = geometry.recordsPerBlock(rows = entry.rows), records = records,
    )
}

private fun checkTable(t: NameTables, table: Long) {
    if (table < 0 || table >= t.tables) throw RangeError("${t.name} has no table $table of ${t.tables}")
}

/** Records in table k: ⌈(records − k) / N⌉. */
fun Manifest.recordsIn(name: String, table: Long): Long {
    val t = tablesOf(name)
    checkTable(t, table)
    return recordsInTable(entries = t.records, tables = t.tables, table = table)
}

/** The column blocks holding records in table k: ⌈records / P⌉ × S, at most `cols` / `ring`. */
fun Manifest.blocksHolding(name: String, table: Long): Long {
    val t = tablesOf(name)
    checkTable(t, table)
    return profile.blocksHoldingRecords(
        recordBytes = t.recordBytes, shape = t.shape,
        records = recordsInTable(entries = t.records, tables = t.tables, table = table),
    )
}

/**
 * The column blocks of each table of `name` whose masks a wallet downloads: every block the masks route serves,
 * `cols` / `ring`, the same in every table; 0 for a name with no record.
 */
fun Manifest.blocksToDownload(name: String): Long {
    val t = tablesOf(name)
    return if (t.records == 0L) 0 else t.cols / profile.ring
}

/** The masks of every block a wallet downloads in every table of `name`, table by table. */
fun Manifest.masksOf(name: String): List<MaskPart> {
    val t = tablesOf(name)
    val blocks = blocksToDownload(name)
    val parts = mutableListOf<MaskPart>()
    for (k in 0 until t.tables) {
        for (b in 0 until blocks) parts.add(MaskPart(name = name, table = k, block = b, route = maskRoute(height = height, name = name, table = k, block = b)))
    }
    return parts.toList()
}

/** The names of the manifest whose table it serves, in the module's order: the names a wallet may query. */
val Manifest.queryNames: List<String> get() = presentNames.filter { servesTable(it) }

/**
 * The names a wallet queries at a sync, in the module's order: every name with a table but `nullifiers` and the
 * shielded `paths`.
 */
val Manifest.syncNames: List<String> get() = queryNames.filter { runCatching { describeName(module, it) }.getOrNull()?.readAt == ReadAt.sync }

/** The names whose masks a wallet keeps current at each sync, in the module's order. */
private val Manifest.maskedNames: List<String>
    get() = queryNames.filter { runCatching { describeName(module, it) }.getOrNull()?.readAt != ReadAt.history }

/**
 * The masks a wallet downloads at the manifest's height: every block the route serves, in every table of every
 * name it queries that holds records (by default every name with a table but `nullifiers`).
 */
fun Manifest.masksToDownload(names: List<String>? = null): List<MaskPart> = (names ?: maskedNames).flatMap { masksOf(it) }

/**
 * The masks a wallet downloads to read where a coin was spent, at the height of the manifest it reads: every block
 * the route serves of every nullifier table.
 */
fun Manifest.nullifierReadMasks(): List<MaskPart> = masksOf("nullifiers")

/** Where the record of `key` lies in `name`'s tables; for `nullifiers` the key is the entry's position in its file. */
fun Manifest.placeKey(name: String, key: Long): RecordPlace {
    val t = tablesOf(name)
    checkCount(key, "a key")
    if (key >= t.records) throw RangeError("$name has ${t.records} records at height $height, no key $key")
    return profile.placeRecord(recordBytes = t.recordBytes, layout = t.placement, key = key)
}

/** The call a wallet sends to `name`, whatever it reads: ⌈`callRequests` / N⌉ requests to each of its N tables. */
fun Manifest.callOf(name: String): PaddedCall {
    val tables = tablesOf(name).tables
    val perTable = profile.requestsPerTable(tables = tables)
    return PaddedCall(tables = tables, requestsPerTable = perTable, requests = tables * perTable)
}

/** The setup inputs of table k of `name`: the same for every table of a name, the seed and snapshot zeros. */
fun Manifest.setupInputs(name: String, table: Long): SetupInputs {
    val t = tablesOf(name)
    checkTable(t, table)
    return SetupInputs(profile = profile, rows = t.rows, seed = ByteArray(setupSeedBytes), snapshot = ByteArray(setupSeedBytes))
}

/**
 * The column blocks holding leaves [first, end) of a group table's tree, per table, in order: for each group
 * holding some of them, only the half or halves they fall in.
 */
fun Manifest.blocksOfLeaves(name: String, leaves: LongRange): List<MaskPart> {
    val size = treeSize(name)
    val first = leaves.lowerBound
    val end = leaves.upperBound
    checkCount(first, "a position")
    checkCount(end, "a position")
    if (end > size) throw RangeError("$name's tree has $size leaves at height $height, no leaves [$first, $end)")
    val t = tablesOf(name)
    val perBlock = leavesPerBlock(profile)
    val s = t.geometry.blocksPerRecord
    val every = (0 until s).toList()
    fun halves(g: Long): List<Long> =
        every.filter { h ->
            val from = g * groupLeaves + h * perBlock
            from < end && from + perBlock > first
        }
    val parts = mutableListOf<MaskPart>()
    if (end == first) return parts.toList()
    val g0 = first / groupLeaves
    val g1 = (end + groupLeaves - 1) / groupLeaves
    for (k in 0 until t.tables) {
        val l0 = recordsInTable(entries = g0, tables = t.tables, table = k)
        val l1 = recordsInTable(entries = g1, tables = t.tables, table = k)
        if (l1 <= l0) continue
        for (u in (l0 / t.recordsPerBlock)..((l1 - 1) / t.recordsPerBlock)) {
            val a = maxOf(l0, u * t.recordsPerBlock)
            val b = minOf(l1, (u + 1) * t.recordsPerBlock)
            val touched = if (b - a > 2) every else listOf(a, b - 1).flatMap { halves(it * t.tables + k) }.toSet().sorted()
            for (h in touched) {
                parts.add(MaskPart(name = name, table = k, block = u * s + h, route = maskRoute(height = height, name = name, table = k, block = u * s + h)))
            }
        }
    }
    return parts.toList()
}

/** The groups of a group table. */
fun Manifest.groupsOf(name: String): Groups {
    val size = treeSize(name)
    val full = fullGroups(treeSize = size)
    return Groups(
        treeSize = size, groups = groupCount(treeSize = size), fullGroups = full,
        openGroup = if (isOpenGroup(full, treeSize = size)) full else null,
    )
}

/** Where the path of tree position `position` comes from, in the group table `name`. */
fun Manifest.pathOf(name: String, position: Long): PathPlace {
    val groups = groupsOf(name)
    checkCount(position, "a position")
    if (position >= groups.treeSize) throw RangeError("$name's tree has ${groups.treeSize} leaves, no position $position")
    val g = groupOf(position = position)
    val place = placeKey(name, key = g.group)
    return PathPlace(
        position = position, group = g.group, offset = g.offset, leafBytes = g.firstByte until (g.lastByte + 1), place = place,
        leafBlock = place.firstBlock + g.offset / leavesPerBlock(profile), open = g.group == groups.openGroup,
        fileEntries = groups.fullGroups, openGroup = groups.openGroup,
    )
}

/** The entries of `file/<name>`: `entries`, or the full groups for a group-roots file. */
fun Manifest.fileEntries(name: String): Long {
    val (description, entry) = entryOf(name)
    if (description.tree != null) return fullGroups(treeSize = treeSize(name))
    return entry.entries ?: throw RangeError("$name has no entries")
}

private fun Manifest.fixedSize(name: String): Long {
    val (description, _) = entryOf(name)
    return description.fileBytes ?: throw RangeError("file/$name's entries have no fixed size")
}

/** The bytes of `file/<name>`, a file of fixed-size entries. */
fun Manifest.fileLength(name: String): Long = Math.multiplyExact(fileEntries(name), fixedSize(name))

/** Entry i of `file/<name>`: bytes [i × `fileBytes`, (i + 1) × `fileBytes`). */
fun Manifest.entryRange(name: String, entry: Long): LongRange {
    val i = entry
    val size = fixedSize(name)
    checkCount(i, "an entry")
    val n = fileEntries(name)
    if (i >= n) throw RangeError("file/$name has $n entries at height $height, no entry $i")
    return (i * size) until ((i + 1) * size)
}

/** The chunks of the Dust spend file at the manifest's height. */
fun Manifest.spendChunks(): SpendChunks {
    val (_, entry) = entryOf("spends")
    val entries = entry.entries!!
    val per = entry.chunkEntries!!
    val chunks = (entries + per - 1) / per
    return SpendChunks(entries = entries, chunks = chunks, fullChunks = entries / per, openEntries = entries % per, indexBytes = chunks * spendIndexEntryBytes)
}

/** How a wallet reads the Dust spend file from entry `e`: chunk k from its start, skipping the entries before e. */
fun Manifest.spendEntry(e: Long): SpendEntry {
    val entries = spendChunks().entries
    checkCount(e, "an entry")
    if (e >= entries) throw RangeError("the spend file has $entries entries at height $height, no entry $e")
    val per = names["spends"]!!.chunkEntries!!
    val chunk = e / per
    return SpendEntry(
        entry = e, chunk = chunk, indexBytes = (chunk * spendIndexEntryBytes) until ((chunk + 1) * spendIndexEntryBytes),
        skip = e - chunk * per,
    )
}

/** The leaves of a group one column block of its record holds: `ring` × `cellBytes` / 32, 128 under `ipir-sp-1`. */
fun leavesPerBlock(profile: Profile): Long {
    val bytes = profile.ring * profile.cellBytes
    if (bytes % leafBytes != 0L) throw RangeError("a column block of $bytes bytes does not hold whole leaves")
    return bytes / leafBytes
}

/**
 * Where a wallet of date `date` (seconds since 1970-01-01 UTC) starts, from the date map's T0 and its pairs: its date's
 * day kept within 0 and the pairs' count − 1, less `stepBackDays`, at least 0, and the sum of the pairs 0 to that day.
 */
fun dateStart(t0: Long, pairs: List<List<Long>>, date: Long, stepBackDays: Long): DateStart {
    checkCount(t0, "T0")
    checkCount(date, "a date")
    checkCount(stepBackDays, "a step back in days")
    if (pairs.isEmpty()) return DateStart(day = 0, positions = listOf(0, 0))
    val dated = minOf(pairs.size.toLong() - 1, maxOf(0L, floorDivide(date - t0, daySeconds)))
    val day = maxOf(0L, dated - stepBackDays)
    var a = 0L
    var b = 0L
    for (j in 0..day.toInt()) {
        checkCount(pairs[j][0], "a pair's value")
        checkCount(pairs[j][1], "a pair's value")
        a = Math.addExact(a, pairs[j][0])
        b = Math.addExact(b, pairs[j][1])
    }
    return DateStart(day = day, positions = listOf(a, b))
}

/** ⌊a / b⌋ for b > 0, also for a below 0 (as `Math.floor`). */
internal fun floorDivide(a: Long, b: Long): Long = if (a >= 0) a / b else -((-a + b - 1) / b)
