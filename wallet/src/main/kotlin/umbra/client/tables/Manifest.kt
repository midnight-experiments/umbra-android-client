// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The manifest: one JSON document per sync module per height, holding only what a wallet cannot compute; everything
// else follows from it by the rules of `Derive.kt`. Ported from UmbraDB's `src/private-sync/tables/manifest.ts`.
//
// - Described once, as data. `manifestNames` gives each name of each sync module, its fields and its file and table
//   sizes. The parser, the writer and the derivation rules read it.
// - Canonical for given values. The writer gives one writing for one set of values: the keys in a fixed order (the top
//   level, then the names in the module's order, then each name's fields in `NameField` order), compact JSON with no
//   final newline, integers as JSON numbers, hashes, roots and etags as 64 lower-case hex digits, `blockTime` as
//   `YYYY-MM-DDTHH:MM:SSZ`, and the Dust parameters as decimal strings, since they are 64-bit.
// - Strict. The parser refuses an unknown `format` or key, a profile this code does not implement, a missing or
//   mistyped field, a field the name must not have, values that contradict each other, more tables than a call has
//   requests, a file longer than 2^53 − 1 bytes, and a text with a key written twice in one object.
// - A table not served. A name whose table the server stopped serving keeps its file: its entry then has its file's
//   fields only, the table's (`tableFields`) absent together.
//
// The checks that relate one field to another give the TypeScript's messages word for word; a field of the wrong type
// is named with its path and what was expected, in words close to the TypeScript's schema library's.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Manifest.swift`.

package umbra.client

/** The manifest format this code reads and writes. */
const val manifestFormat: Long = 1

/** Entries a chunk of the Dust spend file holds, fixed by the format. */
const val spendChunkEntries: Long = 4096

/**
 * The two sync modules. The raw value is the module's name: its identity in a manifest's checks, in a file's `etag`
 * (`FileEtagContext.module`) and in what the wallet shows and reports. A path or a topic is built from `area`, never
 * from the name.
 */
enum class SyncModule(val rawValue: String) {
    shielded("mod-shielded"),
    dust("mod-dust"),
    ;

    /** The area the module's routes and topic are served under: `/<area>/…` and `<area>.generations`. */
    val area: String
        get() = when (this) {
            shielded -> "shielded"
            dust -> "dust"
        }

