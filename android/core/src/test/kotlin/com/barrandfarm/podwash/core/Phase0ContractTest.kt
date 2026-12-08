package com.barrandfarm.podwash.core

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class Phase0ContractTest {
    @Test fun configuredWordsProduceOnlyTheSharedMuteIntervals() {
        val contracts = File(requireNotNull(System.getProperty("podwash.contracts")))
        val rules = JSONObject(File(contracts, "phase0/core-loop.v1.json").readText()).getJSONArray("rules")
        val rule = (0 until rules.length()).map(rules::getJSONObject)
            .single { it.getString("id") == "cleaning.match.exact-word" }
        val input = rule.getJSONObject("given")
        val configured = input.getJSONArray("configuredWords")
        val transcript = input.getJSONArray("words")
        val intervals = MuteIntervals.build(
            (0 until transcript.length()).map { index ->
                val word = transcript.getJSONObject(index)
                TimedWord(word.getString("word"), word.getDouble("start"), word.getDouble("end"))
            },
            (0 until configured.length()).map(configured::getString).toSet(),
        )

        val expected = rule.getJSONObject("expect").getJSONArray("intervals")
        assertEquals(expected.length(), intervals.size)
        intervals.forEachIndexed { index, interval ->
            val golden = expected.getJSONObject(index)
            assertEquals(golden.getDouble("start"), interval.start, 0.000_001)
            assertEquals(golden.getDouble("end"), interval.end, 0.000_001)
        }
    }
}
