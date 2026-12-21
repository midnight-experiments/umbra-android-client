// The UI tests' launch arguments and fixture wallets, in debug builds: the intent extras that stand for the iOS app's
// launch arguments (`LaunchArguments`), the fixture wallet (`-UmbraUITestFixture`) and the transfer fixture
// (`-UmbraUITestTransferFixture`), the clean start (`-UmbraUITestReset`) and a dApp address added at launch
// (`-UmbraUITestDapp <address>`, spec 00104, Part 4). A release build has its own `Fixtures`
// (`src/release/`), which reads no argument and opens no fixture: none of this code is in it.
//
// Android's counterpart of the iOS app's `#if DEBUG` parts of `AppModel.swift`, `WalletModel.swift` and
// `ConnectorModel.swift`.

package umbra.app

import android.content.Context
import android.os.Build
import android.os.Bundle
import umbra.wallet.Storage
import umbra.wallet.WalletOptions
import umbra.wallet.dappAddressProblem

object Fixtures {
    /**
     * The launch arguments an intent's extras stand for: each extra whose name starts with `-Umbra`, a Boolean `true`
     * as the flag alone, any other value as the flag and its value. Read under Robolectric only, where the screen tests
     * run: on a device or an emulator the launcher activity is open to every app, and an extra such as
     * `-UmbraUITestReset` would let any of them delete the wallet (the iOS app takes its arguments from the test runner
     * only).
     */
    fun arguments(extras: Bundle?): List<String> {
        if (extras == null || Build.FINGERPRINT != "robolectric") return emptyList()
        val out = ArrayList<String>()
        for (name in extras.keySet().filter { it.startsWith("-Umbra") }.sorted()) {
            @Suppress("DEPRECATION")
            when (val value = extras.get(name)) {
                null -> continue
                is Boolean -> if (value) out.add(name)
                else -> {
                    out.add(name)
                    out.add(value.toString())
                }
            }
        }
        return out
    }

    /** Whether the launch asks for a fixture wallet instead of a live one. */
    val wanted: Boolean
        get() = LaunchArguments.contains("-UmbraUITestFixture") || LaunchArguments.contains(TransferFixtureWallet.argument)

    /** The words the fixture wallet opens with: the BIP-39 test phrase (public). */
    val mnemonic: String? get() = FixtureWallet.mnemonic

    /**
     * The fixture wallet the launch asks for, over `storage` for the transfer fixture (which keeps what it holds as a
     * live wallet does).
     */
    fun openWallet(server: String, options: WalletOptions, storage: () -> Storage): OpenWallet? =
        if (LaunchArguments.contains(TransferFixtureWallet.argument)) {
            TransferFixtureWallet(server = server, options = options, storage = storage())
        } else {
            FixtureWallet(server = server, options = options)
        }

    /** The room the prover is told the system leaves the app (`-UmbraUITestProverRoom <MiB>`); null when not asked. */
    val proverRoom: ULong?
        get() = LaunchArguments.value("-UmbraUITestProverRoom")?.toULongOrNull()?.let { it shl 20 }

    /**
     * Deletes the Keystore entry, the configuration and every wallet's stored data (`-UmbraUITestReset`): a UI test
     * starts from nothing. The app's model asks it before it reads the configuration.
     */
    fun resetIfAsked(context: Context) {
        if (!LaunchArguments.contains("-UmbraUITestReset")) return
        runCatching { KeyStore.delete(context) }
        AppConfig.removeSaved()
        runCatching { AppFolders.walletsFolder.deleteRecursively() }
    }

    /**
     * The dApp addresses Config lists, from `kept` (the list the app keeps): none after `-UmbraUITestReset`, and with
     * `-UmbraUITestDapp <address>` that address added when it can be added and is not listed yet.
     */
    fun dapps(kept: List<String>): List<String> {
        var list = if (LaunchArguments.contains("-UmbraUITestReset")) emptyList() else kept
        val address = LaunchArguments.value("-UmbraUITestDapp")
        if (address != null && dappAddressProblem(address) == null && address !in list) list = list + address
        return list
    }

    /** The prover's part of `-UmbraUITestReset`: its material, its thread setting and its last proof. */
    fun resetProverIfAsked() {
        if (!LaunchArguments.contains("-UmbraUITestReset")) return
        ProverModel.removeSaved()
        runCatching { AppFolders.materialStore().remove() }
    }
}
