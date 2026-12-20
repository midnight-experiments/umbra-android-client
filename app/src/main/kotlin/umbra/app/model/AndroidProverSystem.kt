// What the prover needs of Android: the room the system leaves the app before a proof, the process's footprint while
// it proves, and no background time to ask for (iOS's `beginBackgroundTask`): a proof under way when the app leaves the
// foreground runs on in the process for as long as Android keeps it.
//
// - **The room**: `ActivityManager.MemoryInfo.availMem`, the memory available on the device; none when Android says
//   memory is low (`lowMemory`), when it starts ending other apps' processes.
// - **The footprint**: the process's resident memory, `VmRSS` of `/proc/self/status` (`physicalFootprint`).
//
// Android's stand-in for the iOS wallet's `ProverSystem.current` (`os_proc_available_memory`, `phys_footprint`,
// background tasks).

package umbra.app

import android.app.ActivityManager
import android.content.Context
import umbra.wallet.ProverSystem
import umbra.wallet.physicalFootprint

/**
 * The memory a proof needs before it starts, in bytes, given to the prover as its `neededMemory`: the prover refuses to
 * start with less room. The process's peak while proving the test Zswap transfer (3 proofs, 4 threads) in a debug
 * build on the Android 15 emulator, 798 MiB, from 222 MiB before the proofs: the iOS wallet's way of measuring it,
 * whose figure (an iPhone 13's) is not copied. Not measured on a phone.
 */
val proofNeededMemory: ULong = 798uL shl 20

/** The room Android leaves the app: the memory available, or none when memory is low; null when it says nothing. */
fun availableMemory(context: Context): ULong? {
    val manager = context.getSystemService(ActivityManager::class.java) ?: return null
    val info = ActivityManager.MemoryInfo()
    manager.getMemoryInfo(info)
    if (info.lowMemory) return 0uL
    return if (info.availMem > 0) info.availMem.toULong() else null
}

/** The prover's system on Android; `room`, when given, stands for the room the system reports (the UI tests'). */
fun androidProverSystem(context: Context, room: ULong? = null): ProverSystem {
    val app = context.applicationContext
    return ProverSystem(
        availableMemory = { room ?: availableMemory(app) },
        footprint = { physicalFootprint() },
        beginBackground = { _, _ -> 0 },
        endBackground = { },
    )
}
