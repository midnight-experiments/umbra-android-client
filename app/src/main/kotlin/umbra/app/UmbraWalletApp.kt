// UmbraDB PIR Wallet for Android: the web wallet's screens over the Kotlin wallet (`umbra.wallet`), which syncs shielded
// tokens and Dust from an UmbraDB server by private information retrieval, and sends them with proofs made on the device.
// The app's model owns the wallet; the Keystore keeps its secret; what a sync reads is kept in the app's no-backup
// files. The prover's model holds the one prover; the transfer's model runs the Send sheet's steps over both; the
// connector's model keeps the dApp addresses and the dApp open in its modal (spec 00104, Part 4).
//
// The application owns the four models, as the iOS app's `@StateObject`s live as long as the app: made at their first
// use (the first activity's), kept through rotations and through activities finished and made again. The settings and
// the folders are set before. In debug builds the UI tests' launch arguments are the first activity's intent extras
// (`Fixtures.arguments`), taken before the models are made: they read them.
//
// Ported from the iOS wallet's App/UmbraWalletApp/UmbraWalletApp.swift.

package umbra.app

import android.app.Activity
import android.app.Application
import android.os.Bundle

class UmbraWalletApp : Application() {
    private class Models(app: UmbraWalletApp) {
        val model = AppModel(app)
        val prover = ProverModel(app)
        val transfer = TransferModel()
        val connector = ConnectorModel()

        init {
            transfer.attach(app = model, prover = prover)
            connector.attach(app = model, prover = prover, transfer = transfer)
            AppLifecycle.start(app, model)
        }
    }

    private val models by lazy { Models(this) }

    /** The app's model, the prover's, the transfer's and the connector's; made at the first use, on the main thread. */
    val model: AppModel get() = models.model
    val prover: ProverModel get() = models.prover
    val transfer: TransferModel get() = models.transfer
    val connector: ConnectorModel get() = models.connector

    /** Whether the launch arguments were taken from the first activity's intent. */
    private var argumentsTaken = false

    override fun onCreate() {
        super.onCreate()
        Settings.use(this)
        AppFolders.use(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (argumentsTaken) return
                argumentsTaken = true
                val arguments = try {
                    Fixtures.arguments(activity.intent?.extras)
                } catch (e: RuntimeException) {
                    // Extras that cannot be read are no launch arguments.
                    emptyList()
                }
                if (LaunchArguments.arguments.isEmpty()) LaunchArguments.arguments = arguments
            }

            override fun onActivityStarted(activity: Activity) {}

            override fun onActivityResumed(activity: Activity) {}

            override fun onActivityPaused(activity: Activity) {}

            override fun onActivityStopped(activity: Activity) {}

            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {}
        })
    }
}
