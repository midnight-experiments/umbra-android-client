// Malformed answers over OkHttp, the Android wallet's transport, through the stand-in server
// (`scripts/stand-in-server.mjs --pin --control`) in front of a real UmbraDB server: skipped unless
// `UMBRA_MALFORMED_STAND_IN` names that stand-in (`scripts/malformed-answers.sh` starts one and runs this) and a test
// wallet's words are in the environment (the variable `UMBRA_MALFORMED_WALLET` names, else `PSS_MNEMONIC_A` or
// `PSS_MNEMONIC_B`; never printed).
//
// The wallet syncs at the stand-in's pinned height until two syncs in a row leave the same coins, balances and Dust (a
// Dust chain found at one sync is checked at the next, though the height stays). Then, a sync each, the stand-in
// answers one route wrong every time it is asked: the shielded manifest as text that is not JSON (asked once: an answer
// is not asked again); the Dust spend file cut short of the length its headers give, the connection closed (asked 3
// times: the client sends a read again twice at most after its connection broke); the Dust spend file with one byte
// changed (asked twice: the tail fails its ETag check, then the file read whole fails it too); and the Dust spend
// file's connection closed with no answer (the stand-in's `fail` route: asked 3 times, the client's three attempts,
// OkHttp sending nothing again itself). Each time the half that reads that route fails with its reason; the other half's result
// stands; the coins, the balances and the Dust are what they were; a sync with every answer whole then passes and
// gives the same. Last, the cut answer once only: the client's second attempt is answered whole and the sync passes,
// with the same coins, balances and Dust.
//
// Android's own: OkHttp in place of the iOS wallet's URLSession, which has no such test.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

class MalformedAnswerLiveTests {
    /** Calls one of the stand-in's control routes; its answer's text. */
    private fun control(standIn: String, method: String, route: String, body: String? = null): String {
        val connection = URI("$standIn/__stand-in/$route").toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("content-type", "application/json")
            connection.outputStream.use { it.write(body.encodeToByteArray()) }
        }
        val text = connection.inputStream.use { it.readBytes().decodeToString() }
        assertEquals("$route: $text", 200, connection.responseCode)
        return text
    }

    /** The requests the stand-in received so far whose path matches `match`. */
    private fun count(standIn: String, match: String): Long {
        val text = control(standIn, "GET", "count?match=${URLEncoder.encode(match, Charsets.UTF_8)}")
        return Regex("\"count\":(\\d+)").find(text)!!.groupValues[1].toLong()
    }

    @Test
    fun testMalformedAnswersFailTheirHalfAndLeaveTheWalletAsItWas(): Unit = runBlocking {
        val standIn = System.getenv("UMBRA_MALFORMED_STAND_IN")
        assumeTrue("UMBRA_MALFORMED_STAND_IN names the stand-in server", standIn != null)
        val env = System.getenv()
        val name = env["UMBRA_MALFORMED_WALLET"]?.takeIf { env[it] != null }
            ?: listOf("PSS_MNEMONIC_A", "PSS_MNEMONIC_B").firstOrNull { env[it] != null }
        assumeTrue("PSS_MNEMONIC_A or PSS_MNEMONIC_B holds a test wallet's words", name != null)
        control(standIn!!, "POST", "clear", "{}")
        // The words go to the wallet alone: never printed, logged or kept beyond this call.
        val wallet = Wallet.open(
            server = standIn,
            secret = env[name]!!,
            options = WalletOptions(sync = SyncOptions(expectedGenesis = preprodGenesis)),
            storage = MemoryStorage(),
        )
        try {
            val first = wallet.sync()
            assertNull("the first sync", first.error)
            val height = wallet.view().shieldedHeight!!
            val at = currentMilliseconds()
            fun held(): Triple<List<CoinView>, List<TokenBalance>, DustView?> = wallet.view(at = at).let { Triple(it.coins, it.balances, it.dust) }
            /** Fails naming the part that differs, without printing the wallet's coins. */
            fun assertHeld(label: String, expected: Triple<List<CoinView>, List<TokenBalance>, DustView?>) {
                val now = held()
                assertTrue("$label: the coins differ", expected.first == now.first)
                assertTrue("$label: the balances differ", expected.second == now.second)
                assertTrue("$label: the Dust differs", expected.third == now.third)
            }
            var syncs = 1
            var before = held()
            while (true) {
                val again = wallet.sync()
                syncs += 1
                assertNull("sync $syncs", again.error)
                val now = held()
                if (now == before) break
                assertTrue("still changing after $syncs syncs at one height", syncs < 5)
                before = now
            }
            assertTrue("the wallet holds coins", before.first.isNotEmpty())
            println("MALFORMED at height $height: the same coins, balances and Dust after $syncs syncs")

            data class Case(val label: String, val match: String, val how: String, val half: String, val asked: LongRange)
            val cases = listOf(
                Case("the shielded manifest not JSON", "^/shielded/$height/manifest", "not-json", "shielded", 1L..1L),
                Case("the Dust spend file cut short", "^/dust/$height/file/spends$", "cut", "Dust", 3L..3L),
                Case("the Dust spend file with one byte changed", "^/dust/$height/file/spends$", "flip", "Dust", 2L..2L),
                Case("the Dust spend file's connection closed with no answer", "^/dust/$height/file/spends$", "closed", "Dust", 3L..3L),
            )
            for (case in cases) {
                if (case.how == "closed") {
                    control(standIn, "POST", "fail", """{"match":"${case.match}"}""")
                } else {
                    control(standIn, "POST", "malform", """{"match":"${case.match}","how":"${case.how}","times":50}""")
                }
                val asked = count(standIn, case.match)
                val report = wallet.sync()
                val askedNow = count(standIn, case.match) - asked
                control(standIn, "POST", "clear", "{}")
                val error = report.error
                assertNotNull("${case.label}: the sync fails", error)
                assertTrue("${case.label}: $error", error!!.startsWith("${case.half} sync"))
                if (case.half == "Dust") {
                    assertNull("${case.label}: no Dust result", report.dust)
                    assertNotNull("${case.label}: the shielded half's result stands", report.shielded)
                } else {
                    assertNull("${case.label}: no shielded result", report.shielded)
                    assertNotNull("${case.label}: the Dust half's result stands", report.dust)
                }
                assertTrue("${case.label}: asked $askedNow times, not ${case.asked}", askedNow in case.asked)
                assertHeld("${case.label}, after it", before)
                val whole = wallet.sync()
                assertNull("${case.label}: the next sync, every answer whole", whole.error)
                assertHeld("${case.label}, after the next sync", before)
                println("MALFORMED ${case.label} (${case.how}): asked $askedNow time(s); the sync failed: ${error.take(160)}; the next sync passed")
            }

            // The cut answer once only.
            val once = cases[1]
            control(standIn, "POST", "malform", """{"match":"${once.match}","how":"cut","times":1}""")
            val asked = count(standIn, once.match)
            val report = wallet.sync()
            val askedNow = count(standIn, once.match) - asked
            control(standIn, "POST", "clear", "{}")
            assertNull("the cut answer once: the second attempt is answered whole", report.error)
            assertEquals("the cut answer once: asked twice", 2L, askedNow)
            assertHeld("the cut answer once, after it", before)
            println("MALFORMED the Dust spend file cut short once: asked $askedNow time(s); ${report.error?.let { "the sync failed: ${it.take(160)}" } ?: "the sync passed"}")
        } finally {
            control(standIn, "POST", "clear", "{}")
            wallet.keys.close()
        }
    }
}
