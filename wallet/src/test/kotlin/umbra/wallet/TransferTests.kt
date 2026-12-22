// The Kotlin side of a transfer against the web wallet's own answers (`fixtures/transfer-web-wallet.json`, written by
// `scripts/transfer-web-wallet.mts` from the web wallet's functions over a synthetic chain of made-up keys):
//
// - the coin choice (`chooseCoins`) and the pool of Dust chains that can pay a fee (`feeChains`), case for case;
// - for each transfer, what `transferInputs` gathers from the wallet's last sync (the coins chosen, their paths and
//   root, the chains that can pay, each one's coin, Night record, paths and roots, the parameters, the time) equal field
//   by field to what the web wallet's `draftTransfer` took, and the review of the Rust library's `draftTransfer` equal to
//   the web wallet's in every figure the ledger's randomness does not move, the fee within 0.1 %; a refusal in the same
//   words;
// - the fee cases: the shared table of the Dust coin choice (`fixtures/fee-cases.json`, spec 00105, F1) made from the
//   wallet's own chains, where the library takes the same chains as the web wallet, in the same order, each paying the
//   same share (the last the rest of a fee within 0.1 %), in as many passes, or refuses for the same reason;
// - the holder of the unproved transaction gives its bytes only inside a closure and drops them when cleared;
// - the refusals of `coinPath`, `dustFee` and `transferInputs`.
//
// With `UMBRA_TRANSFER_RUNS=<folder>`, each drafted transaction (the made-up wallet's, so public) is written there as
// `swift-case-<n>.unproven.bin` with `swift-reviews.json` (the names `scripts/prove-transfer.mts` reads), for that
// script to prove and verify.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/TransferTests.swift`.

package umbra.wallet

import java.io.File
import java.io.FileNotFoundException
import java.math.BigInteger
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.JSON
import umbra.client.JSONNumber
import umbra.client.JSONValue
import umbra.client.Manifest
import umbra.client.NameEntry
import umbra.client.Profile
import umbra.client.RangeError
import umbra.client.SyncModule
import umbra.client.assertThrowsError
import umbra.client.manifestFormat
import uniffi.ps_client.PsException
import uniffi.ps_client.TransferRequest
import uniffi.ps_client.TransferReview
import uniffi.ps_client.WalletKeys

