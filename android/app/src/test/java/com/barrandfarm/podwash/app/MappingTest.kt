package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.work.EpisodeAnalysis
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.CleaningAction
import com.barrandfarm.podwash.playback.schedule.CensorAction as SpanAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.schedule.CensorSpans
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MappingTest {
    private val profanity = CensorInterval(1.0, 1.5)
    private val ad = CensorInterval(30.0, 60.0, CensorAction.MUTE, IntervalSource.UNRELATED_CONTENT)

    @Test
    fun episodeIdsRoundTripAndMatchTheAnalysisId() {
        val k = key("https://a.example/feed?x=1|2", "guid:with/slashes|and pipes")
        assertEquals(k, EpisodeIds.decode(EpisodeIds.encode(k)))
        assertEquals(EpisodeAnalysis.analysisId(k), EpisodeIds.encode(k))
        assertNull(EpisodeIds.decode("no-separator"))
        assertNull(EpisodeIds.decode("\nleading"))
    }

    @Test
    fun currentActionsApplyWithoutReanalysis() {
        val skip = AppSettings(cleaningAction = CleaningAction.Skip, unrelatedContentEnabled = true)
        assertEquals(
            listOf(profanity.copy(action = CensorAction.SKIP), ad.copy(action = CensorAction.SKIP)),
            playbackIntervals(listOf(profanity, ad), skip, PlaybackMode.CLEANED)
        )
        assertEquals(listOf(profanity), playbackIntervals(listOf(profanity, ad), AppSettings(), PlaybackMode.CLEANED))
    }

    @Test
    fun perEpisodeModesNarrowTheIntervals() {
        val on = AppSettings(unrelatedContentEnabled = true)
        assertTrue(playbackIntervals(listOf(profanity, ad), on, PlaybackMode.ORIGINAL).isEmpty())
        assertEquals(listOf(profanity), playbackIntervals(listOf(profanity, ad), on, PlaybackMode.WITHOUT_AD_SKIPPING))
    }

    @Test
    fun intervalsBecomePlaybackSpansInMicroseconds() {
        val spans = CensorSpans.fromCensorIntervals(
            listOf(profanity, ad.copy(action = CensorAction.SKIP), CensorInterval(5.0, 5.0))
        )
        assertEquals(
            listOf(
                CensorSpan(1_000_000, 1_500_000, SpanAction.MUTE, CensorSpan.SOURCE_PROFANITY),
                CensorSpan(30_000_000, 60_000_000, SpanAction.SKIP, CensorSpan.SOURCE_UNRELATED_CONTENT)
            ),
            spans
        )
    }

    @Test
    fun storedSettingsBecomeCleaningSettings() {
        val cleaning = AppSettings(
            customWords = listOf("heck"),
            enabledWordCategories = setOf("fWord", "bogus")
        ).toCleaning()
        assertEquals(setOf("fWord"), cleaning.enabledCategoryIds)
        assertTrue("heck" in cleaning.activeNormalizedTargetSet())
    }
}
