// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The IPIR+SP profile a table layout is computed for, and every byte length that follows from a table's shape: the
// server and a wallet run the same functions. Ported from UmbraDB's `src/private-sync/tables/profile.ts`.
//
// A profile is named in the manifest (`profile.name`) with the five values the layout rules use: `ring`, `cellBytes`,
// `maxRows`, `maxCells` and `callRequests`. The name also fixes the wire sizes, which the manifest does not repeat.
//
// | Bytes | Formula | At 2,048 × 2,048 |
// |---|---|---|
// | one request | 36 + 27,648 + ⌈49 · rows / 8⌉ | 40,228 |
// | one answer | 36 + 32 + ⌈22 · cols / 8⌉ | 5,700 |
// | one column block's masks | 58 · 2,048 / 8 | 14,848 |
// | the cells | 2 · rows · cols | 8,388,608 |
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Profile.swift`.

package umbra.client

/** An IPIR+SP profile: the manifest's values and the wire sizes its name fixes. */
data class Profile(
    /** The manifest's `profile.name`. A client built for another profile refuses it. */
    val name: String,
    /** The ring dimension: rows and columns are multiples of it; a column block is `ring` columns. */
    val ring: Long,
    /** Bytes of one cell. */
    val cellBytes: Long,
    /** Most rows of one table. */
    val maxRows: Long,
    /** Most cells of one table. */
    val maxCells: Long,
    /** Requests in every call. */
    val callRequests: Long,
    /** The magic and setup identifier every request, answer and mask file starts with. */
    val headerBytes: Long,
    /** The evaluation key every request carries. */
    val keyBytes: Long,
    /** Bits of a request's coefficient for each row. */
    val queryBits: Long,
    /** Bits of an answer's coefficient for each column. */
    val answerBits: Long,
    /** The digest of its request an answer carries. */
    val answerDigestBytes: Long,
    /** Bits of one column's masks (two masks). */
    val maskBits: Long,
    /** The server's compiled packing matrix of one column block. */
    val packingBytes: Long,
) {
    private fun multipleOfRing(n: Long): Boolean = n > 0 && n <= maxSafeInteger && n % ring == 0L

    private fun shapeProblem(shape: Shape): String? {
        if (!multipleOfRing(shape.rows) || !multipleOfRing(shape.cols)) {
            return "rows and columns must be non-zero multiples of $ring, got ${shape.rows} × ${shape.cols}"
        }
        if (shape.rows > maxRows) return "a table has at most $maxRows rows, got ${shape.rows}"
        val cells = multipliedOrNull(shape.rows, shape.cols)
        if (cells == null || cells > maxCells) {
            return "a table has at most $maxCells cells, ${shape.rows} × ${shape.cols} is more"
        }
        return null
    }

    /** Whether the profile admits a table of `shape`. */
    fun isShape(shape: Shape): Boolean = shapeProblem(shape) == null

    /** Throws a `RangeError` unless the profile admits a table of `shape`. */
    fun checkShape(shape: Shape) {
        shapeProblem(shape)?.let { throw RangeError(it) }
    }

    private fun checkSide(n: Long, what: String) {
        if (!multipleOfRing(n)) throw RangeError("$what must be a non-zero multiple of $ring, got $n")
    }

    /** Bytes of one request to a table of `rows` rows (it does not depend on the columns). */
    fun requestBytes(rows: Long): Long {
        checkSide(rows, "rows")
        if (rows > maxRows) throw RangeError("a table has at most $maxRows rows, got $rows")
        return headerBytes + keyBytes + (queryBits * rows + 7) / 8
    }

    /** Bytes of one answer from a table of `cols` columns. */
    fun answerBytes(cols: Long): Long {
        checkSide(cols, "columns")
        return headerBytes + answerDigestBytes + (Math.multiplyExact(answerBits, cols) + 7) / 8
    }

    /** One request and its answer: what the shape rule makes fewest. */
    fun exchangeBytes(shape: Shape): Long = requestBytes(rows = shape.rows) + answerBytes(cols = shape.cols)

    /** The column blocks of `cols` columns. */
    fun columnBlocks(cols: Long): Long {
        checkSide(cols, "columns")
        return cols / ring
    }

    /** Bytes of one column block's masks, which a wallet downloads per table state. */
    val blockMasksBytes: Long get() = maskBits * ring / 8

    /** Bytes of the masks of every column block of `cols` columns. */
    fun masksBytes(cols: Long): Long = Math.multiplyExact(columnBlocks(cols = cols), blockMasksBytes)

    /** Bytes of a table's cells. */
    fun cellsBytes(shape: Shape): Long {
        checkShape(shape)
        return shape.rows * shape.cols * cellBytes
    }

    /** A server's memory for `tables` tables of `shape`: the cells and the packing of each column block. */
    fun memoryBytes(shape: Shape, tables: Long = 1): Long {
        checkCount(tables, "tables", min = 1)
        return Math.multiplyExact(tables, Math.addExact(cellsBytes(shape), Math.multiplyExact(columnBlocks(cols = shape.cols), packingBytes)))
    }

    /** The size of one padded call to a name of `tables` tables of `shape`: ⌈`callRequests` / N⌉ requests to each. */
    fun callSize(shape: Shape, tables: Long = 1): CallSize {
        checkCount(tables, "tables", min = 1)
        val requests = tables * ((callRequests + tables - 1) / tables)
        return CallSize(
            requests = requests,
            up = Math.multiplyExact(requests, requestBytes(rows = shape.rows)),
            down = Math.multiplyExact(requests, answerBytes(cols = shape.cols)),
        )
    }

    companion object {
        /** The profile every table of this design uses. */
        val ipirSp1: Profile = Profile(
            name = "ipir-sp-1", ring = 2048, cellBytes = 2, maxRows = 32768, maxCells = 1L shl 30, callRequests = 32, headerBytes = 36,
            keyBytes = 27_648, queryBits = 49, answerBits = 22, answerDigestBytes = 32, maskBits = 58, packingBytes = 33_600_000,
        )
    }
}

/** A table's shape: `rows × cols` cells. */
data class Shape(val rows: Long, val cols: Long)

/** A call to a name of `tables` tables of a shape: its requests in all and its bytes each way. */
data class CallSize(
    /** Requests in all: N × ⌈`callRequests` / N⌉. */
    val requests: Long,
    /** Bytes the wallet sends. */
    val up: Long,
    /** Bytes the server answers. */
    val down: Long,
)

/** `a × b`, or null past 2^63 − 1 (Swift's `multipliedReportingOverflow`). */
internal fun multipliedOrNull(a: Long, b: Long): Long? =
    try {
        Math.multiplyExact(a, b)
    } catch (e: ArithmeticException) {
        null
    }
