// The calls vectors (`vectors/calls/`): the layouts of full and short calls, the plans of read sets, the masks a wallet
// downloads, every refusal as JSON, and the HTTP exchanges of the calls, the masks route and every refusal. The JSON
// vectors are computed again here from the Kotlin library and compared whole, then checked against the profile's
// formulas written out in the test, as UmbraDB's `test/private-sync/call-vectors.test.ts` does. Each refusal is
// answered again by a stand-in of the server's route handlers built from the library's refusal functions (the order of
// `resolveHeight`, the name, table and block checks, the body's length), and the answer's status, headers and body are
// compared with the vector's; the wallet's reading of each refusal is checked too.
// Ported from the iOS wallet's `Tests/UmbraClientTests/CallsVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.floor

/** mulberry32 as `plans.json`'s description states it. */
class Mulberry32(seed: Long) {
    private var a: UInt = seed.toUInt()

    fun next(): Double {
        a += 0x6d2b_79f5u
        var t = (a xor (a shr 15)) * (a or 1u)
        t = t xor (t + ((t xor (t shr 7)) * (t or 61u)))
        return (t xor (t shr 14)).toDouble() / 4_294_967_296.0
    }
}

/** A seeded source in the planner's form: a row ⌊next() × rows⌋. */
fun seededSource(seed: Long): RandomSource {
    val generator = Mulberry32(seed)
    return { bound -> floor(generator.next() * bound.toDouble()).toLong() }
}

/** The figures of `ipir-sp-1` as its formulas give them, written here and not taken from the library. */
object ByHand {
    fun request(rows: Long): Long = 36 + 27_648 + (49 * rows + 7) / 8

    fun answer(cols: Long): Long = 36 + 32 + (22 * cols + 7) / 8

    fun perTable(tables: Long): Long = (32 + tables - 1) / tables

    /** [start, end) of each of `counts` requests (or answers) of `size` bytes, end to end in table order. */
    fun ranges(counts: List<Long>, size: Long): List<List<Long>> = (0 until counts.sum()).map { listOf(it * size, (it + 1) * size) }
}

/** The vector manifests the calls vectors are computed from (`vectors/manifest/`). */
fun vectorManifest(module: SyncModule, file: String): Manifest = parseManifest(module, Vectors.text("manifest/$file"))

/** The manifests of the calls vectors, as (file, module). */
val callManifests: List<Pair<String, SyncModule>> = listOf(
    "shielded-mainnet.json" to SyncModule.shielded, "dust-mainnet.json" to SyncModule.dust, "shielded-50-million.json" to SyncModule.shielded,
)

/** The small test profile `tiny` (ring 16, 8 requests a call) of the HTTP exchanges. */
val tiny = Profile(
    name = "tiny", ring = 16, cellBytes = 2, maxRows = 64, maxCells = 1L shl 12, callRequests = 8, headerBytes = 4, keyBytes = 64, queryBits = 9,
    answerBits = 5, answerDigestBytes = 4, maskBits = 10, packingBytes = 1000,
)
val tinyGenesis: String = "9a".repeat(32)

/** A `tiny` manifest, as UmbraDB's `test/private-sync/tables/tiny.ts` writes it, read by the parser. */
fun tinyManifest(module: SyncModule, height: Long, oldest: Long, names: String): Manifest {
    val dust = if (module == SyncModule.dust) {
        ",\"eraFirstHeight\":50,\"parameters\":{\"nightDustRatio\":\"5000000000\",\"generationDecayRate\":\"8267\",\"dustGracePeriodSeconds\":\"10800\"}"
    } else {
        ""
    }
    val text = "{\"format\":1,\"genesis\":\"$tinyGenesis\",\"height\":$height,\"blockHash\":\"${"b1".repeat(32)}\"," +
        "\"blockTime\":\"2026-11-24T12:00:00Z\",\"oldestHeight\":$oldest,\"globalTtl\":3600$dust," +
        "\"profile\":{\"name\":\"tiny\",\"ring\":16,\"cellBytes\":2,\"maxRows\":64,\"maxCells\":4096,\"callRequests\":8},$names}"
    return parseManifest(module, text, profiles = listOf(tiny))
}

