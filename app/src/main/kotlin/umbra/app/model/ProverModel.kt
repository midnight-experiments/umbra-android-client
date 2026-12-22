// What Details' Prover section shows and what its buttons do: the proving material on this device (`MaterialStore`:
// which of its 12 files are held, a download from the source Config names, its progress and outcome), the number of
// threads a proof takes (a setting kept in the app's settings, by default the processor count, at most 8), and the
// prover's requests (`Prover`) with their states, times, threads and memory.
//
// "Prove the test transactions" proves the two synthetic transactions bundled with the wallet's library (made-up keys,
// public: `TestTransactions.kt`), one after the other. Since they are public, each proved result is written to the
// app's own folder on shared storage (`Android/data/local.umbradb.pirwallet/files/prover-tests/<kind>-<time>.proved.bin`,
// with a line of its figures in `proofs.jsonl`), where a verifier outside the app reads it (`adb pull`). A transfer is
// proved through the same prover (`proveTransfer`, the Send sheet's), one request at a time with the others; its
// transaction is never written anywhere, proved or not.
//
// The last proof made on this device (its time, its number of proofs, its threads) is kept in the settings: the Send
// sheet's review estimates a transfer's proofs from it, and says when there is none. A transfer proved at the proof
// server Config sets (`proveTransfer`'s `server`), or a dApp's fee or circuit (`proveForDapp`'s), goes through the same
// prover, one request at a time with the others, and is not a proof made on this device: its time is not kept.
//
// The prover proves with the Rust library's `prove` and the material, read and checked from the store at the first
// proof and kept until the material is downloaded again or deleted. In debug builds the UI tests' `-UmbraUITestReset`
// deletes the material, the thread setting and the last proof too (`Fixtures`), and `-UmbraUITestProverRoom <MiB>`
// makes the room Android reports for the app that many MiB, so the refusal for too little memory can be seen.
//
// Ported from the iOS wallet's App/UmbraWalletApp/Model/ProverModel.swift.

package umbra.app

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import umbra.wallet.MaterialFileState
import umbra.wallet.MaterialStore
import umbra.wallet.ProofServer
import umbra.wallet.Prover
import umbra.wallet.ProvingRequest
import umbra.wallet.ProvingState
import umbra.wallet.TestTransaction
import umbra.wallet.UnprovedTransaction
import umbra.wallet.WalletError
import uniffi.ps_client.ProofServerRequests
import uniffi.ps_client.ProvingMaterial
import uniffi.ps_client.prove
import uniffi.ps_client.proveUnsealed
import java.io.File
import java.net.URI
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A proof made on this device: what the Send sheet's estimate is made from. */
@Serializable
data class MeasuredProof(val seconds: Double, val proofs: Int, val threads: Int, val label: String)

/** The time the proofs of a transfer would take, and the proof it is reckoned from (Swift's named tuple). */
data class ProofEstimate(val seconds: Double, val from: MeasuredProof)

/** The material as the prover takes it, read from the store once and kept: reached from the prover's thread. */
class MaterialCache(private val store: MaterialStore?) {
    private val lock = ReentrantLock()
    private var material: ProvingMaterial? = null

    fun get(): ProvingMaterial = lock.withLock {
        material?.let { return it }
        val store = store ?: throw WalletError("the app has no folder for the proving material")
        val read = store.material()
        material = read
        read
    }

    fun drop() {
        lock.withLock { material = null }
    }
}

