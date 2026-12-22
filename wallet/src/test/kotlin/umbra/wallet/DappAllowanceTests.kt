// A dApp's fee allowance (spec 00105, Decisions 10 and 11): a Dust registration in the dApp's transaction lets this
// wallet's NIGHT pay part of the fee, and the draft and the check before the hand-back count it from the wallet's
// unspent NIGHT rows, the same rows for both. The transactions are the web wallet's
// (`fixtures/dapp-allowance.json`, made by `scripts/dapp-allowance-web-wallet.mts` on a blank chain of the transfer
// fixture's network and parameters): the example counter's deploy with a registration of the wallet's NIGHT whose
// allowance is what that NIGHT generated (`covered`), one speck more (`above`), and one of another key's NIGHT
// (`foreign`), each with the web wallet's draft or refusal. No server, no proof.
//
// - `testAnAllowanceItsNightCoversIsDraftedSealedAndChecked`: the allowance pays the whole fee: no chain, nothing to
//   prove; sealed and checked with the same rows. The check without them is the ledger's refusal.
// - `testAnAllowanceIsRefusedAtTheDraftInTheWebWalletsWords`: above what the NIGHT generated, of another key, of NIGHT
//   that already generates, of NIGHT the server does not say generates (with or without its block time), and with no
//   row: `InvalidRequest`, at the draft, in the web wallet's words. The probe of the draft tells which rows it counts.
// - `testRowsTheWalletLacksAreReadBeforeTheDraft`: the row as a topic's frame brought it (no block time, no flag): read
//   from `changes` above the height before the row's, then drafted; above what it generated, a catch-up of the routes
//   and the refusal; NIGHT the wallet did not hold yet, brought by the catch-up, drafted again.
// - `testAFailedReadOfTheRowsRefusesInTheWebWalletsWords`: the read fails: `InternalError`, the creation time's words
//   while the row lacks its block time, the flag's words while it lacks only its flag.
// - `testAnAllowanceRefusedForAnotherReasonReadsNothing`: another key's NIGHT, and a transaction that registers
//   nothing, read no row.
// - `testNightTheFollowerBringsAfterTheRefusedDraftIsDraftedAgain`: the catch-up's rows compared with those the read
//   before the draft left, not with those it starts from: NIGHT the follower applies between the refused draft and the
//   catch-up counts, and the fee is drafted again.
// - `testNightAFrameHeldDuringTheCatchUpBringsIsReadAndDraftedAgain` (Decision 8): the catch-up's routes bring nothing,
//   but a frame held during its read brings the NIGHT, with no block time and no flag; once the frame is applied, its
//   fields are read from `changes`, once, and the fee is drafted again.
// - `testNightAFrameHeldDuringTheFirstReadBringsIsReadBeforeTheDraft`: the same for a frame held during the read
//   before the draft: its row's fields are read before the first draft, which then passes.
// - `testNightAFrameHeldDuringACatchUpThatChangedOtherRowsIsReadToo`: the catch-up's routes bring another NIGHT row
//   and a frame held during it brings the registered one: its fields are read too before the second draft.
// - `testAnEventOfTheSocketDuringTheCatchUpReadsTheRoutesOnceMore`, on the wallet's own follower: the NIGHT's frame
//   arrives during the catch-up's read and an event of the socket keeps the release from applying it (a frame that
//   cannot be read, a subscription acknowledged, the socket closed, Stop): the routes are read once more.
// - `testNightAFrameBringsBetweenTheReadAndTheDraftIsReadAndDraftedAgain`, on it too: refused for the flag that frame
//   does not give, its row is read, with no catch-up, and the fee drafted again.
// - `testARefusalForTheFlagReadsAgainOnceAtMost`: `withNightRows` after such a refusal.
// - `testTheSyncsOfADappFeesDraftsCountAgainstOneBound` (Decision 8): the connector's whole draft
//   (`draftConnectorDappFee`), its drafts and syncs stood in for: a fee drafted again after the rows are read counts the
//   first draft's syncs, whether that draft was refused after them or they left something not synced; a `NotSynced`
//   that stands refuses `InternalError`, counted; any other error is a `ConnectorError`.
// - `testATransactionTooSlowToDismissIsRefusedAtTheDraft` (Decision 13): under the chain's parameters with the least
//   time to dismiss lowered to 5 ms, the covered deploy (9.151 ms to dismiss) is refused at the draft, with or
//   without a chain offered and through the read of the rows: `InvalidRequest`, in the library's words, with no catch-up.
//
// The web wallet's `test/follow.test.ts` (Decision 10's and 11's cases) drafts the same transactions.

package umbra.wallet

import java.math.BigInteger
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.client.Bytes
import umbra.client.JSON
import umbra.client.JSONValue
import umbra.client.SyncModule
import uniffi.ps_client.BalanceException
import uniffi.ps_client.checkDappBalance

