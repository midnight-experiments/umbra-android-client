// How far a first sync has come, for a screen that has nothing else to show while it runs: the phases a first sync runs
// (the meter's names, as `updateShielded`, `updateDust` and `Wallet.sync` start them), the share of them finished, and
// the phases under way in words a person reads. The shielded and the Dust halves run at the same time, so their phases
// interleave: the share counts the phases of the list that have ended, each name once (a sync that starts again, or
// reads its files again at a newer height, repeats its phases), and the words name every phase under way, the shielded
// half's first. A wallet with no Dust half (opened from a Zswap seed, or with Dust off) runs no Dust phase, and none is
// counted. A phase that is not in the list (the server's height, the date map, the Dust's generation roots) is named
// while it runs and counts nothing; `notBehind` keeps the share from going back.
// Ported from the iOS wallet's `Sources/UmbraWallet/SyncProgress.swift`.

package umbra.wallet

data class SyncProgress(
    /** The phases finished, of `total`. */
    val done: Int,
    /** The phases this sync runs. */
    val total: Int,
    /** The phase under way, in words; "Starting" before the first. */
    val step: String,
) {
    /**
     * Where a sync whose phases so far are `phases` (in the order they started; a phase whose time is set has ended, the
     * others are under way) has come.
     */
    constructor(phases: List<PhaseCost>, dust: Boolean) : this(from(phases, dust))

    private constructor(progress: SyncProgress) : this(progress.done, progress.total, progress.step)

    /** The phases finished over the phases of the sync, from 0 to 1. */
    val fraction: Double get() = if (total == 0) 0.0 else minOf(1.0, done.toDouble() / total.toDouble())

    /** This progress, never behind `earlier`: a bar that only moves forward. */
    fun notBehind(earlier: SyncProgress?): SyncProgress {
        if (earlier == null || earlier.total != total || earlier.done <= done) return this
        return SyncProgress(done = earlier.done, total = total, step = step)
    }

    companion object {
        val shieldedPhases = listOf(
            "shielded · files", "shielded · scan", "shielded · spends", "shielded · manifest", "shielded · masks",
            "shielded · read coins", "shielded · paths", "shielded · save",
        )
        val dustPhases = listOf(
            "dust · files", "dust · scan", "dust · manifest", "dust · masks", "dust · read first coins", "dust · walk",
            "dust · check chains", "dust · generation paths", "dust · save",
        )

        /** The phases a first sync runs, in order: the shielded half, the Dust half when the wallet has one, the parameters. */
        fun phases(dust: Boolean): List<String> = shieldedPhases + (if (dust) dustPhases else emptyList()) + listOf("parameters")

        /** Before a sync's first phase. */
        fun starting(dust: Boolean): SyncProgress = SyncProgress(done = 0, total = phases(dust).size, step = "Starting")

        private fun from(phases: List<PhaseCost>, dust: Boolean): SyncProgress {
            val list = SyncProgress.phases(dust)
            val total = list.size
            val last = phases.lastOrNull() ?: return SyncProgress(done = 0, total = total, step = "Starting")
            val done = phases.filter { it.ms > 0 }.map { it.phase }.toSet().intersect(list.toSet()).size
            val running = phases.filter { it.ms == 0.0 }
            val named = if (running.isEmpty()) {
                listOf(last)
            } else {
                running.filter { it.phase.startsWith("shielded") } + running.filter { !it.phase.startsWith("shielded") }
            }
            return SyncProgress(done = done, total = total, step = named.joinToString("; ") { words(it.phase) })
        }

        /** A phase in the words a person reads; a phase not known here by its own name. */
        fun words(phase: String): String = when (phase) {
            "height" -> "Asking the server its height"
            "shielded · manifest" -> "Asking the server what it holds"
            "shielded · date map" -> "Finding where the start date begins"
            "shielded · files" -> "Reading the commitments file"
            "shielded · scan" -> "Scanning for this wallet's coins"
            "shielded · masks" -> "Preparing the private reads"
            "shielded · read coins" -> "Reading the coins"
            "shielded · spends" -> "Finding the coins that were spent"
            "shielded · paths" -> "Reading the coins' paths in the tree"
            "shielded · save" -> "Saving the coins"
            "dust · manifest" -> "Asking the server what it holds of the Dust"
            "dust · generation roots" -> "Reading the Dust's generation roots"
            "dust · date map" -> "Finding where the start date begins in the Dust"
            "dust · files" -> "Reading the Dust files"
            "dust · scan" -> "Finding this wallet's Dust"
            "dust · masks" -> "Preparing the private reads of the Dust"
            "dust · read first coins" -> "Reading the Dust's first coins"
            "dust · walk" -> "Following the Dust chains"
            "dust · check chains" -> "Checking the Dust chains"
            "dust · generation paths" -> "Reading the Dust's paths in the tree"
            "dust · save" -> "Saving the Dust"
            "parameters" -> "Reading the ledger's parameters"
            else -> phase
        }
    }
}