/** The prover's state for the screens. Its state changes on the main thread. */
class ProverModel(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The material's files, held or not. */
    var files by mutableStateOf<List<MaterialFileState>>(emptyList())
        private set
    var downloading by mutableStateOf(false)
        private set

    /** Bytes received of those being downloaded, and their total. */
    var received by mutableStateOf(0L)
        private set
    var total by mutableStateOf(0L)
        private set

    /** The last download's outcome, in words, and whether it failed. */
    var downloadNote by mutableStateOf("")
        private set
    var downloadFailed by mutableStateOf(false)
        private set

    /** The threads a proof takes; kept (`setThreads`). Its own setter has another JVM name, as `setThreads` takes it. */
    @set:JvmName("assignThreads")
    var threads by mutableStateOf(Prover.defaultThreads)
        private set

    /** The requests made since launch, in the order made. */
    var requests by mutableStateOf<List<ProvingRequest>>(emptyList())
        private set

    /** The last proof made on this device, kept over launches. */
    var lastProof by mutableStateOf<MeasuredProof?>(null)
        private set

    companion object {
        private const val threadsKey = "umbra-prover-threads"
        private const val lastProofKey = "umbra-prover-last-proof"
        private val json = Json { ignoreUnknownKeys = true }

        /** Forgets the thread setting and the last proof (the UI tests' clean start). */
        fun removeSaved(settings: SettingsStore = Settings.store) {
            settings.remove(threadsKey)
            settings.remove(lastProofKey)
        }
    }

    /** The proofs each request takes, by its identifier. */
    private val proofCounts = HashMap<UUID, Int>()
    private val store: MaterialStore? = try {
        AppFolders.materialStore()
    } catch (e: Exception) {
        null
    }
    private val cache = MaterialCache(store)
    private val prover: Prover

    /** The test transaction each test request proves, by its identifier. */
    private val testKinds = HashMap<UUID, String>()

    init {
        // Debug builds: the UI tests' clean start deletes the material, the thread setting and the last proof.
        Fixtures.resetProverIfAsked()
        lastProof = Settings.store.string(lastProofKey)?.let {
            try {
                json.decodeFromString(MeasuredProof.serializer(), it)
            } catch (e: Exception) {
                null
            }
        }
        val kept = Settings.store.int(threadsKey)
        threads = if (kept > 0) minOf(kept, Prover.maxThreads) else Prover.defaultThreads
        prover = Prover(
            prove = Prover.ProveFunction { unproven, threads -> prove(unproven = unproven, material = cache.get(), threads = threads) },
            system = androidProverSystem(app, room = Fixtures.proverRoom),
            neededMemory = proofNeededMemory,
            onChange = { r -> scope.launch { changed(r.id) } },
        )
        files = store?.states() ?: emptyList()
    }

    /** Sets the threads a proof takes (1 to `Prover.maxThreads`), and keeps the setting. */
    fun setThreads(n: Int) {
        threads = maxOf(1, minOf(n, Prover.maxThreads))
        Settings.store.setInt(threadsKey, threads)
    }

    // The material.

    val heldCount: Int get() = files.count { it.held }
    val complete: Boolean get() = files.isNotEmpty() && files.all { it.held }
    val totalSize: Long get() = files.fold(0L) { sum, f -> sum + f.size.toLong() }

    /** Downloads the files not held from `source`, each checked; the outcome in `downloadNote`. */
    suspend fun download(source: String) {
        val store = store ?: return
        if (downloading) return
        downloading = true
        downloadFailed = false
        downloadNote = ""
        received = 0
        total = 0
        val started = System.nanoTime()
        val report: (ULong, ULong) -> Unit = { got, all ->
            scope.launch {
                if (downloading) {
                    received = maxOf(received, got.toLong())
                    total = all.toLong()
                }
            }
        }
        try {
            plainTextRefusal(source)?.let { throw WalletError(it) }
            val names = store.download(from = source, progress = report)
            val seconds = (System.nanoTime() - started) / 1e9
            downloadNote = if (names.isEmpty()) {
                "Every file was held: nothing was downloaded."
            } else {
                val size = names.mapNotNull { n -> files.firstOrNull { it.name == n }?.size?.toLong() }.sum()
                "Downloaded ${plural(names.size, "file")} (${bytes(size)}) in ${ms(seconds * 1000)}, each checked against the hash the ledger expects."
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            downloadFailed = true
            downloadNote = "The download stopped: ${Prover.reason(e)}."
        } finally {
            cache.drop()
            files = store.states()
            downloading = false
        }
    }

    /** Deletes the material; a proof needs it downloaded again. */
    fun deleteMaterial() {
        val store = store ?: return
        if (downloading) return
        try {
            store.remove()
            downloadFailed = false
            downloadNote = "The proving material was deleted from this device."
        } catch (e: Exception) {
            downloadFailed = true
            downloadNote = "The material could not be deleted: ${e.message ?: e.toString()}"
        }
        cache.drop()
        files = store.states()
    }

    /** The host the held files came from. */
    val origin: String?
        get() = files.firstNotNullOfOrNull { it.origin }?.let { runCatching { URI(it) }.getOrNull() }?.let { u ->
            "${u.scheme ?: ""}://${u.host ?: ""}${if (u.port >= 0) ":${u.port}" else ""}"
        }

    // The requests.

    /** Whether a request is waiting or proving. */
    val busy: Boolean get() = requests.any { !it.state.ended }

    /** The two test transactions, one after the other, with the threads set. */
    fun proveTestTransactions() {
        for (k in TestTransaction.kinds) {
            try {
                val transaction = TestTransaction(k.kind)
                val r = prover.submit(transaction, label = k.label, threads = threads)
                testKinds[r.id] = k.kind
                proofCounts[r.id] = if (k.kind == "zswap-transfer") 3 else 1
                show(r)
            } catch (e: Exception) {
                downloadNote = Prover.reason(e)
            }
        }
    }

    fun cancel(id: UUID) {
        prover.cancel(id)
        prover.request(id)?.let { show(it) }
    }

    /**
     * Logout: every request forgotten, here and in the prover, with what they proved; one proving is dropped when it
     * ends, and its end adds nothing here (`changed` finds no request).
     */
    fun forget() {
        prover.forget()
        requests = emptyList()
        proofCounts.clear()
        testKinds.clear()
    }

    /**
     * A transfer's unproved transaction, proved with the threads set, or at the proof server `server` (its base URL)
     * when one is given, after the requests made before it. The prover clears it when the request ends; the result is the
     * request's (`ended`), never written anywhere.
     */
    fun proveTransfer(transfer: UnprovedTransaction, label: String, proofs: Int, server: String? = null): UUID {
        val r = prover.submit(transfer, label = label, threads = threads, server = server?.let { ProofServer(it) })
        proofCounts[r.id] = proofs
        show(r)
        return r.id
    }

    /**
     * A dApp's request (spec 00104, Part 4), proved with the threads set after the requests made before it: the fee
     * intent of a dApp's transaction, proved without sealing (`proveUnsealed`, with the wallet's material), or one of the
     * dApp's circuits (`prove` given, which holds its material; `hash` gives no hash for a proof that is no transaction).
     * `proofs` counts toward the time a transfer's proofs are estimated at only for a fee intent.
     * With `server` (Config's proof server, Decision 1), the request is the server's, as a transfer's at a proof server
     * is: the fee intent's proofs are made there and bound without sealing (`unsealedAt`), and a circuit's `prove` posts to
     * the same server, which a cancellation cancels.
     */
    fun proveForDapp(
        unproved: UnprovedTransaction,
        label: String,
        prove: Prover.ProveFunction? = null,
        hash: Prover.HashFunction? = null,
        neededMemory: ULong? = null,
        proofs: Int?,
        server: ProofServer? = null,
    ): UUID {
        val cache = cache
        val fee = if (server == null) {
            Prover.ProveFunction { unproven, threads -> proveUnsealed(unproven = unproven, material = cache.get(), threads = threads) }
        } else {
            Prover.ProveFunction { unproven, _ -> unsealedAt(server, unproven) }
        }
        val r = prover.submit(
            unproved, label = label, threads = threads, server = server, prove = prove ?: fee, hash = hash ?: Prover.HashFunction { "" },
            neededMemory = neededMemory,
        )
        if (proofs != null) proofCounts[r.id] = proofs
        show(r)
        return r.id
    }

    /** The wallet's own proving material, read and checked (the files must be held). */
    fun walletMaterial(): ProvingMaterial = cache.get()

    /**
     * A dApp's fee intent (`unproven`, a secret) proved at `server` and bound without sealing (Decision 1): the Rust
     * library's requests for it (each Dust spend's proof), posted to the server's `/prove`, and the answers bound as
     * `proveUnsealed` gives them in the app, which `sealDappBalance` takes. The bodies are zeroed once every request has
     * ended, and the library's own copies when its requests are closed.
     */
    private fun unsealedAt(server: ProofServer, unproven: ByteArray): ByteArray {
        val requests = ProofServerRequests(unproven)
        try {
            val n = requests.count().toInt()
            val circuits = List(n) { requests.keyLocation(it.toUInt()) }
            val bodies = ArrayList<ByteArray>(n)
            try {
                for (i in 0 until n) bodies.add(requests.body(i.toUInt()))
                return requests.unsealed(unproven, server.proveBodies(bodies, circuits))
            } finally {
                for (b in bodies) b.fill(0)
            }
        } finally {
            requests.close()
        }
    }

    /** Waits until a request ends; null for one this prover never made. */
    suspend fun ended(id: UUID): ProvingRequest? = prover.ended(id)

    /**
     * The time the proofs of a transfer of `proofs` proofs would take on this device, from the last proof made here:
     * null when none was made.
     */
    fun estimate(proofs: Int): ProofEstimate? {
        val last = lastProof ?: return null
        if (last.proofs <= 0) return null
        return ProofEstimate(seconds = last.seconds / last.proofs * proofs, from = last)
    }

    /** A request changed: the screens take it as the prover holds it now (the latest of the changes told). */
    private fun changed(id: UUID) {
        val r = prover.request(id) ?: return
        val ended = requests.firstOrNull { it.id == id }?.let { !it.state.ended && r.state.ended } ?: r.state.ended
        show(r)
        if (ended && r.state == ProvingState.done) testKinds[id]?.let { keep(r, kind = it) }
        val seconds = r.seconds
        val proofs = proofCounts[id]
        if (ended && r.state == ProvingState.done && seconds != null && proofs != null && r.server == null) {
            val measured = MeasuredProof(seconds = seconds, proofs = proofs, threads = r.threads, label = r.label)
            lastProof = measured
            Settings.store.setString(lastProofKey, json.encodeToString(MeasuredProof.serializer(), measured))
        }
    }

    private fun show(r: ProvingRequest) {
        val i = requests.indexOfFirst { it.id == r.id }
        requests = if (i >= 0) requests.toMutableList().also { it[i] = r } else requests + r
    }

    /**
     * A test transaction's proved bytes and figures, in the app's folder on shared storage for a verifier outside the
     * app. Test transactions only: they are public.
     */
    private fun keep(r: ProvingRequest, kind: String) {
        val proved = r.proved ?: return
        val base = app.getExternalFilesDir(null) ?: return
        val hash = r.hash ?: ""
        scope.launch(Dispatchers.IO) {
            try {
                val folder = File(base, "prover-tests")
                folder.mkdirs()
                val at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()
                val name = "$kind-${at.replace(":", "")}-${r.id.toString().take(8).uppercase()}.proved.bin"
                val target = File(folder, name)
                val temporary = File(folder, "$name.part")
                temporary.writeBytes(proved)
                if (!temporary.renameTo(target)) throw java.io.IOException("$name could not be written")
                val line = buildJsonObject {
                    put("at", at)
                    put("availableMemory", JsonPrimitive((r.availableMemory ?: 0uL).toLong()))
                    put("bytes", proved.size)
                    put("file", name)
                    put("footprintBefore", JsonPrimitive((r.footprintBefore ?: 0uL).toLong()))
                    put("hash", hash)
                    put("kind", kind)
                    put("label", r.label)
                    put("peakFootprint", JsonPrimitive((r.peakFootprint ?: 0uL).toLong()))
                    put("seconds", r.seconds ?: 0.0)
                    put("threads", r.threads)
                }
                File(folder, "proofs.jsonl").appendText(line.toString() + "\n")
            } catch (e: Exception) {
                // Writing the public result is a convenience for a verifier; the proof itself stands.
            }
        }
    }
}
