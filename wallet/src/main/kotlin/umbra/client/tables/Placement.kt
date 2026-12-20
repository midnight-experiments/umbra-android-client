// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// Where a record lies: from its key to its table, row and columns, and back. The wallet runs it to know which row to
// request and which columns of the answer to decode. Ported from UmbraDB's `src/private-sync/tables/placement.ts`.
//
// - Key. The tree position for a `commitments` record; the group, ⌊position / 256⌋, for a group record (`paths`,
//   `generation-paths`); the map index for a first coin; for a nullifier, its entry's position in the nullifier file.
// - Table and index. With N balanced tables of a name, a record's table is k = key mod N and its index there
//   l = ⌊key / N⌋.
// - Block, row and slot. With P records a unit of S blocks: unit b = ⌊l / P⌋, r = l mod P, row = ⌊r / records per
//   row⌋, slot = r mod records per row. Its first column is b × S × `ring` + slot × E.
// - Safe integers. A key whose columns would pass 2^53 − 1 is refused, as the TypeScript refuses it.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Placement.swift`.

package umbra.client

/** The leaves of a group, fixed by the manifest's format. */
const val groupLeaves: Long = 256

/** Bytes of one leaf (a commitment) in a group record. */
const val leafBytes: Long = 32

/** Bytes of a group record: its 256 commitments. */
const val groupRecordBytes: Long = groupLeaves * leafBytes

/** What a name's placement depends on: the tables' rows and N, the number of tables. */
data class Layout(val rows: Long, val tables: Long)

/** Where a record lies. */
data class RecordPlace(
    val key: Long,
    /** k: its table, key mod N. */
    val table: Long,
    /** l: its index in that table, ⌊key / N⌋. */
    val index: Long,
    /** b: its unit of S column blocks (its column block when S = 1). */
    val unit: Long,
    val row: Long,
    val slot: Long,
    /** The column blocks it spans, b × S to b × S + S − 1. */
    val firstBlock: Long,
    val lastBlock: Long,
    /** The columns it spans, E of them. */
    val firstColumn: Long,
    val lastColumn: Long,
)

/** A tree position's group: the key of its group record, and where its leaf lies in that record. */
data class GroupPlace(
    val position: Long,
    /** ⌊position / 256⌋. */
    val group: Long,
    /** position mod 256: the leaf's slot in the group. */
    val offset: Long,
    /** The leaf's bytes in the group record, [firstByte, lastByte]. */
    val firstByte: Long,
    val lastByte: Long,
)

private fun Profile.checkLayout(layout: Layout) {
    if (layout.rows <= 0 || layout.rows % ring != 0L || layout.rows > maxRows) {
        throw RangeError("rows must be a multiple of $ring from $ring to $maxRows, got ${layout.rows}")
    }
    checkCount(layout.tables, "tables", min = 1)
}

/** Where the record of `key` lies, for records of `recordBytes` bytes in a name of `layout`. */
fun Profile.placeRecord(recordBytes: Long, layout: Layout, key: Long): RecordPlace {
    checkLayout(layout)
    checkCount(key, "a key")
    val g = recordGeometry(recordBytes = recordBytes)
    val p = g.recordsPerBlock(rows = layout.rows)
    val table = key % layout.tables
    val index = key / layout.tables
    val unit = index / p
    val r = index % p
    val row = r / g.recordsPerRow
    val slot = r % g.recordsPerRow
    val firstBlock = unit * g.blocksPerRecord
    val firstColumn = firstBlock * ring + slot * g.cellsPerRecord
    val lastColumn = firstColumn + g.cellsPerRecord - 1
    if (lastColumn > maxSafeInteger) {
        throw RangeError("the record of key $key lies past column 2^53 − 1 in tables of ${layout.rows} rows")
    }
    return RecordPlace(
        key = key, table = table, index = index, unit = unit, row = row, slot = slot, firstBlock = firstBlock,
        lastBlock = firstBlock + g.blocksPerRecord - 1, firstColumn = firstColumn, lastColumn = lastColumn,
    )
}