class DappAllowanceTests {
    companion object {
        val allowance: JSONValue by lazy {
            JSON.value(DappAllowanceTests::class.java.getResourceAsStream("/fixtures/dapp-allowance.json")!!.use { it.readBytes().decodeToString() })
        }

        /** The synced height of the wallet's unshielded rows: above the row's. */
        const val synced = 10L
        val syncedHash: String = "5e".repeat(32)
    }

    private val now: ULong get() = allowance["now"]!!.int!!.toULong()
    private val parameters: JSONValue get() = SentTransferTests.fixture["sync"]!!["parameters"]!!

    private fun transaction(name: String): ByteArray {
        val given = allowance[name]!!["transaction"]!!.string!!
        return Bytes.fromHex(if (given == "covered") allowance["covered"]!!["transaction"]!!.string!! else given)
    }

    private fun refusal(name: String): ConnectorError {
        val web = allowance[name]!!["web"]!!
        return ConnectorError(ConnectorErrorCode.fromRawValue(web["code"]!!.string!!)!!, web["message"]!!.string!!)
    }

    /** The fixture's row of the wallet's NIGHT as a route gives it, with `registeredForDustGeneration`. */
    private fun row(generates: Boolean?): UnshieldedRow {
        val r = allowance["row"]!!
        return UnshieldedRow(
            intentHash = r["intentHash"]!!.string!!.removePrefix("0x"), outputNo = r["outputNo"]!!.int!!, tokenType = nightTokenType,
            value = r["value"]!!.string!!, height = r["height"]!!.int!!, txIndex = r["txIndex"]!!.int!!, blockTime = r["blockTime"]!!.string!!,
            spentHeight = null, spentTxIndex = null, registeredForDustGeneration = generates,
        )
    }

    /** The routes of `mod-unshielded` at `synced`: `changes` and `outputs` give `rows` above `since`; each request kept. */
    private class Routes(var rows: List<UnshieldedRow>) : HTTPTransport {
        val requests = CopyOnWriteArrayList<String>()

        @Volatile
        var failing = false

        @Volatile
        var height = synced

        override suspend fun send(request: HTTPRequest): HTTPResponse {
            fun json(status: Int, body: String) =
                HTTPResponse(status = status, headers = mapOf("content-type" to "application/json"), body = body.toByteArray(Charsets.UTF_8))
            val route = request.url.path.removePrefix("/unshielded/")
            val since = Regex("[?&]since=(\\d+)").find(request.url.rawQuery ?: "")?.groupValues?.get(1)?.toLong()
            requests.add("$route${since?.let { " since=$it" } ?: ""}")
            if (failing) return json(500, """{"error":{"code":"internal","message":"a failure of the test"}}""")
            val given = rows.filter { since == null || it.height > since }.joinToString(",") { r ->
                """{"intentHash":"0x${r.intentHash}","outputNo":${r.outputNo},"tokenType":"0x${r.tokenType}","value":"${r.value}",""" +
                    """"height":"${r.height}","txIndex":${r.txIndex},"blockTime":"${r.blockTime}","spentHeight":null,"spentTxIndex":null,""" +
                    """"registeredForDustGeneration":${r.registeredForDustGeneration}}"""
            }
            return json(200, """{"height":"$height","hash":"0x$syncedHash","outputs":[$given],"nextCursor":null}""")
        }
    }

    /**
     * The transfer fixture's wallet, reading its unshielded tokens over `routes`, holding `held` as its rows at
     * `synced`.
     */
    private fun wallet(held: List<UnshieldedRow>, routes: HTTPTransport = Routes(emptyList()), height: Long = synced): Wallet {
        val storage = MemoryStorage()
        val seeded = SentTransferTests.seeded(storage, unshielded = true)
        val wallet = Wallet.withKeys(
            server = seeded.server, keys = seeded.keys, options = WalletOptions(network = seeded.network, unshielded = true), storage = storage,
            transport = routes,
        )
        val half = wallet.unshielded!!
        half.state = half.state.copy(outputs = held.map { UnshieldedOutput(row = it) }, height = height, hash = syncedHash)
        half.save()
        assertEquals(allowance["network"]?.string, wallet.network)
        return wallet
    }

    /**
     * The fee of `tx` drafted from `wallet` at the fixture's time, as `Wallet.draftDappBalance` drafts it (the seeded
     * wallet keeps no sync's ledger parameters: the chain's are given), counting the wallet's NIGHT rows; with
     * `beforeSync`, with no chain offered, as `Wallet.draftDappBalanceBeforeSync` drafts it.
     */
    private fun drafted(wallet: Wallet, tx: ByteArray, beforeSync: Boolean = false, under: JSONValue = parameters): DraftedDappBalance? =
        if (beforeSync) {
            draftCarriedDappBalance(
                keys = wallet.keys, network = wallet.network, parameters = under, transaction = tx, night = wallet.nightOutputs(now), now = now,
            )
        } else {
            draftDappBalance(
                keys = wallet.keys, dust = wallet.dust, network = wallet.network, parameters = under, transaction = tx,
                night = wallet.nightOutputs(now), now = now,
            )
        }

