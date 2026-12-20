// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// What changed since a wallet's copy: from the manifest it read last and the one it reads now, what it downloads
// again. It depends on the two manifests alone, never on which records are the wallet's. Ported from UmbraDB's
// `src/private-sync/tables/changes.ts`.
//
// - Files. From the count it holds to `entries` (a group-roots file: to the full groups). The Dust spend file from the
//   start of the chunk holding its next entry. The date map whole when its `etag` changed. `generation-paths`, whose
//   roots change in place, also gives back the roots of each changed unit.
// - Masks of a table whose records are appended (`commitments`, both `paths`): per table, the blocks holding the
//   records that changed; for a group table, the halves of the groups holding the new leaves.
// - Masks of a table that carries `changed` (`first-coins`, `generation-paths`): the blocks whose `changed` is above the
//   copy's height.
// - Every block new to the wallet, in every table it keeps masks of.
// - No masks of `nullifiers`, whatever changed in it.
// - Everything of a name again when its `rows`, `tables` or the profile changed, or when it serves fewer blocks than
//   the copy did, and everything of the module when `genesis` changed, or, for Dust, `eraFirstHeight`.
// Ported from the iOS wallet's `Sources/UmbraClient/Tables/Changes.swift`.

package umbra.client

/** What a wallet reads of `file/<name>`; it reads with `If-Match` the name's `etag`. */
sealed class FileRead {
    /** Entries [first, end) of a file of fixed-size entries, and the same as bytes. */
    data class entries(val entries: List<LongRange>, val bytes: List<LongRange>, val ifMatch: String) : FileRead()

    /**
     * The Dust spend file from entry `from`: index entry `chunk` (bytes `indexBytes` of `spends-chunks`) gives where
     * that chunk starts in `spends`; the wallet reads from there to the end and skips `skip` entries of the chunk.
     */
    data class chunks(val from: Long, val chunk: Long, val indexBytes: LongRange, val skip: Long, val ifMatch: String) : FileRead()

    /** The whole file. */
    data class whole(val ifMatch: String) : FileRead()
}

/** Why a name is read again. */
enum class ChangeReason(val rawValue: String) {
    /** The copy did not have it, or the module restarted. */
    new("new"),

    /** Its rows, tables or profile changed. */
    rebuilt("rebuilt"),

    /** Anything else. */
    updated("updated"),
}

/** What a wallet reads again of one name. */
data class NameChanges(
    val name: String,
    val why: ChangeReason,
    /** What to read of its file; null when nothing. */
    val file: FileRead?,
    /** The masks to download at the new height. */
    val masks: List<MaskPart>,
)

/** Why every name is read again from the start. */
enum class Restart(val rawValue: String) {
    genesis("genesis"),
    era("era"),
}

/** What changed since a wallet's copy. */
data class Changes(
    /** Why every name is read again from the start: a new genesis, or a new ledger era (Dust). */
    val restart: Restart?,
    /** The copy's names the wallet drops: those gone from the manifest, or all of them at a restart. */
    val dropped: List<String>,
    /** The names with something to read, and every new name, in the module's order. */
    val names: List<NameChanges>,
)

/** Ranges sorted and joined where they touch or overlap; empty ones left out. */
private fun merged(ranges: List<LongRange>): List<LongRange> {
    val out = mutableListOf<LongRange>()
    for (r in ranges.filter { !it.isEmpty() }.sortedBy { it.lowerBound }) {
        val last = out.lastOrNull()
        if (last != null && r.lowerBound <= last.upperBound) {
            out[out.size - 1] = last.lowerBound until maxOf(last.upperBound, r.upperBound)
        } else {
            out.add(r)
        }
    }
    return out.toList()
}

private fun entriesRead(description: NameDescription, ranges: List<LongRange>, ifMatch: String): FileRead? {
    val entries = merged(ranges)
    if (entries.isEmpty()) return null
    val size = description.fileBytes!!
    return FileRead.entries(entries = entries, bytes = entries.map { (it.lowerBound * size) until (it.upperBound * size) }, ifMatch = ifMatch)
}