    companion object {
        /** Every module, in order (Swift's `allCases`). */
        val allCases: List<SyncModule> get() = enumValues<SyncModule>().toList()

        /** The module of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): SyncModule? = enumValues<SyncModule>().firstOrNull { it.rawValue == rawValue }
    }
}

/** Every field a name may have, in the canonical order. */
enum class NameField(val rawValue: String) {
    fileBytes("fileBytes"),
    chunkEntries("chunkEntries"),
    tableBytes("tableBytes"),
    entries("entries"),
    leaves("leaves"),
    tables("tables"),
    rows("rows"),
    cols("cols"),
    root("root"),
    openRoot("openRoot"),
    changed("changed"),
    etag("etag"),
    ;

    companion object {
        /** Every field, in the canonical order (Swift's `allCases`). */
        val allCases: List<NameField> get() = enumValues<NameField>().toList()

        /** The field of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): NameField? = enumValues<NameField>().firstOrNull { it.rawValue == rawValue }
    }
}

/** When a wallet queries a name's table: at a sync, to spend, or to show where a coin was spent. */
enum class ReadAt(val rawValue: String) {
    sync("sync"),
    spend("spend"),
    history("history"),
    ;

    companion object {
        /** The value of a raw value, or null (Swift's `init?(rawValue:)`). */
        fun fromRawValue(rawValue: String): ReadAt? = enumValues<ReadAt>().firstOrNull { it.rawValue == rawValue }
    }
}

/** The name and field that give a group table's tree size (Swift's `(name:field:)`). */
data class NameTree(val name: String, val field: NameField)

/** What the manifest holds for one name of one sync module, and what its file and table are. Equal by module and name. */
class NameDescription(
    val module: SyncModule,
    val name: String,
    /** Its fields, in the canonical order; each is required (a table's may be absent together). */
    val fields: List<NameField>,
    /** Bytes of one entry of `file/<name>`, when its entries have a fixed size. */
    val fileBytes: Long?,
    /** Entries per chunk, for the Dust spend file (its entries vary in size). */
    val chunkEntries: Long?,
    /** Bytes of one record of `query/<name>`, when the name has a table. */
    val tableBytes: Long?,
    /** For a group table: the name and field that give its tree's size. */
    val tree: NameTree?,
    /** For a name with a table, when a wallet queries it. */
    val readAt: ReadAt?,
    /** What `file/<name>` holds, for the client document. */
    val file: String,
    /** What a record's key is, when the name has a table. */
    val key: String?,
) {
    override fun equals(other: Any?): Boolean = other is NameDescription && module == other.module && name == other.name

    override fun hashCode(): Int = 31 * module.hashCode() + name.hashCode()

    override fun toString(): String = "NameDescription(${module.rawValue} $name)"
}

/** The fields of a name's table: present together, or absent together when the table is not served. */
val tableFields: List<NameField> = listOf(NameField.tableBytes, NameField.tables, NameField.rows, NameField.cols, NameField.changed)

private val recordTable: List<NameField> =
    listOf(NameField.fileBytes, NameField.tableBytes, NameField.entries, NameField.tables, NameField.rows, NameField.cols)
private val groupTable: List<NameField> =
    listOf(NameField.fileBytes, NameField.tableBytes, NameField.tables, NameField.rows, NameField.cols, NameField.root, NameField.openRoot)

/** The names of both sync modules, in each module's canonical order. */
val manifestNameDescriptions: List<NameDescription> = listOf(
    NameDescription(
        module = SyncModule.shielded, name = "commitments", fields = recordTable + NameField.etag, fileBytes = 36, chunkEntries = null, tableBytes = 98,
        tree = null, readAt = ReadAt.sync, file = "One entry per shielded output, in tree order: the ciphertext's point and 4 bytes of element 0",
        key = "The tree position",
    ),
    NameDescription(
        module = SyncModule.shielded, name = "nullifiers", fields = recordTable + NameField.etag, fileBytes = 7, chunkEntries = null, tableBytes = 33,
        tree = null, readAt = ReadAt.history, file = "The first 7 bytes of each shielded nullifier, in chain order",
        key = "The entry's position in `file/nullifiers`",
    ),
    NameDescription(
        module = SyncModule.shielded, name = "paths", fields = groupTable + NameField.etag, fileBytes = 32, chunkEntries = null, tableBytes = 8192,
        tree = NameTree("commitments", NameField.entries), readAt = ReadAt.spend,
        file = "The root of each full group of 256 commitments of the shielded tree", key = "The group, ⌊position / 256⌋",
    ),
    NameDescription(
        module = SyncModule.shielded, name = "date-map", fields = listOf(NameField.entries, NameField.etag), fileBytes = null, chunkEntries = null,
        tableBytes = null, tree = null, readAt = null, file = "The date map: a start time and one pair of positions a day", key = null,
    ),
    NameDescription(
        module = SyncModule.dust, name = "spends", fields = listOf(NameField.chunkEntries, NameField.entries, NameField.etag), fileBytes = null,
        chunkEntries = spendChunkEntries, tableBytes = null, tree = null, readAt = null,
        file = "The Dust spend file: compressed chunks of 4,096 entries (its index is `spends-chunks`)", key = null,
    ),
    NameDescription(
        module = SyncModule.dust, name = "paths",
        fields = listOf(
            NameField.fileBytes, NameField.tableBytes, NameField.leaves, NameField.tables, NameField.rows, NameField.cols, NameField.root,
            NameField.openRoot, NameField.etag,
        ),
        fileBytes = 32, chunkEntries = null, tableBytes = 8192, tree = NameTree("paths", NameField.leaves), readAt = ReadAt.sync,
        file = "The root of each full group of 256 commitments of the Dust commitment tree", key = "The group, ⌊position / 256⌋",
    ),
    NameDescription(
        module = SyncModule.dust, name = "first-coins", fields = recordTable + NameField.changed + NameField.etag, fileBytes = 4, chunkEntries = null,
        tableBytes = 64, tree = null, readAt = ReadAt.sync,
        file = "The first-coins map: 4 bytes per first coin (the start of its owner's Dust public key)",
        key = "The map index (the generation index)",
    ),
    NameDescription(
        module = SyncModule.dust, name = "first-coins-changes", fields = listOf(NameField.fileBytes, NameField.entries, NameField.etag), fileBytes = 8,
        chunkEntries = null, tableBytes = null, tree = null, readAt = null,
        file = "The first-coins change log: each first-coin record changed in place, its index and new spent time", key = null,
    ),
    NameDescription(
        module = SyncModule.dust, name = "generation-paths", fields = groupTable + NameField.changed + NameField.etag, fileBytes = 32,
        chunkEntries = null, tableBytes = 8192, tree = NameTree("first-coins", NameField.entries), readAt = ReadAt.sync,
        file = "The root of each full group of 256 leaves of the generation tree (changed in place)",
        key = "The group of the generation index",
    ),
    NameDescription(
        module = SyncModule.dust, name = "date-map", fields = listOf(NameField.entries, NameField.etag), fileBytes = null, chunkEntries = null,
        tableBytes = null, tree = null, readAt = null, file = "The date map: a start time and one pair of positions a day", key = null,
    ),
)

/** The names of a sync module, in its canonical order. */
fun manifestNames(module: SyncModule): List<NameDescription> = manifestNameDescriptions.filter { it.module == module }

/** The description of a name of a module; throws for a name the module does not have. */
fun describeName(module: SyncModule, name: String): NameDescription =
    manifestNameDescriptions.firstOrNull { it.module == module && it.name == name } ?: throw RangeError("${module.rawValue} has no name $name")

/** The table of a described name (its record size, layout and default chunk), or null for a file alone. */
fun tableOfName(description: NameDescription): NamedTable? =
    if (description.tableBytes == null) null else namedTable(module = description.module, name = description.name)

/** The Dust parameters in force at the height (each a 64-bit unsigned integer; decimal strings in the JSON). */
data class DustParameters(val nightDustRatio: ULong, val generationDecayRate: ULong, val dustGracePeriodSeconds: ULong)

/**
 * What the manifest holds for one name: the fields its description gives, each present, but the table's when the
 * table is not served. Swift's `var`s: change one with `copy(…)`.
 */
data class NameEntry(
    val fileBytes: Long? = null,
    val chunkEntries: Long? = null,
    val tableBytes: Long? = null,
    val entries: Long? = null,
    val leaves: Long? = null,
    val tables: Long? = null,
    val rows: Long? = null,
    val cols: Long? = null,
    val root: String? = null,
    val openRoot: String? = null,
    /**
     * Per table, per served column block (`cols / ring` of them), the last height at which any cell of the block
     * changed.
     */
    val changed: List<List<Long>>? = null,
    val etag: String,
) {
    /** A field's value when it is an integer field. */
    fun int(field: NameField): Long? = when (field) {
        NameField.fileBytes -> fileBytes
        NameField.chunkEntries -> chunkEntries
        NameField.tableBytes -> tableBytes
        NameField.entries -> entries
        NameField.leaves -> leaves
        NameField.tables -> tables
        NameField.rows -> rows
        NameField.cols -> cols
        else -> null
    }

    /** Whether `field` is present. */
    fun has(field: NameField): Boolean = when (field) {
        NameField.root -> root != null
        NameField.openRoot -> openRoot != null
        NameField.changed -> changed != null
        NameField.etag -> true
        else -> int(field) != null
    }
}

/** A sync module's manifest at one height. */
data class Manifest(
    /** The module whose route served it; the JSON does not repeat it. */
    val module: SyncModule,
    val format: Long,
    val genesis: String,
    val height: Long,
    val blockHash: String,
    val blockTime: String,
    val oldestHeight: Long,
    val globalTtl: Long,
    /** Dust only: the first height of the ledger era served. */
    val eraFirstHeight: Long?,
    /** Dust only. */
    val parameters: DustParameters?,
    val profile: Profile,
    /** The names present, by name. */
    val names: Map<String, NameEntry>,
) {
    /** The names present, in the module's order. */
    val presentNames: List<String> get() = manifestNames(module).map { it.name }.filter { names[it] != null }

    /**
     * Whether the manifest serves `name`'s table at its height: the name is present, has a table, and its entry holds
     * the table's fields.
     */
    fun servesTable(name: String): Boolean {
        val entry = names[name] ?: return false
        val description = runCatching { describeName(module, name) }.getOrNull() ?: return false
        return servesTableIn(description, entry)
    }
}

/** A manifest the parser or the writer refuses, with every problem found as `path: problem`. */
class ManifestError(val issues: List<String>) : Exception("invalid manifest: ${issues.joinToString("; ")}") {
    val description: String get() = "invalid manifest: ${issues.joinToString("; ")}"

    override fun toString(): String = description

    override fun equals(other: Any?): Boolean = other is ManifestError && issues == other.issues

    override fun hashCode(): Int = issues.hashCode()
}

/** Whether a name's entry serves its table: its table's fields are all present. */
internal fun servesTableIn(description: NameDescription, entry: NameEntry): Boolean {
    val fields = description.fields.filter { tableFields.contains(it) }
    return fields.isNotEmpty() && fields.all { entry.has(it) }
}

private val profileFields = listOf("name", "ring", "cellBytes", "maxRows", "maxCells", "callRequests")
private val parameterFields = listOf("nightDustRatio", "generationDecayRate", "dustGracePeriodSeconds")

/**
 * Reads the manifest of `module` from its JSON text. Refuses, with a `ManifestError`, anything but a manifest of this
 * format, of one of `profiles`, with exactly its names' fields, and a text with a key written twice in one object.
 */
fun parseManifest(module: SyncModule, text: String, profiles: List<Profile> = listOf(Profile.ipirSp1)): Manifest {
    val parsed = try {
        JSON.parse(text)
    } catch (error: JSONSyntaxError) {
        throw ManifestError(listOf("(manifest): not JSON: ${error.message}"))
    }
    if (parsed.keysWrittenTwice.isNotEmpty()) throw ManifestError(parsed.keysWrittenTwice.map { "$it: written twice in one object" })
    return manifestFromJSON(module, parsed.value, profiles = profiles)
}

/** Reads the manifest of `module` from a JSON value already parsed. */
fun parseManifest(module: SyncModule, json: JSONValue, profiles: List<Profile> = listOf(Profile.ipirSp1)): Manifest =
    manifestFromJSON(module, json, profiles = profiles)

// MARK: - The schema

private class Issues {
    val list = mutableListOf<String>()

    fun add(path: List<String>, message: String) {
        list.add("${if (path.isEmpty()) "(manifest)" else path.joinToString(".")}: $message")
    }
}

private fun kind(value: JSONValue?): String = when (value) {
    null -> "undefined"
    is JSONValue.Null -> "null"
    is JSONValue.Bool -> "boolean"
    is JSONValue.Number -> "number"
    is JSONValue.String -> "string"
    is JSONValue.Array -> "array"
    is JSONValue.Object -> "object"
}

/** The checks of one field's value; each adds its problems to `issues`. */
private sealed class FieldRule {
    object Count : FieldRule()

    object AtLeastOne : FieldRule()

    object Hex : FieldRule()

    object Time : FieldRule()

    class Literal(val expected: Long) : FieldRule()

    object Changed : FieldRule()

    object Text : FieldRule()

    object U64 : FieldRule()

    fun check(value: JSONValue?, path: List<String>, issues: Issues) {
        when (this) {
            Count, AtLeastOne -> {
                val number = value?.number ?: return issues.add(path, "Invalid input: expected number, received ${kind(value)}")
                val int = number.safeInteger ?: return issues.add(path, "Invalid input: expected int, received number")
                val min = if (this == AtLeastOne) 1L else 0L
                if (int < min) issues.add(path, "Too small: expected number to be >=$min")
            }
            is Literal -> {
                if (value?.number?.safeInteger != expected) issues.add(path, "Invalid input: expected $expected")
            }
            Hex -> {
                val s = value?.string ?: return issues.add(path, "Invalid input: expected string, received ${kind(value)}")
                if (!Bytes.isLowerHex(s, bytes = 32)) issues.add(path, "64 lower-case hex digits")
            }
            Time -> {
                val s = value?.string ?: return issues.add(path, "Invalid input: expected string, received ${kind(value)}")
                if (!isTimeText(s)) issues.add(path, "YYYY-MM-DDTHH:MM:SSZ") else if (!isRealTime(s)) issues.add(path, "a real time")
            }
            Text -> {
                if (value?.string == null) issues.add(path, "Invalid input: expected string, received ${kind(value)}")
            }
            U64 -> {
                val s = value?.string ?: return issues.add(path, "Invalid input: expected string, received ${kind(value)}")
                val digits = s.toByteArray(Charsets.UTF_8)
                val decimal = digits.isNotEmpty() && digits.all { it >= '0'.code.toByte() && it <= '9'.code.toByte() } &&
                    (digits.size == 1 || digits[0] != '0'.code.toByte())
                if (!decimal) issues.add(path, "a decimal integer") else if (swiftUInt64(s) == null) issues.add(path, "at most 2^64 − 1")
            }
            Changed -> {
                val lists = value?.array ?: return issues.add(path, "Invalid input: expected array, received ${kind(value)}")
                for ((k, list) in lists.withIndex()) {
                    val heights = list.array
                    if (heights == null) {
                        issues.add(path + k.toString(), "Invalid input: expected array, received ${kind(list)}")
                        continue
                    }
                    for ((b, height) in heights.withIndex()) Count.check(height, path + k.toString() + b.toString(), issues)
                }
            }
        }
    }
}

/** Whether `s` is `YYYY-MM-DDTHH:MM:SSZ`. */
private fun isTimeText(s: String): Boolean {
    val b = s.toByteArray(Charsets.UTF_8)
    val pattern = "dddd-dd-ddTdd:dd:ddZ".toByteArray(Charsets.UTF_8)
    if (b.size != pattern.size) return false
    for (i in b.indices) {
        val c = b[i]
        val p = pattern[i]
        if (p == 'd'.code.toByte()) {
            if (c < '0'.code.toByte() || c > '9'.code.toByte()) return false
        } else if (c != p) {
            return false
        }
    }
    return true
}

/**
 * Whether a `YYYY-MM-DDTHH:MM:SSZ` text names a real time (no 30 February, no hour 24), as `Date.parse` and
 * `toISOString` give it back unchanged.
 */
private fun isRealTime(s: String): Boolean {
    val b = s.toByteArray(Charsets.UTF_8)
    fun number(from: Int, count: Int): Int = (from until from + count).fold(0) { n, i -> n * 10 + (b[i] - '0'.code.toByte()) }
    val year = number(0, 4)
    val month = number(5, 2)
    val day = number(8, 2)
    val hour = number(11, 2)
    val minute = number(14, 2)
    val second = number(17, 2)
    if (month !in 1..12 || hour >= 24 || minute >= 60 || second >= 60) return false
    val leap = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)
    val days = listOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)[month - 1]
    return day in 1..days
}

/** A field of a strict object: its key, its rule, and whether it may be absent. */
private class FieldCheck(val key: String, val rule: FieldRule, val optional: Boolean)

/**
 * The rules of a strict object's fields; an object with a key not among them, or a field that breaks its rule, is
 * refused. Optional fields may be absent.
 */
private fun checkObject(value: JSONValue?, path: List<String>, rules: List<FieldCheck>, issues: Issues) {
    val members = value?.members ?: return issues.add(path, "Invalid input: expected object, received ${kind(value)}")
    for (rule in rules) {
        val field = value[rule.key]
        if (field == null && rule.optional) continue
        rule.rule.check(field, path + rule.key, issues)
    }
    val unknown = members.map { it.first }.filter { key -> rules.none { it.key == key } }
    if (unknown.size == 1) issues.add(path, "Unrecognized key: \"${unknown[0]}\"")
    if (unknown.size > 1) issues.add(path, "Unrecognized keys: ${unknown.joinToString(", ") { "\"$it\"" }}")
}

private fun fieldRule(description: NameDescription, field: NameField): FieldRule = when (field) {
    NameField.fileBytes -> FieldRule.Literal(description.fileBytes!!)
    NameField.chunkEntries -> FieldRule.Literal(description.chunkEntries!!)
    NameField.tableBytes -> FieldRule.Literal(description.tableBytes!!)
    NameField.tables -> FieldRule.AtLeastOne
    NameField.root, NameField.openRoot, NameField.etag -> FieldRule.Hex
    NameField.changed -> FieldRule.Changed
    else -> FieldRule.Count
}

private fun schemaIssues(module: SyncModule, json: JSONValue): List<String> {
    val issues = Issues()
    val members = json.members
    if (members == null) {
        issues.add(emptyList(), "Invalid input: expected object, received ${kind(json)}")
        return issues.list.toList()
    }
    val rules = mutableListOf(
        FieldCheck("format", FieldRule.Literal(manifestFormat), false), FieldCheck("genesis", FieldRule.Hex, false),
        FieldCheck("height", FieldRule.Count, false), FieldCheck("blockHash", FieldRule.Hex, false), FieldCheck("blockTime", FieldRule.Time, false),
        FieldCheck("oldestHeight", FieldRule.Count, false), FieldCheck("globalTtl", FieldRule.Count, false),
    )
    if (module == SyncModule.dust) rules.add(FieldCheck("eraFirstHeight", FieldRule.Count, false))
    for (rule in rules) {
        val field = json[rule.key]
        if (field == null && rule.optional) continue
        rule.rule.check(field, listOf(rule.key), issues)
    }
    checkObject(
        json["profile"], listOf("profile"),
        listOf(FieldCheck("name", FieldRule.Text, false)) + profileFields.drop(1).map { FieldCheck(it, FieldRule.Count, false) }, issues,
    )
    if (module == SyncModule.dust) {
        checkObject(json["parameters"], listOf("parameters"), parameterFields.map { FieldCheck(it, FieldRule.U64, false) }, issues)
    }
    for (d in manifestNames(module)) {
        val entry = json[d.name] ?: continue
        checkObject(entry, listOf(d.name), d.fields.map { FieldCheck(it.rawValue, fieldRule(d, it), tableFields.contains(it)) }, issues)
    }
    val known = mutableListOf("format", "genesis", "height", "blockHash", "blockTime", "oldestHeight", "globalTtl", "profile") +
        manifestNames(module).map { it.name }
    val allKnown = if (module == SyncModule.dust) known + listOf("eraFirstHeight", "parameters") else known
    val unknown = members.map { it.first }.filter { !allKnown.contains(it) }
    if (unknown.size == 1) issues.add(emptyList(), "Unrecognized key: \"${unknown[0]}\"")
    if (unknown.size > 1) issues.add(emptyList(), "Unrecognized keys: ${unknown.joinToString(", ") { "\"$it\"" }}")
    return issues.list.toList()
}

