package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.contract
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.objects
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.strings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CleaningCacheKeysTest {
    private val fixture = contract("cleaning/cache-invalidation.v1.json")

    /** Configuration in the contract's vocabulary; `defaultAction` is carried but never keyed. */
    private data class Config(
        val episodeId: String,
        val audioRevision: String,
        val targetWords: Set<String>,
        val asrModel: String,
        val segmenter: String,
        val skipPreset: SkipPreset,
        val defaultAction: CensorAction
    ) {
        val intervalKey get() = IntervalCacheKey(episodeId, audioRevision, targetWords, asrModel, segmenter, skipPreset)
        val transcriptRevision get() = TranscriptRevision(audioRevision, asrModel)

        fun with(change: JSONObject): Config = Config(
            episodeId = change.optString("episodeId", episodeId),
            audioRevision = change.optString("audioRevision", audioRevision),
            targetWords = change.optJSONArray("targetWords")?.let { strings(it).toSet() } ?: targetWords,
            asrModel = change.optString("asrModel", asrModel),
            segmenter = change.optString("segmenter", segmenter),
            skipPreset = if (change.has(
                    "skipPreset"
                )
            ) {
                SkipPreset.fromRaw(change.getString("skipPreset"))
            } else {
                skipPreset
            },
            defaultAction = if (change.has(
                    "defaultAction"
                )
            ) {
                CensorAction.fromRaw(change.getString("defaultAction"))!!
            } else {
                defaultAction
            }
        )
    }

    private val base = fixture.getJSONObject("base").let {
        Config(
            episodeId = it.getString("episodeId"),
            audioRevision = it.getString("audioRevision"),
            targetWords = strings(it.getJSONArray("targetWords")).toSet(),
            asrModel = it.getString("asrModel"),
            segmenter = it.getString("segmenter"),
            skipPreset = SkipPreset.fromRaw(it.getString("skipPreset")),
            defaultAction = CensorAction.fromRaw(it.getString("defaultAction"))!!
        )
    }

    private fun hit(value: Boolean) = if (value) "hit" else "miss"

    @Test fun invalidationRulesMatchTheContract() {
        for (rule in objects(fixture.getJSONArray("rules"))) {
            val id = rule.getString("id")
            val changed = base.with(rule.getJSONObject("change"))
            val expect = rule.getJSONObject("expect")
            // A transcript is stored per episode, so another episode never sees it.
            val sameEpisode = changed.episodeId == base.episodeId
            assertEquals(
                "$id interval",
                expect.getString("interval"),
                hit(base.intervalKey.matches(changed.intervalKey))
            )
            assertEquals(
                "$id transcriptReuse",
                expect.getString("transcriptReuse"),
                hit(sameEpisode && base.transcriptRevision.isReusableFor(changed.transcriptRevision))
            )
            assertEquals(
                "$id transcriptDisplay",
                expect.getString("transcriptDisplay"),
                hit(sameEpisode && base.transcriptRevision.isDisplayableFor(changed.transcriptRevision))
            )
            if (expect.getString("interval") == "miss" && sameEpisode) {
                assertNotEquals("$id file name", base.intervalKey.fileName, changed.intervalKey.fileName)
            }
        }
    }

    @Test fun keyMaterialAndFileNamesMatchTheGoldens() {
        val goldens = fixture.getJSONObject("goldens")
        assertEquals(goldens.getString("intervalMaterial"), base.intervalKey.material)
        assertEquals(goldens.getString("intervalFileName"), base.intervalKey.fileName)
        assertEquals(goldens.getString("transcriptFileName"), TranscriptRevision.fileName(base.episodeId))
        for (stem in objects(goldens.getJSONArray("episodeStems"))) {
            assertEquals(stem.getString("stem"), CleaningCacheKeys.episodeStem(stem.getString("episodeId")))
        }
    }

    @Test fun episodeStemRulesFollowIos() {
        assertEquals("abc", CleaningCacheKeys.episodeStem("abc"))
        for (unsafe in listOf("", "a/b", "a:b", "a\\b", "a..b", "x".repeat(129))) {
            assertTrue(unsafe, CleaningCacheKeys.episodeStem(unsafe).matches(Regex("ep-[0-9a-f]{64}")))
        }
        assertEquals("x".repeat(128), CleaningCacheKeys.episodeStem("x".repeat(128)))
        assertTrue(base.intervalKey.fileName.startsWith(IntervalCacheKey.filePrefix(base.episodeId)))
    }

    @Test fun wordFingerprintIsTheIosForm() {
        assertEquals("damn\nshit", CleaningCacheKeys.wordFingerprint(listOf("SHIT!", "damn", "shit", "")))
        assertEquals("", CleaningCacheKeys.wordFingerprint(emptyList()))
    }

    @Test fun intervalRecordsDecodeAsTheContractSays() {
        for (record in objects(fixture.getJSONArray("records"))) {
            val id = record.getString("id")
            val expect = record.getJSONObject("expect")
            val decoded = CleaningJson.decodeIntervalRecord(record.getString("json"))
            if (expect.has("decodes") && !expect.getBoolean("decodes")) {
                assertNull(id, decoded)
                continue
            }
            requireNotNull(decoded) { id }
            assertEquals(id, expect.getInt("intervalCount"), decoded.intervals.size)
            assertEquals(id, expect.getBoolean("analysisCompleted"), decoded.analysisCompleted)
            if (expect.has("firstSource")) {
                assertEquals(id, expect.getString("firstSource"), decoded.intervals.first().source.rawValue)
                assertEquals(id, expect.getString("firstAction"), decoded.intervals.first().action.rawValue)
            }
        }
    }

    @Test fun transcriptRecordsDecodeAsTheContractSays() {
        for (record in objects(fixture.getJSONArray("transcriptRecords"))) {
            val id = record.getString("id")
            val expect = record.getJSONObject("expect")
            val decoded = CleaningJson.decodeTranscriptRecord(record.getString("json"))
            assertEquals(
                id,
                expect.getInt("wordCount"),
                decoded?.words?.size ?: CleaningJson.decodeWords(record.getString("json"))!!.size
            )
            assertEquals(
                id,
                expect.getBoolean("reusable"),
                decoded?.revision?.isReusableFor(base.transcriptRevision) ?: false
            )
            assertEquals(
                id,
                expect.getBoolean("displayable"),
                decoded?.revision?.isDisplayableFor(base.transcriptRevision) ?: false
            )
        }
    }

    @Test fun recordsRoundTrip() {
        val record = IntervalCacheRecord(
            listOf(
                CensorInterval(0.92, 1.87, CensorAction.MUTE, IntervalSource.PROFANITY),
                CensorInterval(30.0, 90.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
            ),
            analysisCompleted = true
        )
        assertEquals(record, CleaningJson.decodeIntervalRecord(CleaningJson.encodeIntervalRecord(record)))
        assertEquals(
            IntervalCacheRecord(emptyList(), false),
            CleaningJson.decodeIntervalRecord(
                CleaningJson.encodeIntervalRecord(IntervalCacheRecord(emptyList(), false))
            )
        )
        val transcript =
            TranscriptRecord(
                base.transcriptRevision,
                listOf(TimedWord("Shit!", 3.0, 3.2), TimedWord("é \"q\"", 0.0, 0.5))
            )
        assertEquals(transcript, CleaningJson.decodeTranscriptRecord(CleaningJson.encodeTranscriptRecord(transcript)))
        assertEquals(transcript.words, CleaningJson.decodeWords(CleaningJson.encodeWords(transcript.words)))
        assertEquals(record.intervals, CleaningJson.decodeIntervals(CleaningJson.encodeIntervals(record.intervals)))
    }

    @Test fun malformedJsonIsAMiss() {
        for (bad in listOf(
            "",
            "{",
            "null",
            "42",
            "{\"intervals\":[]}",
            "[{\"start\":1,\"end\":2,\"action\":\"loud\"}]",
            "[{\"start\":1,\"end\":2,\"action\":\"mute\",\"source\":\"other\"}]",
            "[{\"start\":\"1\",\"end\":2,\"action\":\"mute\"}]"
        )) {
            assertNull(bad, CleaningJson.decodeIntervalRecord(bad))
        }
        assertNull(
            CleaningJson.decodeTranscriptRecord(
                "{\"format\":1,\"asrModel\":\"m\",\"audioRevision\":\"a\",\"words\":[{\"word\":1,\"start\":0,\"end\":1}]}"
            )
        )
        assertNull(CleaningJson.decodeWords("{}"))
    }

    /** The iOS pinned summary fixture uses the shared interval JSON form. */
    @Test fun iosIntervalFixtureDecodes() {
        val intervals = CleaningJson.decodeIntervals(
            SharedFixtures.iosFixture("cleaning/cleaning-summary-pinned.intervals.json")
        )
        assertEquals(4, intervals!!.size)
        assertEquals(IntervalSource.UNRELATED_CONTENT, intervals[2].source)
    }
}
