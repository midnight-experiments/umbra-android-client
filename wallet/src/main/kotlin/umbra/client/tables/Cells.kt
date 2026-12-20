// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// A record's bytes as a table's cells, and back: a wallet reads a record from the cells of its answer's row. Ported
// from UmbraDB's `src/private-sync/tables/cells.ts`, the wallet's half (the runs a server writes are not ported).
//
// A record of B bytes is E = ⌈B / 2⌉ cells of 16 bits: cell j is byte 2j (its low 8 bits) and byte 2j + 1 (its high 8
// bits), little-endian; the last cell of an odd-length record has a zero high byte. Its E cells lie side by side in
// one row, from its first column (`placeRecord`).
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Cells.swift`.

package umbra.client

/** The cells of `bytes`, little-endian (cell j is bytes 2j and 2j + 1), `cells` of them (zeros after the bytes). */
fun recordCells(bytes: ByteArray, cells: Long? = null): List<UShort> {
    val count = cells ?: ((bytes.size + 1) / 2).toLong()
    checkCount(count, "a record's cells")
    if (bytes.size > 2 * count) throw RangeError("${bytes.size} bytes do not fit $count cells")
    val out = IntArray(Math.toIntExact(count))
    val whole = bytes.size shr 1
    for (j in 0 until whole) out[j] = (bytes[2 * j].toInt() and 0xff) or ((bytes[2 * j + 1].toInt() and 0xff) shl 8)
    if (bytes.size and 1 == 1) out[whole] = bytes[bytes.size - 1].toInt() and 0xff
    return out.map { it.toUShort() }
}

/** The first `length` bytes the cells hold, little-endian: the inverse of `recordCells`. */
fun bytesOfCells(cells: List<UShort>, length: Long? = null): ByteArray {
    val count = length ?: (cells.size.toLong() * 2)
    checkCount(count, "a length")
    if (count > cells.size.toLong() * 2) throw RangeError("${cells.size} cells hold no $count bytes")
    val out = ByteArray(count.toInt())
    for (b in 0 until count.toInt()) {
        val cell = cells[b shr 1].toInt()
        out[b] = (if (b and 1 == 0) cell and 0xff else cell shr 8).toByte()
    }
    return out
}

/**
 * The record of `key` from the cells of its row as an answer gives them (`rowCells[c]` the cell at column c of
 * the table): its E cells from its first column, as bytes.
 */
fun Profile.recordOfRow(recordBytes: Long, layout: Layout, key: Long, rowCells: List<UShort>): ByteArray {
    val g = recordGeometry(recordBytes = recordBytes)
    val place = placeRecord(recordBytes = recordBytes, layout = layout, key = key)
    if (place.lastColumn >= rowCells.size) {
        throw RangeError("the record of key $key lies past the ${rowCells.size} columns of the row given")
    }
    val first = place.firstColumn.toInt()
    return bytesOfCells(rowCells.subList(first, first + g.cellsPerRecord.toInt()), length = recordBytes)
}