// MARK: - The checks that relate one field to another

private fun entryOf(json: JSONValue, name: String): NameEntry? {
    val e = json[name] ?: return null
    return NameEntry(
        fileBytes = e["fileBytes"]?.int, chunkEntries = e["chunkEntries"]?.int, tableBytes = e["tableBytes"]?.int, entries = e["entries"]?.int,
        leaves = e["leaves"]?.int, tables = e["tables"]?.int, rows = e["rows"]?.int, cols = e["cols"]?.int, root = e["root"]?.string,
        openRoot = e["openRoot"]?.string, changed = e["changed"]?.array?.map { list -> list.array?.mapNotNull { it.int } ?: emptyList() },
        etag = e["etag"]?.string ?: "",
    )
}

private fun treeSizeIn(json: JSONValue, description: NameDescription): Long? {
    val tree = description.tree ?: return null
    return json[tree.name]?.get(tree.field.rawValue)?.int
}

private fun tableProblems(module: SyncModule, json: JSONValue): List<String> {
    val problems = mutableListOf<String>()
    for (d in manifestNames(module)) {
        val e = json[d.name] ?: continue
        val fields = d.fields.filter { tableFields.contains(it) }
        val absent = fields.filter { e[it.rawValue] == null }
        if (absent.isNotEmpty() && absent.size < fields.size) {
            for (f in absent) {
                problems.add(
                    "${d.name}.${f.rawValue}: missing; a table's fields (${fields.joinToString(", ") { it.rawValue }}) are present together or absent together",
                )
            }
        }
    }
    return problems
}