fun tinyShielded(height: Long = 100, oldest: Long = 81, entries: Long = 10, tables: Long = 1): Manifest =
    tinyManifest(
        SyncModule.shielded, height = height, oldest = oldest,
        names = "\"commitments\":{\"fileBytes\":36,\"tableBytes\":98,\"entries\":$entries," +
            "\"tables\":$tables,\"rows\":16,\"cols\":64,\"etag\":\"${"c0".repeat(32)}\"}",
    )

fun tinyDust(height: Long = 100, oldest: Long = 81): Manifest =
    tinyManifest(
        SyncModule.dust, height = height, oldest = oldest,
        names = "\"first-coins\":{\"fileBytes\":4,\"tableBytes\":64,\"entries\":10,\"tables\":1," +
            "\"rows\":16,\"cols\":32,\"changed\":[[$height,$height]],\"etag\":\"${"d0".repeat(32)}\"}",
    )

/** `manifest` at another height of a window from `oldest`, as UmbraDB's test `windowOf` makes it. */
fun atHeight(manifest: Manifest, height: Long, oldest: Long): Manifest {
    val names = manifest.names.mapValues { (_, entry) ->
        val changed = entry.changed
        if (changed != null) entry.copy(changed = changed.map { list -> list.map { minOf(it, height) } }) else entry
    }
    return manifest.copy(height = height, oldestHeight = oldest, names = names)
}

/**
 * A stand-in of the server's query and masks route handlers, from the library's refusal functions, for a body of zero
 * bytes or of the stand-in scheme's requests (magic `STNQ`); it answers only what a refusal or the lengths decide.
 */
class RouteStandIn(val state: ServedState) {
    class Answer(val status: Int, val headers: Map<String, String>, val body: JSONValue?)

    private fun refused(r: RouteRefusal): Answer {
        val headers = LinkedHashMap<String, String>()
        headers["content-type"] = "application/json; charset=utf-8"
        headers.putAll(r.headers)
        val body = r.body?.json ?: j("error" to j("code" to j(r.code.rawValue), "message" to j(r.message)))
        return Answer(status = r.status, headers = headers.toMap(), body = body)
    }

    /** The answer to `method path` with `body`. */
    fun answer(method: String, path: String, body: ByteArray): Answer {
        val mark = path.indexOf('?')
        val route = if (mark >= 0) path.substring(0, mark) else path
        val query = if (mark >= 0) path.substring(mark + 1) else ""
        val parameters = HashMap<String, String>()
        for (pair in query.split("&").filter { it.isNotEmpty() }) {
            val parts = pair.split("=", limit = 2).filter { it.isNotEmpty() }
            parameters[parts[0]] = if (parts.size > 1) parts[1] else ""
        }
        val parts = route.split("/").filter { it.isNotEmpty() }
        if ("/${parts[0]}" != state.prefix) throw Failure("$path is not under ${state.prefix}")
        val height = parts[1].toLongOrNull() ?: throw Failure("no height in $path")
        val genesis = parameters["genesis"]
            // The core refuses a request without its required parameter before the route runs.
            ?: return Answer(
                status = 400, headers = mapOf("content-type" to "application/json; charset=utf-8"),
                body = j("error" to j("code" to j("invalid-request"), "message" to j("input/genesis: Invalid input: expected string, received undefined"))),
            )
        val manifest = try {
            resolveHeight(state, height = height, genesis = genesis)
        } catch (error: RouteRefused) {
            return refused(error.refusal)
        }
        val name = parts[3]
        if (!manifest.queryNames.contains(name)) return refused(notFound(state, NotServed.name))
        if (parts[2] == "masks") {
            val t = manifest.tablesOf(name)
            if (parts[4].toLong() >= t.tables) return refused(notFound(state, NotServed.table))
            if (parts[5].toLong() >= t.cols / manifest.profile.ring) return refused(notFound(state, NotServed.block))
            return Answer(status = 200, headers = mapOf("content-type" to octetStream), body = null)
        }
        val counts = parameters["counts"]?.let { text -> unwrap(RouteInput.counts(text)) }
        val split = try {
            manifest.splitCall(name, body = body, counts = counts)
        } catch (error: CallLengthError) {
            return refused(badCall(state, layout = manifest.callLayout(name)))
        } catch (error: CallCountsError) {
            return refused(badCall(state, layout = manifest.callLayout(name)))
        }
        // The stand-in scheme answers only its own requests.
        val size = split.layout.requestBytes.toInt()
        for ((k, requests) in split.tables.withIndex()) {
            if (split.layout.counts[k] <= 0) continue
            for (i in 0 until split.layout.counts[k].toInt()) {
                if (!requests.copyOfRange(i * size, i * size + 4).contentEquals(Bytes.ascii("STNQ"))) return refused(badCall(state))
            }
        }
        return Answer(status = 200, headers = mapOf("content-type" to octetStream), body = null)
    }
}

