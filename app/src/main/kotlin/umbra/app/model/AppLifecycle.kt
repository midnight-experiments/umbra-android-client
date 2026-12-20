// The app's returns to the foreground and the device's unlocks, for the app's model: Android's counterparts of the iOS
// app's scene phase (`RootView`'s `onChange(of: scenePhase)`) and of its protected data becoming unavailable then
// available again (the Keychain's `protectedDataWillBecomeUnavailable`).
//
// - The process's lifecycle (`ProcessLifecycleOwner`): started, the Wallet screen's view is asked again every 5 seconds
//   and the return is handled (`AppModel.becameActive`: nothing after a short absence, an update after a minute, the
//   socket again when the wallet followed); stopped, the asking stops and the socket closes (`enteredBackground`). The
//   process's lifecycle stops only some time after its last activity, so a rotation is no departure.
// - The device unlocked (`ACTION_USER_PRESENT`, registered while the app runs): the wallet was unlocked, and syncs as at
//   an opening (`AppModel.deviceUnlocked`).

package umbra.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

object AppLifecycle {
    private var started = false

    /** Ties `model` to the process's lifecycle and to the device's unlocks. Once a process; on the main thread. */
    fun start(context: Context, model: AppModel) {
        if (started) return
        started = true
        val process = ProcessLifecycleOwner.get().lifecycle
        process.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                model.startRefreshing()
                model.launch { becameActive() }
            }

            override fun onStop(owner: LifecycleOwner) {
                model.stopRefreshing()
                model.launch { enteredBackground() }
            }
        })
        val unlocked = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_PRESENT) return
                model.deviceUnlocked(inForeground = process.currentState.isAtLeast(Lifecycle.State.STARTED))
            }
        }
        ContextCompat.registerReceiver(
            context.applicationContext, unlocked, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