private fun valueProblems(module: SyncModule, json: JSONValue, profile: Profile): List<String> {
    val problems = tableProblems(module, json).toMutableList()
    if (problems.isNotEmpty()) return problems
    val height = json["height"]!!.int!!
    val oldest = json["oldestHeight"]!!.int!!
    if (oldest > height) problems.add("oldestHeight: $oldest is above height $height")
    if (module == SyncModule.dust) {
        val era = json["eraFirstHeight"]?.int
        if (era != null && era > height) problems.add("eraFirstHeight: $era is above height $height")
    }
    for (d in manifestNames(module)) {
        val e = entryOf(json, d.name) ?: continue
        val fileBytes = d.fileBytes ?: continue
        // Every byte of a file is addressed exactly: its length must be a safe integer.
        val entries: Long? = if (d.tree != null) treeSizeIn(json, d)?.let { it / groupLeaves } else e.entries
        if (entries != null) {
            val length = multipliedOrNull(entries, fileBytes)
            if (length == null || length > maxSafeInteger) problems.add("${d.name}: $entries entries of $fileBytes bytes pass 2^53 − 1 bytes")
        }
    }
    for (d in manifestNames(module)) {
        val e = entryOf(json, d.name) ?: continue
        val table = runCatching { tableOfName(d) }.getOrNull() ?: continue
        if (!servesTableIn(d, e)) continue
        val tables = e.tables!!
        val rows = e.rows!!
        val cols = e.cols!!
        // A call sends ⌈callRequests / N⌉ requests to each of the N tables: more tables than requests would leave one
        // without any.
        if (tables > profile.callRequests) {
            problems.add("${d.name}.tables: $tables tables are more than the ${profile.callRequests} requests of a call")
            continue
        }
        val shape = Shape(rows = rows, cols = cols)
        if (!profile.isShape(shape)) {
            problems.add(
                "${d.name}: $rows × $cols is not a table of ${profile.name} (multiples of ${profile.ring}, at most ${profile.maxRows} rows and ${profile.maxCells} cells)",
            )
            continue
        }
        val g = runCatching { profile.recordGeometry(recordBytes = table.recordBytes) }.getOrNull() ?: continue
        val unitCols = g.blocksPerRecord * profile.ring
        if (cols % unitCols != 0L) problems.add("${d.name}.cols: $cols is not whole units of $unitCols columns")
        var records: Long? = e.entries
        if (table.layout == TableLayout.groups) {
            val widest = profile.maxCols(g)
            if (cols > widest) {
                problems.add("${d.name}.cols: $cols columns are more than a group table's $widest ($groupTableMaxBlocks column blocks)")
            }
            val size = treeSizeIn(json, d)
            if (size == null) {
                problems.add("${d.name}: its tree's size is ${d.tree!!.name}.${d.tree.field.rawValue}, which the manifest does not have")
            }
            records = size?.let { (it + groupLeaves - 1) / groupLeaves }
        }
        if (records != null) {
            val inTable0 = runCatching { recordsInTable(entries = records, tables = tables, table = 0) }.getOrNull()
            val need = inTable0?.let { runCatching { profile.colsFor(g, rows = rows, records = it) }.getOrNull() }
            if (need != null && cols < need) {
                problems.add("${d.name}.cols: $cols columns do not hold $records records in $tables tables of $rows rows ($need needed)")
            }
        }
        val changed = e.changed
        if (d.fields.contains(NameField.changed) && changed != null) {
            val blocks = cols / profile.ring
            if (changed.size.toLong() != tables) problems.add("${d.name}.changed: ${changed.size} lists for $tables tables")
            for ((k, heights) in changed.withIndex()) {
                if (heights.size.toLong() != blocks) problems.add("${d.name}.changed[$k]: ${heights.size} heights for $blocks column blocks")
                if (heights.any { it > height }) problems.add("${d.name}.changed[$k]: a height above $height")
            }
        }
    }
    return problems
}

