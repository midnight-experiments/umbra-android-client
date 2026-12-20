// The prover in the app (plan 00068, phase 3), as screen tests on the JVM: Details' Prover section downloads the proving
// material from a stand-in source (`scripts/stand-in-material.mjs` on 127.0.0.1, started by
// `scripts/app-stand-in-tests.sh` with `MATERIAL`; its address reaches the tests as `MATERIAL_STAND_IN`), then proves the
// two synthetic test transactions with the ledger's prover and shows each one's time, threads and peak memory. A second
// test proves with one thread and sends the app to the background during the Zswap transfer's proofs; a third, only with
// `MATERIAL_PUBLIC=1`, downloads the material once from the default source, Midnight's data provider.
//
// No wallet is opened: the test transactions are made-up keys' and need none. What each test read on the screen is
// written to `CHECKS/prover.txt` and printed (`PROVER …`), its screenshots to `SHOTS`.
//
// The prover's peak is the process's resident memory, which Android reads from `/proc/self/status`; this JVM runs on
// macOS, which has no `/proc`, so the tests give the prover the process's resident size the macOS way (`proc_pidinfo`),
// sampled as on a device (`useHostFootprint`). The background is the activity's stop and the process's, as in
// OpenChecksUITests.kt; Android gives a proof no background time to ask for (iOS's `beginBackgroundTask`): a proof under
// way goes on in the process.
//
// Ported from the iOS wallet's App/UmbraWalletAppUITests/ProverUITests.swift.

package umbra.app

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.test.core.app.ApplicationProvider
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import umbra.wallet.Prover
import umbra.wallet.ProverSystem
import umbra.wallet.physicalFootprint

/** A function of macOS's C library; null on another system. */
private fun macFunction(name: String): Function? {
    if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return null
    return runCatching { NativeLibrary.getProcess().getFunction(name) }.getOrNull()
        ?: runCatching { Function.getFunction("c", name) }.getOrNull()
}

/** `proc_pidinfo`, and the JVM's process identifier (`getpid`: the Android classes the tests compile against have no `ProcessHandle`). */
private val procPidinfo: Function? by lazy { macFunction("proc_pidinfo") }
private val pid: Int? by lazy { macFunction("getpid")?.invokeInt(arrayOf()) }

/**
 * The process's resident memory on macOS, in bytes: `proc_pidinfo`'s `PROC_PIDTASKINFO` (4), whose `proc_taskinfo` (96
 * bytes) holds `pti_resident_size` at offset 8. Null elsewhere or when it says nothing.
 */
fun hostResidentBytes(): ULong? {
    val call = procPidinfo ?: return null
    val self = pid ?: return null
    val info = Memory(96)
    val n = call.invokeInt(arrayOf<Any>(self, 4, 0L, info, 96))
    if (n < 16) return null
    val bytes = info.getLong(8)
    return if (bytes > 0) bytes.toULong() else null
}

/**
 * The prover of the launch's models given the process's footprint as this host reads it: `/proc/self/status` where there
 * is one (the app's own reading), else macOS's resident size. Nothing else of its system changes.
 */
fun WalletUITest.useHostFootprint() {
    val app = ApplicationProvider.getApplicationContext<UmbraWalletApp>()
    val prover = ProverModel::class.java.getDeclaredField("prover").apply { isAccessible = true }.get(app.prover) as Prover
    val field = Prover::class.java.getDeclaredField("system").apply { isAccessible = true }
    val system = field.get(prover) as ProverSystem
    field.set(prover, system.copy(footprint = { physicalFootprint() ?: hostResidentBytes() }))
}

/** A line the stand-in script prints for the record (`PROVER …`), and the same in `CHECKS/prover.txt`. */
fun proverLine(line: String) {
    record("prover.txt", line)
    println("PROVER $line")
}

/** Puts `source` in Config's proving material field and saves (no wallet open: Save only saves). */
fun WalletUITest.setMaterialSource(source: String) {
    tab("Config")
    val field = el("address-material")
    bring(field)
    assertTrue(field.waitForExistence(10.0))
    field.clearText()
    field.typeText(source + "\n")
    assertEquals(source, field.value)
    save(expect = "Saved.")
}

/** Opens Details' Prover section (folded at the start, as every section): through the shared helper. */
fun WalletUITest.openProver() {
    tab("Details")
    openSection("prover")
}

/** The material's line: "N of 12 files …". */
fun WalletUITest.materialLine(): WalletUITest.Element = el("prover-material")

