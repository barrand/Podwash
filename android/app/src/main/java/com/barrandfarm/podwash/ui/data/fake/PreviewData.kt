package com.barrandfarm.podwash.ui.data.fake

import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.CleaningSummary
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.NowPlaying
import com.barrandfarm.podwash.ui.data.Readiness
import com.barrandfarm.podwash.ui.data.SettingsState
import com.barrandfarm.podwash.ui.data.Show
import com.barrandfarm.podwash.ui.data.TimeSpan
import com.barrandfarm.podwash.ui.data.TranscriptWord
import com.barrandfarm.podwash.ui.data.WordCategory
import com.barrandfarm.podwash.ui.data.WordKind
import java.time.LocalDate

/** Deterministic sample content for previews, tests and the pre-integration shell. */
object PreviewData {
    const val FEED_A = "https://example.com/garden.xml"
    const val FEED_B = "https://example.com/history.xml"

    val shows = listOf(
        Show(FEED_A, "Garden Hour", "Green Thumb Media", episodeCount = 3),
        Show(FEED_B, "History Walks", "Footpath Audio", episodeCount = 2)
    )

    private val day = LocalDate.of(2026, 12, 1)

    val episodes = listOf(
        Episode(
            EpisodeKey(FEED_A, "a1"), "Winter Pruning Basics", "Garden Hour", day, 2_400.0,
            readiness = Readiness.ReadyOffline, hasLocalAudio = true, hasTranscript = true,
            cleaningSummary = CleaningSummary(mutedWordCount = 4, adCount = 2, adDurationSeconds = 90.0)
        ),
        Episode(
            EpisodeKey(FEED_A, "a2"),
            "Seed Catalog Season",
            "Garden Hour",
            day.minusDays(7),
            1_800.0,
            readiness = Readiness.Downloading(0.42),
            isCancellable = true
        ),
        Episode(
            EpisodeKey(FEED_A, "a3"),
            "Composting 101",
            "Garden Hour",
            day.minusDays(14),
            2_100.0,
            isPlayed = true
        ),
        Episode(
            EpisodeKey(FEED_B, "b1"),
            "The Old Mill Road",
            "History Walks",
            day.minusDays(2),
            3_000.0,
            readiness = Readiness.DownloadedNotPrepared,
            hasLocalAudio = true
        ),
        Episode(
            EpisodeKey(FEED_B, "b2"),
            "Lighthouse Keepers",
            "History Walks",
            day.minusDays(9),
            2_700.0,
            readiness = Readiness.PreparationFailed,
            hasLocalAudio = true,
            canPlayOriginal = true
        )
    )

    val catalog = listOf(
        CatalogShow(FEED_A, "Garden Hour", "Green Thumb Media"),
        CatalogShow(FEED_B, "History Walks", "Footpath Audio"),
        CatalogShow("https://example.com/science.xml", "Science Shorts", "Lab Notes"),
        CatalogShow("https://example.com/cooking.xml", "Weeknight Kitchen", "Pan & Pot")
    )

    val settings = SettingsState(
        categories = listOf(
            WordCategory("dWord", "D-word", true),
            WordCategory("fWord", "F-word", true),
            WordCategory("godsName", "God's name in vain", false),
            WordCategory("otherProfanity", "Other profanity", false),
            WordCategory("racialSlurs", "Racial slurs", true),
            WordCategory("sWord", "S-word", true)
        ),
        buildId = "dev"
    )

    fun nowPlaying(episode: Episode = episodes.first()) = NowPlaying(
        key = episode.key,
        title = episode.title,
        showTitle = episode.showTitle,
        positionSeconds = 600.0,
        durationSeconds = episode.durationSeconds,
        isPlaying = false,
        analysis = AnalysisChrome.Complete,
        muteSpans = listOf(TimeSpan(300.0, 301.0), TimeSpan(1_200.0, 1_200.8)),
        adSpans = listOf(TimeSpan(0.0, 30.0), TimeSpan(1_500.0, 1_560.0)),
        hasTranscript = episode.hasTranscript
    )

    /** A short transcript with timestamps every few words. */
    val transcript: List<TranscriptWord> = buildList {
        val text = (
            "Welcome back to the show. Today we are talking about pruning in winter. " +
                "This segment is brought to you by our sponsor. Back to the garden, cut above the bud. " +
                "Do not cut too close or the darn branch will split. That is all for today."
            ).split(" ")
        var t = 0.0
        text.forEachIndexed { index, word ->
            val kind = when {
                index in 13..19 -> WordKind.SkippedAd
                word == "darn" -> WordKind.Muted
                else -> WordKind.Spoken
            }
            add(TranscriptWord(word, t, t + 0.4, kind))
            t += if (index % 12 == 11) 6.0 else 0.5
        }
    }
}
