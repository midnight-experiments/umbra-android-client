// The Kotlin side of a transfer against the web wallet's own answers (`fixtures/transfer-web-wallet.json`, written by
// `scripts/transfer-web-wallet.mts` from the web wallet's functions over a synthetic chain of made-up keys):
//
// - the coin choice (`chooseCoins`) and the fee-coin choice (`feeChains`), case for case;
// - for each transfer, what `transferInputs` gathers from the wallet's last sync (the coins chosen, their paths and
//   root, the chain that pays, its coin, Night record, paths and roots, the parameters, the time) equal field by field
//   to what the web wallet's `draftTransfer` took, and the review of the Rust library's `draftTransfer` equal to the web
//   wallet's in every figure the ledger's randomness does not move, the fee within 0.1 %; a refusal in the same words;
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
     * The chains that can pay, most valuable first, equal values in the order the sync holds them; the others left out
     * for the web wallet's reasons (waiting, paying a transfer already sent, paths of another height or missing, a coin
     * made after the block).
     */
    @Test
    fun testChoosesTheFeeCoinAsTheWebWallet() {
        val s = synthetic()
        val manifest = fixture["sync"]!!["dust"]!!["manifest"]!!
        for (set in fixture["fees"]!!.array!!) {
            val (_, dust) = walletHalves()
            dust.state = dust.state.copy(manifest = dustManifest(manifest), chains = set["chains"]!!.array!!.map { chain(it) })
            val chosen = feeChains(keys = s.keys, wallet = dust)
            val expected = set["chosen"]!!.array!!
            val name = set["name"]!!.string!!
            assertEquals(name, expected.map { it["index"]!!.int!! }, chosen.map { it.chain.index })
            assertEquals(name, expected.map { it["value"]!!.string!! }, chosen.map { it.value })
            assertEquals(name, expected.map { it["ctime"]!!.int!!.toULong() }, chosen.map { it.ctime })
            assertEquals(name, expected.map { it["height"]!!.int!! }, chosen.map { it.height })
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
                    for (key in listOf("tokenType", "amount", "to", "inputs", "change", "rootHeight", "root", "feeChain", "dustHeight", "dustTime", "goodUntil", "ttl")) {
                        assertEquals(name, emptyList<String>(), differences("review.$key", review[key], web[key]))
                    }
                    val fee = drafted.review.fee.toDouble()
                    val webFee = web["fee"]!!.string!!.toDouble()
                    val gap = abs(fee - webFee) / webFee
                    largestGap = maxOf(largestGap, gap)
                    assertTrue("$name: the fee ${drafted.review.fee}, the web wallet's ${web["fee"]!!.string!!}", gap <= 0.001)
                    assertEquals(name, drafted.review.change == null, drafted.review.changeCommitment == null)
                    assertTrue(drafted.held)
                    println(
                        "TRANSFER-CASE $i ${t["name"]!!.string!!}: ${inputs.coins.size} coin(s), fee ${drafted.review.fee} (the web wallet's " +
                            "${web["fee"]!!.string!!}, ${String.format(Locale.ROOT, "%.4f", gap * 100)} %), rounds ${drafted.review.feeRounds} " +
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
        assertEquals("no Dust coin of this wallet can pay a fee now: each is waiting for a sync to read its paths, or pays a transfer already sent", refusal())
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