/** A stepper's label (`app.steppers[id].label`): the texts in its row, joined; its two buttons hold none. */
fun WalletUITest.stepperLabel(id: String): String =
    compose.onAllNodes(hasAnyAncestor(hasTestTag(id)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false)
        .joinToString(", ") { label(it) }

/** Download, then waits until the 12 files are held. */
fun WalletUITest.downloadMaterial(timeout: Double) {
    val line = materialLine()
    bring(line)
    assertTrue(line.label, line.label.startsWith("0 of 12"))
    val download = el("prover-download")
    centre(download)
    download.tap()
    val held = poll(timeout) { line.label.startsWith("12 of 12 files") }
    assertTrue("the material: ${line.label}", held)
    val note = el("prover-download-note")
    bring(note)
    assertTrue(note.label, note.label.startsWith("Downloaded 12 files (29.95 MB) in "))
    proverLine("material: ${line.label}; ${note.label}")
}

/**
 * Proves the test transactions and waits for both to end; gives the two requests' lines (Zswap, Dust). `afterTap` runs
 * as soon as the button is tapped, while the first proof starts.
 */
fun WalletUITest.proveTests(afterTap: (() -> Unit)? = null): List<String> {
    val prove = el("prover-prove-tests")
    centre(prove)
    assertTrue(prove.isEnabled)
    prove.tap()
    afterTap?.invoke()
    val zswap = el("prover-request-0")
    val dust = el("prover-request-1")
    centre(zswap)
    assertTrue(zswap.waitForExistence(10.0))
    val done = poll(300.0) { zswap.label.contains(": done;") && dust.label.contains(": done;") }
    assertTrue("${zswap.label} | ${dust.label}", done)
    return listOf(zswap.label, dust.label)
}

class ProverUITests : WalletUITest() {
    private val materialStandIn: String = System.getenv("MATERIAL_STAND_IN") ?: ""

    /** The process of the test's last launch ends with the test. */
    @After
    fun endTheProcess() {
        endProcess()
    }

    /**
     * Material from the stand-in, then the two test transactions proved with the default threads: each done, with its
     * time, threads, peak memory and hash on the screen.
     */
    @Test
    fun testProveTheTestTransactions() {
        assumeTrue("MATERIAL_STAND_IN is not set: run scripts/app-stand-in-tests.sh with MATERIAL", materialStandIn.isNotEmpty())
        launchApp(fixture = false)
        useHostFootprint()
        setMaterialSource("$materialStandIn/good/")
        openProver()
        // Nothing is proved without the material.
        assertFalse(el("prover-prove-tests").isEnabled)
        downloadMaterial(timeout = 120.0)
        val lines = proveTests()
        val figures = Regex("""; \d+ threads?; \d+\.\d\d s; peak \d+ MiB; room (none|\d+ MiB); hash [0-9a-f]{64}$""")
        for ((line, kind) in lines.zip(listOf("the test Zswap transfer (3 proofs)", "the test Dust spend (1 proof)"))) {
            assertTrue(line, line.startsWith("$kind: done; "))
            assertTrue(line, figures.containsMatchIn(line))
            proverLine("proved: $line")
        }
        shot("prover-tests-done")
        // Once both ended, the button proves again.
        assertTrue(el("prover-prove-tests").isEnabled)
    }

    /**
     * One thread, and the app sent to the background as the proofs start, for 20 s: Android leaves the proof running in
     * the process, so both are done when the app returns. The times Home was pressed and the app came back go to
     * `CHECKS/prover.txt`; the app's `proofs.jsonl` has when each proof ended.
     */
    @Test
    fun testAProofGoesOnInTheBackground() {
        assumeTrue("MATERIAL_STAND_IN is not set: run scripts/app-stand-in-tests.sh with MATERIAL", materialStandIn.isNotEmpty())
        launchApp(fixture = false)
        useHostFootprint()
        setMaterialSource("$materialStandIn/good/")
        openProver()
        downloadMaterial(timeout = 120.0)
        val stepper = el("prover-threads")
        centre(stepper)
        val decrement = el("prover-threads-Decrement")
        for (i in 0 until 16) {
            if (stepperLabel("prover-threads").contains("Threads: 1")) break
            decrement.tap()
        }
        val threads = stepperLabel("prover-threads")
        assertTrue(threads, threads.contains("Threads: 1"))
        var home = ""
        var back = ""
        val lines = proveTests {
            pressHome()
            home = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
            pause(20.0)
            activate()
            back = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
        }
        assertTrue(lines[0], lines[0].contains("; 1 thread; "))
        proverLine("in the background from $home to $back, one thread: ${lines[0]} | ${lines[1]}")
        shot("prover-background-done")
    }

    /**
     * Only with `MATERIAL_PUBLIC=1`: the material downloaded once from the default source (Midnight's data provider,
     * https://srs.midnight.network/), checked, then the test transactions proved with it.
     */
    @Test
    fun testMaterialFromTheDataProvider() {
        assumeTrue("MATERIAL_PUBLIC=1 downloads 29.9 MB from the data provider: once, on purpose", System.getenv("MATERIAL_PUBLIC") == "1")
        launchApp(fixture = false)
        useHostFootprint()
        openProver()
        val from = Element("the default source", listOf(hasText("From https://srs.midnight.network/, set in Config.") to true))
        bring(from)
        assertTrue("the default source", from.exists)
        downloadMaterial(timeout = 600.0)
        val origin = labelled("https://srs.midnight.network")
        assertTrue("downloaded from the data provider", origin.exists)
        val lines = proveTests()
        proverLine("from the data provider: ${lines[0]} | ${lines[1]}")
        shot("prover-data-provider-done")
    }
}