    /**
     * The chain's parameters with the ledger's limit on the time to dismiss lowered: at least 5 ms (15 ms) and 0.016 µs
     * a byte (2 µs). Both are picoseconds in SCALE's compact form, side by side: the time a byte, then the least time.
     */
    private val slowToDismiss: JSONValue get() {
        val bytes = Bytes.fromHex(parameters["parameters"]!!.string!!.removePrefix("0x"))
        val limits = Bytes.fromHex("02127a00" + "0700d6117e03")
        val at = (0..bytes.size - limits.size).filter { i -> limits.indices.all { bytes[i + it] == limits[it] } }
        assertEquals("the limits are found once", 1, at.size)
        Bytes.fromHex("02000100" + "0700f2052a01").copyInto(bytes, at[0])
        return JSON.value("{\"parameters\":\"0x${Bytes.hex(bytes)}\"}")
    }

    /** The drafts `read` made. */
    private var drafts = 0

    /** `tx`'s fee drafted from `wallet` with its NIGHT rows read where the draft counts one they lack (`withNightRows`). */
    private suspend fun read(wallet: Wallet, tx: ByteArray, under: JSONValue = parameters): DraftedDappBalance =
        withNightRows(
            draft = { drafts += 1; drafted(wallet, tx, under = under)!! },
            read = { since, catchUp -> wallet.readNightRows(transaction = tx, now = now, since = since, catchUp = catchUp, parameters = under) },
        )

    /** The error `body` throws; a failure when it throws none. */
    private suspend fun refused(body: suspend () -> Any?): Throwable =
        try {
            body()
            throw AssertionError("not refused")
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            e
        }

    /** Two fees in specks within 0.1% of each other: the bindings drawn when pricing move a fee by a few bytes' price. */
    private fun near(a: String, b: String): Boolean {
        val x = a.toBigInteger()
        val y = b.toBigInteger()
        return y.signum() > 0 && (x - y).abs() * BigInteger.valueOf(1000) <= y
    }

    @Test
    fun testAnAllowanceItsNightCoversIsDraftedSealedAndChecked() {
        val wallet = wallet(held = listOf(row(generates = false)))
        val web = allowance["covered"]!!["web"]!!
        val draft = drafted(wallet, transaction("covered"))!!
        val r = draft.review
        assertTrue("${r.fee} near the web wallet's ${web["fee"]}", near(r.fee, web["fee"]!!.string!!))
        assertEquals("the allowance pays the whole fee", r.fee, r.carried)
        assertEquals(emptyList<ULong>(), r.feeChains.map { it.chain })
        assertFalse("nothing to prove", draft.proves)
        assertEquals(1, draft.night.size)
        val sealed = draft.seal(provedFee = null)
        draft.check(sealed, now = now)
        // The check without the wallet's NIGHT: the ledger refuses the allowance, as the web wallet's check without it.
        val blank = try {
            checkDappBalance(
                keys = wallet.keys, proved = sealed.transaction, night = emptyList(), networkId = draft.network,
                ledgerParameters = draft.ledgerParameters, now = now,
            )
            null
        } catch (e: BalanceException) {
            connectorReason(e)
        }
        val words = allowance["covered"]!!["blankCheck"]!!.string!!
        assertTrue("$blank", blank != null && blank.contains(words))
        println("DAPP allowance covered: fee ${r.fee} (web ${web["fee"]}), carried ${r.carried}, sealed ${sealed.transaction.size} bytes, checked")
        wallet.keys.close()
    }