private fun profileProblems(json: JSONValue, profiles: List<Profile>): Pair<Profile?, List<String>> {
    val given = json["profile"]!!
    val name = given["name"]?.string ?: ""
    val profile = profiles.firstOrNull { it.name == name }
        ?: return null to listOf("profile.name: ${JSONValue.string(name).compactText} is not a profile this client implements")
    val values = listOf(
        "ring" to profile.ring, "cellBytes" to profile.cellBytes, "maxRows" to profile.maxRows, "maxCells" to profile.maxCells,
        "callRequests" to profile.callRequests,
    )
    val problems = values.mapNotNull { (field, value) ->
        val got = given[field]!!.int!!
        if (got == value) null else "profile.$field: $got is not $value, the value of ${profile.name}"
    }
    return profile to problems
}

/** Checks a manifest's JSON value and returns it as a `Manifest`; throws a `ManifestError` naming every problem. */
private fun manifestFromJSON(module: SyncModule, json: JSONValue, profiles: List<Profile>): Manifest {
    val issues = schemaIssues(module, json)
    if (issues.isNotEmpty()) throw ManifestError(issues)
    val (profile, profileFound) = profileProblems(json, profiles)
    val problems = profileFound.toMutableList()
    if (profile != null) problems += valueProblems(module, json, profile)
    if (problems.isNotEmpty()) throw ManifestError(problems)
    val names = LinkedHashMap<String, NameEntry>()
    for (d in manifestNames(module)) entryOf(json, d.name)?.let { names[d.name] = it }
    val parameters = if (module == SyncModule.dust) {
        json["parameters"]?.let { p ->
            DustParameters(
                nightDustRatio = swiftUInt64(p["nightDustRatio"]!!.string!!)!!,
                generationDecayRate = swiftUInt64(p["generationDecayRate"]!!.string!!)!!,
                dustGracePeriodSeconds = swiftUInt64(p["dustGracePeriodSeconds"]!!.string!!)!!,
            )
        }
    } else {
        null
    }
    return Manifest(
        module = module, format = json["format"]!!.int!!, genesis = json["genesis"]!!.string!!, height = json["height"]!!.int!!,
        blockHash = json["blockHash"]!!.string!!, blockTime = json["blockTime"]!!.string!!, oldestHeight = json["oldestHeight"]!!.int!!,
        globalTtl = json["globalTtl"]!!.int!!, eraFirstHeight = if (module == SyncModule.dust) json["eraFirstHeight"]!!.int!! else null,
        parameters = parameters, profile = profile!!, names = names.toMap(),
    )
}

