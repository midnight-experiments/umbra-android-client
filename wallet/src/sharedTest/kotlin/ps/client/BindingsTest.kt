// Every function the Rust library exports to Kotlin (`uniffi.ps_client`), called once with an input from UmbraDB's
// client vectors (`vendor/umbradb/test/private-sync/vectors/`), from the IPIR+SP client's vectors, or from the Rust
// repository's cross-check with the web wallet (fixed test secrets, never a real wallet's), and checked against the
// value the vector or the web wallet gives. The port of the iOS wallet's Tests/PsClientTests/BindingsTests.swift. It is
// compiled into both test source sets: on the JVM it loads the host build of the library, on a device or emulator the
// library of its ABI; the vectors come from `VectorFiles`, which each source set gives. Needs no server.
package ps.client

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import uniffi.ps_client.DustGenerationInfo
import uniffi.ps_client.DustParameters
import uniffi.ps_client.PsClient
import uniffi.ps_client.PsException
import uniffi.ps_client.QualifiedDustOutput
import uniffi.ps_client.ShieldedCoin
import uniffi.ps_client.WalletAddresses
import uniffi.ps_client.WalletKeys
import uniffi.ps_client.coinCommitment
import uniffi.ps_client.coinNullifier
import uniffi.ps_client.dustCommitment
import uniffi.ps_client.dustFirstNonce
import uniffi.ps_client.dustGenerationValue
import uniffi.ps_client.dustNullifier
import uniffi.ps_client.masksBytes
import uniffi.ps_client.mnemonicIsValid
import uniffi.ps_client.newMnemonic
import uniffi.ps_client.pads
import uniffi.ps_client.requestBytes
import uniffi.ps_client.responseBytes
import uniffi.ps_client.scan
import uniffi.ps_client.scanEntryBytes
import uniffi.ps_client.successorDustUtxo
import uniffi.ps_client.treeLeaf
import uniffi.ps_client.treeNode
import uniffi.ps_client.updatedValue

private fun vectorJson(path: String): JsonObject = Json.parseToJsonElement(String(VectorFiles.bytes(path))).jsonObject

private fun bytes(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

private fun bytes(hex: JsonElement?): ByteArray = bytes(hex!!.jsonPrimitive.content)

private fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it.toInt() and 0xff) }

/// Little-endian bytes as an unsigned integer.
private fun uint(data: ByteArray): ULong = data.reversed().fold(0uL) { acc, b -> (acc shl 8) or (b.toULong() and 0xffuL) }

private inline fun assertRefused(body: () -> Unit) {
    try {
        body()
    } catch (e: PsException) {
        return
    }
    fail("expected a refusal (PsException)")
}

/// The cross-check's values (`mobile/tests/web-wallet-reference.json` of the Rust repository), for its first secret, a
/// mnemonic made from the entropy 00 01 … 1f, and its first Zswap seed.
private object WebWallet {
    const val mnemonic = "abandon amount liar amount expire adjust cage candy arch gather drum bullet absurd math era live bid rhythm alien crouch range attend journey unaware"
    const val zswapSeed = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
    const val walletId = "f464699622d00a2a87e9e46f"
    const val coinPublicKey = "48b8db6d4a3516b415cd97e3b0f935501b7f0d5d182ef8e5afd3cd47b07f30a1"
    const val encryptionPublicKey = "18c20e66fa91b37c57db634bf82da20e8ff0c52f3c2c3158dbbe502366bc0f9c"
    const val dustPublicKey = "c06fd7ad2700b1b0544f6e4fdede9301acc9fd4e1921cdcad68052ffe60df36b"
    const val unshieldedAddress = "756702a2cdb9f176a71cac97d364ec286607a55dd3bbc30e498e74991193b82c"
    val preprod = WalletAddresses(
        shielded = "mn_shield-addr_preprod1fzudkm22x5ttg9wdjl3mp7f42qdh7r2arqh03ed060x50vrlxzs33sswvmafrvmu2ldkxjlc9k3qarlsc5hnctp3trdmu5prv67ql8q82ue3n",
        unshielded = "mn_addr_preprod1w4ns9gkdh8chdfcu4jtaxe8v9pnq0f2a6wauxrjf3e6fjyvnhqkqgmvxa5",
        dust = "mn_dust_preprod1w0qxl4adyuqtrvz5fahylhk7jvq6ej0afcvjrnw266q99llxphekkple47v",
    )
    const val seedWalletId = "6645fb21889a8f7aa0fe2c15"
    val coin = ShieldedCoin(nonce = bytes("0104070a0d101316191c1f2225282b2e3134373a3d404346494c4f5255585b5e"), tokenType = ByteArray(32), value = "1000000")
    const val coinCommitment = "c88c3b72fbdcb90afb97b285c0f30bbdc81468d6d00c0172c3920feb34c21de7"
    const val coinNullifier = "53ae328a9aef5e533e0927d646b2875f4439976331782836c5957628a57bf98e"
    const val initialNonce = "02070c11161b20252a2f34393e43484d52575c61666b70757a7f84898e93989d"
    const val firstNonce = "7b6f33cd077b37ce7088cb2e01260b0a430a3f7e673da4339bb32054144d7673"
    const val firstNullifier = "84443dad933c433ac43f675a7673883e153b860b0b157942695fbe890c7a5e2a"
    const val updatedValue = "1506660750000000000"
    const val successorCommitment = "8979e8ac8b17a55dcc9c8e92cfc0d25360bb4dc541ddeedd035dd26e4e751f42"
    const val successorNonce = "8d87c71d608364f7da2e56cc68a27049eb24eb3f46d12a2a22566654999b5602"
    const val successorValue = "1506660749876543211"
    val parameters = DustParameters(nightDustRatio = 5_000_000_000uL, generationDecayRate = 8_267u, dustGracePeriodSeconds = 10_800uL)
}

