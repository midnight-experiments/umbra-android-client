// The wallet's half of a shielded output (`shielded/read-record.md`): the six pads of the entry's point, elements 1 to 5
// rebuilt from the read record, the coin decrypted as the ledger does, and its commitment recomputed with the wallet's
// own coin public key. A match of the commitments file is settled when the commitment's first 16 bytes are the
// record's. Ported from the web wallet's `src/sync/shielded-crypto.ts`; the pads and the commitment are the Rust
// library's.
// Ported from the iOS wallet's Sources/UmbraWallet/Sync/ShieldedCrypto.swift.

package umbra.wallet

import uniffi.ps_client.WalletKeys
import umbra.client.Bytes
import umbra.client.Unsigned128
import umbra.client.commitmentPointBytes
import umbra.client.readRecordParts
import umbra.client.rebuildElements
import umbra.client.scalarFieldPrime

/** A shielded coin as the ledger takes it: its nonce and token type, 32 bytes each, and its value (below 2^128). */
class LedgerCoin(val nonce: ByteArray, val type: ByteArray, val value: Unsigned128) {
    override fun equals(other: Any?): Boolean =
        other is LedgerCoin && nonce.contentEquals(other.nonce) && type.contentEquals(other.type) && value == other.value

    override fun hashCode(): Int = listOf(nonce.contentHashCode(), type.contentHashCode(), value.hashCode()).hashCode()

    override fun toString(): String = "LedgerCoin(nonce=${Bytes.hex(nonce)}, type=${Bytes.hex(type)}, value=$value)"
}

/**
 * The coin elements 1 to 5 (5 × 32 bytes) decrypt to under `pads` (6 × 32 bytes), or null when a message is out of its
 * range: m1 and m3 below 2^8, m2 and m4 below 2^248, m5 below 2^128.
 */
fun coinOf(elements: ByteArray, pads: ByteArray): LedgerCoin? {
    val m = mutableListOf<ByteArray>()
    for (i in 1..5) {
        val e = elements.copyOfRange(32 * (i - 1), 32 * i)
        val pad = pads.copyOfRange(32 * i, 32 * i + 32)
        m.add(Field.subtract(Field.reduce(e), Field.reduce(pad)))
    }
    fun below(x: ByteArray, bytes: Int): Boolean = (bytes until x.size).all { x[it] == 0.toByte() }
    if (!(below(m[0], 1) && below(m[1], 31) && below(m[2], 1) && below(m[3], 31) && below(m[4], 16))) return null
    // The ledger encodes 32 bytes as (the last byte, bytes 0 to 30).
    val nonce = m[1].copyOfRange(0, 31) + byteArrayOf(m[0][0])
    val type = m[3].copyOfRange(0, 31) + byteArrayOf(m[2][0])
    return LedgerCoin(nonce = nonce, type = type, value = Unsigned128(littleEndian = m[4], count = 16))
}

/** A match settled: the coin, and its whole commitment. */
class SettledCoin(val coin: LedgerCoin, val commitment: ByteArray)

/** Swift's `Result<Success, Failure>`: the outcome of `settleOutput`. */
sealed class SettleResult {
    data class success(val value: SettledCoin) : SettleResult()

    data class failure(val error: SettleRefusal) : SettleResult()
}

/**
 * Settles a match of the commitments file with the record read at its position: the coin, or a reason when the record
 * is not the wallet's coin or the cells are not the record's (the caller cannot tell the two apart).
 */
fun settleOutput(entry: ByteArray, record: ByteArray, keys: WalletKeys): SettleResult {
    val parts = readRecordParts(record)
    val elements = parts.elements ?: return SettleResult.failure(SettleRefusal("the record is of an output with no ciphertext"))
    val pads = RustLibrary.pads(entry.copyOfRange(0, commitmentPointBytes), keys)
        ?: return SettleResult.failure(SettleRefusal("the entry's point is not one the ledger accepts"))
    val coin = coinOf(elements = rebuildElements(shortened = elements, pads = pads), pads = pads)
        ?: return SettleResult.failure(SettleRefusal("the record does not decrypt to a coin"))
    val commitment = RustLibrary.coinCommitment(nonce = coin.nonce, type = coin.type, value = coin.value.description, coinPublicKey = keys.coinPublicKey())
    if (!commitment.copyOfRange(0, parts.commitment.size).contentEquals(parts.commitment)) {
        return SettleResult.failure(SettleRefusal("the coin's commitment is not the record's"))
    }
    return SettleResult.success(SettledCoin(coin = coin, commitment = commitment))
}

/** Why a record does not settle a match. */
class SettleRefusal internal constructor(val reason: String) : Exception(reason) {
    override fun equals(other: Any?): Boolean = other is SettleRefusal && reason == other.reason

    override fun hashCode(): Int = reason.hashCode()
}

/** Field elements of the BLS12-381 scalar field as 32 bytes little-endian: reduction and subtraction. */
internal object Field {
    private val prime: ByteArray = scalarFieldPrime

    /** x mod p for any 256-bit x (below 3p, since p is above 2^254: two subtractions at most). */
    fun reduce(x: ByteArray): ByteArray {
        var v = x.copyOf()
        while (!less(v, prime)) v = sub(v, prime)
        return v
    }

    /** (a − b) mod p for a and b below p. */
    fun subtract(a: ByteArray, b: ByteArray): ByteArray = if (less(a, b)) add(sub(prime, b), a) else sub(a, b)

    /** a − b for a at least b. */
    private fun sub(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(32)
        var borrow = 0
        for (i in 0 until 32) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff) - borrow
            out[i] = ((d + 256) and 0xff).toByte()
            borrow = if (d < 0) 1 else 0
        }
        return out
    }

    /** a + b, for a sum below 2^256. */
    private fun add(a: ByteArray, b: ByteArray): ByteArray {
        val out = ByteArray(32)
        var carry = 0
        for (i in 0 until 32) {
            val s = (a[i].toInt() and 0xff) + (b[i].toInt() and 0xff) + carry
            out[i] = (s and 0xff).toByte()
            carry = s shr 8
        }
        return out
    }

    /** Whether a < b, both little-endian of 32 bytes. */
    fun less(a: ByteArray, b: ByteArray): Boolean {
        for (i in 31 downTo 0) {
            val x = a[i].toInt() and 0xff
            val y = b[i].toInt() and 0xff
            if (x != y) return x < y
        }
        return false
    }
}
