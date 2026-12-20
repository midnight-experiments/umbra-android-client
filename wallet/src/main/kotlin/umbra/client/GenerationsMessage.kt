// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The `generations` topic's message, one schema for both sync modules (`docs/private-sync/common/generations-topic.md`):
// a generation's height, and per name of a file a wallet keeps current the bytes that height added to it, as lower-case
// hex in the form the file's document gives. Ported from UmbraDB's `src/private-sync/tables/module/topic.ts` (the
// schema a wallet reads; following the topic is the wallet's).
// Ported from the iOS wallet's `Sources/UmbraClient/GenerationsMessage.swift`.

package umbra.client

/** The topic each sync module declares, served as `<area>.generations`. */
const val generationsTopic: String = "generations"

/** One entry of a generations message: a name and the bytes the height added to its file (Swift's `(name:bytes:)`). */
data class GenerationsEntry(val name: String, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is GenerationsEntry && name == other.name && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * name.hashCode() + bytes.contentHashCode()

    override fun toString(): String = "GenerationsEntry(name=$name, bytes=${Bytes.hex(bytes)})"
}

/** The message of one generation. */
data class GenerationsMessage(
    /** The height whose generation was published. */
    val height: Long,
    /** Per name, in the order written, the bytes the height added to its file; empty when it added none. */
    val entries: List<GenerationsEntry>,
) {
    /** The bytes a name gained, null when the message does not name it. */
    fun added(name: String): ByteArray? = entries.firstOrNull { it.name == name }?.bytes

    /** The message as a module writes it. */
    val json: JSONValue
        get() = JSONValue.`object`(
            listOf(
                "height" to JSONValue.number(JSONNumber(height)),
                "entries" to JSONValue.`object`(entries.map { it.name to JSONValue.string(Bytes.hex(it.bytes)) }),
            ),
        )

    companion object {
        /** The topic a module's messages are served on, named by its area: `shielded.generations`, `dust.generations`. */
        fun topic(module: SyncModule): String = "${module.area}.$generationsTopic"

        /**
         * Reads a message as the topic's schema gives it: an object of exactly `height` (an integer from 0) and `entries`
         * (names of 1 to 64 lower-case letters, digits and hyphens, starting with a letter or digit, each lower-case hex of
         * whole bytes). Throws a `RangeError` naming what is not.
         */
        fun decode(json: JSONValue): GenerationsMessage {
            val members = json.members ?: throw RangeError("a generations message is an object")
            val unknown = members.map { it.first }.firstOrNull { it != "height" && it != "entries" }
            if (unknown != null) throw RangeError("a generations message has no field $unknown")
            val height = json["height"]?.int
            if (height == null || height < 0) throw RangeError("a generations message's height is an integer from 0")
            val named = json["entries"]?.members ?: throw RangeError("a generations message's entries are an object")
            val entries = mutableListOf<GenerationsEntry>()
            for ((name, value) in named) {
                val letters = name.toByteArray(Charsets.UTF_8)
                fun allowed(c: Byte): Boolean = (c >= 'a'.code.toByte() && c <= 'z'.code.toByte()) || (c >= '0'.code.toByte() && c <= '9'.code.toByte())
                if (letters.size !in 1..64 || !allowed(letters[0]) || !letters.all { allowed(it) || it == '-'.code.toByte() }) {
                    throw RangeError("$name is not a name of a file")
                }
                val hex = value.string
                if (hex == null || hex.toByteArray(Charsets.UTF_8).size % 2 != 0 ||
                    !Bytes.isLowerHex(hex, bytes = hex.toByteArray(Charsets.UTF_8).size / 2)
                ) {
                    throw RangeError("entries.$name is lower-case hex of whole bytes")
                }
                entries.add(GenerationsEntry(name, Bytes.fromHex(hex)))
            }
            return GenerationsMessage(height = height, entries = entries.toList())
        }
    }
}
