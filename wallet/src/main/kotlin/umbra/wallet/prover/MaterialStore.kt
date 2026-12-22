// The proving material on the device: the 12 public files a shielded transfer with its Dust fee needs (the Zswap spend
// and output circuits, the Dust spend circuit, the parameters for 2^13 to 2^15 rows; 29.9 MB), which the Rust library
// lists with the SHA-256 the ledger expects for each (`provingMaterialFiles`). They are downloaded once from their
// source (by default Midnight's data provider, `https://srs.midnight.network/`, the address the wallet SDK's prover and
// the proof server fetch them from), each checked against its hash, and kept in a folder the app gives, which it keeps
// out of device backups, so a later launch downloads nothing.
//
// - **A download** fetches each file not held from `<source>/<name>`, writes it under a temporary name beside its
//   place (`<name>.<UUID>.download`, one per download), checks the answer's status, the file's size and its SHA-256,
//   and only then moves it into place and records where it came from (`origins.json`: the address, the size, the hash,
//   when). A file missing at the source, cut short, of another size or with another hash is not kept, and the error
//   names it. The files already held stay.
// - **Before use** (`material()`), every file is read and its SHA-256 checked again; the Rust library's
//   `ProvingMaterial` checks each against the ledger's hash once more. A file that is missing or fails names itself,
//   and a file whose hash fails is deleted, so the next download fetches it again. Nothing is proved without all 12.
//
// Nothing here is secret: the files are public, the same for every wallet. No wallet data is sent with a request.
// Ported from the iOS wallet's `Sources/UmbraWallet/Prover/MaterialStore.swift`.

package umbra.wallet

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uniffi.ps_client.ExpectedMaterialFile
import uniffi.ps_client.MaterialFile
import uniffi.ps_client.ProvingMaterial
import uniffi.ps_client.provingMaterialFiles
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One file of the proving material, as the store holds it. */
data class MaterialFileState(
    /** The data provider's name of the file (`zswap/10/spend.prover`, `bls_midnight_2p15`, …). */
    val name: String,
    val size: ULong,
    /** The SHA-256 the ledger expects, hex. */
    val sha256: String,
    val what: String,
    /** Whether the file is in place with its size and a record of where it came from. Its hash is checked at each use. */
    val held: Boolean,
    /** The address it was downloaded from, when it is held. */
    val origin: String?,
)

/** Where a held file came from, kept beside the files in `origins.json`. */
@Serializable
internal data class MaterialOrigin(
    val url: String,
    val size: ULong,
    val sha256: String,
    /** ISO 8601, UTC. */
    val downloadedAt: String,
)

/**
 * The proving material on the device (see the file's description): the store in `folder` (made if needed; the app
 * gives one it keeps out of backups, `ProvingMaterial/` under its no-backup files folder), for `files` (the Rust
 * library's list by default), downloading through `session`.
 */