// MARK: - The writer

/** The manifest's JSON value with its keys in the canonical order. */
fun manifestJSON(manifest: Manifest): JSONValue {
    val top = mutableListOf<Pair<String, JSONValue>>(
        "format" to JSONValue.number(JSONNumber(manifest.format)), "genesis" to JSONValue.string(manifest.genesis),
        "height" to JSONValue.number(JSONNumber(manifest.height)), "blockHash" to JSONValue.string(manifest.blockHash),
        "blockTime" to JSONValue.string(manifest.blockTime), "oldestHeight" to JSONValue.number(JSONNumber(manifest.oldestHeight)),
        "globalTtl" to JSONValue.number(JSONNumber(manifest.globalTtl)),
    )
    manifest.eraFirstHeight?.let { top.add("eraFirstHeight" to JSONValue.number(JSONNumber(it))) }
    manifest.parameters?.let { p ->
        top.add(
            "parameters" to JSONValue.`object`(
                listOf(
                    "nightDustRatio" to JSONValue.string(p.nightDustRatio.toString()),
                    "generationDecayRate" to JSONValue.string(p.generationDecayRate.toString()),
                    "dustGracePeriodSeconds" to JSONValue.string(p.dustGracePeriodSeconds.toString()),
                ),
            ),
        )
    }
    val profile = manifest.profile
    top.add(
        "profile" to JSONValue.`object`(
            listOf(
                "name" to JSONValue.string(profile.name), "ring" to JSONValue.number(JSONNumber(profile.ring)),
                "cellBytes" to JSONValue.number(JSONNumber(profile.cellBytes)), "maxRows" to JSONValue.number(JSONNumber(profile.maxRows)),
                "maxCells" to JSONValue.number(JSONNumber(profile.maxCells)), "callRequests" to JSONValue.number(JSONNumber(profile.callRequests)),
            ),
        ),
    )
    for (name in manifestNames(manifest.module).map { it.name }) {
        val entry = manifest.names[name] ?: continue
        val fields = mutableListOf<Pair<String, JSONValue>>()
        for (field in NameField.allCases) {
            when (field) {
                NameField.root -> entry.root?.let { fields.add(field.rawValue to JSONValue.string(it)) }
                NameField.openRoot -> entry.openRoot?.let { fields.add(field.rawValue to JSONValue.string(it)) }
                NameField.etag -> fields.add(field.rawValue to JSONValue.string(entry.etag))
                NameField.changed -> entry.changed?.let { lists ->
                    fields.add(field.rawValue to JSONValue.array(lists.map { list -> JSONValue.array(list.map { JSONValue.number(JSONNumber(it)) }) }))
                }
                else -> entry.int(field)?.let { fields.add(field.rawValue to JSONValue.number(JSONNumber(it))) }
            }
        }
        top.add(name to JSONValue.`object`(fields.toList()))
    }
    return JSONValue.`object`(top.toList())
}

/**
 * The manifest's canonical bytes as text: compact JSON, keys in the canonical order, no final newline. Throws a
 * `ManifestError` for a manifest the parser would refuse.
 */
fun writeManifest(manifest: Manifest, profiles: List<Profile> = listOf(Profile.ipirSp1)): String {
    val json = manifestJSON(manifest)
    manifestFromJSON(manifest.module, json, profiles = profiles)
    return json.compactText
}