class BindingsTest {
    /// `PsClient`, `PsRequest.bytes`, `requestBytes`, `responseBytes`, `masksBytes`: a table of the IPIR+SP vectors.
    @Test
    fun testThePirClient() {
        val masks = VectorFiles.bytes("ipir-sp-client/masks-2048x2048.bin")
        assertEquals(masks.size, masksBytes(2048u).toInt())
        PsClient(2048u, 2048u, masks).use { client ->
            val setups = vectorJson("setup-identifier/identifiers.json")["setups"]!!.jsonArray
            val setup = setups.first { it.jsonObject["rows"]!!.jsonPrimitive.int == 2048 }.jsonObject
            assertEquals(setup["setupId"]!!.jsonPrimitive.content, hex(client.setupId()))
            client.request(0u).use { request ->
                assertEquals(requestBytes(2048u).toInt(), request.bytes().size)
                // The vector's answer is for a request made from the vector's randomness, not this one: decoding it is
                // refused.
                val answer = VectorFiles.bytes("ipir-sp-client/answer-2048x2048-row-0.bin")
                assertEquals(responseBytes(2048u).toInt(), answer.size)
                assertRefused { client.decode(request, answer) }
            }
        }
    }

    /// `WalletKeys` and its accessors, `newMnemonic`, `mnemonicIsValid`: the web wallet's keys for the test secrets.
    @Test
    fun testTheKeys() {
        assertTrue(mnemonicIsValid(WebWallet.mnemonic))
        assertFalse(mnemonicIsValid(WebWallet.mnemonic + " abandon"))
        assertRefused { WalletKeys.fromMnemonic("not a mnemonic") }
        WalletKeys.fromMnemonic(WebWallet.mnemonic).use { keys ->
            assertEquals(WebWallet.walletId, keys.walletId())
            assertEquals(WebWallet.coinPublicKey, hex(keys.coinPublicKey()))
            assertEquals(WebWallet.encryptionPublicKey, hex(keys.encryptionPublicKey()))
            assertEquals(WebWallet.dustPublicKey, keys.dustPublicKey()?.let(::hex))
            assertEquals(WebWallet.unshieldedAddress, keys.unshieldedAddress()?.let(::hex))
            assertTrue(keys.hasDust())
            assertEquals(WebWallet.preprod, keys.addresses("preprod"))
        }
        WalletKeys.fromSecret("  " + WebWallet.mnemonic.uppercase() + "\n").use { typed ->
            assertEquals(WebWallet.walletId, typed.walletId())
        }
        WalletKeys.fromSecret("0x" + WebWallet.zswapSeed).use { seeded ->
            assertEquals(WebWallet.seedWalletId, seeded.walletId())
            assertFalse(seeded.hasDust())
            assertNull(seeded.addresses("preprod").dust)
        }
        WalletKeys.fromZswapSeed(bytes(WebWallet.zswapSeed)).use { assertEquals(WebWallet.seedWalletId, it.walletId()) }
        val words = newMnemonic()
        assertEquals(24, words.split(" ").size)
        assertTrue(mnemonicIsValid(words))
    }

    /// `scanEntryBytes`, `scan`, `pads`: the scan vector's file and wallet A's key (`commitments-file/`).
    @Test
    fun testTheScan() {
        assertEquals(36u, scanEntryBytes())
        val chain = vectorJson("commitments-file/fixture-chain.json")
        val file = bytes(chain["heights"]!!.jsonArray.last().jsonObject["file"])
        val wallet = vectorJson("commitments-file/scan.json")["wallets"]!!.jsonArray[0].jsonObject
        WalletKeys.fromZswapSeed(bytes(wallet["stream"])).use { keys ->
            assertEquals(wallet["matches"]!!.jsonArray.map { it.jsonPrimitive.int.toUInt() }, scan(file, keys))
            val firstPads = pads(file.copyOfRange(0, 32), keys)
            assertEquals(192, firstPads?.size)
            assertEquals(wallet["pads"]!!.jsonArray[0].jsonPrimitive.content, firstPads?.let { hex(it.copyOfRange(0, 32)) })
            // An all-zero point is not one the ledger accepts: no pads.
            assertNull(pads(ByteArray(32), keys))
        }
    }

