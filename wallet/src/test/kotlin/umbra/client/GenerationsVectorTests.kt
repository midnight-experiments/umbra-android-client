// The generations vectors (`vectors/generations/`): a start and 30 heights of a test chain, with the names each height
// publishes and its manifest's canonical text, and each generation's topic message. As UmbraDB's
// `test/private-sync/tables/module/vectors.test.ts` reads them: one manifest a height that a wallet accepts, its window
// from the start, the nullifier names gone at 31; and messages of the topic's schema. Beyond it: each manifest written
// again by the canonical writer is its text byte for byte, and each message's bytes are what its height added to each
// file, by the manifests before and after it.
// Ported from the iOS wallet's `Tests/UmbraClientTests/GenerationsVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** The `small` test profile of UmbraDB's module tests (ring 256). */
val small = Profile(
    name = "small", ring = 256, cellBytes = 2, maxRows = 1024, maxCells = 1L shl 20, callRequests = 32, headerBytes = 36, keyBytes = 64,
    queryBits = 49, answerBits = 22, answerDigestBytes = 32, maskBits = 58, packingBytes = 1000,
)

class GenerationsVectorTests {
    private val start = 10L
    private val last = 40L
    private val dropAt = 31L

    @Test
    fun testTimeline() {
        val timeline = Vectors.json("generations/timeline.json")
        assertEquals(small.name, timeline["profile"]?.string)
        assertEquals(start, timeline["start"]?.int)
        val heights = unwrap(timeline["heights"]?.array)
        assertEquals((start..last).toList(), heights.map { it["height"]!!.int!! })
        for (h in heights) {
            val height = h["height"]!!.int!!
            val text = h["manifest"]!!.string!!
            val m = parseManifest(SyncModule.shielded, text, profiles = listOf(small))
            assertEquals("names at $height", h["names"]!!.array!!.map { it.string!! }, m.presentNames)
            assertEquals(height, m.height)
            assertEquals("the window at $height", maxOf(start, height - 19), m.oldestHeight)
            assertEquals("the canonical text at $height", text, writeManifest(m, profiles = listOf(small)))
            // A wallet built for `ipir-sp-1` alone refuses the test profile.
            assertThrowsError<ManifestError> { parseManifest(SyncModule.shielded, text) }
        }
        assertEquals(listOf("commitments", "paths"), heights.firstOrNull { it["height"]?.int == dropAt }?.get("names")?.array?.map { it.string!! })
    }

    @Test
    fun testMessages() {
        val timeline = unwrap(Vectors.json("generations/timeline.json")["heights"]?.array)
        val manifests = timeline.associate { it["height"]!!.int!! to parseManifest(SyncModule.shielded, it["manifest"]!!.string!!, profiles = listOf(small)) }
        val file = Vectors.json("generations/messages.json")
        assertEquals(Vectors.json("generations/timeline.json")["stream"]?.string, file["stream"]?.string)
        val messages = unwrap(file["messages"]?.array)
        assertEquals(last - start, messages.size.toLong())
        for ((i, json) in messages.withIndex()) {
            val message = GenerationsMessage.decode(json)
            assertSameJSON(message.json, json, "message $i")
            // Each height published after the start has its message, in order.
            assertEquals(start + 1 + i, message.height)
            val now = unwrap(manifests[message.height])
            val before = unwrap(manifests[message.height - 1])
            for ((name, bytes) in message.entries) {
                // A name absent from the manifest of that height is not in its message.
                assertNotNull("$name at ${message.height}", now.names[name])
                val description = describeName(SyncModule.shielded, name)
                val fileBytes = unwrap(description.fileBytes)
                val added = now.fileEntries(name) - (if (before.names[name] == null) 0L else before.fileEntries(name))
                assertEquals("the bytes ${message.height} added to $name", added * fileBytes, bytes.size.toLong())
            }
            assertEquals(
                "names at ${message.height}", now.presentNames.filter { listOf("commitments", "nullifiers").contains(it) }, message.entries.map { it.name },
            )
        }
        assertEquals("shielded.generations", GenerationsMessage.topic(SyncModule.shielded))
        assertEquals("dust.generations", GenerationsMessage.topic(SyncModule.dust))
    }

    @Test
    fun testAMessageOutsideTheSchemaIsRefused() {
        assertThrowsError<RangeError> { GenerationsMessage.decode(JSON.value("""{"height":1,"entries":{"commitments":"0"}}""")) }
        assertThrowsError<RangeError> { GenerationsMessage.decode(JSON.value("""{"height":1,"entries":{"Commitments":""}}""")) }
        assertThrowsError<RangeError> { GenerationsMessage.decode(JSON.value("""{"height":1,"entries":{},"more":1}""")) }
        assertThrowsError<RangeError> { GenerationsMessage.decode(JSON.value("""{"height":-1,"entries":{}}""")) }
    }

    @Test
    fun testTheFolderHoldsTheVectorsTested() {
        assertEquals(listOf("messages.json", "timeline.json"), Vectors.files("generations"))
    }
}
