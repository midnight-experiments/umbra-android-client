// The parameters vector (`vectors/parameters/parameters.json`): the parameters route's answer at real heights of
// Mainnet, Preview and Preprod, under ledger 9 and ledger 8. Each answer is read into the wallet's types (integers as
// ULong, never a double) and written back to the same JSON; the networks and ledgers are the ones listed; a ledger 8
// height answers `shieldedRootTtl` 3,600 and a ledger 9 one `globalTtl`; the serialization's tag is the ledger's.
// The values of `parameters` itself are read by the ledger: that check is phase 3's (the plan lists it under 2.4).
// Ported from the iOS wallet's `Tests/UmbraClientTests/ParametersVectorTests.swift`.

package umbra.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.junit.Test

class ParametersVectorTests {
    @Test
    fun testAnswers() {
        val v = Vectors.json("parameters/parameters.json")
        val answers = unwrap(v["answers"]?.array)
        assertEquals(
            listOf("mainnet v9", "preview v9", "preprod v9", "preprod v9", "preprod v8"),
            answers.map { "${it["network"]!!.string!!} ${it["ledger"]!!.string!!}" },
        )
        for (entry in answers) {
            val what = "${entry["network"]!!.string!!} ${entry["answer"]!!["height"]!!.string!!}"
            val json = unwrap(entry["answer"])
            val answer = LedgerParametersAnswer.decode(json)
            assertSameJSON(answer.json, json, "$what: read and written back")
            assertEquals(what, listOf("height", "globalTtl", "shieldedRootTtl", "dust", "feePrices", "parameters"), json.keys)
            val ledger = entry["ledger"]!!.string!!
            // shieldedRootTtl: 3,600 at a ledger 8 height, global_ttl from ledger 9 on.
            assertEquals(what, if (ledger == "v8") 3600uL else answer.globalTtl, answer.shieldedRootTtl)
            assertEquals(what, if (ledger == "v8") "midnight:ledger-parameters[v5]" else "midnight:ledger-parameters[v8]", answer.parametersTag)
            // The fee prices' factors average 1 (`parameters.md`, "The values").
            val factors = listOf(answer.feePrices.readFactor, answer.feePrices.computeFactor, answer.feePrices.blockUsageFactor, answer.feePrices.writeFactor)
            assertEquals(what, 1.0, factors.sum() / 4, 1e-9)
        }
        val v8 = LedgerParametersAnswer.decode(unwrap(answers.firstOrNull { it["ledger"]?.string == "v8" }?.get("answer")))
        assertEquals(listOf(1_209_600uL, 3600uL), listOf(v8.globalTtl, v8.shieldedRootTtl))
        assertNotNull(v["about"]?.string)
        assertNotNull(v["source"]?.string)
    }

    @Test
    fun testAnAnswerWithAnIntegerAsANumberIsRefused() {
        val answer = unwrap(Vectors.json("parameters/parameters.json")["answers"]?.get(0)?.get("answer"))
        val members = (answer as? JSONValue.Object)?.value?.toMutableList() ?: return fail("not an object")
        members[1] = "globalTtl" to j(1_209_600)
        assertThrowsError<RangeError> { LedgerParametersAnswer.decode(JSONValue.`object`(members.toList())) }
    }

    @Test
    fun testTheFolderHoldsTheVectorTested() {
        assertEquals(listOf("parameters.json"), Vectors.files("parameters"))
    }
}