/** The stand-in scheme of UmbraDB's tests: a request is the magic `STNQ`, the row as a u32 little-endian, then zeros. */
class StandInScheme : RequestScheme<StandInScheme.Request> {
    class Request(override val bytes: ByteArray) : BuiltRequest

    override fun request(setup: SetupInputs, row: Long): Request {
        val length = setup.profile.requestBytes(rows = setup.rows)
        val head = Bytes.ascii("STNQ") + Bytes.littleEndian(row.toULong(), count = 4)
        return Request(bytes = head + ByteArray((length - head.size).toInt()))
    }
}

class CallsVectorTests {
    @Test
    fun testLayouts() {
        val committed = Vectors.json("calls/layouts.json")
        val layouts = unwrap(committed["layouts"]?.array)
        assertEquals(callManifests.size, layouts.size)
        for ((entry, fileAndModule) in layouts.zip(callManifests)) {
            val (file, module) = fileAndModule
            val m = vectorManifest(module, file)
            assertEquals(module.rawValue, entry["module"]?.string)
            assertEquals(file, entry["manifest"]?.string)
            assertEquals(m.height, entry["height"]?.int)
            val names = unwrap(entry["names"]?.array)
            assertEquals(m.queryNames, names.mapNotNull { it["name"]?.string })
            for ((v, name) in names.zip(m.queryNames)) {
                val l = m.callLayout(name)
                fun ranges(layout: CallLayout, answers: Boolean): JSONValue =
                    JSONValue.array(
                        layout.counts.withIndex().flatMap { (k, count) ->
                            (0 until count).map { j(if (answers) layout.answerRange(table = k.toLong(), i = it) else layout.requestRange(table = k.toLong(), i = it)) }
                        },
                    )
                val last = (0 until l.tables).map { if (it == l.tables - 1) 1L else 0L }
                val half = (l.requestsPerTable + 1) / 2
                val firstAndLast = if (l.tables == 1L) listOf(half) else last.withIndex().map { (offset, element) -> if (offset == 0) half else element }
                val shortCalls = listOf(last, firstAndLast).map { counts ->
                    val s = m.callLayout(name, counts = counts)
                    j(
                        "counts" to j(s.countsParameter!!), "requests" to j(s.requests), "bodyBytes" to j(s.bodyBytes),
                        "answerBodyBytes" to j(s.answerBodyBytes), "requestRanges" to ranges(s, answers = false),
                        "answerRanges" to ranges(s, answers = true),
                    )
                }
                val computed = j(
                    "name" to j(name), "tables" to j(l.tables), "requestsPerTable" to j(l.requestsPerTable), "requests" to j(l.requests),
                    "rows" to j(l.rows), "cols" to j(l.cols), "requestBytes" to j(l.requestBytes), "answerBytes" to j(l.answerBytes),
                    "bodyBytes" to j(l.bodyBytes), "answerBodyBytes" to j(l.answerBodyBytes), "requestRanges" to ranges(l, answers = false),
                    "answerRanges" to ranges(l, answers = true), "shortCalls" to JSONValue.array(shortCalls),
                )
                assertSameJSON(computed, v, "$file $name")

                // Read as a client: every figure is the formulas'.
                val named = m.names[name]!!
                val tables = named.tables!!
                val rows = named.rows!!
                val cols = named.cols!!
                val r = ByHand.perTable(tables)
                val request = ByHand.request(rows)
                val answer = ByHand.answer(cols)
                val full = List(tables.toInt()) { r }
                assertEquals(listOf(tables, r, tables * r, rows, cols), listOf(v["tables"], v["requestsPerTable"], v["requests"], v["rows"], v["cols"]).map { it?.int })
                assertEquals(
                    listOf(request, answer, tables * r * request, tables * r * answer),
                    listOf(v["requestBytes"], v["answerBytes"], v["bodyBytes"], v["answerBodyBytes"]).map { it?.int },
                )
                assertEquals(ByHand.ranges(full, request), v["requestRanges"]?.array?.map { ints(it) })
                assertEquals(ByHand.ranges(full, answer), v["answerRanges"]?.array?.map { ints(it) })
                for (short in unwrap(v["shortCalls"]?.array)) {
                    val counts = unwrap(RouteInput.counts(short["counts"]!!.string!!))
                    val sum = counts.sum()
                    assertTrue(counts.size.toLong() == tables && counts.all { it >= 0 && it <= r } && sum > 0)
                    assertEquals(listOf(sum, sum * request, sum * answer), listOf(short["requests"], short["bodyBytes"], short["answerBodyBytes"]).map { it?.int })
                    assertEquals(ByHand.ranges(counts, request), short["requestRanges"]?.array?.map { ints(it) })
                    assertEquals(ByHand.ranges(counts, answer), short["answerRanges"]?.array?.map { ints(it) })
                }
            }
        }
    }