class MaterialStore(
    val folder: File,
    /** The files the material is made of, from the Rust library. */
    val files: List<ExpectedMaterialFile> = provingMaterialFiles(),
    private val session: OkHttpClient = sharedSession,
) {
    companion object {
        /** Midnight's data provider, where the wallet SDK's prover and the proof server fetch the material. */
        const val defaultSource = "https://srs.midnight.network/"

        /**
         * The client of every store not given one: no cache, as OkHttp keeps none unless asked, and no redirect followed,
         * so a download goes only to the source the app checked (Midnight's provider answers its files directly).
         */
        private val sharedSession: OkHttpClient by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build() }

        private val originsJson = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
        }
        private val originsSerializer = MapSerializer(String.serializer(), MaterialOrigin.serializer())
    }

    private val lock = ReentrantLock()

    init {
        Files.createDirectories(folder.toPath())
    }

    /** The total size of the material, in bytes. */
    val totalSize: ULong get() = files.fold(0uL) { sum, f -> sum + f.size }

    /** Each file, held or not. Reads sizes and the records only; the hashes are checked at each use. */
    fun states(): List<MaterialFileState> {
        val origins = lock.withLock { readOrigins() }
        return files.map { f ->
            val origin = origins[f.name]
            val held = origin?.sha256 == f.sha256 && fileSize(path(f.name)) == f.size
            MaterialFileState(name = f.name, size = f.size, sha256 = f.sha256, what = f.what, held = held, origin = if (held) origin?.url else null)
        }
    }

    /** Whether every file is held. */
    val complete: Boolean get() = states().all { it.held }

    /**
     * Downloads every file not held from `from` (its address ends with or without `/`), one at a time, checking each.
     * `progress` is told the bytes received of those to download, and their total. Returns the names downloaded (none
     * when every file was held). Throws at the first file that fails, naming it; those downloaded before it stay.
     */
    suspend fun download(from: String, progress: (received: ULong, total: ULong) -> Unit = { _, _ -> }): List<String> =
        withContext(Dispatchers.IO) {
            val base = from.trim(::isSpaceOrNewline)
            val scheme = base.substringBefore(':', missingDelimiterValue = "")
            val root = (if (base.endsWith("/")) base else "$base/").toHttpUrlOrNull()
            if (root == null || (scheme != "http" && scheme != "https")) {
                throw WalletError("the proving material's source is not an http or https address: $base")
            }
            val wanted = states().filter { !it.held }
            val total = wanted.fold(0uL) { sum, f -> sum + f.size }
            var done = 0uL
            progress(0uL, total)
            for (file in wanted) {
                val url = root.resolve(file.name) ?: throw WalletError("${file.name}: no address under $base")
                val before = done
                fetch(file, url) { received -> progress(before + minOf(received, file.size), total) }
                done += file.size
                progress(done, total)
            }
            wanted.map { it.name }
        }

    /**
     * The material for the prover: every file read and checked against its hash, then handed to the Rust library's
     * `ProvingMaterial`, which checks each again. A file missing, of another size or with another hash names itself; one
     * with another hash is deleted with its record. The caller closes the material it is given.
     */
    fun material(): ProvingMaterial {
        val given = ArrayList<MaterialFile>()
        for (f in files) {
            val file = path(f.name)
            val bytes = contents(file) ?: throw WalletError("the proving material lacks ${f.name}: download it first")
            if (bytes.size.toULong() != f.size || hex(MessageDigest.getInstance("SHA-256").digest(bytes)) != f.sha256) {
                lock.withLock {
                    file.deleteRecursively()
                    val origins = readOrigins().toMutableMap()
                    origins.remove(f.name)
                    writeOrigins(origins)
                }
                throw WalletError("${f.name} on this device is not the file the ledger expects (its SHA-256 differs): it was deleted, download it again")
            }
            given.add(MaterialFile(name = f.name, bytes = bytes))
        }
        return ProvingMaterial(files = given)
    }

    /** Deletes every file and record of the material. */
    fun remove() {
        lock.withLock {
            val items = folder.listFiles() ?: throw IOException("${folder.path} cannot be listed")
            for (item in items) {
                if (!item.deleteRecursively()) throw IOException("${item.path} could not be deleted")
            }
        }
    }

    // One file.

    /** Downloads `file` from `url` under a temporary name beside its place, checks it, and moves it into place. */
    private suspend fun fetch(file: MaterialFileState, url: HttpUrl, received: (ULong) -> Unit) {
        val target = path(file.name)
        // A name of its own: two downloads of one file do not share it (spec 00105, C4).
        val temporary = File(target.path + ".${UUID.randomUUID()}.download")
        Files.createDirectories(target.absoluteFile.parentFile!!.toPath())
        try {
            val request = Request.Builder().url(url).build()
            val status = try {
                session.newCall(request).send { response ->
                    if (response.code == 200) writeBody(response, temporary, received)
                    response.code
                }
            } catch (e: NotWritten) {
                throw WalletError("${file.name} could not be written on this device")
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw WalletError("the download of ${file.name} failed or was cut short (${e.javaClass.simpleName}): nothing of it was kept")
            }
            if (status == 404) throw WalletError("the source has no ${file.name} (HTTP 404): nothing of it was kept")
            if (status != 200) throw WalletError("the source answered HTTP $status for ${file.name}: nothing of it was kept")
            val size = fileSize(temporary) ?: 0uL
            if (size != file.size) {
                throw WalletError(
                    "${file.name} came as $size bytes, not the ${file.size} the ledger's file has: it was cut short or is another file; " +
                        "nothing of it was kept",
                )
            }
            if (sha256(temporary) != file.sha256) {
                throw WalletError("${file.name} is not the file the ledger expects (its SHA-256 differs): nothing of it was kept")
            }
            lock.withLock {
                target.deleteRecursively()
                Files.move(temporary.toPath(), target.toPath())
                val origins = readOrigins().toMutableMap()
                origins[file.name] = MaterialOrigin(url = url.toString(), size = file.size, sha256 = file.sha256, downloadedAt = isoNow())
                writeOrigins(origins)
            }
        } finally {
            temporary.deleteRecursively()
        }
    }

    // Files.

    private fun path(name: String): File = name.split("/").filter { it.isNotEmpty() }.fold(folder) { parent, part -> File(parent, part) }

    private val originsFile: File get() = File(folder, "origins.json")

    private fun readOrigins(): Map<String, MaterialOrigin> {
        val text = contents(originsFile)?.decodeToString() ?: return emptyMap()
        return try {
            originsJson.decodeFromString(originsSerializer, text)
        } catch (e: IllegalArgumentException) {
            emptyMap()
        }
    }

    /** Writes the records, pretty and with sorted keys; a failure to write is not an error (the file is not held then). */
    private fun writeOrigins(origins: Map<String, MaterialOrigin>) {
        val text = originsJson.encodeToString(JsonElement.serializer(), sortedKeys(originsJson.encodeToJsonElement(originsSerializer, origins)))
        try {
            writeAtomically(originsFile, text.encodeToByteArray())
        } catch (e: IOException) {
            // As the Swift's `try?`: the records stay as they were.
        }
    }

    private fun fileSize(file: File): ULong? = if (file.exists()) file.length().toULong() else null

    /** The bytes of a file; null when it is missing or cannot be read. */
    private fun contents(file: File): ByteArray? {
        if (!file.isFile) return null
        return try {
            file.readBytes()
        } catch (e: IOException) {
            null
        }
    }

    /** The SHA-256 of a file, read a mebibyte at a time. */
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return hex(digest.digest())
    }

    private fun hex(digest: ByteArray): String = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun isoNow(): String = DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(ChronoUnit.SECONDS))
}

