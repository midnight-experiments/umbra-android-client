// The test helpers: where UmbraDB's client vectors are (the system property `umbradb.vectors`, else
// `vendor/umbradb/test/private-sync/vectors/`), reading them as JSON with exact numbers, comparing JSON as `toEqual`
// does (an object's keys in any order), and reading an HTTP exchange in the vectors' text format (`binary-routes.md`,
// "Vectors").
// Ported from the iOS wallet's `Tests/UmbraClientTests/Vectors.swift`.

package umbra.client

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.io.FileNotFoundException

object Vectors {
    /** The vectors folder: the system property `umbradb.vectors` when set, else the copy vendored in this repository. */
    val root: File by lazy {
        System.getProperty("umbradb.vectors")?.let { File(it) } ?: File("../vendor/umbradb/test/private-sync/vectors")
    }

    fun url(path: String): File = File(root, path)

    fun data(path: String): ByteArray = url(path).readBytes()

    fun bytes(path: String): ByteArray = data(path)

    fun text(path: String): String = String(data(path), Charsets.UTF_8)

    fun json(path: String): JSONValue = JSON.value(text(path))

    /** The files of a folder of the vectors, sorted. */
    fun files(folder: String): List<String> = (url(folder).list() ?: throw FileNotFoundException(url(folder).path)).sorted()
}

/** XCTest's `XCTUnwrap`: the value, the test failing when it is null. */
fun <T : Any> unwrap(value: T?, message: String = "a value is missing"): T {
    if (value == null) fail(message)
    return value!!
}

/** XCTest's `XCTAssertThrowsError`: the error `body` throws, the test failing when it throws none. */
inline fun <reified E : Throwable> assertThrowsError(message: String = "an error is expected", body: () -> Unit): E {
    try {
        body()
    } catch (e: Throwable) {
        if (e is E) return e
        throw e
    }
    fail(message)
    throw AssertionError(message)
}

/** A JSON value built in a test. */
fun j(value: Long): JSONValue = JSONValue.number(JSONNumber(value))

fun j(value: Int): JSONValue = JSONValue.number(JSONNumber(value))

fun j(value: String): JSONValue = JSONValue.string(value)

fun j(value: Boolean): JSONValue = JSONValue.bool(value)

@JvmName("jLongs")
fun j(values: List<Long>): JSONValue = JSONValue.array(values.map { j(it) })

@JvmName("jInts")
fun j(values: List<Int>): JSONValue = JSONValue.array(values.map { j(it) })

fun j(range: LongRange): JSONValue = j(listOf(range.lowerBound, range.upperBound))

fun j(range: IntRange): JSONValue = j(listOf(range.lowerBound, range.upperBound))

fun j(vararg members: Pair<String, JSONValue>): JSONValue = JSONValue.`object`(members.toList())

/** Whether two JSON values are equal as `toEqual` compares them: an object's keys in any order. */
fun sameJSON(a: JSONValue, b: JSONValue): Boolean {
    if (a is JSONValue.Object && b is JSONValue.Object) {
        val left = LinkedHashMap<String, JSONValue>().apply { a.value.forEach { put(it.first, it.second) } }
        val right = LinkedHashMap<String, JSONValue>().apply { b.value.forEach { put(it.first, it.second) } }
        return left.size == right.size && left.all { (key, value) -> right[key]?.let { sameJSON(value, it) } ?: false }
    }
    if (a is JSONValue.Array && b is JSONValue.Array) {
        return a.value.size == b.value.size && a.value.indices.all { sameJSON(a.value[it], b.value[it]) }
    }
    return a == b
}

/** Asserts two JSON values are equal as `toEqual` compares them, naming the case. */
fun assertSameJSON(computed: JSONValue, vector: JSONValue, what: String) {
    assertTrue("$what: computed ${computed.compactText}, the vector holds ${vector.compactText}", sameJSON(computed, vector))
}

/** The JSON value of a vector field that is an array of integers. */
fun ints(value: JSONValue?): List<Long> = value?.array?.mapNotNull { it.int } ?: emptyList()

/** One side of an HTTP exchange: its head's lines (request or status line first) and its body. */
class ExchangeSide(val head: List<String>, val body: ByteArray) {
    /** A header's value, its name compared in any case. */
    fun header(name: String): String? =
        head.drop(1).firstOrNull { it.lowercase().startsWith(name.lowercase() + ":") }
            ?.let { trimmingWhitespaces(it.substring(name.length + 1)) }

    /** The status of a response's status line. */
    val status: Int? get() = head.firstOrNull()?.let { it.split(" ").filter { part -> part.isNotEmpty() }[1].toIntOrNull() }
}

/** An HTTP exchange of the vectors: what it shows, the request as a client sends it, and the answer. */
class Exchange(val about: String, val request: ExchangeSide, val response: ExchangeSide) {
    companion object {
        /** Reads a vector file's text, as `test/private-sync/http-vectors.ts` reads it. */
        fun read(text: String): Exchange {
            val lines = ArrayDeque((if (text.endsWith("\n")) text.dropLast(1) else text).split("\n"))
            val first = lines.removeFirstOrNull() ?: ""
            val about = if (first.startsWith("# ")) first.drop(2) else first

            fun side(name: String): ExchangeSide {
                if (lines.isEmpty() || lines.removeFirst() != name) throw Failure("a vector's $name section is missing")
                val head = mutableListOf<String>()
                while (true) {
                    if (lines.isEmpty()) throw Failure("a vector's $name head does not end")
                    val line = lines.removeFirst()
                    if (line.isEmpty()) break
                    head.add(line)
                }
                val bodyLine = lines.removeFirstOrNull() ?: ""
                val parts = bodyLine.split(" ").filter { it.isNotEmpty() }
                val length = parts.getOrNull(1)?.toIntOrNull()
                if (parts.size < 2 || parts[0] != "BODY" || length == null) throw Failure("a vector's $name has no BODY line")
                val isText = parts.size == 3 && parts[2] == "text"
                val written = mutableListOf<String>()
                while (lines.isNotEmpty() && lines.first() != "RESPONSE") written.add(lines.removeFirst())
                val body = if (isText) {
                    val joined = written.joinToString("\n")
                    joined.codePoints().toArray().let { points -> ByteArray(points.size) { points[it].toByte() } }
                } else {
                    Bytes.fromHex(written.joinToString(""))
                }
                if (body.size != length) throw Failure("a vector's $name body is ${body.size} bytes, not $length")
                return ExchangeSide(head.toList(), body)
            }
            val request = side("REQUEST")
            val response = side("RESPONSE")
            return Exchange(about, request, response)
        }
    }
}