    private class PlanCase(
        val module: SyncModule,
        val file: String,
        val name: String,
        val call: CallChoice,
        val seed: Long?,
        val reads: List<RowRead>,
    )

    @Test
    fun testPlans() {
        val committed = Vectors.json("calls/plans.json")
        val cases = unwrap(committed["cases"]?.array)
        // The cases as UmbraDB's test makes them: per call kind, manifest and name, four read sets; full calls seeded 1, 2, ….
        val expected = mutableListOf<PlanCase>()
        var seed = 1L
        for (call in listOf(CallChoice.full, CallChoice.short)) {
            for ((file, module) in callManifests) {
                val m = vectorManifest(module, file)
                for (name in m.queryNames) {
                    val l = m.callLayout(name)
                    val readSets: List<List<RowRead>> = listOf(
                        emptyList(), listOf(RowRead(table = l.tables - 1, row = l.rows - 1)),
                        (0..l.requestsPerTable).map { RowRead(table = 0, row = 2 * it) },
                        (0 until 2 * l.tables).map { RowRead(table = it % l.tables, row = 100 + it) },
                    )
                    for (reads in readSets) {
                        expected.add(PlanCase(module, file, name, call, if (call == CallChoice.full) seed else null, reads))
                        if (call == CallChoice.full) seed += 1
                    }
                }
            }
        }
        assertEquals(expected.size, cases.size)
        for ((c, e) in cases.zip(expected)) {
            val what = "${e.file} ${e.name} ${e.call.rawValue} ${c["reads"]!!.compactText}"
            assertEquals(e.module.rawValue, c["module"]?.string)
            assertEquals(e.file, c["manifest"]?.string)
            assertEquals(e.name, c["name"]?.string)
            assertEquals(e.call.rawValue, c["call"]?.string)
            assertEquals(e.seed, c["seed"]?.int)
            assertEquals(e.reads.map { listOf(it.table, it.row) }, c["reads"]?.array?.map { ints(it) })
            val m = vectorManifest(e.module, e.file)
            val plans = m.planCalls(e.name, reads = e.reads, call = e.call, random = seededSource(e.seed ?: 0))
            val computed = JSONValue.array(
                plans.map { plan ->
                    fun share(k: Long): List<PlannedRequest> = plan.requests.filter { it.table == k }
                    val members = mutableListOf<Pair<String, JSONValue>>()
                    plan.layout.countsParameter?.let { members.add("counts" to j(it)) }
                    members.add("rows" to JSONValue.array((0 until plan.layout.tables).map { k -> j(share(k).map { it.row }) }))
                    members.add("real" to j((0 until plan.layout.tables).map { k -> share(k).count { it.real } }))
                    JSONValue.`object`(members.toList())
                },
            )
            assertSameJSON(computed, c["calls"]!!, what)

            // The calls planned again from the description's rules alone, without the library's planner.
            val l = m.callLayout(e.name)
            val calls = unwrap(c["calls"]?.array)
            if (e.call == CallChoice.short && e.reads.isEmpty()) assertTrue(calls.isEmpty())
            for (planned in calls) {
                val lengths = planned["rows"]!!.array!!.map { it.array!!.size.toLong() }
                if (e.call == CallChoice.full) {
                    assertEquals(List(l.tables.toInt()) { l.requestsPerTable }, lengths)
                } else {
                    assertEquals(lengths, ints(planned["real"]))
                    assertTrue(lengths.all { it <= l.requestsPerTable } && lengths.any { it > 0 })
                    assertEquals(if (lengths.all { it == l.requestsPerTable }) null else lengths.joinToString(","), planned["counts"]?.string)
                }
                assertTrue(planned["rows"]!!.array!!.flatMap { ints(it) }.all { it >= 0 && it < l.rows })
            }
            val entry = m.names[e.name]!!
            val tables = entry.tables!!
            val rows = entry.rows!!
            val r = ByHand.perTable(entry.tables!!)
            val wanted = List(tables.toInt()) { mutableListOf<Long>() }
            for (read in e.reads) {
                if (!wanted[read.table.toInt()].contains(read.row)) wanted[read.table.toInt()].add(read.row)
            }
            val needed = wanted.maxOfOrNull { (it.size + r - 1) / r } ?: 0L
            val next = Mulberry32(e.seed ?: 0)
            val again = JSONValue.array(
                (0 until (if (e.call == CallChoice.full) maxOf(1L, needed) else needed)).map { index ->
                    val own = wanted.map { it.drop((index * r).toInt()).take(r.toInt()) }
                    val byTable = own.map { list ->
                        if (e.call == CallChoice.full) list + (0 until (r - list.size)).map { floor(next.next() * rows.toDouble()).toLong() } else list
                    }
                    val counts = own.map { it.size.toLong() }
                    val members = mutableListOf<Pair<String, JSONValue>>()
                    if (e.call == CallChoice.short && !counts.all { it == r }) members.add("counts" to j(counts.joinToString(",")))
                    members.add("rows" to JSONValue.array(byTable.map { j(it) }))
                    members.add("real" to j(counts))
                    JSONValue.`object`(members.toList())
                },
            )
            assertSameJSON(again, c["calls"]!!, "$what, planned by hand")
        }
    }

