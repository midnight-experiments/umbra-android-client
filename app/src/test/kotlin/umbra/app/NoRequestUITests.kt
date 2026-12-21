// SC-006 of project 00072 (its iOS plan's tasks 6.10 and 6.11), as a screen test on the JVM through the stand-in
// (`scripts/stand-in-server.mjs --topics --control`, started by `scripts/app-stand-in-tests.sh`; the test is skipped
// unless `STAND_IN` names it): with no request of its user and nothing found by the scan, a wallet sends no manifest,
// mask or call, and in step with the topic nothing at all. The public test phrase (its scan finds nothing on Preprod's
// new heights) follows its topics with the stand-in's made-up frames off: a minute in step, no request while heights
// apply; the WebSocket cut for a minute (every socket closed, every new one refused): updates of the files alone (the
// server's height, every file as of it), about every 10 seconds; the WebSocket back (a missed height): one update, the
// same, then nothing again. What a wallet's scan finds is read after the delay with a sync's requests: `TopicTests`
// checks that against a stand-in module. The stand-in's log, marked at each change (`OUT/stand-in.jsonl`), is the
// record; what the test counted goes to `CHECKS/sc006.txt`. The wallet reads its unshielded tokens from the first sync:
// while the socket is down and when it is back, it also reads the changes of its unshielded address
// (`/unshielded/changes`), a public read by address, counted apart from the files.
//
// The iOS test sleeps while the app runs in its own process; here the app runs while the test lets it (`idle`), for the
// same real time.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/NoRequestUITests.swift.

package umbra.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoRequestUITests : WalletUITest() {
    @Test
    fun testNoRequestWithoutTheUser() {
        launch(fixture = false)
        useStandIn()
        // The stand-in serves the whole suite: its made-up frames and the WebSocket back as they were, whatever happens.
        try {
            control("made-up", body = """{"on":false}""")
            control("mark", body = "SC-006: the public phrase opened (its sync, the user's request)")
            restore(publicPhrase)
            val status = el("sync-status")
            val following = { status.label.endsWith("following new heights") }
            assertTrue(status.label, waitFor(90.0, following))
            val files = { received(match = fileRoutes) }
            val manifests = { received(match = manifestRoutes) }
            val unshieldedChanges = { received(match = "^/unshielded/changes\\?") }

            // In step: a minute, heights applied from the topic, no request.
            idle(3.0)
            control("mark", body = "SC-006: in step, 60 s")
            val inStep = received("/")
            val heightBefore = statusHeight()
            idle(60.0)
            val sentInStep = received("/") - inStep
            val heightAfter = statusHeight()
            assertEquals("in step: no request", 0, sentInStep)
            assertTrue("heights applied from the topic: $heightBefore, then $heightAfter", heightAfter > heightBefore)

            // The WebSocket cut: the files alone, as of the server's height, about every 10 seconds.
            control("mark", body = "SC-006: the WebSocket cut, 60 s")
            val cutAll = received("/")
            val cutFiles = files()
            val cutUnshielded = unshieldedChanges()
            control("socket", body = """{"open":false}""")
            assertTrue(status.label, waitFor(20.0) { status.label.endsWith("reading the files' tails") })
            idle(60.0)
            val sentCut = received("/") - cutAll
            val filesCut = files() - cutFiles
            val unshieldedCut = unshieldedChanges() - cutUnshielded
            assertTrue("tail reads while the socket is down", filesCut > 0)
            assertEquals("only the files and the unshielded changes: no manifest, mask or call", filesCut + unshieldedCut, sentCut)

            // Back: every file as of the server's height, which puts them in step, then nothing.
            control("mark", body = "SC-006: the WebSocket back")
            val backAll = received("/")
            val backManifests = manifests()
            val filesAfterCut = files()
            val unshieldedAfterCut = unshieldedChanges()
            control("socket", body = """{"open":true}""")
            assertTrue(status.label, waitFor(60.0, following))
            idle(5.0)
            val sentBack = received("/") - backAll
            val manifestsBack = manifests() - backManifests
            assertEquals("no manifest: the files are in step at the height they were read as of", 0, manifestsBack)
            assertEquals(
                "back: the files and the unshielded changes alone, no manifest, mask or call",
                files() - filesAfterCut + unshieldedChanges() - unshieldedAfterCut,
                sentBack,
            )
            control("mark", body = "SC-006: in step again, 30 s")
            val again = received("/")
            idle(30.0)
            val sentAgain = received("/") - again
            assertEquals("in step again: no request", 0, sentAgain)

            // No sync ran on its own: the last incremental sync is none; the last update read nothing privately.
            tab("Details")
            val header = syncHeader(full = false)
            assertEquals("no sync without a request", "Last incremental sync", header.label)
            val check = sectionHeader("last-update")
            revealSection("last-update")
            assertFalse(check.label, check.label.contains("read privately"))
            val counted = "in step 60 s: $sentInStep requests, heights $heightBefore → $heightAfter\tcut 60 s: $sentCut requests, $filesCut of " +
                "them files', $unshieldedCut unshielded changes\tback: $sentBack requests, $manifestsBack manifests\tin step again 30 s: " +
                "$sentAgain\t${check.label}"
            record("sc006.txt", counted)
            println("SYNC SC-006 ${counted.replace("\t", "; ")}")
        } finally {
            control("socket", body = """{"open":true}""")
            control("made-up", body = """{"on":true}""")
        }
    }
}
