// Where the app keeps what it synced, the prover's material and the parameters of dApps' circuits: folders under the
// app's no-backup files folder, the iOS app's Application Support (which it keeps out of device backups). None holds a
// secret: the wallets' stores hold public chain data and the wallet's own records; the material and parameters are
// public.
//
// Android's stand-in for the iOS wallet's `FileStorage.applicationSupport()` and `MaterialStore.applicationSupport()`.

package umbra.app

import android.content.Context
import umbra.wallet.FileStorage
import umbra.wallet.MaterialStore
import uniffi.ps_client.ExpectedMaterialFile
import java.io.File

object AppFolders {
    @Volatile
    private var base: File? = null

    /** Takes the folders under `context`'s no-backup files folder from now on. */
    fun use(context: Context) {
        base = context.noBackupFilesDir
    }

    private fun root(): File = base ?: throw IllegalStateException("the app's folders are not set yet")

    /** The folder of every wallet's store (`UmbraWallet/`). */
    val walletsFolder: File get() = File(root(), "UmbraWallet")

    /** The wallets' store: one folder, every wallet's data under `wallet/<wallet identifier>/`. */
    fun walletStorage(): FileStorage = FileStorage(walletsFolder)

    /** The prover's material (`ProvingMaterial/`). */
    fun materialStore(): MaterialStore = MaterialStore(folder = File(root(), "ProvingMaterial"))

    /**
     * The parameters file a dApp's circuit needs (`CircuitParameters/`, spec 00104, Part 4): apart from the wallet's
     * material, every circuit size's file in one folder.
     */
    fun circuitParameters(file: ExpectedMaterialFile): MaterialStore =
        MaterialStore(folder = File(root(), "CircuitParameters"), files = listOf(file))
}
