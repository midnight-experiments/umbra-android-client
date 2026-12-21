// Reading a Midnight address: bech32m (BIP-350) with no length limit, its prefix and its bytes. The Send form checks
// with it that an address is a shielded address of the wallet's network holding two 32-byte keys, or an unshielded
// address of that network holding 32 bytes, as the web wallet's page does with `@scure/base` (`shieldedAddressProblem`
// and `unshieldedAddressProblem` in `src/ui/main.ts`).
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/Bech32m.swift.

package umbra.app

object Bech32m {
    private const val charset = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"
    private const val constant = 0x2bc830a3

    /** A decoded string: its prefix (lower case) and its bytes. */
    class Decoded(val prefix: String, val bytes: ByteArray)

    private fun polymod(values: List<Int>): Int {
        val generator = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        var chk = 1
        for (v in values) {
            val top = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if ((top ushr i) and 1 == 1) chk = chk xor generator[i]
        }
        return chk
    }

    private fun expanded(prefix: String): List<Int> {
        val bytes = prefix.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xff }
        return bytes.map { it ushr 5 } + listOf(0) + bytes.map { it and 31 }
    }

    /**
     * The prefix and the bytes of a bech32m string; null for one that is not bech32m (mixed case, a character outside
     * the alphabet, a wrong checksum, padding bits set).
     */
    fun decode(text: String): Decoded? {
        val t = trimmingSpacesAndNewlines(text)
        if (t.lowercase() != t && t.uppercase() != t) return null
        val lower = t.lowercase()
        val separator = lower.lastIndexOf('1')
        if (separator < 0) return null
        val prefix = lower.substring(0, separator)
        val data = lower.substring(separator + 1)
        if (prefix.isEmpty() || data.length < 6 || !prefix.toByteArray(Charsets.UTF_8).all { (it.toInt() and 0xff) in 33..126 }) return null
        val values = ArrayList<Int>(data.length)
        for (c in data) {
            val i = charset.indexOf(c)
            if (i < 0) return null
            values.add(i)
        }
        if (polymod(expanded(prefix) + values) != constant) return null
        // Five-bit groups to bytes; the bits left over must be fewer than 5 and zero.
        var accumulator = 0L
        var bits = 0
        val out = java.io.ByteArrayOutputStream()
        for (v in values.dropLast(6)) {
            accumulator = ((accumulator shl 5) or v.toLong()) and 0xffffffffL
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write(((accumulator ushr bits) and 0xff).toInt())
            }
        }
        if (bits >= 5 || (accumulator and ((1L shl bits) - 1)) != 0L) return null
        return Decoded(prefix, out.toByteArray())
    }
}

/** The prefix of a shielded address of `network`. */
fun shieldedAddressPrefix(network: String): String = if (network == "mainnet") "mn_shield-addr" else "mn_shield-addr_$network"

/** What is wrong with `text` as a shielded address of `network`; null when nothing is. */
fun shieldedAddressProblem(text: String, network: String): String? {
    val decoded = Bech32m.decode(text) ?: return "The address is not a Midnight address."
    if (decoded.prefix != shieldedAddressPrefix(network)) {
        return "The address is not a shielded address of ${networkLabel(network)} (it starts with ${decoded.prefix})."
    }
    if (decoded.bytes.size != 64) return "The address does not hold a shielded address's two keys."
    return null
}

/** The prefix of an unshielded address of `network`. */
fun unshieldedAddressPrefix(network: String): String = if (network == "mainnet") "mn_addr" else "mn_addr_$network"

/**
 * What is wrong with `text` as an unshielded address of `network`; null when nothing is. The web wallet's
 * `unshieldedAddressProblem`.
 */
fun unshieldedAddressProblem(text: String, network: String): String? {
    val decoded = Bech32m.decode(text) ?: return "The address is not a Midnight address."
    if (decoded.prefix != unshieldedAddressPrefix(network)) {
        return "The address is not an unshielded address of ${networkLabel(network)} (it starts with ${decoded.prefix})."
    }
    if (decoded.bytes.size != 32) return "The address does not hold an unshielded address's 32 bytes."
    return null
}