class TransferTests {
    companion object {
        private fun fixtureText(name: String): String =
            (TransferTests::class.java.getResourceAsStream("/fixtures/$name") ?: throw FileNotFoundException("fixtures/$name"))
                .use { String(it.readBytes(), Charsets.UTF_8) }

        private val fixture: JSONValue by lazy { JSON.value(fixtureText("transfer-web-wallet.json")) }

        private fun hex(value: JSONValue?): ByteArray {
            val text = value?.string ?: throw WalletError("not hex: $value")
            return Bytes.fromHex(text)
        }

        private fun dustCoin(j: JSONValue): DustCoin = DustCoin(
            initialValue = j["initialValue"]!!.string!!, nonce = hex(j["nonce"]), seq = j["seq"]!!.int!!.toUInt(), ctime = j["ctime"]!!.int!!.toULong(),
            backingNight = j["backingNight"]!!.string!!, mtIndex = j["mtIndex"]!!.int!!,
        )

        private fun chain(j: JSONValue): DustChain = DustChain(
            index = j["index"]!!.int!!, record = hex(j["record"]), first = dustCoin(j["first"]!!), last = dustCoin(j["last"]!!),
            steps = j["steps"]!!.int!!.toInt(), status = enumValues<DustChainStatus>().first { it.rawValue == j["status"]!!.string!! },
            commitmentPathHeight = j["commitmentPathHeight"]?.int, generationPathHeight = j["generationPathHeight"]?.int,
            commitmentPath = j["commitmentPath"]?.array?.map { hex(it) }, generationPath = j["generationPath"]?.array?.map { hex(it) },
            sentIn = j["sentIn"]?.string,
        )

        private fun dustManifest(m: JSONValue): Manifest {
            val p = m["parameters"]!!
            return Manifest(
                module = SyncModule.dust, format = manifestFormat, genesis = m["genesis"]!!.string!!, height = m["height"]!!.int!!, blockHash = "0".repeat(64),
                blockTime = m["blockTime"]!!.string!!, oldestHeight = m["height"]!!.int!!, globalTtl = 0, eraFirstHeight = m["eraFirstHeight"]!!.int!!,
                parameters = umbra.client.DustParameters(
                    nightDustRatio = p["nightDustRatio"]!!.string!!.toULong(), generationDecayRate = p["generationDecayRate"]!!.string!!.toULong(),
                    dustGracePeriodSeconds = p["dustGracePeriodSeconds"]!!.string!!.toULong(),
                ),
                profile = Profile.ipirSp1,
                names = mapOf(
                    "paths" to NameEntry(root = m["names"]!!["paths"]!!["root"]!!.string!!, etag = ""),
                    "generation-paths" to NameEntry(root = m["names"]!!["generation-paths"]!!["root"]!!.string!!, etag = ""),
                ),
            )
        }

        private fun walletHalves(): Pair<ShieldedWallet, DustWallet> {
            val storage = MemoryStorage()
            val stateFile = WalletStateFile(storage = storage, key = "test/wallet.json")
            return Pair(
                ShieldedWallet(storage = storage, prefix = "test/shielded", stateFile = stateFile),
                DustWallet(storage = storage, prefix = "test/dust", stateFile = stateFile),
            )
        }

        private fun synthetic(): Synthetic {
            val f = fixture
            val s = f["sync"]!!["shielded"]!!
            val m = s["manifest"]!!
            val (shielded, dust) = walletHalves()
            shielded.state = shielded.state.copy(
                genesis = m["genesis"]!!.string!!,
                manifest = Manifest(
                    module = SyncModule.shielded, format = manifestFormat, genesis = m["genesis"]!!.string!!, height = m["height"]!!.int!!,
                    blockHash = "0".repeat(64), blockTime = m["blockTime"]!!.string!!, oldestHeight = m["height"]!!.int!!, globalTtl = 0,
                    eraFirstHeight = null, parameters = null, profile = Profile.ipirSp1,
                    names = mapOf(
                        "commitments" to NameEntry(entries = m["names"]!!["commitments"]!!["entries"]!!.int!!, etag = ""),
                        "paths" to NameEntry(root = m["names"]!!["paths"]!!["root"]!!.string!!, openRoot = m["names"]!!["paths"]!!["openRoot"]!!.string!!, etag = ""),
                    ),
                ),
            )
            for (g in s["groups"]!!.array!!) {
                shielded.groups = shielded.groups + (g["group"]!!.int!! to GroupRecord(record = hex(g["record"]), full = g["full"]!!.bool!!, height = g["height"]!!.int!!))
            }
            shielded.roots = hex(s["roots"])
            shielded.state = shielded.state.copy(
                coins = s["coins"]!!.array!!.map { c ->
                    WalletCoin(
                        position = c["position"]!!.int!!, commitment = c["commitment"]!!.string!!, nonce = c["nonce"]!!.string!!, type = c["type"]!!.string!!,
                        value = c["value"]!!.string!!, nullifier = c["nullifier"]!!.string!!, foundAt = c["foundAt"]!!.int!!, spentEntries = emptyList(),
                        spend = null, cleanReads = emptyList(), pathHeight = c["pathHeight"]!!.int!!, sentIn = null,
                    )
                },
            )
            val d = f["sync"]!!["dust"]!!
            dust.state = dust.state.copy(
                genesis = d["manifest"]!!["genesis"]!!.string!!, eraFirstHeight = d["manifest"]!!["eraFirstHeight"]!!.int!!,
                manifest = dustManifest(d["manifest"]!!), chains = d["chains"]!!.array!!.map { chain(it) },
            )
            return Synthetic(
                keys = keysFromSecret(f["secret"]!!.string!!), shielded = shielded, dust = dust, parameters = f["sync"]!!["parameters"]!!,
                network = f["network"]!!.string!!, now = f["now"]!!.int!!.toULong(),
            )
        }
    }

