// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The ledger's Merkle tree hash, from the ledger's own functions, for the Merkle library, which takes its hash as a
// `TreeHash`. Ported from UmbraDB's `src/ledger/merkle-hash.ts`. The functions come from the Rust library (phase 3 of
// the iOS plan joins them); this file only shapes their inputs and outputs.
//
// - `node`: `transientHash` over two field atoms, the ledger's `transient_hash(&[left, right])`. A field atom is the
//   element's little-endian bytes without their trailing zero bytes, and so is the hash it returns.
// - `leaf`: `degradeToTransient` of the stored 32-byte value, its bytes 0 to 30 as a field element.
//
// What a position of each tree stores: the Zswap commitment tree the coin commitment; the Dust commitment tree the
// Dust commitment as 32 little-endian bytes; the Dust generation tree the generation record's hash, `generationValue`,
// rewritten in place when the record's Night is spent.
// Ported from the iOS wallet's `Sources/UmbraClient/Merkle/LedgerHash.swift`.

package umbra.client

/** What the hash takes from the ledger. */
interface LedgerHashFunctions {
    /**
     * The ledger's `transient_hash` over field atoms (each an element's little-endian bytes without trailing zeros);
     * returns one field atom.
     */
    fun transientHash(atoms: List<ByteArray>): ByteArray

    /** The ledger's `degrade_to_transient` of a stored 32-byte value: its bytes 0 to 30 as one field atom. */
    fun degradeToTransient(value: ByteArray): ByteArray
}

/** A Dust generation record, as the ledger's `DustGenerationInfo` gives it. Equal by value, its bytes compared. */
class GenerationRecord(
    /** The Night's value, in stars (a u128). */
    val value: Unsigned128,
    /** The owner's Dust public key, a field element as 32 little-endian bytes. */
    val owner: ByteArray,
    /** The Night output's initial nonce: 32 bytes. */
    val nonce: ByteArray,
    /** The time the Night was spent, in seconds; null while it is unspent (the ledger's `Timestamp::MAX`). */
    val dtime: ULong?,
) {
    override fun equals(other: Any?): Boolean =
        other is GenerationRecord && value == other.value && owner.contentEquals(other.owner) && nonce.contentEquals(other.nonce) && dtime == other.dtime

    override fun hashCode(): Int = listOf(value.hashCode(), owner.contentHashCode(), nonce.contentHashCode(), dtime.hashCode()).hashCode()

    override fun toString(): String = "GenerationRecord(value=$value, owner=${Bytes.hex(owner)}, nonce=${Bytes.hex(nonce)}, dtime=$dtime)"
}

/** `bytes` without its trailing zero bytes: a field atom. */
internal fun fieldAtom(bytes: ByteArray): ByteArray {
    var end = bytes.size
    while (end > 0 && bytes[end - 1] == 0.toByte()) end -= 1
    return bytes.copyOfRange(0, end)
}

/** A field atom as 32 little-endian bytes. */
internal fun fieldElement(atom: ByteArray): ByteArray {
    if (atom.size > nodeBytes) throw Failure("the ledger returned something other than one field element")
    return atom.copyOf(nodeBytes)
}

/** The tree hash of the ledger's functions. */
class LedgerTreeHash(val ledger: LedgerHashFunctions) : TreeHash {
    override fun leaf(value: ByteArray): ByteArray {
        if (value.size != nodeBytes) throw RangeError("a stored value has $nodeBytes bytes, not ${value.size}")
        return fieldElement(ledger.degradeToTransient(value))
    }

    override fun node(left: ByteArray, right: ByteArray): ByteArray =
        fieldElement(ledger.transientHash(listOf(fieldAtom(left), fieldAtom(right))))
}

/**
 * The value a generation record's position stores: the ledger's `merkle_hash`, `upgrade_from_transient` of
 * `transient_hash` over the record's field representation (value, owner, the nonce's byte 31 then its bytes 0 to 30,
 * dtime in seconds), so 32 bytes whose byte 31 is zero.
 */
fun generationValue(ledger: LedgerHashFunctions, record: GenerationRecord): ByteArray {
    if (record.nonce.size != nodeBytes) throw RangeError("a generation record's nonce has $nodeBytes bytes, not ${record.nonce.size}")
    if (record.owner.size != nodeBytes || !FieldElement.less(record.owner, scalarFieldPrime)) {
        throw RangeError("a generation record's owner is not a field element")
    }
    val atoms = listOf(
        fieldAtom(record.value.littleEndianBytes(count = 16)!!),
        fieldAtom(record.owner),
        fieldAtom(record.nonce.copyOfRange(nodeBytes - 1, nodeBytes)),
        fieldAtom(record.nonce.copyOfRange(0, nodeBytes - 1)),
        fieldAtom(Bytes.littleEndian(record.dtime ?: ULong.MAX_VALUE, count = 8)),
    )
    val hash = fieldElement(ledger.transientHash(atoms))
    hash[nodeBytes - 1] = 0
    return hash
}