/** The key of the record at a table's unit, row and slot: the inverse of `placeRecord`. */
fun Profile.keyOf(recordBytes: Long, layout: Layout, table: Long, unit: Long, row: Long, slot: Long): Long {
    checkLayout(layout)
    val g = recordGeometry(recordBytes = recordBytes)
    checkCount(unit, "a unit")
    if (table < 0 || table >= layout.tables) throw RangeError("no table $table of ${layout.tables}")
    if (row < 0 || row >= layout.rows) throw RangeError("no row $row of ${layout.rows}")
    if (slot < 0 || slot >= g.recordsPerRow) throw RangeError("no slot $slot of ${g.recordsPerRow}")
    val index = Math.addExact(Math.multiplyExact(unit, g.recordsPerBlock(rows = layout.rows)), row * g.recordsPerRow + slot)
    val key = Math.addExact(Math.multiplyExact(index, layout.tables), table)
    if (key > maxSafeInteger) {
        throw RangeError("the record at unit $unit, row $row, slot $slot of table $table has a key past 2^53 − 1")
    }
    return key
}

/**
 * The key of the record holding the cell at `row` and `column` of table `table`, or null for a cell past the last
 * whole record of its block's row, which holds zeros.
 */
fun Profile.keyAtCell(recordBytes: Long, layout: Layout, table: Long, row: Long, column: Long): Long? {
    checkLayout(layout)
    checkCount(column, "a column")
    val g = recordGeometry(recordBytes = recordBytes)
    val unitWidth = g.blocksPerRecord * ring
    val unit = column / unitWidth
    val slot = (column - unit * unitWidth) / g.cellsPerRecord
    if (slot >= g.recordsPerRow) return null
    return keyOf(recordBytes = recordBytes, layout = layout, table = table, unit = unit, row = row, slot = slot)
}

/**
 * The column blocks holding records in a table of `shape` with `records` records: ⌈records / P⌉ × S, at most the
 * shape's.
 */
fun Profile.blocksHoldingRecords(recordBytes: Long, shape: Shape, records: Long): Long {
    checkCount(records, "records")
    val g = recordGeometry(recordBytes = recordBytes)
    val perBlock = g.recordsPerBlock(rows = shape.rows)
    val blocks = (records + perBlock - 1) / perBlock * g.blocksPerRecord
    return minOf(blocks, shape.cols / ring)
}

/** Requests to each table of a name in one call: ⌈`callRequests` / N⌉. */
fun Profile.requestsPerTable(tables: Long): Long {
    checkCount(tables, "tables", min = 1)
    return (callRequests + tables - 1) / tables
}

/** Records in table k of a name of `entries` records in `tables` tables: ⌈(entries − k) / N⌉. */
fun recordsInTable(entries: Long, tables: Long, table: Long): Long {
    checkCount(entries, "entries")
    checkCount(tables, "tables", min = 1)
    if (table < 0 || table >= tables) throw RangeError("no table $table of $tables")
    return maxOf(0L, ceilDivide(entries - table, tables))
}

/** ⌈a / b⌉ for b > 0, also for a below 0 (as `Math.ceil`). */
internal fun ceilDivide(a: Long, b: Long): Long = if (a >= 0) (a + b - 1) / b else -((-a) / b)

/** The group of a tree position, and its leaf's bytes in the 8 KB group record. */
fun groupOf(position: Long): GroupPlace {
    checkCount(position, "a position")
    val group = position / groupLeaves
    val offset = position % groupLeaves
    return GroupPlace(position = position, group = group, offset = offset, firstByte = offset * leafBytes, lastByte = offset * leafBytes + leafBytes - 1)
}

/** The group records of a tree of `treeSize` leaves: ⌈treeSize / 256⌉, the last one still filling unless it is full. */
fun groupCount(treeSize: Long): Long {
    checkCount(treeSize, "a tree's size")
    return (treeSize + groupLeaves - 1) / groupLeaves
}

/** The full groups of a tree of `treeSize` leaves: ⌊treeSize / 256⌋. */
fun fullGroups(treeSize: Long): Long {
    checkCount(treeSize, "a tree's size")
    return treeSize / groupLeaves
}

/** Whether `group` is the one still filling in a tree of `treeSize` leaves (its root is the manifest's `openRoot`). */
fun isOpenGroup(group: Long, treeSize: Long): Boolean {
    checkCount(group, "a group")
    return group == fullGroups(treeSize = treeSize) && group < groupCount(treeSize = treeSize)
}