    /** A coin of a choice's vector. */
    private data class Coin(override val position: Long, override val value: String) : ValuedCoin

    /** The synthetic wallet's last sync, as the fixture holds it. */
    private class Synthetic(
        val keys: WalletKeys,
        val shielded: ShieldedWallet,
        val dust: DustWallet,
        val parameters: JSONValue,
        val network: String,
        val now: ULong,
    )

    /** Every leaf of `a` and `b`, compared by key, whatever the order of an object's keys; the differences as text. */
    private fun differences(path: String, a: JSONValue?, b: JSONValue?): List<String> {
        if (a is JSONValue.Object && b is JSONValue.Object) {
            val keys = (a.value.map { it.first } + b.value.map { it.first }).toSortedSet()
            return keys.flatMap { differences("$path.$it", a[it], b[it]) }
        }
        if (a is JSONValue.Array && b is JSONValue.Array) {
            if (a.value.size != b.value.size) return listOf("$path: ${a.value.size} items, the web wallet's ${b.value.size}")
            return a.value.indices.flatMap { differences("$path[$it]", a.value[it], b.value[it]) }
        }
        return if (a == b) emptyList() else listOf("$path: ${a?.compactText ?: "absent"}, the web wallet's ${b?.compactText ?: "absent"}")
    }

    /** A refusal's message alone, whichever side refused. */
    private fun message(error: Throwable): String = when (error) {
        is WalletError -> error.message
        is PsException.Failed -> error.reason
        is Failure -> error.message
        is RangeError -> error.message
        else -> error.toString()
    }

    private fun request(r: JSONValue): TransferRequest =
        TransferRequest(tokenType = hex(r["type"]), amount = r["amount"]!!.string!!, to = r["to"]!!.string!!)

    // The choices.

    /**
     * The coins that pay an amount: the smallest that holds it, or the largest first; equal values by position; the
     * refusals in the web wallet's words.
     */
    @Test
    fun testChoosesCoinsAsTheWebWallet() {
        val choices = fixture["choices"]!!.array!!
        assertEquals(20, choices.size)
        for (c in choices) {
            val coins = c["coins"]!!.array!!.map { Coin(position = it["position"]!!.int!!, value = it["value"]!!.string!!) }
            val amount = c["amount"]!!.string!!
            val what = "${c["name"]!!.string!!}, amount $amount"
            try {
                val chosen = chooseCoins(coins, amount = amount).map { it.position }
                assertEquals(what, c["chosen"]?.array?.map { it.int!! }, chosen)
            } catch (e: WalletError) {
                assertEquals(what, c["error"]?.string, message(e))
            }
        }
    }

    /**
     * The chains that can pay, the pool the library chooses among: in ascending generation index, those worth 0
     * included; the others left out for the web wallet's reasons (waiting, paying a transfer already sent, paths of
     * another height or missing, a coin made after the block).
     */
    @Test
    fun testGathersTheFeePoolAsTheWebWallet() {
        val s = synthetic()
        val manifest = fixture["sync"]!!["dust"]!!["manifest"]!!
        for (set in fixture["fees"]!!.array!!) {
            val (_, dust) = walletHalves()
            dust.state = dust.state.copy(manifest = dustManifest(manifest), chains = set["chains"]!!.array!!.map { chain(it) })
            val pool = feeChains(keys = s.keys, wallet = dust)
            val expected = set["pool"]!!.array!!
            val name = set["name"]!!.string!!
            assertEquals(name, expected.map { it["index"]!!.int!! }, pool.map { it.chain.index })
            assertEquals(name, expected.map { it["value"]!!.string!! }, pool.map { it.value })
            assertEquals(name, expected.map { it["ctime"]!!.int!!.toULong() }, pool.map { it.ctime })
            assertEquals(name, expected.map { it["height"]!!.int!! }, pool.map { it.height })
        }
    }

