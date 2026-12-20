// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The IPIR+SP profile `ipir-sp-1` as the wallet sees it: its constants, the shapes it allows, and every byte length as
// a function of a table's shape. The same numbers as the Rust client crate's `profile` module. Ported from UmbraDB's
// `src/private-sync/ipir-sp/client/sizes.ts`.
//
// | Bytes | Formula | 2,048 × 2,048 |
// |---|---|---|
// | one request | 36 + 27,648 + ⌈49 × rows / 8⌉ | 40,228 |
// | one answer | 36 + 32 + ⌈22 × cols / 8⌉ | 5,700 |
// | a table's published masks | 36 + ⌈58 × cols / 8⌉ | 14,884 |
// | one decoded row | 2 × cols | 4,096 |
//
// A request does not depend on the column count: the setup is the one without the column count.
// Ported from the iOS wallet's `Sources/UmbraClient/IpirSp/IpirSizes.swift`.

package umbra.client

/** The client's view of `ipir-sp-1`. */
object IpirSp1 {
    /** The profile's name in the manifest. */
    const val profileName: String = "ipir-sp-1"

    /** Ring dimension: a column block is this many columns, and rows and columns are multiples of it. */
    const val ring: Long = 2048

    /** The most rows of a table. */
    const val maxRows: Long = 32_768

    /** The most cells of a table. */
    const val maxCells: Long = 1L shl 30

    /** The most columns of a table: `maxCells / ring`, at 2,048 rows. */
    const val maxCols: Long = maxCells / ring

    /** Every request, answer and mask file starts with a 4-byte magic and the 32-byte setup identifier. */
    const val headerBytes: Long = 36

    /** Bytes of the evaluation key in each request: 2 × 2,048 coefficients of 54 bits. */
    const val keyBytes: Long = 27_648

    /** Bits of each query coefficient, one a row. */
    const val queryBits: Long = 49

    /** Bits of each answer coefficient, one a column. */
    const val responseBits: Long = 22

    /** Bits of each published mask coefficient, two a column. */
    const val maskBits: Long = 29

    /** Bytes of randomness a request draws. */
    const val randomnessBytes: Long = 32

    /** The row counts the profile allows: 2,048, 4,096, …, 32,768. */
    val rowCounts: List<Long> = (1..(maxRows / ring)).map { it * ring }

    private fun isCount(count: Long, max: Long): Boolean = count >= ring && count <= max && count % ring == 0L

    /** Why a row count is refused, or null when the profile allows it. */
    fun rowsProblem(rows: Long): String? =
        if (isCount(rows, maxRows)) null else "a table's rows must be a multiple of $ring from $ring to $maxRows, got $rows"

    /** Why a column count is refused, or null when the profile allows it. */
    fun colsProblem(cols: Long): String? =
        if (isCount(cols, maxCols)) null else "a table's columns must be a multiple of $ring from $ring to $maxCols, got $cols"

    /** Why a shape is refused, or null when the profile allows it. */
    fun shapeProblem(rows: Long, cols: Long): String? {
        (rowsProblem(rows) ?: colsProblem(cols))?.let { return it }
        return if (Math.multiplyExact(rows, cols) > maxCells) "a table holds at most 2^30 cells, $rows × $cols is more" else null
    }

    /** Bytes of one request to a table of `rows` rows. */
    fun requestBytes(rows: Long): Long = headerBytes + keyBytes + (queryBits * rows + 7) / 8

    /** Bytes of one answer from a table of `cols` columns: header, the request's SHA-256, one coefficient a column. */
    fun responseBytes(cols: Long): Long = headerBytes + 32 + (responseBits * cols + 7) / 8

    /** Bytes of the published masks of a table of `cols` columns. */
    fun masksBytes(cols: Long): Long = headerBytes + (2 * maskBits * cols + 7) / 8

    /** Bytes of one decoded row of a table of `cols` columns: one 16-bit cell a column. */
    fun rowBytes(cols: Long): Long = 2 * cols
}
