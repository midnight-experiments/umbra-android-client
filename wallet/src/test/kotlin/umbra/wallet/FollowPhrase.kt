// The public BIP-39 test phrase (32 zero bytes of entropy) and the local server the following's tests name, from the
// iOS wallet's `FollowTests.swift` (the rest of those tests is ported with the following).
// Ported from the iOS wallet's `Tests/UmbraWalletTests/FollowTests.swift`.

package umbra.wallet

/** The BIP-39 test phrase of 32 zero bytes of entropy: public, never a wallet's own. */
val followPhrase: String = List(23) { "abandon" }.joinToString(" ") + " art"

/** A server address no test reaches unless it names one. */
const val followServer: String = "http://127.0.0.1:10540"