    /**
     * The chains that pay a fee, as the library's draft and the web wallet's review name them: the same chains in the
     * same order, each but the last paying the same share (its whole value), the shares adding up to the fee.
     */
    private fun sharesAgree(review: TransferReview, web: JSONValue, name: String) {
        val ours = review.feeChains
        val theirs = web["feeChains"]!!.array!!
        assertEquals("$name: the chains that pay", theirs.map { it["chain"]!!.int!! }, ours.map { it.chain.toLong() })
        assertEquals("$name: the shares taken whole", theirs.dropLast(1).map { it["pays"]!!.string!! }, ours.dropLast(1).map { it.pays })
        val sum = ours.fold(BigInteger.ZERO) { a, c -> a + BigInteger(c.pays) }
        assertEquals("$name: the shares add up to the fee", BigInteger(review.fee), sum)
        assertEquals("$name: the passes", web["feeRounds"]!!.int!!, review.feeRounds.toLong())
    }

    /**
     * The shared table's cases of the Dust coin choice, made from the wallet's own chains: the library takes the web
     * wallet's chains, in its order, with its shares and passes, or refuses for its reason. Its own words: a pool the
     * passes run through ("exhausted"), a pool left with chains worth 0 ("declined"); with no chain at all, the wallet's
     * guard, in the web wallet's words. And the outcome is the table's: the coins it names, its passes.
     */
    @Test
    fun testChoosesTheFeeCoinAsTheWebWallet() {
        val s = synthetic()
        val table = JSON.value(fixtureText("fee-cases.json"))["cases"]!!.array!!
        val cases = fixture["feeCases"]!!.array!!
        assertEquals(11, cases.size)
        assertEquals("the one case not made: the cost of each spend leaving two coins short", 12, table.size)
        val request = TransferRequest(
            tokenType = hex(cases[0]["inputs"]!!["request"]!!["type"]), amount = "400000", to = cases[0]["inputs"]!!["request"]!!["to"]!!.string!!,
        )
        for (c in cases) {
            val name = c["name"]!!.string!!
            val expected = table.first { it["name"]?.string == name }["expected"]!!
            val ids = c["ids"]!!.members!!.associate { it.second.int!! to it.first }
            val (_, dust) = walletHalves()
            dust.state = dust.state.copy(
                genesis = s.dust.state.genesis, eraFirstHeight = s.dust.state.eraFirstHeight, manifest = dustManifest(c["manifest"]!!),
                chains = c["chains"]!!.array!!.map { chain(it) },
            )
            assertEquals(name, c["pool"]!!.array!!.map { it["index"]!!.int!! }, feeChains(keys = s.keys, wallet = dust).map { it.chain.index })
            val inputs: TransferInputs
            val drafted: DraftedTransfer
            try {
                inputs = transferInputs(keys = s.keys, shielded = s.shielded, dust = dust, network = s.network, parameters = s.parameters, request = request, now = s.now)
                // A refusal's inputs are the request alone: the web wallet keeps none past it.
                if (c["error"]?.string == null) assertEquals(name, emptyList<String>(), differences("inputs", inputs.json, c["inputs"]))
                drafted = draftTransfer(keys = s.keys, inputs = inputs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val words = message(e)
                val refused = c["error"]?.string ?: fail("$name: refused, where the web wallet drafted: $words") as Nothing
                assertEquals(name, false, expected["ok"]?.bool)
                when (c["reason"]?.string) {
                    "exhausted" -> assertTrue("$name: $words", words.startsWith("the Dust chains that can pay now do not cover the fee: "))
                    "declined" -> assertTrue(
                        "$name: $words",
                        words.startsWith("the Dust chains that can pay now do not cover the fee of at least ") && words.endsWith("are worth 0 at the declared time"),
                    )
                    else -> assertEquals(name, refused, words)
                }
                assertEquals(name, expected["reason"]!!.string!!, c["reason"]?.string ?: "exhausted")
                println("FEE-CASE $name: refused: $words")
                continue
            }
            try {
                val web = c["review"]
                if (web == null || c["error"]?.string != null) fail("$name: drafted, where the web wallet refused: ${c["error"]?.string ?: ""}")
                sharesAgree(drafted.review, web!!, name)
                val fee = drafted.review.fee.toDouble()
                val webFee = web["fee"]!!.string!!.toDouble()
                assertTrue("$name: the fee ${drafted.review.fee}, the web wallet's ${web["fee"]!!.string!!}", abs(fee - webFee) / webFee <= 0.001)
                assertEquals("$name: the table's coins", expected["taken"]!!.array!!.map { it["id"]!!.string!! }, drafted.review.feeChains.map { ids[it.chain.toLong()] })
                assertEquals("$name: the table's passes", expected["passes"]!!.int!!, drafted.review.feeRounds.toLong())
                println(
                    "FEE-CASE $name: chains ${drafted.review.feeChains.joinToString(", ") { "${it.chain} pays ${it.pays}" }}; " +
                        "fee ${drafted.review.fee} (the web wallet's ${web["fee"]!!.string!!}), passes ${drafted.review.feeRounds}",
                )
            } finally {
                drafted.clear()
            }
        }
    }

    // The transfers.

    /**
     * For each transfer of the fixture: the inputs equal the web wallet's field by field; the review equal in every
     * figure the randomness does not move, the fee within 0.1 %; a refusal in the same words.
     */
    @Test
    fun testTransferInputsAndReviewEqualTheWebWallets() {
        val s = synthetic()
        val runs = System.getenv("UMBRA_TRANSFER_RUNS")?.let { File(it) }
        runs?.mkdirs()
        val reviews = ArrayList<JSONValue>()
        var largestGap = 0.0
        val transfers = fixture["transfers"]!!.array!!
        assertEquals(9, transfers.size)
        for ((i, t) in transfers.withIndex()) {
            val name = "case $i (${t["name"]!!.string!!})"
            val request = request(t["inputs"]!!["request"]!!)
            try {
                val inputs = transferInputs(keys = s.keys, shielded = s.shielded, dust = s.dust, network = s.network, parameters = s.parameters, request = request, now = s.now)
                assertEquals(name, fixture["ledgerParameters"]!!.string!!, Bytes.hex(inputs.ledgerParameters))
                val drafted = draftTransfer(keys = s.keys, inputs = inputs)
                try {
                    val refused = t["error"]?.string
                    if (refused != null) fail("$name: drafted, where the web wallet refused: $refused")
                    assertEquals(name, emptyList<String>(), differences("inputs", inputs.json, t["inputs"]))
                    val review = drafted.review.json
                    val web = t["review"]!!
                    assertEquals(
                        name,
                        listOf(
                            "tokenType", "amount", "to", "inputs", "paymentCommitment", "change", "changeCommitment", "rootHeight", "root", "fee",
                            "feeRounds", "feeChains", "dustHeight", "dustTime", "goodUntil", "ttl",
                        ),
                        review.members!!.map { it.first },
                    )
                    for (key in listOf("tokenType", "amount", "to", "inputs", "change", "rootHeight", "root", "dustHeight", "dustTime", "goodUntil", "ttl")) {
                        assertEquals(name, emptyList<String>(), differences("review.$key", review[key], web[key]))
                    }
                    sharesAgree(drafted.review, web, name)
                    val fee = drafted.review.fee.toDouble()
                    val webFee = web["fee"]!!.string!!.toDouble()
                    val gap = abs(fee - webFee) / webFee
                    largestGap = maxOf(largestGap, gap)
                    assertTrue("$name: the fee ${drafted.review.fee}, the web wallet's ${web["fee"]!!.string!!}", gap <= 0.001)
                    assertEquals(name, drafted.review.change == null, drafted.review.changeCommitment == null)
                    assertTrue(drafted.held)
                    println(
                        "TRANSFER-CASE $i ${t["name"]!!.string!!}: ${inputs.coins.size} coin(s), fee ${drafted.review.fee} (the web wallet's " +
                            "${web["fee"]!!.string!!}, ${String.format(Locale.ROOT, "%.4f", gap * 100)} %), passes ${drafted.review.feeRounds} " +
                            "(${web["feeRounds"]!!.int!!}), ${drafted.size} bytes (${t["transactionBytes"]!!.int!!})",
                    )
                    if (runs != null) {
                        drafted.withTransaction { File(runs, "swift-case-$i.unproven.bin").writeBytes(it) }
                        reviews.add(
                            JSONValue.`object`(
                                listOf("case" to JSONValue.number(JSONNumber(i)), "name" to t["name"]!!, "review" to review, "inputs" to inputs.json),
                            ),
                        )
                    }
                } finally {
                    drafted.clear()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                assertEquals(name, t["error"]?.string, message(e))
            }
        }
        println("TRANSFER-FEE the largest gap with the web wallet's fee: ${String.format(Locale.ROOT, "%.4f", largestGap * 100)} %")
        if (runs != null) {
            val json = JSONValue.`object`(
                listOf(
                    "about" to JSONValue.string("The made-up wallet's transfers drafted by TransferTests (public: made-up keys)"),
                    "tblock" to fixture["tblock"]!!, "cases" to JSONValue.array(reviews.toList()),
                ),
            )
            File(runs, "swift-reviews.json").writeText(json.indentedText(spaces = 1) + "\n", Charsets.UTF_8)
        }
    }

    /** The unproved transaction is reached only inside `withTransaction`, and is gone once cleared; its size stays. */
    @Test
    fun testTheUnprovedTransactionIsHeldForTheProverOnly() {
        val s = synthetic()
        val t = fixture["transfers"]!![0]!!
        val request = request(t["inputs"]!!["request"]!!)
        val drafted = draftTransfer(
            keys = s.keys,
            inputs = transferInputs(keys = s.keys, shielded = s.shielded, dust = s.dust, network = s.network, parameters = s.parameters, request = request, now = s.now),
        )
        val tag = "midnight:transaction[".toByteArray(Charsets.UTF_8)
        assertArrayEquals(tag, drafted.withTransaction { it.copyOfRange(0, minOf(tag.size, it.size)) })
        assertEquals(drafted.size, drafted.withTransaction { it.size.toLong() })
        assertTrue(drafted.held)
        // The test alone keeps the held array (the prover must not), to see that clearing zeroes it, not only drops it.
        // Its bytes are never printed.
        val held = drafted.withTransaction { it }
        assertTrue("the transaction has bytes other than zero", held.any { it != 0.toByte() })
        drafted.clear()
        assertFalse(drafted.held)
        assertTrue("every byte of the held array is zero after clear()", held.all { it == 0.toByte() })
        assertThrowsError<WalletError> { drafted.withTransaction { } }
        assertTrue(drafted.size > 2000)
        // Two drafts of the same transfer differ: the system's randomness.
        val again = draftTransfer(
            keys = s.keys,
            inputs = transferInputs(keys = s.keys, shielded = s.shielded, dust = s.dust, network = s.network, parameters = s.parameters, request = request, now = s.now),
        )
        try {
            assertFalse(again.review.paymentCommitment.contentEquals(drafted.review.paymentCommitment))
        } finally {
            again.clear()
        }
    }

    // The refusals.

    @Test
    fun testRefusesWhatTheWebWalletRefuses() {
        val s = synthetic()
        val t = fixture["transfers"]!![1]!!
        val r = t["inputs"]!!["request"]!!
        val request = request(r)
        fun refusal(
            shielded: ShieldedWallet = s.shielded,
            dust: DustWallet? = s.dust,
            parameters: JSONValue? = s.parameters,
            now: ULong = s.now,
        ): String? = try {
            transferInputs(keys = s.keys, shielded = shielded, dust = dust, network = s.network, parameters = parameters, request = request, now = now)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            message(e)
        }
        assertNull(refusal())
        assertEquals("the server gave no ledger parameters: the fee cannot be priced", refusal(parameters = null))
        assertEquals("the wallet has no Dust key: it cannot pay a fee", refusal(dust = null))
        val (blank, blankDust) = walletHalves()
        assertEquals("the wallet has not synced yet", refusal(shielded = blank))
        assertEquals("the wallet has not synced yet", refusal(dust = blankDust))

        // The Dust paths too old for the chain: less than a minute left of the grace period.
        val grace = s.dust.state.manifest!!.parameters!!.dustGracePeriodSeconds
        val goodUntil = (millisecondsOf(iso = s.dust.state.manifest!!.blockTime) / 1000).toULong() + grace
        assertNull(refusal(now = goodUntil - 60uL))
        assertEquals(
            "the Dust paths are of ${isoString(milliseconds = (goodUntil - grace).toLong() * 1000)}, " +
                "too old for the chain to take a spend dated then: sync again",
            refusal(now = goodUntil - 59uL),
        )

        // No chain can pay: waiting, or paying a transfer already sent.
        val chains = s.dust.state.chains
        s.dust.state = s.dust.state.copy(chains = chains.map { it.copy(sentIn = "ab") })
        assertEquals("no Dust coin of this wallet can pay a fee now: it holds none, or each pays a transfer already sent", refusal())
        s.dust.state = s.dust.state.copy(chains = chains)

        // A coin's path: its group unread, read while filling at another height, a slot that is not the coin's, a record
        // that does not hash to the group's root.
        val coin = s.shielded.state.coins.first { it.type == r["type"]!!.string!! && it.value == "500000" }
        val held = s.shielded.groups[0L]!!
        s.shielded.groups = s.shielded.groups - 0L
        assertEquals("the wallet has not read the group of position ${coin.position} yet: sync again", refusal())
        assertThrowsError<WalletError> { coinPath(s.shielded, coin) }
        s.shielded.groups = s.shielded.groups + (0L to GroupRecord(record = held.record, full = false, height = held.height - 1))
        assertEquals("the group of position ${coin.position} was read while filling, at height ${held.height - 1}: sync again", refusal())
        var record = held.record.copyOf()
        record[(coin.position * 32).toInt()] = (record[(coin.position * 32).toInt()].toInt() xor 1).toByte()
        s.shielded.groups = s.shielded.groups + (0L to GroupRecord(record = record, full = false, height = held.height))
        assertEquals("the group's slot does not hold the coin's commitment", refusal())
        record = held.record.copyOf()
        val other = (if (coin.position == 0L) 1 else 0) * 32
        record[other] = (record[other].toInt() xor 1).toByte()
        s.shielded.groups = s.shielded.groups + (0L to GroupRecord(record = record, full = false, height = held.height))
        assertEquals("group 0's record does not hash to its published root", refusal())
        s.shielded.groups = s.shielded.groups + (0L to held)
        assertNull(refusal())

        // A coin whose fields do not give its commitment.
        val coins = s.shielded.state.coins
        s.shielded.state = s.shielded.state.copy(
            coins = coins.map {
                if (it.position != coin.position) it else WalletCoin(
                    position = it.position, commitment = it.commitment, nonce = "0".repeat(64), type = it.type, value = it.value,
                    nullifier = it.nullifier, foundAt = it.foundAt, spentEntries = emptyList(), spend = null, cleanReads = emptyList(),
                    pathHeight = it.pathHeight, sentIn = null,
                )
            },
        )
        assertEquals("the coin at position ${coin.position} does not give its commitment", refusal())
        s.shielded.state = s.shielded.state.copy(coins = coins)

        // A chain whose paths were not read: `dustFee` refuses it.
        val unread = chains[0].copy(generationPath = null)
        val from = feeChains(keys = s.keys, wallet = s.dust)[0]
        val error = assertThrowsError<WalletError> {
            dustFee(keys = s.keys, wallet = s.dust, from = FeeChain(chain = unread, value = from.value, ctime = from.ctime, height = from.height))
        }
        assertEquals("the chain's paths were not read: sync again", message(error))
    }
}