    /// `coinCommitment`, `coinNullifier`: a read record's coin (`read-record/`) and the cross-check's coin.
    @Test
    fun testTheShieldedFunctions() {
        val wallet = vectorJson("read-record/decrypt.json")["wallets"]!!.jsonArray[0].jsonObject
        val output = wallet["outputs"]!!.jsonArray[0].jsonObject
        val coinJson = output["coin"]!!.jsonObject
        val coin = ShieldedCoin(nonce = bytes(coinJson["nonce"]), tokenType = bytes(coinJson["type"]), value = coinJson["value"]!!.jsonPrimitive.content)
        assertEquals(output["commitment"]!!.jsonPrimitive.content, hex(coinCommitment(coin, bytes(wallet["coinPublicKey"]))))
        WalletKeys.fromMnemonic(WebWallet.mnemonic).use { keys ->
            assertEquals(WebWallet.coinCommitment, hex(coinCommitment(WebWallet.coin, keys.coinPublicKey())))
            assertEquals(WebWallet.coinNullifier, hex(coinNullifier(WebWallet.coin, keys)))
        }
    }

    /// `dustFirstNonce`, `dustCommitment`, `dustGenerationValue`: a real first coin (`first-coins/records.json`);
    /// `dustNullifier`, `updatedValue`, `successorDustUtxo`: the cross-check's Night output and Dust key.
    @Test
    fun testTheDustFunctions() {
        val first = vectorJson("first-coins/records.json")["firstCoins"]!!.jsonArray[0].jsonObject
        val owner = bytes(first["owner"])
        val record = bytes(first["record"])
        val initialNonce = record.copyOfRange(0, 32)
        val nonce = dustFirstNonce(initialNonce, owner)
        assertEquals(first["nonce"]!!.jsonPrimitive.content, hex(nonce))
        val epoch = 946_684_800uL
        val spent = uint(record.copyOfRange(60, 64))
        val coin = QualifiedDustOutput(
            initialValue = uint(record.copyOfRange(32, 44)).toString(), owner = owner, nonce = nonce, seq = 0u,
            ctime = uint(record.copyOfRange(44, 48)) + epoch, backingNight = initialNonce, mtIndex = uint(record.copyOfRange(48, 52)),
        )
        assertEquals(first["commitment"]!!.jsonPrimitive.content, hex(dustCommitment(coin)))
        val generation = DustGenerationInfo(
            value = uint(record.copyOfRange(52, 60)).toString(), owner = owner, nonce = initialNonce,
            dtime = if (spent == 0xffff_ffffuL) null else spent + epoch,
        )
        assertEquals(first["generationLeaf"]!!.jsonPrimitive.content, hex(dustGenerationValue(generation)))

        WalletKeys.fromMnemonic(WebWallet.mnemonic).use { keys ->
            val mine = keys.dustPublicKey()!!
            val backing = bytes(WebWallet.initialNonce)
            val firstNonce = dustFirstNonce(backing, mine)
            assertEquals(WebWallet.firstNonce, hex(firstNonce))
            val output = QualifiedDustOutput(
                initialValue = "0", owner = mine, nonce = firstNonce, seq = 0u, ctime = 1_790_000_000uL, backingNight = backing, mtIndex = 7uL,
            )
            assertEquals(WebWallet.firstNullifier, hex(dustNullifier(output, keys)))
            val night = DustGenerationInfo(value = "2025000000", owner = mine, nonce = backing, dtime = null)
            assertEquals(WebWallet.updatedValue, updatedValue(1_790_000_000uL, "0", night, 1_790_090_000uL, WebWallet.parameters))
            val next = successorDustUtxo(output, 1_790_090_000uL, "123456789", 9uL, night, keys, WebWallet.parameters)
            assertEquals(1u, next.seq)
            assertEquals(9uL, next.mtIndex)
            assertEquals(WebWallet.successorValue, next.initialValue)
            assertEquals(WebWallet.successorNonce, hex(next.nonce))
            assertEquals(WebWallet.successorCommitment, hex(dustCommitment(next)))
            WalletKeys.fromZswapSeed(bytes(WebWallet.zswapSeed)).use { seeded -> assertRefused { dustNullifier(output, seeded) } }
        }
    }

    /// `treeLeaf`, `treeNode`: Mainnet's Zswap path of a position in a full group (`merkle-path/full-group.json`), from
    /// its stored value to the tree's root.
    @Test
    fun testTheTreeHashes() {
        val vector = vectorJson("merkle-path/full-group.json")
        val given = vector["given"]!!.jsonObject
        val computed = vector["computed"]!!.jsonObject
        val slot = computed["slot"]!!.jsonPrimitive.int
        val record = bytes(given["record"])
        var node = treeLeaf(record.copyOfRange(32 * slot, 32 * slot + 32))
        assertEquals(computed["leaf"]!!.jsonPrimitive.content, hex(node))
        val siblings = (computed["siblings"] as JsonArray).map { bytes(it.jsonPrimitive.content) }
        val goesLeft = (computed["goesLeft"] as JsonArray).map { it.jsonPrimitive.boolean }
        for ((sibling, left) in siblings.zip(goesLeft)) {
            node = if (left) treeNode(node, sibling) else treeNode(sibling, node)
        }
        assertArrayEquals(bytes(given["root"]), node)
    }
}
