// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// Balanced tables and capacity: how many tables a name has and the shape each allocates at a build. Ported from
// UmbraDB's `src/private-sync/tables/capacity.ts`, without `nextRecord` (the server's step at each record).
//
// - Balanced tables. A name is one table while one shape within `maxCells` (and, for a group table,
//   `groupTableMaxBlocks` blocks) holds its records. Past that it gains tables: N is the fewest whose shape holds
//   ⌈records / N⌉, and a record's table is key mod N.
// - Capacity. At a build a name's capacity is its records at that moment plus one chunk (about 6 months of growth).
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Capacity.swift`.

package umbra.client

/** A name's tables: N, and the shape each table allocates (`cols` is the allocation, not the served columns). */
data class Allocation(val tables: Long, val rows: Long, val cols: Long) {
    val shape: Shape get() = Shape(rows = rows, cols = cols)
    val layout: Layout get() = Layout(rows = rows, tables = tables)
}

/** An allocation made at a build for `capacity` records: the records then plus one chunk. */
data class Build(val tables: Long, val rows: Long, val cols: Long, val capacity: Long) {
    val allocation: Allocation get() = Allocation(tables = tables, rows = rows, cols = cols)
}

/** The tables of a name, by module and name, with the record size and the default chunk the design gives them. */
data class NamedTable(
    val module: SyncModule,
    val name: String,
    val recordBytes: Long,
    /** Records by key or groups of 256 leaves. */
    val layout: TableLayout,
    /** About 6 months of growth, in records (groups for a group table), from Mainnet's rates. */
    val defaultChunk: Long,
)

/** How a name's records are keyed: by key, or by groups of 256 leaves. */
enum class TableLayout(val rawValue: String) {
    records("records"),
    groups("groups"),
}

/**
 * The six tables of the two sync modules. A nullifier record is 33 bytes: bytes 7 to 31 of the nullifier, the height
 * it was spent at and the transaction's index there.
 */
val namedTables: List<NamedTable> = listOf(
    NamedTable(module = SyncModule.shielded, name = "commitments", recordBytes = 98, layout = TableLayout.records, defaultChunk = 28_000),
    NamedTable(module = SyncModule.shielded, name = "nullifiers", recordBytes = 33, layout = TableLayout.records, defaultChunk = 28_000),
    NamedTable(module = SyncModule.shielded, name = "paths", recordBytes = 8192, layout = TableLayout.groups, defaultChunk = 110),
    NamedTable(module = SyncModule.dust, name = "paths", recordBytes = 8192, layout = TableLayout.groups, defaultChunk = 38_000),
    NamedTable(module = SyncModule.dust, name = "first-coins", recordBytes = 64, layout = TableLayout.records, defaultChunk = 110_000),
    NamedTable(module = SyncModule.dust, name = "generation-paths", recordBytes = 8192, layout = TableLayout.groups, defaultChunk = 420),
)

/** The named table of a module; throws for a name the module does not have. */
fun namedTable(module: SyncModule, name: String): NamedTable =
    namedTables.firstOrNull { it.module == module && it.name == name } ?: throw RangeError("${module.rawValue} has no table $name")

/** No table holds more records of `recordBytes` bytes than this, whatever its shape. */
fun Profile.mostRecordsPerTable(recordBytes: Long): Long {
    val g = recordGeometry(recordBytes = recordBytes)
    val unitCols = g.blocksPerRecord * ring
    // ⌊(maxCells / unitCols) × recordsPerRow⌋, as the TypeScript computes it in doubles.
    val byCells = Math.floor(maxCells.toDouble() / unitCols.toDouble() * g.recordsPerRow.toDouble()).toLong()
    val byWidth = maxRows * (maxCols(g) / unitCols) * g.recordsPerRow
    return minOf(byCells, byWidth)
}

/** The fewest tables, at least `atLeast`, whose shape holds ⌈records / N⌉ records, and that shape. */
fun Profile.tablesFor(recordBytes: Long, records: Long, atLeast: Long = 1): Allocation {
    checkCount(records, "records")
    checkCount(atLeast, "tables", min = 1)
    val most = mostRecordsPerTable(recordBytes = recordBytes)
    var tables = maxOf(atLeast, (records + most - 1) / most)
    while (true) {
        val shape = shapeFor(recordBytes = recordBytes, records = (records + tables - 1) / tables)
        if (shape != null) return Allocation(tables = tables, rows = shape.rows, cols = shape.cols)
        tables += 1
    }
}

/** The allocation at a build: capacity = `entries` + `chunk`, at least the `tables` the name has. */
fun Profile.planBuild(recordBytes: Long, entries: Long, chunk: Long, tables: Long? = null): Build {
    checkCount(entries, "entries")
    checkCount(chunk, "a chunk", min = 1)
    val capacity = entries + chunk
    val a = tablesFor(recordBytes = recordBytes, records = capacity, atLeast = tables ?: 1)
    return Build(tables = a.tables, rows = a.rows, cols = a.cols, capacity = capacity)
}

/**
 * The columns a name of `entries` records serves: the blocks holding records in its fullest table (table 0), at
 * least one unit. Throws when the allocation does not hold them, or is wider than a table of these records may be.
 */
fun Profile.servedCols(recordBytes: Long, allocation: Allocation, entries: Long): Long {
    checkShape(allocation.shape)
    checkCount(allocation.tables, "tables", min = 1)
    val g = recordGeometry(recordBytes = recordBytes)
    val widest = maxCols(g)
    if (allocation.cols > widest) {
        throw RangeError("a table of $recordBytes-byte records is at most $widest columns wide, got ${allocation.rows} × ${allocation.cols}")
    }
    val records = recordsInTable(entries = entries, tables = allocation.tables, table = 0)
    val cols = colsFor(g, rows = allocation.rows, records = records)
    if (cols > allocation.cols) {
        throw RangeError("$entries records do not fit ${allocation.tables} tables of ${allocation.rows} × ${allocation.cols}")
    }
    return cols
}
