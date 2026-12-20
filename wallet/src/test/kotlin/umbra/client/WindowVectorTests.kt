// The window's timeline vector (`vectors/window/timeline.json`): for a start and 45 heights published after it, the
// window at each latest height, and for sample heights asked at sample latest heights whether a call is answered, is
// `height-gone` or `height-ahead`. Each window is the rule's (`windowOf`), and each call is answered or refused by
// `resolveHeight` over a state that serves that window, as a wallet expects the server to.
// Ported from the iOS wallet's `Tests/UmbraClientTests/WindowVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Test

class WindowVectorTests {
    @Test
    fun testTimeline() {
        val v = Vectors.json("window/timeline.json")
        val heights = unwrap(v["heights"]?.int)
        val start = unwrap(v["start"]?.int)
        assertEquals(defaultWindowHeights, heights)
        assertEquals(1000L, start)

        // The window at each latest height, from the start to 45 heights after it.
        val windows = unwrap(v["windows"]?.array)
        assertEquals(46, windows.size)
        for ((i, window) in windows.withIndex()) {
            val w = windowOf(first = start, latest = start + i, heights = heights)
            assertSameJSON(j("oldest" to j(w.oldest), "latest" to j(w.latest)), window, "the window at ${start + i}")
        }

        // The heights asked at each sample latest height: the start's height before, 20 and 19 below the latest, the
        // latest, one below and one above it.
        val asked = unwrap(v["asked"]?.array)
        val samples = listOf(1000L, 1001, 1010, 1019, 1020, 1021, 1039, 1040, 1045)
        val expected = samples.flatMap { latest ->
            setOf(start - 1, latest - 20, latest - 19, latest - 1, latest, latest + 1).sorted().map { latest to it }
        }
        assertEquals(expected.map { listOf(it.first, it.second) }, asked.map { listOf(it["latest"]!!.int!!, it["height"]!!.int!!) })

        // Each call against a state serving that window: answered, height-gone or height-ahead.
        val manifest = vectorManifest(SyncModule.shielded, "shielded-mainnet.json")
        for (a in asked) {
            val latest = a["latest"]!!.int!!
            val height = a["height"]!!.int!!
            val w = windowOf(first = start, latest = latest, heights = heights)
            val state = servedState(
                module = SyncModule.shielded, genesis = manifest.genesis, prefix = "/shielded",
                manifests = (w.oldest..w.latest).map { atHeight(manifest, it, oldest = w.oldest) },
            )
            assertEquals(listOf(w.oldest, latest), listOf(state.oldest, state.latest))
            val outcome: String = try {
                val served = resolveHeight(state, height = height, genesis = manifest.genesis)
                assertEquals(height, served.height)
                "answered"
            } catch (refused: RouteRefused) {
                assertEquals(latest, refused.refusal.body?.latest)
                refused.refusal.code.rawValue
            }
            assertEquals("$height at $latest", a["outcome"]?.string, outcome)
            val byRule = if (height > latest) "height-ahead" else if (height < w.oldest) "height-gone" else "answered"
            assertEquals("$height at $latest, by the rule", byRule, outcome)
        }
    }

    @Test
    fun testTheFolderHoldsTheVectorTested() {
        assertEquals(listOf("timeline.json"), Vectors.files("window"))
    }
}
