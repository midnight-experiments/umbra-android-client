// The reports a wallet keeps (`Wallet.keep`): the last 60, and the last full sync's apart from them, so the Details
// screen still shows a full sync that 60 later reports pushed out; and the last full and incremental syncs' saved with
// the wallet's data (`<prefix>/reports.json`) and read when the wallet is opened again, none when there is no file, one
// that cannot be read, or one of a format this build does not know; dropped by `forget` and `Wallet.deleteStored`. The
// wallet is the BIP-39 test phrase of 32 zero bytes of entropy (public), its storage in memory; the reports are made up
// and no request is sent.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/ReportsTests.swift`.

package umbra.wallet

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import umbra.client.unwrap

class ReportsTests {
    companion object {
        const val server = "http://127.0.0.1:1"
    }

    private fun report(kind: String, n: Int, history: Boolean = false): SyncReport = SyncReport(
        startedAt = "report $n", kind = kind, scanner = "cpu", phases = if (history) listOf(PhaseCost(phase = "history · manifest")) else emptyList(),
        totals = CostTotals(), requests = emptyList(), shielded = null, dust = null, log = emptyList(), error = null,
    )

    /** A report with every part filled, as a sync makes one. */
    private fun fullReport(kind: String, n: Int, error: String? = null): SyncReport {
        val phase = PhaseCost(
            phase = "shielded · scan", requests = 2, calls = 1, bytesUp = 482_736, bytesDown = 45_600, ms = 1_238.5, networkMs = 97.25,
            note = "76,098 entries by cpu: 5 candidates",
        )
        return SyncReport(
            startedAt = "2026-12-01T20:00:0$n.123Z", kind = kind, scanner = "metal (Apple M4 Max)", phases = listOf(phase, PhaseCost(phase = "parameters")),
            totals = CostTotals(requests = 24, calls = 5, bytesUp = 2_490_000, bytesDown = 5_610_000, ms = 1_760.25, networkMs = 420.5),
            requests = listOf(
                RequestLog(
                    phase = "shielded · files", method = "GET", path = "shielded/file/commitments", status = 206, bytesUp = 0, bytesDown = 2_740_000,
                    ms = 9.5,
                ),
            ),
            shielded = ShieldedSummary(
                height = 3_663_000, blockTime = "2026-12-01T20:00:00Z", entries = 76_098, nullifiers = 59_000, newEntries = 12,
                newCandidates = 1, settled = 1, dropped = 0, pending = 0, first = kind == "first",
            ),
            dust = DustSummary(
                height = 3_663_000, blockTime = "2026-12-01T20:00:00Z", eraFirstHeight = 3_400_000, firstCoins = 2_980, spends = 139_128,
                leaves = 199_977, newCandidates = 0, newChains = 0, moved = 1, pending = 0, first = kind == "first",
            ),
            log = listOf("shielded path of position 69310: a line of the log"), error = error,
        )
    }

    private fun open(storage: Storage): Wallet = Wallet.open(server = server, secret = followPhrase, storage = storage)

    @Test
    fun testTheLastFullSyncIsKeptPastSixtyReports() {
        val wallet = open(MemoryStorage())
        assertNull(wallet.lastFullSync)
        wallet.keep(report("first", 0))
        for (n in 1..70) wallet.keep(report("incremental", n, history = n == 35), sync = n != 35)
        assertEquals(syncReportsKept, wallet.reports.size)
        assertEquals("report 11", wallet.reports.firstOrNull()?.startedAt)
        assertFalse("the full sync pushed out of the 60", wallet.reports.any { it.kind == "first" })
        assertEquals("and still kept", "report 0", wallet.lastFullSync?.startedAt)
        assertEquals("report 70", wallet.lastIncrementalSync?.startedAt)
        // The next full sync replaces it; a read of where coins were spent (kind "incremental") replaces neither.
        wallet.keep(report("first", 71))
        wallet.keep(report("incremental", 72, history = true), sync = false)
        assertEquals("report 71", wallet.lastFullSync?.startedAt)
        assertEquals("report 70", wallet.lastIncrementalSync?.startedAt)
        assertEquals(syncReportsKept, wallet.reports.size)
    }

    /** Saved when a sync ends, and read by a new wallet object over the same storage: both reports equal, every part. */
    @Test
    fun testTheTwoReportsAreSavedAndReadAtTheNextOpen() {
        val storage = MemoryStorage()
        val wallet = open(storage)
        val full = fullReport("first", 1)
        val incremental = fullReport("incremental", 2, error = "NetworkError: The network connection was lost. (-1005)")
        wallet.keep(full)
        wallet.keep(incremental)
        wallet.keep(report("incremental", 3, history = true), sync = false)
        val saved = unwrap(storage.read(wallet.reportsKey))
        println("REPORTS-JSON ${saved.size} bytes for a full and an incremental report of one phase with a note and one request")

        val again = open(storage)
        assertEquals(full, again.lastFullSync)
        assertEquals(incremental, again.lastIncrementalSync)
        assertEquals("the 60 are not saved", 0, again.reports.size)
        // A later incremental sync replaces only its own.
        val later = fullReport("incremental", 4)
        again.keep(later)
        val third = open(storage)
        assertEquals(full, third.lastFullSync)
        assertEquals(later, third.lastIncrementalSync)
    }

    /**
     * No file (a build before this one saved none), a file that cannot be read, and a file of another format: the
     * wallet opens, with no report.
     */
    @Test
    fun testNoUnreadableOrUnknownReportsOpenAsNone() {
        val storage = MemoryStorage()
        val wallet = open(storage)
        assertNull(wallet.lastFullSync)
        assertNull(wallet.lastIncrementalSync)
        val key = wallet.reportsKey

        storage.write(key, "not a JSON document".toByteArray(Charsets.UTF_8))
        val unreadable = open(storage)
        assertNull(unreadable.lastFullSync)
        assertNull(unreadable.lastIncrementalSync)

        val json = Json {
            encodeDefaults = true
            explicitNulls = false
        }
        val other = SavedReports(format = 2, full = fullReport("first", 1), incremental = null)
        storage.write(key, json.encodeToString(SavedReports.serializer(), other).toByteArray(Charsets.UTF_8))
        val unknown = open(storage)
        assertNull("a format this build does not know", unknown.lastFullSync)

        // A document with other keys: an older or a later layout.
        storage.write(key, """{"format":1,"reports":3}""".toByteArray(Charsets.UTF_8))
        assertNull(open(storage).lastFullSync)
        // And a sync after it saves over it.
        unreadable.keep(fullReport("first", 5))
        assertEquals("2026-12-01T20:00:05.123Z", open(storage).lastFullSync?.startedAt)
    }

    /** Full Sync's drop (`forget`) and Logout's (`Wallet.deleteStored`) delete the saved reports with the rest. */
    @Test
    fun testForgetAndDeleteStoredDropTheSavedReports() {
        val storage = MemoryStorage()
        val wallet = open(storage)
        wallet.keep(fullReport("first", 1))
        wallet.keep(fullReport("incremental", 2))
        assertNotNull(storage.read(wallet.reportsKey))
        wallet.forget()
        assertNull("Full Sync's drop", storage.read(wallet.reportsKey))
        assertNull(open(storage).lastFullSync)
        wallet.keep(fullReport("first", 3))
        assertNotNull(storage.read(wallet.reportsKey))
        Wallet.deleteStored(walletId = wallet.keys.walletId(), storage = storage)
        assertNull("Logout's", storage.read(wallet.reportsKey))
        assertEquals(emptyList<String>(), storage.keys("wallet/"))
    }
}
