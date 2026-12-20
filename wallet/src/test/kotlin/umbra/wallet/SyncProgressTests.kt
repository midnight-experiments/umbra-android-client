// The first sync's progress (`SyncProgress`) over recorded lists of phases: the phases of wallet A's first sync in the
// order of plan 00072's task 6.11 (every file as of one height, the scan and the spends, then the manifest of that
// height; names only, the order the meter started them, the server's height and the Dust's generation roots left out as
// they count nothing), and the same sync without its Dust half, as a wallet opened from a Zswap seed runs it. Needs no
// server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/SyncProgressTests.swift`.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncProgressTests {
    companion object {
        /** Wallet A's first sync, phase by phase. */
        val recorded = listOf(
            "shielded · files", "shielded · scan", "shielded · spends", "shielded · manifest", "shielded · masks",
            "shielded · read coins", "shielded · paths", "shielded · save", "dust · files", "dust · scan", "dust · manifest",
            "dust · masks", "dust · read first coins", "dust · walk", "dust · check chains", "dust · generation paths",
            "dust · save", "parameters",
        )

        /** The same without the Dust half. */
        val recordedWithoutDust = recorded.filter { !it.startsWith("dust · ") }
    }

    /** The first `count` phases of `names`: every one ended but the last, which is under way unless `ended`. */
    private fun phases(names: List<String>, count: Int, ended: Boolean = false): List<PhaseCost> =
        names.take(count).mapIndexed { i, name ->
            val p = PhaseCost(phase = name)
            if (i < count - 1 || ended) p.copy(ms = 12.5) else p
        }

    @Test
    fun testTheListIsTheRecordedSyncs() {
        assertEquals(recorded, SyncProgress.phases(dust = true))
        assertEquals(recordedWithoutDust, SyncProgress.phases(dust = false))
        assertEquals(18, SyncProgress.phases(dust = true).size)
        assertEquals(9, SyncProgress.phases(dust = false).size)
    }

    /** Before the first phase: nothing done, "Starting". */
    @Test
    fun testStarting() {
        for (dust in listOf(true, false)) {
            val p = SyncProgress(phases = emptyList(), dust = dust)
            assertEquals(SyncProgress.starting(dust = dust), p)
            assertEquals(0.0, p.fraction, 0.0)
            assertEquals("Starting", p.step)
        }
    }

    /**
     * Each phase under way counts the phases before it as done, and names itself; the share rises at each phase and
     * reaches 1 when the last one ends.
     */
    @Test
    fun testEachPhaseOfTheRecordedSync() {
        for ((names, dust) in listOf(recorded to true, recordedWithoutDust to false)) {
            var before = -1.0
            for (k in 1..names.size) {
                val p = SyncProgress(phases = phases(names, k), dust = dust)
                assertEquals(names.size, p.total)
                assertEquals(names[k - 1], k - 1, p.done)
                assertEquals((k - 1).toDouble() / names.size.toDouble(), p.fraction, 1e-12)
                assertTrue(names[k - 1], p.fraction > before)
                assertEquals(SyncProgress.words(names[k - 1]), p.step)
                assertNotEquals("words, not the meter's key", names[k - 1], p.step)
                before = p.fraction
            }
            val end = SyncProgress(phases = phases(names, names.size, ended = true), dust = dust)
            assertEquals(names.size, end.done)
            assertEquals(1.0, end.fraction, 0.0)
        }
    }

    /** A few of the words, as a person reads them. */
    @Test
    fun testWords() {
        assertEquals("Reading the commitments file", SyncProgress.words("shielded · files"))
        assertEquals("Scanning for this wallet's coins", SyncProgress.words("shielded · scan"))
        assertEquals("Reading the coins", SyncProgress.words("shielded · read coins"))
        assertEquals("Reading the Dust files", SyncProgress.words("dust · files"))
        assertEquals("a phase not known here: its own name", "history · masks", SyncProgress.words("history · masks"))
        assertEquals("Asking the server its height", SyncProgress.words("height"))
        for (name in recorded + listOf("height", "shielded · date map", "dust · date map", "dust · generation roots")) {
            val words = SyncProgress.words(name)
            assertFalse(words, words.contains("·"))
            assertEquals(words, true, words.firstOrNull()?.isUpperCase())
        }
    }

    /**
     * The server's height and the date map, read before the files at a first sync with a start date, are named while
     * they run and count nothing.
     */
    @Test
    fun testTheHeightAndTheDateMapTakeTheFilesPlace() {
        val withMap = mutableListOf(PhaseCost(phase = "height"))
        assertEquals(0, SyncProgress(phases = withMap, dust = true).done)
        assertEquals("Asking the server its height", SyncProgress(phases = withMap, dust = true).step)
        withMap[0] = withMap[0].copy(ms = 3.0)
        withMap.add(PhaseCost(phase = "shielded · date map"))
        val p = SyncProgress(phases = withMap, dust = true)
        assertEquals(0, p.done)
        assertEquals("Finding where the start date begins", p.step)
        withMap[1] = withMap[1].copy(ms = 3.0)
        withMap.add(PhaseCost(phase = "shielded · files"))
        assertEquals(0, SyncProgress(phases = withMap, dust = true).done)
    }

    /**
     * A move to a newer target height after the scan: the server's height, the files and the scan again; the scan counts
     * once, the share stays, and the words say what runs.
     */
    @Test
    fun testTheBarOnlyMovesForward() {
        val list = phases(recorded, 3, ended = true).toMutableList()
        val afterManifest = SyncProgress(phases = list, dust = true)
        assertEquals(3, afterManifest.done)
        list.add(PhaseCost(phase = "height"))
        assertEquals("Asking the server its height", SyncProgress(phases = list, dust = true).step)
        assertEquals(3, SyncProgress(phases = list, dust = true).done)
        list[list.size - 1] = list[list.size - 1].copy(ms = 2.0)
        list.add(PhaseCost(phase = "shielded · scan"))
        val raw = SyncProgress(phases = list, dust = true)
        assertEquals("the scan again counts once", 3, raw.done)
        assertEquals("Scanning for this wallet's coins", raw.step)
        val shown = raw.notBehind(afterManifest)
        assertEquals(3, shown.done)
        list[list.size - 1] = list[list.size - 1].copy(ms = 2.0)
        list.add(PhaseCost(phase = "shielded · spends"))
        assertEquals(3, SyncProgress(phases = list, dust = true).done)
        list[list.size - 1] = list[list.size - 1].copy(ms = 2.0)
        list.add(PhaseCost(phase = "shielded · manifest"))
        assertEquals(3, SyncProgress(phases = list, dust = true).notBehind(shown).done)
        list[list.size - 1] = list[list.size - 1].copy(ms = 2.0)
        list.add(PhaseCost(phase = "shielded · masks"))
        assertEquals(4, SyncProgress(phases = list, dust = true).notBehind(shown).done)
        val behind = SyncProgress(done = 2, total = 18, step = "x")
        assertEquals("never behind an earlier share", 3, behind.notBehind(shown).done)
        // Nothing earlier, or another sync's total: as it is.
        assertEquals(raw, raw.notBehind(null))
        assertEquals(raw, raw.notBehind(SyncProgress(done = 5, total = 9, step = "")))
    }

    /** A phase that is not in the list (another request's) counts nothing and is named while it runs. */
    @Test
    fun testAPhaseNotInTheList() {
        val list = phases(recorded, 5, ended = true).toMutableList()
        list.add(PhaseCost(phase = "something new"))
        val p = SyncProgress(phases = list, dust = true)
        assertEquals(5, p.done)
        assertEquals("something new", p.step)
        assertEquals(0, SyncProgress(phases = listOf(PhaseCost(phase = "history · manifest")), dust = true).done)
    }

    /**
     * The shielded and the Dust syncs at the same time: their phases interleave; the share counts the ended ones, and
     * the words name each phase under way, the shielded half's first.
     */
    @Test
    fun testBothHalvesAtTheSameTime() {
        val list = mutableListOf(PhaseCost(phase = "shielded · files"), PhaseCost(phase = "dust · files"))
        var p = SyncProgress(phases = list, dust = true)
        assertEquals(0, p.done)
        assertEquals("Reading the commitments file; Reading the Dust files", p.step)
        list[1] = list[1].copy(ms = 4.0)
        list.add(PhaseCost(phase = "dust · scan"))
        p = SyncProgress(phases = list, dust = true)
        assertEquals(1, p.done)
        assertEquals("Reading the commitments file; Finding this wallet's Dust", p.step)
        list[0] = list[0].copy(ms = 9.0)
        list[2] = list[2].copy(ms = 1.0)
        list.add(PhaseCost(phase = "dust · manifest"))
        list.add(PhaseCost(phase = "shielded · scan"))
        p = SyncProgress(phases = list, dust = true)
        assertEquals(3, p.done)
        assertEquals("Scanning for this wallet's coins; Asking the server what it holds of the Dust", p.step)
        // Every phase of both halves ended, in any order: the whole.
        val all = recorded.reversed().map { name -> PhaseCost(phase = name).copy(ms = 1.0) }
        assertEquals(1.0, SyncProgress(phases = all, dust = true).fraction, 0.0)
    }
}