    @Test
    fun testAnAllowanceIsRefusedAtTheDraftInTheWebWalletsWords(): Unit = runBlocking {
        val wallet = wallet(held = listOf(row(generates = false)))
        assertEquals(refusal("above"), refused { drafted(wallet, transaction("above"))!! })
        assertEquals(refusal("foreign"), refused { drafted(wallet, transaction("foreign"))!! })
        // The draft with no chain offered (`draftDappBalanceBeforeSync`) refuses the same way.
        assertEquals(refusal("above"), refused { drafted(wallet, transaction("above"), beforeSync = true) })
        // NIGHT that already generates Dust counts 0.
        val generating = wallet(held = listOf(row(generates = true)))
        assertEquals(refusal("generating"), refused { drafted(generating, transaction("covered"))!! })
        // NIGHT the server does not say generates: the allowance cannot be checked.
        val unsaid = wallet(held = listOf(row(generates = null)))
        assertEquals(
            ConnectorError(ConnectorErrorCode.invalidRequest, noGenerationFlagReason),
            refused { drafted(unsaid, transaction("covered"))!! },
        )
        // No row of it (a wallet that does not read its unshielded tokens, or a row without its block time): counts 0.
        val none = SentTransferTests.seeded(MemoryStorage())
        assertEquals(refusal("generating"), refused { drafted(none, transaction("covered"))!! })
        val timeless = wallet(held = listOf(row(generates = false).copy(blockTime = null)))
        assertEquals(refusal("generating"), refused { drafted(timeless, transaction("covered"))!! })
        // A row without its block time is given all the same: without the flag too, it is refused for the flag.
        val unsaidTimeless = wallet(held = listOf(row(generates = null).copy(blockTime = null)))
        assertEquals(
            ConnectorError(ConnectorErrorCode.invalidRequest, noGenerationFlagReason),
            refused { drafted(unsaidTimeless, transaction("covered"))!! },
        )
        // The probe: the draft counts the wallet's row for a registration of it, and none for another key's or none.
        val key = row(generates = false).key
        fun counts(w: Wallet, name: String, probed: Set<String>): Boolean =
            countsNightOf(w.keys, w.network, parameters, transaction(name), w.unshielded!!, probed, now)
        assertTrue(counts(wallet, "covered", setOf(key)))
        assertTrue(counts(wallet, "above", setOf(key)))
        assertFalse(counts(wallet, "covered", setOf("ab".repeat(32) + "/0")))
        assertFalse(counts(wallet, "covered", emptySet()))
        assertFalse(counts(wallet, "foreign", setOf(key)))
        val whole = SentTransferTests.hex(SentTransferTests.carried["whole"]?.get("transaction"))
        assertFalse(countsNightOf(wallet.keys, wallet.network, parameters, whole, wallet.unshielded!!, setOf(key), now))
        // The refusal after which the wallet reads its routes again.
        assertTrue(aboveGenerated(refusal("above")))
        assertTrue(aboveGenerated(refusal("generating")))
        assertFalse(aboveGenerated(ConnectorError(ConnectorErrorCode.invalidRequest, noGenerationFlagReason)))
        assertFalse(aboveGenerated(refusal("foreign")))
        assertFalse(aboveGenerated(ConnectorError(ConnectorErrorCode.internalError, refusal("above").reason)))
        for (w in listOf(wallet, generating, unsaid, none, timeless, unsaidTimeless)) w.keys.close()
    }

    @Test
    fun testRowsTheWalletLacksAreReadBeforeTheDraft(): Unit = runBlocking {
        val routes = Routes(listOf(row(generates = false)))
        val wallet = wallet(held = listOf(row(generates = null).copy(blockTime = null)), routes = routes)
        val draft = read(wallet, transaction("covered"))
        // Above the height before the row's (7), as the web wallet reads it; no catch-up.
        assertEquals(listOf("changes since=6"), routes.requests)
        assertEquals(listOf(row(generates = false)), wallet.unshielded!!.state.outputs.map { it.row })
        assertEquals(draft.review.fee, draft.review.carried)
        draft.check(draft.seal(provedFee = null), now = now)
        // Held whole now: drafted again with no read.
        read(wallet, transaction("covered"))
        assertEquals(1, routes.requests.size)
        // Read, and still above what the NIGHT generated: a catch-up of the routes, which brings nothing; refused.
        val again = Routes(listOf(row(generates = false)))
        val above = wallet(held = listOf(row(generates = null).copy(blockTime = null)), routes = again)
        assertEquals(refusal("above"), refused { read(above, transaction("above")) })
        assertEquals(listOf("changes since=6", "changes since=$synced"), again.requests)
        // Held whole and above: the catch-up alone, and no draft again when it brought nothing.
        val whole = Routes(listOf(row(generates = false)))
        val complete = wallet(held = listOf(row(generates = false)), routes = whole)
        drafts = 0
        assertEquals(refusal("above"), refused { read(complete, transaction("above")) })
        assertEquals(listOf("changes since=$synced"), whole.requests)
        assertEquals(1, drafts)
        // The server says it generates: the library's refusal for NIGHT that generates.
        val generates = Routes(listOf(row(generates = true)))
        val generating = wallet(held = listOf(row(generates = null)), routes = generates)
        assertEquals(refusal("generating"), refused { read(generating, transaction("covered")) })
        assertEquals(listOf("changes since=6", "changes since=$synced"), generates.requests)
        // NIGHT the wallet did not hold yet (a frame missed since its sync at 6): the catch-up brings it, drafted again.
        val missed = Routes(listOf(row(generates = false)))
        val late = wallet(held = emptyList(), routes = missed, height = 6)
        drafts = 0
        val caught = read(late, transaction("covered"))
        assertEquals(2, drafts)
        assertEquals(caught.review.fee, caught.review.carried)
        assertEquals(listOf("changes since=6"), missed.requests)
        assertEquals(listOf(row(generates = false)), late.unshielded!!.state.outputs.map { it.row })
        for (w in listOf(wallet, above, complete, generating, late)) w.keys.close()
    }

