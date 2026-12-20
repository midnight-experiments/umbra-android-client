// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// A table's masks as the IPIR+SP client loads them (`ipir-sp/request-and-answer.md`, "The masks"): the magic `RNP3`,
// the table's setup identifier, every served block's first mask in block order, then every block's second mask. The
// server publishes one block's masks at a time, with no header, so the wallet computes the identifier itself
// (`ipir-sp/setup-identifier.md`): the SHA-256 of 283 bytes that depend on the profile and the rows alone. Ported from
// the web wallet's `src/pir/masks.ts`.
// Ported from the iOS wallet's `Sources/UmbraClient/IpirSp/MasksFile.swift`.

package umbra.client

/** The masks file of a table of `ipir-sp-1`, from its served column blocks' masks. */
object MasksFile {
    /** The magic every masks file starts with. */
    val magic: ByteArray get() = Bytes.ascii("RNP3")

    /** Bytes of one column block's masks under `ipir-sp-1`: two masks of 2,048 words of 29 bits. */
    const val blockMasksBytes: Int = 14_848

    /** Bytes of one of a block's two masks. */
    const val halfBlockBytes: Int = blockMasksBytes / 2

    /** The bytes the setup identifier of a table of `rows` rows hashes: 283 of them. */
    fun setupIdentifierInput(rows: Long): ByteArray {
        val u64 = { value: ULong -> Bytes.littleEndian(value, count = 8) }
        // d, q, p, gadget bits, digits, dropped bits, sampler (Gaussian).
        val parameters: List<ULong> = listOf(2048uL, 1uL shl 54, 1uL shl 16, 19uL, 2uL, 16uL, 0uL)
        return Bytes.concat(
            listOf(Bytes.ascii("ipir-sp/native/v1/setup"), Bytes.ascii("/umbradb-without-columns-v1/"), Bytes.ascii("reinspiring-native-experimental-v1"))
                + parameters.map(u64)
                + listOf(
                    Bytes.ascii("/two-mask-one-key-v1/"), Bytes.ascii("/rounded-public-masks-v1/"), u64(29uL), u64(rows.toULong()), u64(49uL), u64(22uL),
                    ByteArray(32), ByteArray(32),
                ),
        )
    }

    /** The setup identifier of an `ipir-sp-1` table of `rows` rows, without the column count: 32 bytes. */
    fun setupIdentifier(rows: Long): ByteArray {
        val input = setupIdentifierInput(rows = rows)
        if (input.size != 283) throw Failure("the setup identifier hashes 283 bytes, built ${input.size}")
        return Bytes.sha256(input)
    }

    /** The masks file of a table of `rows` rows from its served blocks' masks, block 0 first. */
    fun file(rows: Long, blocks: List<ByteArray>): ByteArray {
        for ((b, block) in blocks.withIndex()) {
            if (block.size != blockMasksBytes) throw Failure("block $b's masks are ${block.size} bytes, not $blockMasksBytes")
        }
        return Bytes.concat(
            listOf(magic, setupIdentifier(rows = rows)) + blocks.map { it.copyOfRange(0, halfBlockBytes) } +
                blocks.map { it.copyOfRange(halfBlockBytes, it.size) },
        )
    }

    /**
     * The served blocks' masks of a masks file: the inverse of `file`. Throws for a file of another magic, identifier or
     * length than a table of `rows` rows and `cols` columns has.
     */
    fun blocks(of: ByteArray, rows: Long, cols: Long): List<ByteArray> {
        val file = of
        if (file.size.toLong() != IpirSp1.masksBytes(cols = cols)) {
            throw Failure("the masks file of $cols columns is ${IpirSp1.masksBytes(cols = cols)} bytes, got ${file.size}")
        }
        if (!file.copyOfRange(0, 4).contentEquals(magic)) throw Failure("a masks file starts with RNP3")
        val header = IpirSp1.headerBytes.toInt()
        if (!file.copyOfRange(4, header).contentEquals(setupIdentifier(rows = rows))) {
            throw Failure("the masks file is not of the setup of $rows rows")
        }
        val count = (cols / IpirSp1.ring).toInt()
        val body = file.copyOfRange(header, file.size)
        return (0 until count).map { b ->
            body.copyOfRange(b * halfBlockBytes, (b + 1) * halfBlockBytes) +
                body.copyOfRange((count + b) * halfBlockBytes, (count + b + 1) * halfBlockBytes)
        }
    }
}
