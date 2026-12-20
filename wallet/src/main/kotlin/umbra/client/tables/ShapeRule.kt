// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The shape rule: the rows and columns of a table that holds a number of records, column block first. Ported from
// UmbraDB's `src/private-sync/tables/shape.ts`.
//
// - Records. A record of B bytes takes E = ⌈B / `cellBytes`⌉ cells side by side in one row, and spans S = ⌈E / `ring`⌉
//   column blocks. A row of a block holds ⌊`ring` / E⌋ records when S = 1, and one record per S blocks otherwise. With
//   `rows` rows a block (a unit of S blocks) holds P = `rows` × that many.
// - Column block first. Records fill one block, row by row, before the next block starts, so a table of n records has
//   ⌈n / P⌉ units of S blocks, at least one.
// - The rule. Among the row counts the profile allows (multiples of `ring` up to `maxRows`), the shape whose columns
//   hold the records and whose request plus answer is fewest bytes, at most `maxCells` cells. Ties go to fewer cells,
//   then to fewer rows.
// - Group tables (`paths`, `generation-paths`), whose records span two blocks, are at most `groupTableMaxBlocks` column
//   blocks wide: 4 groups a row.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/ShapeRule.swift`.

package umbra.client

/** How a record of some size lies in a table. */
data class RecordGeometry(
    val recordBytes: Long,
    /** E: the cells of one record. */
    val cellsPerRecord: Long,
    /** S: the column blocks one record spans. */
    val blocksPerRecord: Long,
    /** Records side by side in a row of one block, or 1 per S blocks when S > 1. */
    val recordsPerRow: Long,
) {
    /** P: the records one block holds at `rows` rows (one unit of S blocks when a record spans several). */
    fun recordsPerBlock(rows: Long): Long = rows * recordsPerRow
}

/** The most column blocks a group table spans: 4 groups a row, each group's 8,192-byte record two blocks side by side. */
const val groupTableMaxBlocks: Long = 8

/** E, S and the records a row holds, for records of `recordBytes` bytes. */
fun Profile.recordGeometry(recordBytes: Long): RecordGeometry {
    checkCount(recordBytes, "a record's size", min = 1)
    val cellsPerRecord = (recordBytes + cellBytes - 1) / cellBytes
    val blocksPerRecord = (cellsPerRecord + ring - 1) / ring
    val cells = multipliedOrNull(ring, blocksPerRecord)?.let { multipliedOrNull(it, ring) }
    if (cells == null || cells > maxCells) {
        throw RangeError("a record of $recordBytes bytes is larger than one table of $maxCells cells")
    }
    val recordsPerRow = if (blocksPerRecord == 1L) ring / cellsPerRecord else 1
    return RecordGeometry(recordBytes = recordBytes, cellsPerRecord = cellsPerRecord, blocksPerRecord = blocksPerRecord, recordsPerRow = recordsPerRow)
}

/**
 * The most columns a table of these records may have: `groupTableMaxBlocks` blocks for records that span several
 * blocks (one record wide for a record wider than that), and every width `maxCells` allows for records one block
 * wide.
 */
fun Profile.maxCols(`for`: RecordGeometry): Long {
    if (`for`.blocksPerRecord == 1L) return maxCells / ring
    return maxOf(groupTableMaxBlocks, `for`.blocksPerRecord) * ring
}

/** The columns of `records` records at `rows` rows, column block first: whole units of S blocks, at least one. */
fun Profile.colsFor(geometry: RecordGeometry, rows: Long, records: Long): Long {
    checkCount(records, "records")
    val perBlock = geometry.recordsPerBlock(rows = rows)
    return Math.multiplyExact(Math.multiplyExact(maxOf(1L, (records + perBlock - 1) / perBlock), geometry.blocksPerRecord), ring)
}

/** The whole units of S blocks in `cols` columns. */
fun Profile.unitsOf(geometry: RecordGeometry, cols: Long): Long = cols / (geometry.blocksPerRecord * ring)

/** The records a table of `shape` holds, column block first. */
fun Profile.capacityOf(geometry: RecordGeometry, shape: Shape): Long =
    unitsOf(geometry, cols = shape.cols) * geometry.recordsPerBlock(rows = shape.rows)

/** The smallest table of records of `recordBytes` bytes: `ring` rows, one unit of S blocks. */
fun Profile.smallestShape(recordBytes: Long): Shape {
    val geometry = recordGeometry(recordBytes = recordBytes)
    return Shape(rows = ring, cols = geometry.blocksPerRecord * ring)
}

/**
 * The shape of one table of `records` records of `recordBytes` bytes, by the rule; null when no shape within
 * `maxCells`, and for group records within `groupTableMaxBlocks` blocks, holds them.
 */
fun Profile.shapeFor(recordBytes: Long, records: Long): Shape? {
    checkCount(records, "records")
    val geometry = recordGeometry(recordBytes = recordBytes)
    val widest = maxCols(geometry)
    var best: Shape? = null
    var bestCost = Long.MAX_VALUE
    var rows = ring
    while (rows <= maxRows) {
        val cols = colsFor(geometry, rows = rows, records = records)
        if (Math.multiplyExact(rows, cols) <= maxCells && cols <= widest) {
            val candidate = Shape(rows = rows, cols = cols)
            val cost = exchangeBytes(candidate)
            val held = best
            if (held == null || cost < bestCost || (cost == bestCost && candidate.rows * candidate.cols < held.rows * held.cols)) {
                best = candidate
                bestCost = cost
            }
        }
        rows += ring
    }
    return best
}
