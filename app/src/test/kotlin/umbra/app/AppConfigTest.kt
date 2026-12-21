// The configuration (`AppConfig.kt`): its defaults from the build, the JSON it keeps under the iOS app's key (the iOS
// app's fields, and Android's prover setting under the web wallet's names), how a saved configuration is read over the
// defaults (the Wallet screen's unshielded switch on for one saved before the switch existed), the proof server in use,
// and the wallet's options it gives.

package umbra.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import umbra.wallet.MaterialStore
import umbra.wallet.Padding
import umbra.wallet.preprodGenesis

class AppConfigTest {
    private val key = "umbra-wallet-config"

    @Test
    fun defaultsComeFromTheBuild() {
        val d = AppConfig.defaults
        assertEquals(BuildConfig.UMBRA_DEFAULT_SERVER.trim(), d.server)
        assertEquals(BuildConfig.UMBRA_DEFAULT_NODE.trim(), d.node)
        assertEquals("preprod", d.network)
        assertEquals(preprodGenesis, d.genesis)
        assertEquals("", d.startDate)
        assertEquals("pow2", d.padding)
        assertTrue(d.persist)
        assertTrue(d.follow)
        assertEquals(0, d.delay)
        assertEquals(MaterialStore.defaultSource, d.materialSource)
        assertTrue("unshielded tokens read from the first sync", d.unshielded)
        assertEquals("in this app", AppConfig.provingInApp, d.proving)
        assertEquals("", d.proofServer)
        assertNull(d.proofServerInUse)
    }

    @Test
    fun theProofServerInUseIsTheAddressTypedWhenTheServerIsChosen() {
        val d = AppConfig.defaults
        assertEquals("http://127.0.0.1:6300", d.copy(proving = AppConfig.provingAtServer, proofServer = " http://127.0.0.1:6300 \n").proofServerInUse)
        assertNull("no address", d.copy(proving = AppConfig.provingAtServer, proofServer = "  ").proofServerInUse)
        assertNull("in this app, the address kept is not used", d.copy(proving = AppConfig.provingInApp, proofServer = "http://127.0.0.1:6300").proofServerInUse)
    }

    @Test
    fun nothingSavedIsTheDefaults() {
        assertEquals(AppConfig.defaults, AppConfig.load(MemorySettings()))
    }

    @Test
    fun savesTheSwiftKeysAndReadsThemBack() {
        val settings = MemorySettings()
        val c = AppConfig.defaults.copy(
            server = "https://server.example", network = "preview", genesis = "ab", startDate = "2026-11-30", padding = "full", persist = false,
            follow = false, delay = 5, node = "wss://node.example", materialSource = "https://material.example/", unshielded = false,
            proving = AppConfig.provingAtServer, proofServer = "http://127.0.0.1:6300",
        )
        c.save(settings)
        val saved = Json.parseToJsonElement(settings.string(key) ?: "").jsonObject
        assertEquals(
            setOf(
                "server", "network", "genesis", "startDate", "padding", "persist", "follow", "delay", "node", "materialSource",
                "unshielded", "proving", "proofServer",
            ),
            saved.keys,
        )
        assertEquals(JsonPrimitive("server"), saved["proving"])
        assertEquals(JsonPrimitive(5), saved["delay"])
        assertEquals(JsonPrimitive(false), saved["persist"])
        assertEquals(JsonPrimitive(false), saved["unshielded"])
        assertEquals(c, AppConfig.load(settings))
        AppConfig.removeSaved(settings)
        assertNull(settings.string(key))
        assertEquals(AppConfig.defaults, AppConfig.load(settings))
    }

    @Test
    fun aSavedConfigurationIsReadOverTheDefaults() {
        val settings = MemorySettings()
        settings.setString(key, """{"server":"https://other.example","delay":7}""")
        assertEquals(AppConfig.defaults.copy(server = "https://other.example", delay = 7), AppConfig.load(settings))
        // Saved before the Wallet screen's unshielded switch existed: it loads with the switch on.
        assertTrue(AppConfig.load(settings).unshielded)
        settings.setString(key, """{"server":"https://other.example","unshielded":false}""")
        assertEquals(AppConfig.defaults.copy(server = "https://other.example", unshielded = false), AppConfig.load(settings))
    }

    @Test
    fun keysThisBuildDoesNotKnowAreLeftUnread() {
        val settings = MemorySettings()
        // The iOS app's scan choice and an earlier build's proof server.
        settings.setString(key, """{"scanner":"metal","prover":"http://127.0.0.1:6300","network":"preview"}""")
        assertEquals(AppConfig.defaults.copy(network = "preview"), AppConfig.load(settings))
    }

    @Test
    fun anUnreadableConfigurationIsTheDefaults() {
        val settings = MemorySettings()
        for (text in listOf("not json", "[1,2]", """{"delay":"seven"}""", """{"persist":null}""", "")) {
            settings.setString(key, text)
            assertEquals(text, AppConfig.defaults, AppConfig.load(settings))
        }
    }

    @Test
    fun givesTheWalletsOptions() {
        val c = AppConfig.defaults.copy(
            network = "preview", genesis = " \tabc ", startDate = "2026-11-30", padding = "pad8", delay = 3, node = "  wss://node.example ",
        )
        val o = c.walletOptions
        assertEquals("preview", o.network)
        assertEquals("abc", o.sync.expectedGenesis)
        assertEquals(1_795_996_800L, o.sync.startDate)
        assertEquals(Padding.pad8, o.sync.padding)
        assertEquals(4L, o.sync.maxCalls)
        assertEquals(3L, o.readDelay)
        assertEquals("wss://node.example", o.node)
        assertTrue("the Wallet screen's switch, on by default", o.unshielded)
        assertFalse(c.copy(unshielded = false).walletOptions.unshielded)
        val blank = AppConfig.defaults.copy(genesis = "  ", startDate = "", padding = "unknown", delay = -4, node = " ")
        val b = blank.walletOptions
        assertNull(b.sync.expectedGenesis)
        assertNull(b.sync.startDate)
        assertEquals(Padding.pow2, b.sync.padding)
        assertEquals(0L, b.readDelay)
        assertNull(b.node)
    }

    @Test
    fun startDateAtMidnightUtc() {
        assertEquals(0L, AppConfig.defaults.copy(startDate = "1970-01-01").startSeconds)
        assertNull(AppConfig.defaults.copy(startDate = "2026-13-01").startSeconds)
        assertNull(AppConfig.defaults.copy(startDate = "yesterday").startSeconds)
        assertNull(AppConfig.defaults.startSeconds)
    }

    @Test
    fun serverTrimmed() {
        assertEquals("https://server.example", AppConfig.defaults.copy(server = "\n https://server.example \t").serverTrimmed)
    }

    @Test
    fun networksAndPaddings() {
        assertEquals("Preprod", networkLabel("preprod"))
        assertEquals("devnet", networkLabel("devnet"))
        assertEquals(preprodGenesis, networks.first { it.key == "preprod" }.genesis)
        assertEquals(Padding.allCases, paddingTexts.map { it.padding })
        assertFalse(paddingTexts.any { it.text.isEmpty() })
        assertTrue(JsonObject(emptyMap()).isEmpty())
    }
}