    @Test
    fun testAFailedReadOfTheRowsRefusesInTheWebWalletsWords(): Unit = runBlocking {
        val routes = Routes(listOf(row(generates = false))).also { it.failing = true }
        val probe = UnshieldedClient(base = "http://127.0.0.1:1", transport = routes)
        val wallet = wallet(held = listOf(row(generates = null).copy(blockTime = null)), routes = routes)
        val address = wallet.unshielded!!.address
        suspend fun reason(since: Long): String =
            describeError(refused { probe.changes(address = address, since = since) }).replace(address, "…")
        assertEquals(
            ConnectorError(
                ConnectorErrorCode.internalError, "the creation time of this wallet's NIGHT the transaction registers could not be read: ${reason(6)}",
            ),
            refused { read(wallet, transaction("covered")) },
        )
        assertEquals(listOf(null), wallet.unshielded!!.state.outputs.map { it.row.blockTime })
        // A row stored before the wallet kept the flag: the flag's words.
        val unsaid = wallet(held = listOf(row(generates = null)), routes = routes)
        assertEquals(
            ConnectorError(
                ConnectorErrorCode.internalError,
                "whether this wallet's NIGHT the transaction registers already generates Dust could not be read: ${reason(6)}",
            ),
            refused { read(unsaid, transaction("covered")) },
        )
        for (w in listOf(wallet, unsaid)) w.keys.close()
    }

    @Test
    fun testAnAllowanceRefusedForAnotherReasonReadsNothing(): Unit = runBlocking {
        val routes = Routes(listOf(row(generates = false)))
        val wallet = wallet(held = listOf(row(generates = null).copy(blockTime = null)), routes = routes)
        assertEquals(refusal("foreign"), refused { read(wallet, transaction("foreign")) })
        // A deploy that registers nothing, its fee all carried (`dapp-carried.json`): drafted with no read.
        read(wallet, SentTransferTests.hex(SentTransferTests.carried["whole"]?.get("transaction")))
        assertEquals(emptyList<String>(), routes.requests)
        assertEquals(listOf(row(generates = null).copy(blockTime = null)), wallet.unshielded!!.state.outputs.map { it.row })
        wallet.keys.close()
    }

    @Test
    fun testATransactionTooSlowToDismissIsRefusedAtTheDraft(): Unit = runBlocking {
        val routes = Routes(listOf(row(generates = false)))
        val wallet = wallet(held = listOf(row(generates = false)), routes = routes)
        val words = Regex("this transaction would take (\\d+\\.\\d{3})ms to dismiss, more than the 5\\.000ms the ledger allows for its size")
        fun check(e: Throwable) {
            assertTrue("$e", e is ConnectorError && e.code == ConnectorErrorCode.invalidRequest)
            println("DISMISS ${(e as ConnectorError).reason}")
            val m = words.matchEntire(e.reason)
            assertTrue(e.reason, m != null && m.groupValues[1].toDouble() > 5.0)
        }
        check(refused { drafted(wallet, transaction("covered"), beforeSync = true, under = slowToDismiss) })
        check(refused { drafted(wallet, transaction("covered"), under = slowToDismiss) })
        drafts = 0
        check(refused { read(wallet, transaction("covered"), under = slowToDismiss) })
        assertEquals("drafted once, with no catch-up", Pair(1, emptyList<String>()), Pair(drafts, routes.requests.toList()))
        // Under the chain's own limits it drafts.
        drafted(wallet, transaction("covered"), beforeSync = true)!!
        wallet.keys.close()
    }

    @Test
    fun testNightTheFollowerBringsAfterTheRefusedDraftIsDraftedAgain(): Unit = runBlocking {
        val routes = Routes(emptyList())
        val wallet = wallet(held = emptyList(), routes = routes)
        drafts = 0
        val drafted = withNightRows(
            draft = {
                drafts += 1
                try {
                    drafted(wallet, transaction("covered"))!!
                } catch (e: ConnectorError) {
                    // The follower applies a frame with the row, whole as a route gives it.
                    val half = wallet.unshielded!!
                    half.state = half.state.copy(outputs = listOf(UnshieldedOutput(row = row(generates = false))))
                    throw e
                }
            },
            read = { since, catchUp -> wallet.readNightRows(transaction = transaction("covered"), now = now, since = since, catchUp = catchUp, parameters = parameters) },
        )
        assertEquals(2, drafts)
        assertEquals("the catch-up brought nothing new", listOf("changes since=$synced"), routes.requests.toList())
        assertEquals(drafted.review.fee, drafted.review.carried)
        drafted.clear()
        wallet.keys.close()
    }