    @Test
    fun testMasks() {
        val committed = Vectors.json("calls/masks.json")
        val masks = unwrap(committed["masks"]?.array)
        assertEquals(callManifests.size, masks.size)
        for ((v, fileAndModule) in masks.zip(callManifests)) {
            val (file, module) = fileAndModule
            val m = vectorManifest(module, file)
            val computed = j(
                "module" to j(module.rawValue), "manifest" to j(file), "height" to j(m.height), "blockBytes" to j(m.profile.blockMasksBytes),
                "sync" to JSONValue.array(m.masksToDownload().map { j(it.route) }),
                "history" to JSONValue.array(if (m.names["nullifiers"] == null) emptyList() else m.nullifierReadMasks().map { j(it.route) }),
            )
            assertSameJSON(computed, v, file)
            val sync = v["sync"]!!.array!!.map { it.string!! }
            val history = v["history"]!!.array!!.map { it.string!! }
            for (route in sync + history) {
                val parts = route.split("/").filter { it.isNotEmpty() }
                assertEquals(m.height, parts[0].toLongOrNull())
                assertEquals("masks", parts[1])
                val entry = unwrap(m.names[parts[2]])
                assertTrue(parts[3].toLong() < entry.tables!!)
                assertTrue(parts[4].toLong() < entry.cols!! / m.profile.ring)
            }
            assertEquals(sync.size, sync.toSet().size)
            assertTrue(history.all { it.split("/").filter { part -> part.isNotEmpty() }[2] == "nullifiers" })
        }
        assertEquals(
            listOf(listOf(3, 1), listOf(5, 0), listOf(76, 23)),
            masks.map { listOf(it["sync"]!!.array!!.size, it["history"]!!.array!!.size) },
        )
    }

