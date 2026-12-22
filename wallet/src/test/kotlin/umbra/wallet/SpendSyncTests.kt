// Decision 8 of spec 00105: before a draft, every coin it uses is synced. A coin or a Dust chain whose paths a sync left
// for later (more groups than one padded call carries) is synced before the draft, in as many calls as its groups take;
// a chain whose Night record following changed counts as not synced; the wallet refuses only when what it uses still
// cannot be synced, and says what and why. Against a stand-in server whose tables answer real records (`PathsWorld`).
// `Wallet.syncFor` is what the app's step Paths and the connector run before a draft, and the draft is the library's.
// A dApp transaction whose own Dust pays its whole fee (Decision 6) is the draft the connector makes before any sync
// for the paths (`draftDappBalanceBeforeSync`), on a deploy of `fixtures/dapp-carried.json`. Also: more groups missing
// than one padded call carries, all read in the one sync before the draft; a coin found by the shielded re-read after a
// target move (B3); more Dust chains found and not checked than one call to `first-coins` carries; a Dust half whose
// first private read failed; the refusal's words for a dApp's page.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/SpendSyncTests.swift` (itself from the web wallet's
// `test/spend-sync.test.ts`).

package umbra.wallet

import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.SyncModule

class SpendSyncTests {
    companion object {
        /** A million NIGHT, in stars: Dust for many fees. */
        private const val night: ULong = 1_000_000_000_000uL
    }

    /** The example counter's deploy on the synthetic chain, `fixtures/dapp-counter.json`: proved, unbound, its fee for the wallet to pay. */
    private fun deploy(): ByteArray {
        val text = (SpendSyncTests::class.java.getResourceAsStream("/fixtures/dapp-counter.json") ?: throw FileNotFoundException("fixtures/dapp-counter.json"))
            .use { String(it.readBytes(), Charsets.UTF_8) }
        return Bytes.fromHex(JSON.value(text)["deploy"]!!.string!!)
    }

