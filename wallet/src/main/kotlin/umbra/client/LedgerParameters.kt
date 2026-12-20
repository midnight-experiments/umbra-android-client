// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 only (see NOTICE): the repository's MIT option does not cover this file.
// The answer of the ledger parameters route, `GET /chain/parameters[?height=…]`
// (`docs/private-sync/common/parameters.md`): the parameters in force after a block. A wallet reads how long its paths
// stay valid (`shieldedRootTtl`, the Dust grace period) and the parameters it prices a transaction with. Integers are
// decimal digits in a string, the fee prices JSON numbers, `parameters` `0x` and lowercase hex of the ledger's tagged
// serialization, which only the ledger reads.
// Ported from the iOS wallet's `Sources/UmbraClient/LedgerParameters.swift`.

package umbra.client

/**
 * The fee prices, as the ledger package gives them (each a fixed-point number of the ledger, as a double). Equal as
 * Swift's doubles are: by `==` (0.0 equals −0.0).
 */
data class FeePrices(
    val overallPrice: Double,
    val readFactor: Double,
    val computeFactor: Double,
    val blockUsageFactor: Double,
    val writeFactor: Double,
) {
    private val values: List<Double> get() = listOf(overallPrice, readFactor, computeFactor, blockUsageFactor, writeFactor)

    override fun equals(other: Any?): Boolean =
        other is FeePrices && values.indices.all { values[it] == other.values[it] }

    override fun hashCode(): Int = values.map { if (it == 0.0) 0.0 else it }.hashCode()
}

/** The parameters route's answer. Equal by value, its bytes compared. */
data class LedgerParametersAnswer(
    /** The block the parameters are in force after. */
    val height: ULong,
    /** The ledger parameter `global_ttl`, in seconds. */
    val globalTtl: ULong,
    /**
     * How long a shielded path's root stays accepted after its block, in seconds: 3,600 under ledger 8, `global_ttl`
     * from ledger 9 on.
     */
    val shieldedRootTtl: ULong,
    /** The Dust parameters. */
    val dust: DustParameters,
    val feePrices: FeePrices,
    /** The whole parameters, the ledger's tagged serialization. */
    val parameters: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is LedgerParametersAnswer && height == other.height && globalTtl == other.globalTtl && shieldedRootTtl == other.shieldedRootTtl &&
            dust == other.dust && feePrices == other.feePrices && parameters.contentEquals(other.parameters)

    override fun hashCode(): Int =
        listOf(height.hashCode(), globalTtl.hashCode(), shieldedRootTtl.hashCode(), dust.hashCode(), feePrices.hashCode(), parameters.contentHashCode())
            .hashCode()

    override fun toString(): String =
        "LedgerParametersAnswer(height=$height, globalTtl=$globalTtl, shieldedRootTtl=$shieldedRootTtl, dust=$dust, feePrices=$feePrices, " +
            "parameters=${parameters.size} bytes)"

    /** The tag the serialization starts with: `midnight:ledger-parameters[v8]` under ledger 9, `[v5]` under ledger 8. */
    val parametersTag: String?
        get() {
            val prefix = Bytes.ascii("midnight:ledger-parameters[")
            if (parameters.size < prefix.size || !parameters.copyOfRange(0, prefix.size).contentEquals(prefix)) return null
            val close = parameters.indexOf(']'.code.toByte())
            if (close < 0 || close + 1 >= parameters.size || parameters[close + 1] != ':'.code.toByte()) return null
            return String(parameters, 0, close + 1, Charsets.UTF_8)
        }

    /** The answer as the route writes it. */
    val json: JSONValue
        get() = JSONValue.`object`(
            listOf(
                "height" to JSONValue.string(height.toString()), "globalTtl" to JSONValue.string(globalTtl.toString()),
                "shieldedRootTtl" to JSONValue.string(shieldedRootTtl.toString()),
                "dust" to JSONValue.`object`(
                    listOf(
                        "nightDustRatio" to JSONValue.string(dust.nightDustRatio.toString()),
                        "generationDecayRate" to JSONValue.string(dust.generationDecayRate.toString()),
                        "dustGracePeriodSeconds" to JSONValue.string(dust.dustGracePeriodSeconds.toString()),
                    ),
                ),
                "feePrices" to JSONValue.`object`(
                    listOf(
                        "overallPrice" to JSONValue.number(JSONNumber(feePrices.overallPrice)),
                        "readFactor" to JSONValue.number(JSONNumber(feePrices.readFactor)),
                        "computeFactor" to JSONValue.number(JSONNumber(feePrices.computeFactor)),
                        "blockUsageFactor" to JSONValue.number(JSONNumber(feePrices.blockUsageFactor)),
                        "writeFactor" to JSONValue.number(JSONNumber(feePrices.writeFactor)),
                    ),
                ),
                "parameters" to JSONValue.string("0x" + Bytes.hex(parameters)),
            ),
        )

    companion object {
        /** Reads the route's JSON answer; throws a `RangeError` naming the first field that is not as the document gives it. */
        fun decode(json: JSONValue): LedgerParametersAnswer {
            fun integer(value: JSONValue?, what: String): ULong {
                val text = value?.string
                val number = text?.let { swiftUInt64(it) }
                if (number == null || number.toString() != text) throw RangeError("$what is an integer as decimal digits in a string")
                return number
            }
            fun price(name: String): Double {
                val value = json["feePrices"]?.get(name)?.double
                if (value == null || !value.isFinite()) throw RangeError("feePrices.$name is a number")
                return value
            }
            val hex = json["parameters"]?.string
            if (hex == null || !hex.startsWith("0x") || !hex.substring(2).toByteArray(Charsets.UTF_8).all { (it >= '0'.code.toByte() && it <= '9'.code.toByte()) || (it >= 'a'.code.toByte() && it <= 'f'.code.toByte()) }) {
                throw RangeError("parameters is 0x and lowercase hexadecimal")
            }
            val dust = json["dust"]
            return LedgerParametersAnswer(
                height = integer(json["height"], "height"), globalTtl = integer(json["globalTtl"], "globalTtl"),
                shieldedRootTtl = integer(json["shieldedRootTtl"], "shieldedRootTtl"),
                dust = DustParameters(
                    nightDustRatio = integer(dust?.get("nightDustRatio"), "dust.nightDustRatio"),
                    generationDecayRate = integer(dust?.get("generationDecayRate"), "dust.generationDecayRate"),
                    dustGracePeriodSeconds = integer(dust?.get("dustGracePeriodSeconds"), "dust.dustGracePeriodSeconds"),
                ),
                feePrices = FeePrices(
                    overallPrice = price("overallPrice"), readFactor = price("readFactor"), computeFactor = price("computeFactor"),
                    blockUsageFactor = price("blockUsageFactor"), writeFactor = price("writeFactor"),
                ),
                parameters = Bytes.fromHex(hex.substring(2)),
            )
        }
    }
}
