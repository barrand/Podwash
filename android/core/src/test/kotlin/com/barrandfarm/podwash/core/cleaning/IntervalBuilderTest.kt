package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.MuteInterval
import com.barrandfarm.podwash.core.MuteIntervals
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.contract
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.intervals
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.objects
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.rule
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.strings
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.words
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class IntervalBuilderTest {
    private val tolerance = 0.0005
    private val matching = contract("cleaning/matching.v1.json")

    private fun assertIntervals(expected: List<CensorInterval>, actual: List<CensorInterval>, label: String = "") {
        assertEquals("$label count", expected.size, actual.size)
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            assertEquals("$label start[$i]", e.start, a.start, tolerance)
            assertEquals("$label end[$i]", e.end, a.end, tolerance)
            assertEquals("$label action[$i]", e.action, a.action)
            assertEquals("$label source[$i]", e.source, a.source)
        }
    }

    private fun iosTranscript(name: String) =
        words(JSONArray(SharedFixtures.iosFixture("transcripts/$name.input.json")))

    private fun iosGolden(name: String) =
        intervals(JSONArray(SharedFixtures.iosFixture("transcripts/$name.expected.json")))

    @Test fun constantsMatchTheContract() {
        val constants = matching.getJSONObject("constants")
        assertEquals(constants.getDouble("startPaddingSeconds"), IntervalBuilder.START_PADDING_SECONDS, 1e-12)
        assertEquals(constants.getDouble("endPaddingSeconds"), IntervalBuilder.END_PADDING_SECONDS, 1e-12)
        assertEquals(constants.getDouble("minCensorSeconds"), IntervalBuilder.MIN_CENSOR_SECONDS, 1e-12)
    }

    /** iOS `testSpecGoldenExample`, reading the same hand-computed fixture files. */
    @Test fun specSection8GoldenFromTheIosFixtures() {
        val actual = IntervalBuilder.buildIntervals(iosTranscript("spec-section8"), setOf("shit", "damn"))
        assertIntervals(iosGolden("spec-section8"), actual, "spec-section8")
    }

    /** iOS `testPaddingConstantsAndMidpointExpansion`, same fixture files. */
    @Test fun clampExpansionGoldenFromTheIosFixtures() {
        val actual = IntervalBuilder.buildIntervals(iosTranscript("clamp-expansion"), setOf("shit", "damn"))
        assertIntervals(iosGolden("clamp-expansion"), actual, "clamp-expansion")
    }

    @Test fun paddingCasesFromTheContract() {
        for (case in objects(rule(matching, "cleaning.pad.cases").getJSONObject("given").getJSONArray("cases"))) {
            val word = case.getJSONArray("word")
            val expected = case.getJSONArray("interval")
            val actual = IntervalBuilder.paddedInterval(word.getDouble(0), word.getDouble(1))
            val note = case.getString("note")
            assertEquals(note, expected.getDouble(0), actual.start, tolerance)
            assertEquals(note, expected.getDouble(1), actual.end, tolerance)
            assertEquals(note, IntervalSource.PROFANITY, actual.source)
        }
    }

    @Test fun mergeCasesFromTheContract() {
        for (case in objects(rule(matching, "cleaning.merge.cases").getJSONObject("given").getJSONArray("cases"))) {
            assertIntervals(
                intervals(case.getJSONArray("output")),
                IntervalBuilder.merge(intervals(case.getJSONArray("input"))),
                case.getString("note")
            )
        }
    }

    @Test fun buildCasesFromTheContract() {
        for (id in listOf(
            "cleaning.build.skip-action",
            "cleaning.build.untimed-words-dropped",
            "cleaning.build.unsorted-transcript"
        )) {
            val given = rule(matching, id).getJSONObject("given")
            val actual = IntervalBuilder.buildIntervals(
                words(given.getJSONArray("words")),
                strings(given.getJSONArray("targetWords")).toSet(),
                CensorAction.fromRaw(given.getString("action"))!!
            )
            assertIntervals(intervals(rule(matching, id).getJSONObject("expect").getJSONArray("intervals")), actual, id)
        }
    }

    @Test fun phase0ContractStillHoldsForBothEntryPoints() {
        val rule = rule(contract("phase0/core-loop.v1.json"), "cleaning.match.exact-word")
        val given = rule.getJSONObject("given")
        val words = words(given.getJSONArray("words"))
        val configured = strings(given.getJSONArray("configuredWords")).toSet()
        val expected = intervals(rule.getJSONObject("expect").getJSONArray("intervals"))
        assertIntervals(expected, IntervalBuilder.buildIntervals(words, configured), "IntervalBuilder")
        val legacy: List<MuteInterval> = MuteIntervals.build(words, configured)
        assertIntervals(expected, legacy.map { CensorInterval(it.start, it.end) }, "MuteIntervals")
    }

    @Test fun emptyTargetsOrTranscriptGiveNoIntervals() {
        val words = listOf(TimedWord("damn", 1.0, 1.2))
        assertEquals(emptyList<CensorInterval>(), IntervalBuilder.buildIntervals(words, emptySet()))
        assertEquals(emptyList<CensorInterval>(), IntervalBuilder.buildIntervals(words, setOf("\$#!")))
        assertEquals(emptyList<CensorInterval>(), IntervalBuilder.buildIntervals(emptyList(), setOf("damn")))
    }

    @Test fun infiniteTimesAreDropped() {
        val words = listOf(
            TimedWord("damn", Double.NEGATIVE_INFINITY, 1.0),
            TimedWord("damn", 2.0, Double.POSITIVE_INFINITY)
        )
        assertEquals(emptyList<CensorInterval>(), IntervalBuilder.buildIntervals(words, setOf("damn")))
    }

    @Test fun storedIntervalsTakeTheCurrentActions() {
        val stored = listOf(
            CensorInterval(1.0, 2.0, CensorAction.MUTE, IntervalSource.PROFANITY),
            CensorInterval(10.0, 40.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
        )
        assertEquals(
            listOf(
                CensorInterval(1.0, 2.0, CensorAction.SKIP, IntervalSource.PROFANITY),
                CensorInterval(10.0, 40.0, CensorAction.MUTE, IntervalSource.UNRELATED_CONTENT)
            ),
            IntervalBuilder.applyActions(
                stored,
                CensorAction.SKIP,
                unrelatedEnabled = true,
                unrelatedAction = CensorAction.MUTE
            )
        )
        assertEquals(
            listOf(CensorInterval(1.0, 2.0, CensorAction.MUTE, IntervalSource.PROFANITY)),
            IntervalBuilder.applyActions(
                stored,
                CensorAction.MUTE,
                unrelatedEnabled = false,
                unrelatedAction = CensorAction.SKIP
            )
        )
    }
}