private fun grown(name: String, what: String, before: Long, after: Long): Boolean {
    if (after < before) throw RangeError("$name: $what went from $before to $after with neither a new genesis nor a new era")
    return after > before
}

/** The read of a name's file from entry `from` (0 for a name read whole), or null when there is nothing new. */
private fun fileFrom(now: Manifest, description: NameDescription, from: Long, extra: List<LongRange> = emptyList()): FileRead? {
    val entry = now.names[description.name]!!
    if (description.chunkEntries != null) {
        if (entry.entries!! <= from) return null
        val spend = now.spendEntry(from)
        return FileRead.chunks(from = from, chunk = spend.chunk, indexBytes = spend.indexBytes, skip = spend.skip, ifMatch = entry.etag)
    }
    if (description.fileBytes == null) return FileRead.whole(ifMatch = entry.etag)
    val end = now.fileEntries(description.name)
    return entriesRead(description, listOf(from until maxOf(from, end)) + extra, entry.etag)
}

/** Whether a wallet keeps the masks of a name's table at a sync. */
private fun syncedMasks(manifest: Manifest, description: NameDescription): Boolean =
    description.tableBytes != null && description.readAt != ReadAt.history && manifest.servesTable(description.name)

/** Everything of a name: its file from the start and every mask it keeps at a sync. */
private fun everything(now: Manifest, description: NameDescription): NameChanges {
    val file = fileFrom(now, description, 0)
    val masks = if (syncedMasks(now, description)) now.masksOf(description.name) else emptyList()
    return NameChanges(name = description.name, why = ChangeReason.new, file = file, masks = masks)
}

/** Per table, the blocks holding the records of keys [first, end). */
private fun blocksOfKeys(now: Manifest, name: String, keys: LongRange): List<MaskPart> {
    val t = now.tablesOf(name)
    val s = t.geometry.blocksPerRecord
    val parts = mutableListOf<MaskPart>()
    for (k in 0 until t.tables) {
        val l0 = recordsInTable(entries = keys.lowerBound, tables = t.tables, table = k)
        val l1 = recordsInTable(entries = keys.upperBound, tables = t.tables, table = k)
        if (l1 <= l0) continue
        for (u in (l0 / t.recordsPerBlock)..((l1 - 1) / t.recordsPerBlock)) {
            for (b in (u * s) until (u * s + s)) {
                parts.add(MaskPart(name = name, table = k, block = b, route = maskRoute(height = now.height, name = name, table = k, block = b)))
            }
        }
    }
    return parts.toList()
}

/** Per table, the blocks a wallet downloads now and held no mask of in the copy. */
private fun blocksNewToWallet(copy: Manifest, now: Manifest, name: String): List<MaskPart> {
    val b0 = copy.blocksToDownload(name)
    val b1 = now.blocksToDownload(name)
    val parts = mutableListOf<MaskPart>()
    for (k in 0 until now.tablesOf(name).tables) {
        if (b0 >= b1) continue
        for (b in b0 until b1) parts.add(MaskPart(name = name, table = k, block = b, route = maskRoute(height = now.height, name = name, table = k, block = b)))
    }
    return parts.toList()
}

/** The parts of both lists, each once (the later one kept), by table and then block. */
private fun joined(a: List<MaskPart>, b: List<MaskPart>): List<MaskPart> {
    val byKey = HashMap<String, MaskPart>()
    for (part in a + b) byKey["${part.table}/${part.block}"] = part
    return byKey.values.sortedWith(compareBy<MaskPart> { it.table }.thenBy { it.block })
}

/** The blocks a wallet downloads whose `changed` is above the copy's height. */
private fun changedBlocks(copy: Manifest, now: Manifest, name: String): List<MaskPart> {
    val changed = now.names[name]!!.changed!!
    return now.masksOf(name).filter { changed[it.table.toInt()][it.block.toInt()] > copy.height }
}

/**
 * For a group table carrying `changed`, the file entries of every changed unit, across all tables, cut at the full
 * groups.
 */
