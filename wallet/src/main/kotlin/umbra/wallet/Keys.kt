// A wallet's keys, derived on the device by the Rust library (`WalletKeys` of the bindings, which keeps every secret
// inside Rust and zeroes it when dropped), and what the wallet shows and stores of them. Ported from the web wallet's
// `src/keys.ts`:
//
// - A secret the user typed is a BIP-39 mnemonic of 12 to 24 words (`m/44'/2400'/0'/role/0`, role 3 Zswap, role 2 Dust,
//   role 0 Night), or a 32-byte Zswap seed in hex (shielded only). A mistyped word is refused before anything is
//   derived.
// - The wallet identifier names the wallet's stored data: a digest of its public keys, never a secret.
// - Nothing here is logged, stored or sent. The scan's secret never leaves Rust: the scan and the pads take the handle.
// Ported from the iOS wallet's `Sources/UmbraWallet/Keys.swift`.

package umbra.wallet

import umbra.client.Bytes
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.mnemonicIsValid
import uniffi.ps_client.newMnemonic

/** Preprod's genesis block hash (`reaching-a-server.md`, "The genesis check"). */
const val preprodGenesis = "df831b09a8baa92badf47762ce5ac439b7e47e3ed3d39600cfdd44fad552361b"

/** The wallet's addresses on a network, as the wallet SDK writes them. */
data class WalletAddressesView(
    val shielded: String,
    /** Absent for a wallet opened from a Zswap seed alone. */
    val unshielded: String?,
    val dust: String?,
)

/**
 * The keys of a secret the user typed: a mnemonic or a Zswap seed in hex. Throws for a phrase that is not a valid
 * BIP-39 phrase, before anything is derived.
 */
fun keysFromSecret(secret: String): WalletKeys = WalletKeys.fromSecret(secret = secret)

/**
 * Whether `secret` is a 32-byte Zswap seed in hex (`0x` allowed): a shielded-only wallet. ASCII digits only, as the
 * Rust library takes (spec 00105, C5).
 */
fun isZswapSeedHex(secret: String): Boolean {
    var text = trimmingWhitespacesAndNewlines(secret)
    if (text.startsWith("0x")) text = text.substring(2)
    return text.length == 64 && text.all { isHexDigit(it) }
}

/**
 * Whether `secret` opens a wallet: a Zswap seed in hex, or a valid BIP-39 phrase of 12 to 24 words once trimmed,
 * lower-cased and its words joined by single spaces. Nothing is derived; nothing of the secret is kept.
 */
fun secretOpensWallet(secret: String): Boolean = isZswapSeedHex(secret) || mnemonicIsValid(mnemonic = secret)

/** 24 new words from the system's random source (256 bits of entropy), for a new wallet. */
fun newWalletMnemonic(): String = newMnemonic()

/** The coin public key, hex. */
val WalletKeys.coinPublicKeyHex: String get() = Bytes.hex(coinPublicKey())

/** The encryption public key, hex. */
val WalletKeys.encryptionPublicKeyHex: String get() = Bytes.hex(encryptionPublicKey())

/** The wallet's addresses on `network` (`preprod`, `preview`, `mainnet`, `undeployed`). */
fun WalletKeys.addressesView(network: String): WalletAddressesView {
    val a = addresses(network = network)
    return WalletAddressesView(shielded = a.shielded, unshielded = a.unshielded, dust = a.dust)
}

/**
 * An ASCII hexadecimal digit: 0 to 9, a to f, A to F. Not their fullwidth forms, which Swift's `Character.isHexDigit`
 * takes and the Rust library refuses (spec 00105, C5).
 */
private fun isHexDigit(c: Char): Boolean =
    c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

/** Swift's `trimmingCharacters(in: .whitespacesAndNewlines)`: Unicode's separators, U+0009 to U+000D and U+0085. */
internal fun trimmingWhitespacesAndNewlines(text: String): String {
    fun isSpace(c: Char): Boolean = when (c.category) {
        CharCategory.SPACE_SEPARATOR, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> true
        else -> c in '\u0009'..'\u000D' || c == '\u0085'
    }
    return text.trim { isSpace(it) }
}
