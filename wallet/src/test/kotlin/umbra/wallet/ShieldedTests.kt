// The web wallet's `test/shielded.test.ts`, case for case: the scan of the fixture chain's commitments file with each
// wallet's key, and each match settled with its read record (`sync/ShieldedCrypto.kt`). The web wallet takes a wallet's
// scan secret from the vector; here the keys are made from the vector's Zswap seed (`stream`), whose scan secret is the
// vector's `secret` (phase 1's tests check that). The scan runs through the Rust library on one thread and through
// `CoreScanner` on several, with the same result. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/ShieldedTests.swift`.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.Failure
import umbra.client.JSONValue
import umbra.client.Vectors
import umbra.client.ints
import umbra.client.unwrap
import uniffi.ps_client.WalletKeys

class ShieldedTests {
    /** "scans the fixture chain's commitments file with each wallet's secret". */
    @Test
    fun testScansTheFixtureChainsCommitmentsFileWithEachWalletsSecret(): Unit = runBlocking {
        val chain = Vectors.json("commitments-file/fixture-chain.json")
        val file = hexBytes(chain["heights"]?.array?.lastOrNull()?.get("file"))
        val scan = Vectors.json("commitments-file/scan.json")
        val byName = HashMap<String, WalletKeys>()
        for (wallet in unwrap(scan["wallets"]?.array)) {
            val name = wallet["name"]!!.string!!
            val keys = WalletKeys.fromZswapSeed(seed = hexBytes(wallet["stream"]))
            byName[name] = keys
            val matches = ints(wallet["matches"])
            assertEquals("wallet $name, one thread", matches, RustLibrary.scan(file, keys).map { it.toLong() })
            val threaded = CoreScanner(threads = 3).scan(file, keys = keys, progress = null)
            assertEquals("wallet $name, three threads", matches, threaded)
            // Pad 0 of each entry's point is the vector's (null for the entry of zeros).
            for ((i, pad) in unwrap(wallet["pads"]?.array).withIndex()) {
                val pads = RustLibrary.pads(file.copyOfRange(36 * i, 36 * i + 32), keys)
                if (pad is JSONValue.Null) {
                    assertNull("wallet $name, entry $i", pads)
                } else {
                    assertEquals("wallet $name, entry $i", pad.string, pads?.let { Bytes.hex(it.copyOfRange(0, 32)) })
                }
            }
        }
        // A forged entry matches the scan and is a candidate like the wallet's own; only the record settles them.
        val candidates = unwrap(scan["candidates"])
        val a = unwrap(byName[candidates["wallet"]!!.string!!])
        assertEquals(ints(candidates["matches"]), RustLibrary.scan(hexBytes(candidates["file"]), a).map { it.toLong() })
    }

    /** "settles each match with its read record, and drops the other wallet's outputs". */
    @Test
    fun testSettlesEachMatchWithItsReadRecordAndDropsTheOtherWalletsOutputs() {
        val vector = Vectors.json("read-record/decrypt.json")
        var settled = 0
        for (wallet in unwrap(vector["wallets"]?.array)) {
            val keys = WalletKeys.fromZswapSeed(seed = hexBytes(wallet["stream"]))
            assertEquals(wallet["coinPublicKey"]?.string, keys.coinPublicKeyHex)
            for (output in unwrap(wallet["outputs"]?.array)) {
                val position = output["position"]!!.int!!
                when (val result = settleOutput(entry = hexBytes(output["entry"]), record = hexBytes(output["record"]), keys = keys)) {
                    is SettleResult.failure -> fail("position $position: ${result.error.reason}")
                    is SettleResult.success -> {
                        assertEquals("position $position", output["commitment"]?.string, Bytes.hex(result.value.commitment))
                        val coin = output["coin"]!!
                        assertEquals("position $position", coin["nonce"]?.string, Bytes.hex(result.value.coin.nonce))
                        assertEquals("position $position", coin["type"]?.string, Bytes.hex(result.value.coin.type))
                        assertEquals("position $position", coin["value"]?.let { jsString(it) }, result.value.coin.value.description)
                        settled += 1
                    }
                }
            }
            for (other in unwrap(wallet["others"]?.array)) {
                if (settleOutput(entry = hexBytes(other["entry"]), record = hexBytes(other["record"]), keys = keys) is SettleResult.success) {
                    fail("position ${other["position"]!!.int!!}: another wallet's output settled")
                }
            }
        }
        assertTrue(settled > 5)
    }
}

/** The bytes of a vector's hex string (the wallet tests' `hexBytes`). */
private fun hexBytes(value: JSONValue?): ByteArray {
    val text = value?.string ?: throw Failure("not a hex string: $value")
    return Bytes.fromHex(text)
}