    @Test
    fun testRefusals() {
        val committed = Vectors.json("calls/refusals.json")
        val cases = unwrap(committed["cases"]?.array)
        val shielded = vectorManifest(SyncModule.shielded, "shielded-mainnet.json")
        val dust = vectorManifest(SyncModule.dust, "dust-mainnet.json")
        val genesis = shielded.genesis
        assertEquals(
            listOf(
                listOf("503", "not-ready"), listOf("503", "not-ready"), listOf("410", "chain-changed"), listOf("400", "invalid-request"),
                listOf("410", "era-changed"), listOf("410", "height-gone"), listOf("410", "height-gone"), listOf("409", "height-ahead"),
                listOf("400", "bad-call"), listOf("400", "bad-call"), listOf("400", "bad-call"), listOf("400", "bad-call"), listOf("400", "bad-call"),
                listOf("400", "bad-call"), listOf("404", "not-found"), listOf("404", "not-found"), listOf("404", "not-found"),
            ),
            cases.map { listOf(it["status"]!!.int!!.toString(), it["body"]!!["code"]?.string ?: it["body"]!!["error"]!!["code"]!!.string!!) },
        )
        for (c in cases) {
            val what = c["why"]!!.string!!
            val module = unwrap(SyncModule.fromRawValue(c["module"]!!.string!!))
            val window = c["window"]!!
            val manifests: List<Manifest> = if (window.isNull) {
                emptyList()
            } else {
                val oldest = window["oldest"]!!.int!!
                val latest = window["latest"]!!.int!!
                (oldest..latest).map { atHeight(if (module == SyncModule.shielded) shielded else dust, it, oldest = oldest) }
            }
            val state = servedState(
                module = module, genesis = genesis, prefix = if (module == SyncModule.dust) "/dust" else "/shielded", manifests = manifests,
                eraFirstHeight = c["eraFirstHeight"]?.int,
            )
            val request = c["request"]!!
            val answer = RouteStandIn(state = state).answer(
                method = request["method"]!!.string!!, path = request["path"]!!.string!!, body = ByteArray(request["bodyBytes"]!!.int!!.toInt()),
            )
            assertEquals(what, c["status"]!!.int, answer.status.toLong())
            assertSameJSON(JSONValue.`object`(answer.headers.map { it.key to j(it.value) }), c["headers"]!!, "$what: headers")
            assertSameJSON(unwrap(answer.body), c["body"]!!, "$what: body")

            // Each body from the case's window, written here: latest the window's newest (null before the first), manifest
            // that height's route, Retry-After 5 and 2 by default.
            val body = c["body"]!!
            val code = body["code"]?.string
            if (code == null) {
                assertEquals(listOf("error"), body.keys)
                continue
            }
            val latest = if (window.isNull) null else window["latest"]!!.int
            val area = if (module == SyncModule.dust) "dust" else "shielded"
            assertEquals(listOf("code", "message", "latest", "manifest"), body.keys)
            assertEquals(latest, body["latest"]?.int)
            assertEquals(latest?.let { "/$area/$it/manifest" } ?: "/$area/manifest", body["manifest"]?.string)
            val retry = mapOf("not-ready" to "5", "height-ahead" to "2")[code]
            assertEquals(retry, c["headers"]!!["retry-after"]?.string)
            val rule = refusalRule(unwrap(RouteRefusalCode.fromRawValue(code)))
            assertEquals(c["status"]!!.int, rule.status.toLong())
            assertEquals(if (retry == null) null else "retry-after", rule.header)

            // The wallet's reading of the answer.
            val read = RouteAnswerError.read(status = c["status"]!!.int!!.toInt(), retryAfter = retry, body = Bytes.ascii(body.compactText), what = what)
            assertEquals(
                RouteAnswerError.refusal(
                    status = rule.status, code = code, message = body["message"]!!.string!!, latest = latest, manifest = body["manifest"]!!.string!!,
                    retryAfterSeconds = retry?.toDouble(),
                ),
                read,
            )
        }
    }

    /** The tiny windows of the exchanges, as UmbraDB's test makes them. */
    private fun tinyState(which: String): ServedState = when (which) {
        "shielded" -> servedState(
            module = SyncModule.shielded, genesis = tinyGenesis, prefix = "/shielded",
            manifests = (0 until 20).map { tinyShielded(height = 81L + it, oldest = 81) },
        )
        "split" -> servedState(
            module = SyncModule.shielded, genesis = tinyGenesis, prefix = "/shielded",
            manifests = (0 until 20).map { tinyShielded(height = 81L + it, oldest = 81, entries = 10, tables = 2) },
        )
        "dust" -> servedState(
            module = SyncModule.dust, genesis = tinyGenesis, prefix = "/dust", manifests = (0 until 20).map { tinyDust(height = 81L + it, oldest = 81) },
            eraFirstHeight = 95,
        )
        else -> servedState(module = SyncModule.shielded, genesis = tinyGenesis, prefix = "/shielded", manifests = emptyList())
    }

    private class RefusalExchange(val file: String, val state: String, val status: Int, val code: String)

    /** The refusal exchanges: each one's state, and what it shows. */
    private val refusalExchanges = listOf(
        RefusalExchange("not-ready.txt", "none", 503, "not-ready"), RefusalExchange("height-gone.txt", "shielded", 410, "height-gone"),
        RefusalExchange("height-ahead.txt", "shielded", 409, "height-ahead"), RefusalExchange("era-changed.txt", "dust", 410, "era-changed"),
        RefusalExchange("chain-changed.txt", "shielded", 410, "chain-changed"), RefusalExchange("bad-call.txt", "shielded", 400, "bad-call"),
        RefusalExchange("not-found.txt", "shielded", 404, "not-found"),
    )