/** A failure to write the downloaded bytes on the device (not the network's). */
private class NotWritten : Exception()

/**
 * Writes the answer's body to `file`, telling `received` the bytes so far. A failure to read the body throws the
 * network's `IOException`; a failure to write the file, `NotWritten`.
 */
private fun writeBody(response: Response, file: File, received: (ULong) -> Unit) {
    val input = (response.body ?: throw IOException("an answer with no body")).byteStream()
    val output = try {
        FileOutputStream(file)
    } catch (e: IOException) {
        throw NotWritten()
    }
    try {
        val buffer = ByteArray(1 shl 16)
        var count = 0uL
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            try {
                output.write(buffer, 0, n)
            } catch (e: IOException) {
                throw NotWritten()
            }
            count += n.toULong()
            received(count)
        }
    } finally {
        try {
            output.close()
        } catch (e: IOException) {
            // A file cut short this way fails the size check.
        }
    }
}

/**
 * Sends the call and hands its answer to `read`, both on the I/O dispatcher; the coroutine cancelled, the call is
 * cancelled, which ends a read under way.
 */
private suspend fun <T> Call.send(read: (Response) -> T): T = coroutineScope {
    val call = this@send
    val watch = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) { call.execute().use(read) }
    } finally {
        watch.cancel()
    }
}

/** A JSON value with every object's keys sorted, as Swift's `JSONEncoder` writes with `.sortedKeys`. */
private fun sortedKeys(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.toSortedMap().mapValues { sortedKeys(it.value) })
    is JsonArray -> JsonArray(element.map { sortedKeys(it) })
    else -> element
}

/** Swift's `whitespacesAndNewlines`: Unicode's space, line and paragraph separators, U+0009 to U+000D, and U+0085. */
private fun isSpaceOrNewline(c: Char): Boolean = when (c.category) {
    CharCategory.SPACE_SEPARATOR, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR -> true
    else -> c in '\u0009'..'\u000D' || c == '\u0085'
}