    @Test
    fun testTheSyncsOfADappFeesDraftsCountAgainstOneBound(): Unit = runBlocking {
        val above = refusal("above")
        val rows = listOf(row(generates = false))
        val notSynced = NotSynced(missing = listOf(Unsynced(module = SyncModule.dust, why = "Dust chain 0: x")), syncs = 3, failed = "y")
        suspend fun run(before: List<() -> Int?>, synced: List<(Int) -> Pair<Int, Result<Int>>>): Pair<Result<Int>, List<Int>> {
            val befores = ArrayDeque(before)
            val steps = ArrayDeque(synced)
            val afters = ArrayList<Int>()
            val outcome = try {
                Result.success(
                    draftConnectorDappFee(
                        beforeSync = { befores.removeFirst()() },
                        synced = { after ->
                            afters.add(after)
                            steps.removeFirst()(after)
                        },
                        read = { since, _ -> NightRowsRead(changed = since != null, refusal = null, rows = rows) },
                    ),
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
            return Pair(outcome, afters)
        }
        // Refused above what the NIGHT generated after 2 syncs: the second draft's syncs start at 2.
        var (outcome, afters) = run(listOf({ null }, { null }), listOf({ _ -> Pair(2, Result.failure(above)) }, { after -> Pair(after + 1, Result.success(7)) }))
        assertEquals(7, outcome.getOrThrow())
        assertEquals(listOf(0, 2), afters)
        // The syncs left something not synced, then the carried Dust's draft was refused above what the NIGHT generated:
        // the second draft's syncs start at the `NotSynced`'s count.
        run(listOf({ null }, { throw above }, { null }), listOf({ _ -> throw notSynced }, { after -> Pair(after, Result.success(8)) })).let {
            outcome = it.first
            afters = it.second
        }
        assertEquals(8, outcome.getOrThrow())
        assertEquals(listOf(0, 3), afters)
        // That `NotSynced` standing: `InternalError`, counted.
        outcome = run(listOf({ null }, { null }), listOf({ _ -> throw notSynced })).first
        assertEquals(
            ConnectorError(ConnectorErrorCode.internalError, "this wallet's Dust could not be synced to pay the fee: ${notSynced.forPage}"),
            outcome.exceptionOrNull(),
        )
        // Any other error: a `ConnectorError`.
        outcome = run(listOf({ null }), listOf({ _ -> Pair(1, Result.failure(BalanceException.Refused(code = "InsufficientFunds", reason = "no Dust"))) })).first
        assertEquals(ConnectorError(ConnectorErrorCode.insufficientFunds, "no Dust"), outcome.exceptionOrNull())
    }

    @Test
    fun testNightAFrameHeldDuringTheCatchUpBringsIsReadAndDraftedAgain(): Unit = runBlocking {
        val routes = Routes(emptyList())
        val wallet = wallet(held = emptyList(), routes = routes)
        val half = wallet.unshielded!!
        var holds = 0
        // The follower's frames held during each read; the frame arrives during the catch-up's and is applied at its end,
        // with the row as a frame gives it (no block time, no flag). By then the routes have the row too.
        val hold: suspend (suspend () -> Unit) -> Boolean = { read ->
            holds += 1
            read()
            if (holds == 2) {
                half.state = half.state.copy(outputs = listOf(UnshieldedOutput(row = row(generates = null).copy(blockTime = null))))
                routes.rows = listOf(row(generates = false))
            }
            true
        }
        drafts = 0
        val drafted = withNightRows(
            draft = { drafts += 1; drafted(wallet, transaction("covered"))!! },
            read = { since, catchUp -> wallet.readNightRows(transaction = transaction("covered"), now = now, since = since, catchUp = catchUp, parameters = parameters, hold = hold) },
        )
        assertEquals(2, drafts)
        assertEquals("the read before, the catch-up, the frame's fields", 3, holds)
        assertEquals(listOf("changes since=$synced", "changes since=6"), routes.requests.toList())
        assertEquals(listOf(row(generates = false)), half.state.outputs.map { it.row })
        assertEquals(drafted.review.fee, drafted.review.carried)
        drafted.clear()
        wallet.keys.close()
    }

    /** A hold that applies, at the end of its `at`-th read, a frame with the registered row (no block time, no flag). */
    private fun holdingAFrame(wallet: Wallet, routes: Routes, at: Int, counted: () -> Unit): suspend (suspend () -> Unit) -> Boolean {
        var holds = 0
        return { read ->
            holds += 1
            counted()
            read()
            if (holds == at) {
                val half = wallet.unshielded!!
                half.state = half.state.copy(outputs = half.state.outputs + UnshieldedOutput(row = row(generates = null).copy(blockTime = null)))
                routes.rows = routes.rows + row(generates = false)
            }
            true
        }
    }

    @Test
    fun testNightAFrameHeldDuringTheFirstReadBringsIsReadBeforeTheDraft(): Unit = runBlocking {
        val routes = Routes(emptyList())
        val wallet = wallet(held = emptyList(), routes = routes)
        var holds = 0
        val hold = holdingAFrame(wallet, routes, at = 1) { holds += 1 }
        drafts = 0
        val drafted = withNightRows(
            draft = { drafts += 1; drafted(wallet, transaction("covered"))!! },
            read = { since, catchUp -> wallet.readNightRows(transaction = transaction("covered"), now = now, since = since, catchUp = catchUp, parameters = parameters, hold = hold) },
        )
        assertEquals(Triple(1, 2, listOf("changes since=6")), Triple(drafts, holds, routes.requests.toList()))
        assertEquals(listOf(row(generates = false)), wallet.unshielded!!.state.outputs.map { it.row })
        assertEquals(drafted.review.fee, drafted.review.carried)
        drafted.clear()
        wallet.keys.close()
    }

    @Test
    fun testNightAFrameHeldDuringACatchUpThatChangedOtherRowsIsReadToo(): Unit = runBlocking {
        // Another NIGHT row of this wallet, whole, which the catch-up's routes bring (above the wallet's height, 6).
        val other = row(generates = false).copy(intentHash = "cd".repeat(32), height = 8)
        val routes = Routes(listOf(other))
        val wallet = wallet(held = emptyList(), routes = routes, height = 6)
        var holds = 0
        val hold = holdingAFrame(wallet, routes, at = 2) { holds += 1 }
        drafts = 0
        val drafted = withNightRows(
            draft = { drafts += 1; drafted(wallet, transaction("covered"))!! },
            read = { since, catchUp -> wallet.readNightRows(transaction = transaction("covered"), now = now, since = since, catchUp = catchUp, parameters = parameters, hold = hold) },
        )
        assertEquals(Triple(2, 3, listOf("changes since=6", "changes since=6")), Triple(drafts, holds, routes.requests.toList()))
        assertEquals(setOf(other, row(generates = false)), wallet.unshielded!!.state.outputs.map { it.row }.toSet())
        assertEquals(drafted.review.fee, drafted.review.carried)
        drafted.clear()
        wallet.keys.close()
    }

    /**
     * The wallet's own follower, its socket opened by hand and in step at the wallet's height, and the hold of its frames
     * as the app model makes it: `events` runs at the end of the `at`-th read, before the frames are released.
     */
    private class LiveHold(val follow: Follow, val at: Int, val events: (Follow) -> Unit) {
        var holds = 0
        val hold: suspend (suspend () -> Unit) -> Boolean = { read ->
            holds += 1
            follow.holdFrames()
            read()
            if (holds == at) events(follow)
            follow.releaseFrames()
        }
    }

    private val subscribed = """{"type":"subscribed","topics":["shielded.generations","unshielded.changes"],"height":"6"}"""

    /** The wallet at height 6 with no NIGHT, its routes there too, and its follower in step. */
    private suspend fun live(at: Int, events: (Follow, Routes) -> Unit): Triple<Wallet, Routes, LiveHold> {
        val routes = Routes(emptyList())
        routes.height = 6
        val wallet = wallet(held = emptyList(), routes = routes, height = 6)
        val follow = wallet.follow()
        follow.connecting()
        follow.opened()
        follow.received(subscribed)
        follow.holdFrames()
        wallet.readUnshielded()
        assertTrue(follow.releaseFrames())
        assertTrue(follow.unshieldedInStep)
        routes.requests.clear()
        return Triple(wallet, routes, LiveHold(follow, at) { events(it, routes) })
    }

    /** The next block (7), made with the fixture's NIGHT output: its frame, which says neither the block time nor the flag. */
    private fun nextBlock(wallet: Wallet, routes: Routes): String {
        val r = row(generates = false)
        routes.height = 7
        routes.rows = listOf(r)
        val entry = """{"intentHash":"0x${r.intentHash}","outputNo":${r.outputNo},"tokenType":"0x${r.tokenType}","value":"${r.value}","txIndex":${r.txIndex}}"""
        return """{"type":"height","height":"7","hash":"0x$syncedHash","messages":[{"topic":"unshielded.changes",""" +
            """"value":{"address":"${wallet.unshielded!!.address}","spent":[],"created":[$entry]}}]}"""
    }

    @Test
    fun testAnEventOfTheSocketDuringTheCatchUpReadsTheRoutesOnceMore(): Unit = runBlocking {
        val events: List<Triple<String, Boolean, (Follow) -> Unit>> = listOf(
            Triple("no event", false) { _ -> },
            Triple("a frame that cannot be read", false) { f -> f.received("{") },
            Triple("a subscription", true) { f ->
                f.connecting()
                f.opened()
                f.received(subscribed)
            },
            Triple("closed", false) { f -> f.closed() },
            Triple("stopped", false) { f -> f.stop() },
        )
        for ((name, first, event) in events) {
            var opened: Wallet? = null
            val (wallet, routes, live) = live(at = 2) { follow, routes ->
                val frame = nextBlock(opened!!, routes)
                if (first) event(follow)
                follow.received(frame)
                if (!first) event(follow)
            }
            opened = wallet
            drafts = 0
            val drafted = withNightRows(
                draft = { drafts += 1; drafted(wallet, transaction("covered"))!! },
                read = { since, catchUp ->
                    wallet.readNightRows(transaction = transaction("covered"), now = now, since = since, catchUp = catchUp, parameters = parameters, hold = live.hold)
                },
            )
            assertEquals(name, 2, drafts)
            assertEquals("$name: the read before, the catch-up, the look after it", 3, live.holds)
            assertEquals("$name: the catch-up, then the routes or the frame's row", listOf("changes since=6", "changes since=6"), routes.requests.toList())
            assertEquals(name, 7L, wallet.unshielded!!.state.height)
            assertEquals(name, listOf(row(generates = false)), wallet.unshielded!!.state.outputs.map { it.row })
            assertEquals("$name: the follower owes no read of its own", null, live.follow.unshieldedDueAt)
            assertEquals(name, drafted.review.fee, drafted.review.carried)
            drafted.clear()
            wallet.keys.close()
        }
    }

    @Test
    fun testNightAFrameBringsBetweenTheReadAndTheDraftIsReadAndDraftedAgain(): Unit = runBlocking {
        // Between the read before the draft and the draft; or during the read of another frame's row, before the draft.
        for (during in listOf(false, true)) {
            var opened: Wallet? = null
            val (wallet, routes, live) = live(at = if (during) 2 else 0) { follow, routes -> follow.received(nextBlock(opened!!, routes)) }
            opened = wallet
            val half = wallet.unshielded!!
            val other = row(generates = false).copy(intentHash = "cd".repeat(32), height = 5)
            val hold: suspend (suspend () -> Unit) -> Boolean = { read ->
                val covered = live.hold(read)
                if (during && live.holds == 1) half.state = half.state.copy(outputs = listOf(UnshieldedOutput(row = other)))
                covered
            }
            drafts = 0
            val refusals = ArrayList<Throwable>()
            val drafted = withNightRows(
                draft = {
                    drafts += 1
                    if (!during && drafts == 1) live.follow.received(nextBlock(wallet, routes))
                    try {
                        drafted(wallet, transaction("covered"))!!
                    } catch (e: ConnectorError) {
                        refusals.add(e)
                        throw e
                    }
                },
                read = { since, catchUp ->
                    wallet.readNightRows(transaction = transaction("covered"), now = now, since = since, catchUp = catchUp, parameters = parameters, hold = hold)
                },
            )
            assertEquals(2, drafts)
            assertEquals(listOf(ConnectorError(ConnectorErrorCode.invalidRequest, noGenerationFlagReason)), refusals)
            assertEquals("the frame's row alone", listOf("changes since=6"), routes.requests.toList())
            assertEquals(listOf(row(generates = false)), half.state.outputs.map { it.row }.filter { it.height == 7L })
            assertEquals(drafted.review.fee, drafted.review.carried)
            drafted.clear()
            wallet.keys.close()
        }
    }

    @Test
    fun testARefusalForTheFlagReadsAgainOnceAtMost(): Unit = runBlocking {
        val unknown = ConnectorError(ConnectorErrorCode.invalidRequest, noGenerationFlagReason)
        val above = refusal("above")
        val rows = listOf(row(generates = null))
        suspend fun run(refusals: List<ConnectorError>, changed: Boolean): Triple<Result<Int>, Int, List<Pair<List<UnshieldedRow>?, Boolean>>> {
            var made = 0
            val asked = ArrayList<Pair<List<UnshieldedRow>?, Boolean>>()
            val outcome = try {
                Result.success(
                    withNightRows(
                        draft = { made += 1; refusals.getOrNull(made - 1)?.let { throw it }; made },
                        read = { since, catchUp ->
                            asked.add(Pair(since, catchUp))
                            NightRowsRead(changed = since != null && changed, refusal = null, rows = rows)
                        },
                    ),
                )
            } catch (e: ConnectorError) {
                Result.failure(e)
            }
            return Triple(outcome, made, asked)
        }
        assertEquals(Triple(Result.success(2), 2, listOf(Pair(null, false), Pair(rows, false))), run(listOf(unknown), changed = true))
        assertEquals(Triple(Result.success(2), 2, listOf(Pair(null, false), Pair(rows, true))), run(listOf(above), changed = true))
        for ((refusals, changed) in listOf(Pair(listOf(unknown), false), Pair(listOf(unknown, unknown), true), Pair(listOf(above, unknown), true))) {
            val (outcome, made, asked) = run(refusals, changed)
            assertEquals(unknown, outcome.exceptionOrNull())
            assertEquals("again once at most, and only when the rows changed", refusals.size, made)
            assertEquals(2, asked.size)
        }
    }
}
