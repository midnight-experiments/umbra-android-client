// The check of a copy against the `ETag` of the answer that reached the file's end (`sync/FileCheck.kt`, the spend
// file's in `sync/Dust.kt`): equal, the tail appended; different, nothing appended, the manifest asked, the file read
// whole again; another chain or era, the sync starts again; a `416` of a size below the copy, nothing read; a copy held
// from a date's pointer, not checked. The running hash gives what a hash of the whole gives. Against a stand-in file
// route. Needs no server.
// Ported from the iOS wallet's `Tests/UmbraWalletTests/FileCheckTests.swift`.

package umbra.wallet

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import umbra.client.Bytes
import umbra.client.FileEtagContext
import umbra.client.SyncModule
import umbra.client.fileEtag
import umbra.client.unwrap

class FileCheckTests {
    private val context = FileEtagContext(genesis = "5e".repeat(32), era = 0, module = "mod-shielded", name = "commitments")

    private fun file(n: Int, seed: Int = 3): ByteArray = ByteArray(n) { (it * 13 + seed).toByte() }

    /** A stand-in `commitments` route whose ETag is the file's etag of `context`. */
    private fun server(bytes: ByteArray, context: FileEtagContext? = null, limit: Long = 1L shl 20): Triple<TailServer, StandInTransport, ModuleClient> {
        val s = TailServer(file = bytes, limit = limit)
        val c = context ?: this.context
        s.etagOf = { fileEtag(c, bytes = it) }
        val t = StandInTransport { request, _ -> s.answer(request) }
        return Triple(s, t, ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = t, meter = Meter()))
    }

    @Test
    fun testTheRunningHashGivesTheWholesHash() {
        val bytes = file(10_000)
        val hash = RunningHash()
        assertArrayEquals(Bytes.sha256(bytes.copyOfRange(0, 4000)), hash.digest(bytes.copyOfRange(0, 4000)))
        assertEquals(4000L, hash.count)
        assertArrayEquals(Bytes.sha256(bytes), hash.digest(bytes, upTo = 6000, then = bytes.copyOfRange(6000, bytes.size)))
        assertEquals("the tail is hashed on a copy", 6000L, hash.count)
        // A copy shorter than what was hashed (put back after a failed sync): hashed again from its start.
        assertArrayEquals(Bytes.sha256(bytes.copyOfRange(0, 100)), hash.digest(bytes.copyOfRange(0, 100)))
        assertEquals(100L, hash.count)
    }

    @Test
    fun testEqualTheTailIsAppended(): Unit = runBlocking {
        val whole = file(36 * 50)
        val (_, transport, client) = server(whole, limit = 500)
        val held = whole.copyOfRange(0, 36 * 20)
        val read = readTail(
            client, "commitments", held = held, align = 36, context = context, hash = RunningHash(),
            identity = { fail("no manifest on an equal ETag") },
        )
        assertEquals(TailRead.Kind.append, read.kind)
        assertTrue(read.checked)
        assertArrayEquals(whole.copyOfRange(36 * 20, whole.size), read.bytes)
        assertEquals("the running hash caught up to the copy", held.size.toLong(), read.hash.count)
        assertEquals("bytes=720-", transport.sent.firstOrNull()?.headers?.get("Range"))
        assertTrue(transport.sent.all { it.headers["If-Match"] == null })
    }

    @Test
    fun testA416OfTheSizeHeldIsCheckedToo(): Unit = runBlocking {
        val whole = file(36 * 5)
        val (_, _, client) = server(whole)
        val read = readTail(client, "commitments", held = whole, align = 36, context = context, hash = RunningHash(), identity = { fail("no manifest") })
        assertEquals(TailRead.Kind.append, read.kind)
        assertTrue(read.bytes.isEmpty())
        assertTrue("the 416's ETag equals the copy's own", read.checked)
    }

    @Test
    fun testADifferenceAppendsNothingAsksTheManifestAndReadsTheFileWhole(): Unit = runBlocking {
        val whole = file(36 * 30)
        val (_, transport, client) = server(whole)
        val held = whole.copyOfRange(0, 36 * 10)
        held[7] = (held[7].toInt() xor 1).toByte()
        var asked = 0
        val read = readTail(client, "commitments", held = held, align = 36, context = context, hash = RunningHash(), identity = { asked += 1 })
        assertEquals(1, asked)
        assertEquals(TailRead.Kind.replace, read.kind)
        assertArrayEquals("the file read whole takes the copy's place", whole, read.bytes)
        assertEquals(listOf("bytes=360-", "bytes=0-"), transport.sent.map { it.headers["Range"]!! })
    }

    @Test
    fun testAnotherChainOrEraStartsTheSyncAgain(): Unit = runBlocking {
        // The server's file is of another genesis: its ETag is not the copy's, and the manifest says so.
        val other = FileEtagContext(genesis = "77".repeat(32), era = 0, module = "mod-shielded", name = "commitments")
        val whole = file(36 * 30)
        val (_, transport, client) = server(whole, context = other)
        try {
            readTail(
                client, "commitments", held = whole.copyOfRange(0, 360), align = 36, context = context, hash = RunningHash(),
                identity = { throw SyncRestart(why = SyncRestart.Why.genesis, message = "another chain") },
            )
            fail("a restart")
        } catch (error: SyncRestart) {
            assertEquals(SyncRestart.Why.genesis, error.why)
        }
        assertEquals("nothing read whole", 1, transport.sent.size)
    }

    @Test
    fun testAFileThatStillDoesNotHashIsAnError(): Unit = runBlocking {
        val whole = file(36 * 30)
        val s = TailServer(file = whole, limit = 1L shl 20)
        s.etagOf = { "ab".repeat(32) }
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.shielded, transport = StandInTransport { r, _ -> s.answer(r) }, meter = Meter())
        try {
            readTail(client, "commitments", held = whole.copyOfRange(0, 360), align = 36, context = context, hash = RunningHash(), identity = {})
            fail("an error")
        } catch (error: WalletError) {
            assertEquals("file/commitments read whole does not hash to its ETag", error.message)
        }
    }

    @Test
    fun testA416BelowTheCopyReadsNothingNew(): Unit = runBlocking {
        val whole = file(36 * 30)
        val (_, _, client) = server(whole.copyOfRange(0, 36 * 10))
        var asked = 0
        val read = readTail(client, "commitments", held = whole, align = 36, context = context, hash = RunningHash(), identity = { asked += 1 })
        assertEquals("the manifest says whether the chain or era changed", 1, asked)
        assertEquals(TailRead.Kind.behind, read.kind)
        assertTrue(read.bytes.isEmpty())
    }

    @Test
    fun testACopyHeldFromADateIsNotChecked(): Unit = runBlocking {
        val whole = file(36 * 30)
        val (_, transport, client) = server(whole)
        val read = readTail(
            client, "commitments", held = whole.copyOfRange(360, 720), heldFrom = 360, align = 36, context = null, hash = RunningHash(),
            identity = { fail("no manifest") },
        )
        assertEquals(TailRead.Kind.append, read.kind)
        assertFalse(read.checked)
        assertArrayEquals(whole.copyOfRange(720, whole.size), read.bytes)
        assertEquals("bytes=720-", transport.sent.firstOrNull()?.headers?.get("Range"))
    }

    @Test
    fun testTheSpendFileOfADifferentCopyIsReadWholeAgain(): Unit = runBlocking {
        val routes = SpendFileTests.SpendRoutes(entries = 6000)
        val storage = MemoryStorage()
        val wallet = DustWallet(storage = storage, prefix = "wallet/w/s/dust", stateFile = WalletStateFile(storage = storage, key = "wallet/w/s/wallet.json"))
        wallet.state = wallet.state.copy(genesis = SpendFileTests.genesis, eraFirstHeight = SpendFileTests.era)
        val client = ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = routes.transport, meter = Meter())
        val firstRead = readSpends(client, wallet, identity = { fail("no manifest") })
        wallet.apply(unwrap(firstRead))
        // A full chunk of the copy differs from the server's (a byte of its first prefix); the server's file grows.
        val copy = wallet.spendsFile.copyOf()
        copy[30] = (copy[30].toInt() xor 1).toByte()
        wallet.spendsFile = copy
        wallet.spendsHash = RunningHash()
        routes.grow(to = 7000)
        val transport = routes.transport
        var asked = 0
        val again = readSpends(
            ModuleClient(base = "http://stand-in", module = SyncModule.dust, transport = transport, meter = Meter()), wallet,
            identity = { asked += 1 },
        )
        val read = unwrap(again)
        assertEquals(1, asked)
        assertEquals(0L, read.chunk)
        assertTrue(read.checked)
        wallet.apply(read)
        assertArrayEquals(routes.spends.file, wallet.spendsFile)
        assertEquals(7000, wallet.spends.count)
        assertEquals("bytes=0-", transport.sent.filter { it.url.path.substringAfterLast('/') == "spends" }.map { it.headers["Range"]!! }.lastOrNull())
    }
}
