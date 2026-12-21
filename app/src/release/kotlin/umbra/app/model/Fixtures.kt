// A release build's `Fixtures`: no launch argument is read and no fixture wallet is opened. The debug build's
// (`src/debug/`) holds the UI tests' fixtures; none of their code is in a release build.

package umbra.app

import android.content.Context
import android.os.Bundle
import umbra.wallet.Storage
import umbra.wallet.WalletOptions

object Fixtures {
    @Suppress("UNUSED_PARAMETER")
    fun arguments(extras: Bundle?): List<String> = emptyList()

    val wanted: Boolean get() = false

    val mnemonic: String? get() = null

    @Suppress("UNUSED_PARAMETER")
    fun openWallet(server: String, options: WalletOptions, storage: () -> Storage): OpenWallet? = null

    val proverRoom: ULong? get() = null

    @Suppress("UNUSED_PARAMETER")
    fun resetIfAsked(context: Context) {}

    fun resetProverIfAsked() {}

    fun dapps(kept: List<String>): List<String> = kept
}