    @Test
    fun testRefusalExchanges() {
        for (x in refusalExchanges) {
            val file = x.file
            val exchange = Exchange.read(Vectors.text("calls/$file"))
            assertTrue(file, exchange.about.startsWith("TEST PROFILE tiny"))
            val line = exchange.request.head[0].split(" ").filter { it.isNotEmpty() }
            assertEquals(3, line.size)
            assertEquals("HTTP/1.1", line[2])
            if (line[0] == "POST") assertEquals(file, exchange.request.body.size, exchange.request.header("content-length")?.toIntOrNull())
            val answer = RouteStandIn(state = tinyState(x.state)).answer(method = line[0], path = line[1], body = exchange.request.body)
            assertEquals(file, x.status, exchange.response.status)
            assertEquals(file, x.status, answer.status)
            assertEquals(file, "application/json; charset=utf-8", exchange.response.header("content-type"))
            assertEquals(file, answer.headers["retry-after"], exchange.response.header("retry-after"))
            val body = JSON.value(String(exchange.response.body, Charsets.UTF_8))
            assertSameJSON(unwrap(answer.body), body, file)
            assertEquals("$file: the body's text is its compact JSON", String(exchange.response.body, Charsets.UTF_8), body.compactText)
            val read = RouteAnswerError.read(status = x.status, retryAfter = exchange.response.header("retry-after"), body = exchange.response.body, what = file)
            if (x.code == "not-found") {
                assertEquals(
                    RouteAnswerError.server(status = 404, code = "not-found", message = "$file: this module serves no table of that name at this height"), read,
                )
            } else {
                assertEquals(file, x.code, read.refusalCode?.rawValue)
                if (read is RouteAnswerError.refusal) {
                    assertEquals(file, if (x.code == "not-ready") null else 100L, read.latest)
                    assertEquals(
                        file, if (x.code == "not-ready") "/shielded/manifest" else "/${if (x.state == "dust") "dust" else "shielded"}/100/manifest",
                        read.manifest,
                    )
                    assertEquals(file, mapOf("not-ready" to 5.0, "height-ahead" to 2.0)[x.code], read.retryAfterSeconds)
                }
            }
        }
    }