private fun changedRoots(copy: Manifest, now: Manifest, name: String): List<LongRange> {
    val t = now.tablesOf(name)
    val units = mutableListOf<Long>()
    for (part in changedBlocks(copy, now, name)) {
        val unit = part.block / t.geometry.blocksPerRecord
        if (!units.contains(unit)) units.add(unit)
    }
    val full = fullGroups(treeSize = now.treeSize(name))
    val span = t.recordsPerBlock * t.tables
    return units.map { u -> (u * span) until maxOf(u * span, minOf((u + 1) * span, full)) }
}

private fun since(copy: Manifest, now: Manifest, description: NameDescription): NameChanges? {
    val name = description.name
    val old = copy.names[name]!!
    val entry = now.names[name]!!
    val hasChanged = description.fields.contains(NameField.changed)
    val file: FileRead?
    if (description.tree != null) {
        val before = fullGroups(treeSize = copy.treeSize(name))
        grown(name, "the tree's size", copy.treeSize(name), now.treeSize(name))
        file = fileFrom(now, description, before, if (hasChanged) changedRoots(copy, now, name) else emptyList())
    } else if (description.fileBytes == null && description.chunkEntries == null) {
        file = if (entry.etag == old.etag) null else FileRead.whole(ifMatch = entry.etag)
    } else {
        val before = copy.fileEntries(name)
        grown(name, "entries", before, now.fileEntries(name))
        file = fileFrom(now, description, before)
    }
    var why = ChangeReason.updated
    var masks: List<MaskPart> = emptyList()
    if (syncedMasks(now, description) && !syncedMasks(copy, description)) {
        // The copy's table was not served: the wallet keeps no mask of it.
        why = ChangeReason.rebuilt
        masks = now.masksOf(name)
    } else if (syncedMasks(now, description)) {
        val t0 = copy.tablesOf(name)
        val t1 = now.tablesOf(name)
        val narrower = now.blocksToDownload(name) < copy.blocksToDownload(name)
        if (t0.rows != t1.rows || t0.tables != t1.tables || copy.profile.name != now.profile.name || narrower) {
            why = ChangeReason.rebuilt
            masks = now.masksOf(name)
        } else {
            var changed: List<MaskPart> = emptyList()
            if (hasChanged) {
                changed = changedBlocks(copy, now, name)
            } else if (description.tree != null) {
                changed = now.blocksOfLeaves(name, copy.treeSize(name) until now.treeSize(name))
            } else if (entry.entries!! > old.entries!!) {
                changed = blocksOfKeys(now, name, old.entries until entry.entries)
            }
            masks = joined(changed, blocksNewToWallet(copy, now, name))
        }
    }
    if (file == null && masks.isEmpty()) return null
    return NameChanges(name = name, why = why, file = file, masks = masks)
}

/**
 * What a wallet whose copy is the manifest `copy` reads again now that the module serves `now`. Throws when the two
 * are of different modules, when `now` is older on the same chain, or when a count went down without a new genesis
 * or era.
 */
fun changesSince(copy: Manifest, now: Manifest): Changes {
    if (copy.module != now.module) throw RangeError("a ${copy.module.rawValue} copy and a ${now.module.rawValue} manifest")
    if (copy.genesis == now.genesis && now.height < copy.height) {
        throw RangeError("the manifest at ${now.height} is older than the copy at ${copy.height}")
    }
    val restart: Restart? = if (copy.genesis != now.genesis) {
        Restart.genesis
    } else if (now.module == SyncModule.dust && copy.eraFirstHeight != now.eraFirstHeight) {
        Restart.era
    } else {
        null
    }
    val dropped = copy.presentNames.filter { restart != null || now.names[it] == null }
    val names = mutableListOf<NameChanges>()
    for (description in manifestNames(now.module)) {
        if (now.names[description.name] == null) continue
        val kept = restart == null && copy.names[description.name] != null
        val change = if (kept) since(copy, now, description) else everything(now, description)
        if (change != null) names.add(change)
    }
    return Changes(restart = restart, dropped = dropped, names = names.toList())
}