    /** 33 coins, one in each of 33 groups: one call to `paths` carries 32 rows. The coin of group 32 alone holds 500. */
    private fun thirtyThreeGroups(): PathsWorld = PathsWorld(
        PathsWorld.Shape(
            height = 100, coins = (0 until 33).map { PathsWorld.Coin(position = it * 256 + 5, value = if (it == 32) 1000uL else 1uL) },
            shieldedSize = 33 * 256 + 10, chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night)), dustSize = 4, firstCoins = 2,
        ),
    )

    /**
     * Two chains whose Night records lie in generation groups 0 and 32, both in table 0 of 32 tables: a call carries one
     * row of each table, so a sync reads the first chain's generation path and leaves the second's for later. The first
     * chain holds too little Dust for a fee.
     */
    private fun generationGroups(coins: List<PathsWorld.Coin> = listOf(PathsWorld.Coin(3, 1000uL)), shieldedSize: Int = 10): PathsWorld = PathsWorld(
        PathsWorld.Shape(
            height = 100, coins = coins, shieldedSize = shieldedSize,
            chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = 1000uL), PathsWorld.Chain(index = 8192, position = 1, nightValue = night)),
            dustSize = 4, firstCoins = 8193, generationTables = 32,
        ),
    )

    private suspend fun sync(wallet: Wallet) {
        val report = wallet.sync()
        assertNull(report.error)
    }

    // A spend syncs every coin it uses before its draft.

    @Test
    fun testACoinWhoseGroupDidNotFitTheSendSyncsOneCallIsSyncedAndSpentFromTheFirstReview(): Unit = runBlocking {
        val world = thirtyThreeGroups()
        val wallet = world.wallet()
        // The Send sync: one call to `paths`, 32 groups read; the coin of group 32 waits for its path.
        sync(wallet)
        assertEquals(1, world.calls("shielded", "paths").size)
        val big = 32L * 256 + 5
        assertNull(wallet.shielded.state.coins.first { it.position == big }.pathHeight)
        assertEquals(32, wallet.shielded.state.coins.count { it.pathHeight == 100L })

        // The review takes it: waiting for its path is no reason to leave it out.
        val request = world.request("500")
        assertEquals(listOf(big), chooseCoins(spendable(wallet.shielded, type = PathsWorld.token), amount = "500").map { it.position })
        assertEquals(listOf(Unsynced(SyncModule.shielded, "the coin at position $big: its group was not read yet")), wallet.notSynced(request))

        // Before the draft the coin is synced, though the last sync is seconds old, and the draft spends it.
        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(100L, wallet.shielded.state.coins.first { it.position == big }.pathHeight)
        assertEquals(1, world.calls("shielded", "paths", from = from).size)
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertEquals(listOf(big.toULong()), drafted.review.inputs.map { it.position })
        } finally {
            drafted.clear()
        }
    }

    /**
     * 65 coins, one in each of 65 groups, the coin of group 64 alone holding 500. The Send sync's one call reads groups 0
     * to 31; the 33 left take two padded calls, both in the one sync before the draft.
     */
    @Test
    fun testEveryGroupMissingIsReadInTheOneSyncBeforeTheDraft(): Unit = runBlocking {
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = (0 until 65).map { PathsWorld.Coin(position = it * 256 + 5, value = if (it == 64) 1000uL else 1uL) },
                shieldedSize = 65 * 256 + 10, chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night)), dustSize = 4, firstCoins = 2,
            ),
        )
        val wallet = world.wallet()
        sync(wallet)
        assertEquals(32, wallet.shielded.state.coins.count { it.pathHeight == 100L })
        val request = world.request("500")
        assertEquals(listOf(Unsynced(SyncModule.shielded, "the coin at position ${64 * 256 + 5}: its group was not read yet")), wallet.notSynced(request))

        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(2, world.calls("shielded", "paths", from = from).size)
        assertEquals(65, wallet.shielded.state.coins.count { it.pathHeight == 100L })
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertEquals(listOf((64uL * 256uL + 5uL)), drafted.review.inputs.map { it.position })
        } finally {
            drafted.clear()
        }
    }

    @Test
    fun testADustChainWaitingForItsPathsIsSyncedAndCanPay(): Unit = runBlocking {
        val world = generationGroups()
        val wallet = world.wallet()
        sync(wallet)
        val dust = wallet.dust!!
        fun waiting(): DustChain? = dust.state.chains.firstOrNull { it.index == 8192L }
        assertEquals(listOf(0L, 8192L), dust.state.chains.map { it.index })
        assertNull(waiting()?.generationPath)
        assertEquals(1, world.calls("dust", "generation-paths").size)
        val request = world.request("500")
        assertEquals(listOf(Unsynced(SyncModule.dust, "Dust chain 8192: its Night record has no generation path at the sync's height")), wallet.notSynced(request))

        // The chain is synced first, the generation paths read in two calls (one row of table 0 each), and the chain pays.
        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(100L, waiting()?.generationPathHeight)
        assertEquals(2, world.calls("dust", "generation-paths", from = from).size)
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertTrue(drafted.review.feeChains.map { it.chain }.contains(8192uL))
        } finally {
            drafted.clear()
        }
    }

    @Test
    fun testAChainWhoseRecordFollowingChangedIsSyncedBeforeItsFeeDraft(): Unit = runBlocking {
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(3, 1000uL)), shieldedSize = 10,
                chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night)), dustSize = 4, firstCoins = 2,
            ),
        )
        val wallet = world.wallet()
        sync(wallet)
        val dust = wallet.dust!!
        fun chain(): DustChain = dust.state.chains[0]
        assertEquals(100L, chain().generationPathHeight)
        val follow = wallet.follow()

        // Height 101: the chain's Night is spent; the change log's entry rewrites its record, as following applies it.
        val change = world.spendNight(0, spentTime = world.time - 60uL)
        follow.received(
            """{"type":"height","messages":[{"topic":"dust.generations","value":{"height":101,"entries":{"first-coins":"",""" +
                """"first-coins-changes":"${Bytes.hex(change)}","spends":""}}}]}""",
        )
        assertEquals(SocketOutcome.applied, follow.socketView.log.last().messages.first().outcome)
        assertEquals(101L, wallet.filesAt.dust)
        assertNull(chain().generationPath)
        assertEquals(listOf(Unsynced(SyncModule.dust, "Dust chain 0: its Night record has no generation path at the sync's height")), wallet.notSynced(null))

        // A dApp's fee: the chain is synced at 101 before the draft, its generation path read for the new record, and it pays.
        val from = world.queries.size
        val syncs = wallet.syncFor(null)
        assertEquals(1, syncs)
        assertEquals(101L, chain().generationPathHeight)
        assertEquals(listOf(101L), world.calls("dust", "generation-paths", from = from).map { it.height })
        val drafted = wallet.draftDappBalance(deploy(), now = world.time)
        try {
            assertEquals(listOf(0uL), drafted.review.feeChains.map { it.chain })
        } finally {
            drafted.clear()
        }
    }

    @Test
    fun testRefusesAfterABoundedNumberOfSyncsWithWhatAndWhyWhenTheServerKeepsFailing(): Unit = runBlocking {
        val world = thirtyThreeGroups()
        val wallet = world.wallet()
        sync(wallet)
        // From now on every call to the shielded `paths` fails.
        world.failing = { area, name -> area == "shielded" && name == "paths" }
        val from = world.queries.size
        try {
            wallet.syncFor(world.request("500"))
            fail("synced")
        } catch (error: NotSynced) {
            val prefix = "the coin at position 8197: its group was not read yet (after 3 syncs for the paths; the last failed: shielded sync: "
            assertTrue(error.message, error.message.startsWith(prefix) && error.message.endsWith(")"))
            // A dApp's page is told how many, not which: no position, no sync's failure.
            assertEquals("1 coin not synced (after 3 syncs for the paths, the last of which failed)", error.forPage)
        }
        // Three syncs, each stopped at its failed call.
        assertEquals(listOf(500, 500, 500), world.calls("shielded", "paths", from = from).map { it.status })
    }

    // What a spend's syncs for its paths read, and when they stop.

    @Test
    fun testACoinWhoseGroupsAnswerFailedItsCheckIsReadAgainWithinTheBoundAndSpent(): Unit = runBlocking {
        // One coin, in the open group: every sync reads that group again.
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(5, 1000uL)), shieldedSize = 10,
                chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night)), dustSize = 4, firstCoins = 2,
            ),
        )
        val wallet = world.wallet()
        sync(wallet)
        fun coin(): WalletCoin = wallet.shielded.state.coins[0]
        assertEquals(100L, coin().pathHeight)
        // A second sync at the same height gets a wrong answer: the group is dropped, and with it the coin's path (B2).
        world.wrong = { area, name -> area == "shielded" && name == "paths" }
        sync(wallet)
        assertNull(coin().pathHeight)
        assertNull(wallet.shielded.groups[0L])
        val request = world.request("500")
        assertEquals(listOf(Unsynced(SyncModule.shielded, "the coin at position 5: its group was not read yet")), wallet.notSynced(request))

        // The coin is synced: the first answer is wrong again, the second right.
        var wrong = 1
        world.wrong = { area, name ->
            if (area == "shielded" && name == "paths" && wrong > 0) {
                wrong -= 1
                true
            } else {
                false
            }
        }
        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(2, syncs)
        assertEquals(2, world.calls("shielded", "paths", from = from).size)
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertEquals(listOf(5uL), drafted.review.inputs.map { it.position })
        } finally {
            drafted.clear()
        }
    }

    @Test
    fun testADustChainFoundAndNotCheckedYetIsSyncedAndPays(): Unit = runBlocking {
        // First coins at positions 0 and 8192 of the Dust tree: groups 0 and 32, both in table 0 of 32 tables, one row of
        // each a call. The sync checks the first chain and leaves the second found and not checked. The first holds too
        // little Dust for a fee.
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(3, 1000uL)), shieldedSize = 10,
                chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = 1000uL), PathsWorld.Chain(index = 1, position = 8192, nightValue = night)),
                dustSize = 8194, firstCoins = 2, dustTables = 32,
            ),
        )
        val wallet = world.wallet()
        sync(wallet)
        val dust = wallet.dust!!
        assertEquals(listOf(0L), dust.state.chains.map { it.index })
        assertEquals(listOf(1L), dust.state.candidates.map { it.index })
        val request = world.request("500")
        assertEquals(listOf(Unsynced(SyncModule.dust, "Dust chain 1: found, its first coin not checked yet")), wallet.notSynced(request))

        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(listOf(0L, 1L), dust.state.chains.map { it.index })
        assertEquals(2, world.calls("dust", "paths", from = from).size)
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertTrue(drafted.review.feeChains.map { it.chain }.contains(1uL))
        } finally {
            drafted.clear()
        }
    }

    /**
     * The draft before any sync (`draftDappBalanceBeforeSync`, the connector's first) offers no chain while one is not
     * synced: the deploy that spends another wallet's Dust worth more than its fee (`fixtures/dapp-carried.json`) is
     * drafted, nothing asked of the server and no chain taken; the counter's deploy, which carries none, is not (null):
     * its fee takes a chain, and waits for the sync for the paths, though the chain synced could pay it alone.
     */
    @Test
    fun testADappsTransactionWhoseOwnDustPaysItsWholeFeeIsDraftedWithNoSyncThoughAChainIsNotSynced(): Unit = runBlocking {
        // As `generationGroups`, but the first chain, synced, holds Dust for a fee too.
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(3, 1000uL)), shieldedSize = 10,
                chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night), PathsWorld.Chain(index = 8192, position = 1, nightValue = night)),
                dustSize = 4, firstCoins = 8193, generationTables = 32,
            ),
        )
        val wallet = world.wallet()
        sync(wallet)
        assertNull(wallet.dust?.state?.chains?.firstOrNull { it.index == 8192L }?.generationPath)
        assertEquals(listOf(Unsynced(SyncModule.dust, "Dust chain 8192: its Night record has no generation path at the sync's height")), wallet.notSynced(null))
        val whole = SentTransferTests.carried["whole"]!!
        val carried = Bytes.fromHex(whole["transaction"]!!.string!!)
        val from = world.queries.size
        val drafted = wallet.draftDappBalanceBeforeSync(carried, now = SentTransferTests.fixture["now"]!!.int!!.toULong())
        assertNotNull("drafted with no sync", drafted)
        try {
            assertEquals(drafted!!.review.fee, drafted.review.carried)
            assertEquals(whole["web"]?.get("carried")?.string, drafted.review.carried)
            assertFalse(drafted.proves)
            assertEquals(0, drafted.review.feeChains.size)
        } finally {
            drafted?.clear()
        }
        // Drafted from the chains that can pay now, the counter's fee would take chain 0, chain 8192 never weighed.
        val partial = wallet.draftDappBalance(deploy(), now = world.time)
        try {
            assertEquals(listOf(0uL), partial.review.feeChains.map { it.chain })
        } finally {
            partial.clear()
        }
        assertNull("a fee that takes a chain waits for the sync", wallet.draftDappBalanceBeforeSync(deploy(), now = world.time))
        assertEquals("nothing asked of the server", from, world.queries.size)
        assertTrue("no chain held", wallet.dust!!.state.chains.all { it.sentIn == null })
        assertNull(wallet.dust?.state?.chains?.firstOrNull { it.index == 8192L }?.generationPath)
    }

    @Test
    fun testASyncForADustChainsPathsReadsTheShieldedGroupTableAsAnySyncDoes(): Unit = runBlocking {
        // 65 shielded coins, one in each of 65 groups: a sync's one call reads 32 groups. A Dust chain waits for its
        // generation path (as above).
        val world = generationGroups(coins = (0 until 65).map { PathsWorld.Coin(position = it * 256 + 5, value = 1uL) }, shieldedSize = 65 * 256 + 10)
        val wallet = world.wallet()
        sync(wallet)
        // A dApp's fee needs the chain, not the shielded coins: the shielded table gets its one call.
        val from = world.queries.size
        val syncs = wallet.syncFor(null)
        assertEquals(1, syncs)
        assertEquals(100L, wallet.dust?.state?.chains?.firstOrNull { it.index == 8192L }?.generationPathHeight)
        assertEquals(2, world.calls("dust", "generation-paths", from = from).size)
        assertEquals(1, world.calls("shielded", "paths", from = from).size)
        val drafted = wallet.draftDappBalance(deploy(), now = world.time)
        try {
            assertTrue(drafted.review.feeChains.map { it.chain }.contains(8192uL))
        } finally {
            drafted.clear()
        }
    }

    @Test
    fun testATransferWhoseDustModuleTheServerStopsServingIsRefusedTheModuleNamed(): Unit = runBlocking {
        val world = generationGroups()
        val wallet = world.wallet()
        sync(wallet)
        world.dustGone = true
        try {
            wallet.syncFor(world.request("500"))
            fail("synced")
        } catch (error: NotSynced) {
            val prefix = "the server does not serve mod-dust (404): the Dust chains cannot be synced (after 1 sync for the paths"
            assertTrue(error.message, error.message.startsWith(prefix))
            assertTrue(error.forPage, error.forPage.startsWith(prefix))
        }
    }

    @Test
    fun testManyDustChainsFoundAndNotCheckedAreReadInTheOneSyncBeforeTheDraft(): Unit = runBlocking {
        // 66 chains whose first-coin records lie in 66 rows of the one `first-coins` table (64 records a row): a sync's
        // call carries 32 rows, so it checks 32 chains and leaves 34 found and not checked.
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(3, 1000uL)), shieldedSize = 10,
                chains = (0 until 66).map { PathsWorld.Chain(index = it * 64, position = it, nightValue = night) }, dustSize = 100, firstCoins = 65 * 64 + 1,
            ),
        )
        val wallet = world.wallet()
        sync(wallet)
        val dust = wallet.dust!!
        assertEquals(32, dust.state.chains.size)
        assertEquals(34, dust.state.candidates.size)
        val request = world.request("500")
        assertEquals(34, wallet.notSynced(request).size)
        assertEquals(Unsynced(SyncModule.dust, "Dust chain 2048: found, its first coin not checked yet"), wallet.notSynced(request).first())

        // The sync before the draft reads every candidate's record, in two calls.
        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(2, world.calls("dust", "first-coins", from = from).size)
        assertEquals(66, dust.state.chains.size)
        assertEquals(0, dust.state.candidates.size)
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertFalse(drafted.review.feeChains.isEmpty())
        } finally {
            drafted.clear()
        }
    }

    @Test
    fun testADustHalfWhoseFirstPrivateReadFailedIsSyncedBeforeTheDraft(): Unit = runBlocking {
        // The first sync's Dust read fails at its call to `paths`: the scan found the chain, and no private read of the
        // Dust half passed (no manifest held), so which chains can pay is not known.
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(3, 1000uL)), shieldedSize = 10,
                chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night)), dustSize = 4, firstCoins = 2,
            ),
        )
        val wallet = world.wallet()
        world.failing = { area, name -> area == "dust" && name == "paths" }
        val report = wallet.sync()
        assertNotNull(report.error)
        val dust = wallet.dust!!
        assertNull(dust.state.manifest)
        assertEquals(listOf(0L), dust.state.candidates.map { it.index })
        assertEquals(listOf<Long?>(100L), wallet.shielded.state.coins.map { it.pathHeight })
        val request = world.request("500")
        assertEquals(listOf(Unsynced(SyncModule.dust, "the wallet's Dust has not synced yet")), wallet.notSynced(request))

        // The server answers again: one sync before the draft checks the chain, which pays.
        world.failing = null
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(listOf(0L), dust.state.chains.map { it.index })
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertEquals(listOf(0uL), drafted.review.feeChains.map { it.chain })
        } finally {
            drafted.clear()
        }
    }

    // B3: a coin found by the shielded re-read after a target move.

    /**
     * The Send sync's shielded half reads privately at 100; Dust's private read is refused `410` and the target moves to
     * 101, where an output to the wallet arrived. The shielded re-read at 101 finds and settles the coin and sends no
     * second `paths` call, so the coin has no path yet: it is synced before the draft, and spent from the first review.
     */
    @Test
    fun testACoinFoundByTheShieldedReReadAfterATargetMoveIsSyncedBeforeTheDraft(): Unit = runBlocking {
        // A coin of 1 in the full group 0; the open group 1 holds positions 256 to 299.
        val world = PathsWorld(
            PathsWorld.Shape(
                height = 100, coins = listOf(PathsWorld.Coin(5, 1uL)), shieldedSize = 300,
                chains = listOf(PathsWorld.Chain(index = 0, position = 0, nightValue = night)), dustSize = 4, firstCoins = 2,
            ),
        )
        // Height 101 is ready, with the output at position 300; the server shows 100 until Dust's first masks of 100.
        val received = world.receive(1000uL)
        assertEquals(300, received)
        world.height = 100
        world.moveOn = Pair("/dust/100/masks/", 101)
        val wallet = world.wallet()
        sync(wallet)
        assertEquals(101L, wallet.shielded.state.manifest?.height)
        assertEquals(101L, wallet.dust?.state?.manifest?.height)
        // One `paths` call, at 100: the re-read sent none. A call to `commitments` each private read, the one at 101
        // settling the coin found. The coin of group 0 is at 101 from its full record; the coin found has no path.
        assertEquals(listOf(100L), world.calls("shielded", "paths").map { it.height })
        assertEquals(listOf(100L, 101L), world.calls("shielded", "commitments").map { it.height })
        assertEquals(listOf(5L, 300L), wallet.shielded.state.coins.map { it.position })
        assertEquals(listOf(101L, null), wallet.shielded.state.coins.map { it.pathHeight })
        val request = world.request("500")
        assertEquals(listOf(Unsynced(SyncModule.shielded, "the coin at position 300: its group was not read yet")), wallet.notSynced(request))

        val from = world.queries.size
        val syncs = wallet.syncFor(request)
        assertEquals(1, syncs)
        assertEquals(listOf(101L), world.calls("shielded", "paths", from = from).map { it.height })
        assertEquals(listOf<Long?>(101L, 101L), wallet.shielded.state.coins.map { it.pathHeight })
        val drafted = wallet.draft(request, now = world.time)
        try {
            assertEquals(listOf(300uL), drafted.review.inputs.map { it.position })
        } finally {
            drafted.clear()
        }
    }
}