    @Test
    fun testCallExchanges() {
        val manifest = tinyShielded()
        // call.txt: the full call to commitments at 100, row 3 then 7 dummies drawn with mulberry32 seed 1.
        val call = Exchange.read(Vectors.text("calls/call.txt"))
        val l = manifest.callLayout("commitments")
        assertEquals(
            listOf(8L, 86L, 48L, 688L, 384L),
            listOf(l.requests, l.requestBytes, l.answerBytes, call.request.body.size.toLong(), call.response.body.size.toLong()),
        )
        assertEquals("POST /shielded/100/query/commitments?genesis=$tinyGenesis HTTP/1.1", call.request.head[0])
        assertEquals(
            "POST /" + ModuleRoutes.query(SyncModule.shielded, height = 100, name = "commitments", genesis = tinyGenesis) + " HTTP/1.1",
            call.request.head[0],
        )
        assertEquals(200, call.response.status)
        assertEquals(octetStream, call.response.header("content-type"))
        val plan = unwrap(
            manifest.planCalls("commitments", reads = listOf(RowRead(table = 0, row = 3)), call = CallChoice.full, random = seededSource(1)).firstOrNull(),
        )
        assertEquals(3L, plan.requests.map { it.row }.firstOrNull())
        for (i in 0 until 8) {
            val requestRange = l.requestRange(table = 0, i = i.toLong())
            val answerRange = l.answerRange(table = 0, i = i.toLong())
            val request = call.request.body.copyOfRange(requestRange.lowerBound.toInt(), requestRange.upperBound.toInt())
            val answer = call.response.body.copyOfRange(answerRange.lowerBound.toInt(), answerRange.upperBound.toInt())
            assertArrayEquals(Bytes.ascii("STNQ"), request.copyOfRange(0, 4))
            assertEquals("request $i's row", plan.requests[i].row, (request[4].toInt() and 0xff).toLong())
            assertArrayEquals(Bytes.ascii("STNA"), answer.copyOfRange(0, 4))
            assertArrayEquals(Bytes.sha256(request).copyOfRange(0, 4), answer.copyOfRange(4, 8))
        }
        val split = splitAnswers(plan, answer = call.response.body)
        assertEquals(listOf(3L), split.filter { it.real }.map { it.row })

        // short-call.txt and short-call-tables.txt: only their requests, in table order, each answered in turn.
        class ShortCase(val file: String, val m: Manifest, val counts: List<Long>, val rows: List<Pair<Long, Long>>)
        for (case in listOf(
            ShortCase("short-call.txt", manifest, listOf(1L), listOf(0L to 3L)),
            ShortCase("short-call-tables.txt", tinyShielded(entries = 10, tables = 2), listOf(0L, 2L), listOf(1L to 5L, 1L to 2L)),
        )) {
            val file = case.file
            val exchange = Exchange.read(Vectors.text("calls/$file"))
            val s = case.m.callLayout("commitments", counts = case.counts)
            assertTrue(file, exchange.request.head[0].contains("&counts=${case.counts.joinToString(",")} HTTP/1.1"))
            assertEquals(
                "POST /" + ModuleRoutes.query(SyncModule.shielded, height = 100, name = "commitments", genesis = tinyGenesis, counts = s.countsParameter) +
                    " HTTP/1.1",
                exchange.request.head[0],
            )
            assertEquals(file, listOf(s.requests * 86, s.requests * 48), listOf(exchange.request.body.size.toLong(), exchange.response.body.size.toLong()))
            val planned = unwrap(
                case.m.planCalls("commitments", reads = case.rows.map { RowRead(table = it.first, row = it.second) }, call = CallChoice.short).firstOrNull(),
            )
            assertEquals(case.counts, planned.layout.counts)
            for ((i, tableAndRow) in case.rows.withIndex()) {
                val (table, row) = tableAndRow
                val request = exchange.request.body.copyOfRange(i * 86, (i + 1) * 86)
                assertArrayEquals(Bytes.ascii("STNQ"), request.copyOfRange(0, 4))
                assertEquals(row, (request[4].toInt() and 0xff).toLong())
                assertEquals((i * 86L) until ((i + 1) * 86L), s.requestRange(table = table, i = i - (if (table == 0L) 0L else s.counts[0])))
                val answer = exchange.response.body.copyOfRange(i * 48, (i + 1) * 48)
                assertArrayEquals(Bytes.sha256(request).copyOfRange(0, 4), answer.copyOfRange(4, 8))
            }
            assertArrayEquals("$file: the body the stand-in scheme builds", exchange.request.body, assembleCall(planned, scheme = StandInScheme()).body)
        }
    }

    @Test
    fun testMasksExchanges() {
        val whole = Exchange.read(Vectors.text("calls/masks.txt"))
        assertEquals(
            "GET /" + ModuleRoutes.masks(SyncModule.shielded, height = 100, name = "commitments", table = 0, block = 2, genesis = tinyGenesis) + " HTTP/1.1",
            whole.request.head[0],
        )
        val answer = RouteStandIn(state = tinyState("shielded")).answer(
            method = "GET", path = whole.request.head[0].split(" ").filter { it.isNotEmpty() }[1], body = ByteArray(0),
        )
        assertEquals(200, answer.status)
        assertEquals(200, whole.response.status)
        assertEquals(tiny.blockMasksBytes, whole.response.body.size.toLong())
        assertEquals(20, whole.response.body.size)
        assertNull(whole.response.header("etag"))
        assertEquals(octetStream, whole.response.header("content-type"))
        val range = Exchange.read(Vectors.text("calls/masks-range.txt"))
        assertEquals(ModuleRoutes.range(4L until 12L), range.request.header("range"))
        assertEquals(206, range.response.status)
        assertArrayEquals(whole.response.body.copyOfRange(4, 12), range.response.body)
    }

    @Test
    fun testTheFolderHoldsTheVectorsTested() {
        assertEquals(
            listOf(
                "bad-call.txt", "call.txt", "chain-changed.txt", "era-changed.txt", "height-ahead.txt", "height-gone.txt", "layouts.json", "masks-range.txt",
                "masks.json", "masks.txt", "not-found.txt", "not-ready.txt", "plans.json", "refusals.json", "short-call-tables.txt", "short-call.txt",
            ),
            Vectors.files("calls"),
        )
    }
}
