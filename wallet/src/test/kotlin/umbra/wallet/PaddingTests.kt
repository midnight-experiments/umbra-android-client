// The web wallet's `test/padding.test.ts`, case for case: how a call is padded under each policy, and how the wallet's
// rows and the dummies are planned into calls (`pir/Reader.kt`). Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/PaddingTests.swift`.

package umbra.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.RowRead
import umbra.client.SyncModule
import umbra.client.Vectors
import umbra.client.parseManifest
import umbra.client.unwrap

class PaddingTests {
    /** "gives each policy's count for the rows read of a table". */
    @Test
    fun testEachPolicysCountForTheRowsReadOfATable() {
        fun counts(padding: Padding): List<Long> = listOf<Long>(0, 1, 2, 3, 4, 5, 8, 9, 16, 17, 32).map { paddedCount(padding, it, 32) }
        assertEquals(listOf<Long>(32, 32, 32, 32, 32, 32, 32, 32, 32, 32, 32), counts(Padding.full))
        assertEquals(listOf<Long>(8, 8, 8, 8, 8, 8, 8, 32, 32, 32, 32), counts(Padding.pad8))
        assertEquals(listOf<Long>(4, 4, 4, 4, 4, 16, 16, 16, 16, 32, 32), counts(Padding.pad4))
        assertEquals(listOf<Long>(1, 1, 2, 4, 4, 8, 8, 16, 16, 32, 32), counts(Padding.pow2))
        assertEquals(listOf<Long>(0, 1, 2, 3, 4, 5, 8, 9, 16, 17, 32), counts(Padding.none))
        // Never more than a call sends to one table (11 with three tables).
        assertEquals(11L, paddedCount(Padding.pad4, 5, 11))
        assertEquals(11L, paddedCount(Padding.pow2, 9, 11))
    }

    /** "plans the wallet's rows first, then dummies, and no call only without padding". */
    @Test
    fun testWalletsRowsFirstThenDummiesAndNoCallOnlyWithoutPadding() {
        val manifest = parseManifest(SyncModule.shielded, Vectors.text("manifest/shielded-mainnet.json"))
        val reads = listOf(RowRead(table = 0, row = 7), RowRead(table = 0, row = 7), RowRead(table = 0, row = 9), RowRead(table = 0, row = 300))
        val plan = unwrap(planPadded(manifest, "commitments", reads = reads, padding = Padding.pow2).firstOrNull())
        assertEquals(listOf(true, true, true, false), plan.requests.map { it.real })
        assertEquals(listOf<Long>(7, 9, 300), plan.requests.take(3).map { it.row })
        assertEquals(listOf<Long>(4), plan.layout.counts)
        assertEquals(4L * 40_228, plan.layout.bodyBytes)
        assertEquals(listOf(1), planPadded(manifest, "commitments", reads = emptyList(), padding = Padding.pow2).map { it.requests.size })
        assertEquals(listOf(8), planPadded(manifest, "commitments", reads = emptyList(), padding = Padding.pad8).map { it.requests.size })
        assertEquals(0, planPadded(manifest, "commitments", reads = emptyList(), padding = Padding.none).size)
        val full = planPadded(manifest, "commitments", reads = reads, padding = Padding.full)
        assertEquals(1, full.size)
        assertTrue(full[0].layout.full)
        // 33 rows of one table are two calls under every policy.
        val many = (0L until 33).map { RowRead(table = 0, row = it) }
        assertEquals(listOf(32, 1), planPadded(manifest, "commitments", reads = many, padding = Padding.pow2).map { it.requests.size })
    }
}
