package com.barrandfarm.podwash.core.model

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTest {
    private val date = Instant.parse("2026-03-01T10:00:00Z")
    private val k = EpisodeKey("https://f/feed", "e1")

    @Test fun episodeIdPrefersGuidThenLinkThenTitleAndDate() {
        assertEquals("guid-1", EpisodeIdentity.episodeId("guid-1", "https://l", "T", date))
        assertEquals("https://l", EpisodeIdentity.episodeId("  ", "https://l", "T", date))
        assertEquals("https://l", EpisodeIdentity.episodeId(null, " https://l ", "T", date))
        assertEquals("T|${date.epochSecond}", EpisodeIdentity.episodeId("", "", "T", date))
    }

    @Test fun sameGuidInTwoFeedsIsTwoEpisodes() {
        val a = EpisodeIdentity.key("https://a/feed", "ep-1", null, "T", date)
        val b = EpisodeIdentity.key("https://b/feed", "ep-1", null, "T", date)
        assertNotEquals(a, b)
    }

    @Test fun newestFirstKeepsSourceOrderForEqualDates() {
        val e = listOf("a" to 1L, "b" to 3L, "c" to 1L, "d" to 3L).map { (id, s) ->
            Episode(EpisodeKey("https://f", id), id, Instant.ofEpochSecond(s))
        }
        assertEquals(listOf("b", "d", "a", "c"), Episode.newestFirst(e).map { it.key.episodeId })
    }

    @Test fun progressMarksPlayedAtNinetyFivePercentAndNeverUnmarks() {
        assertFalse(EpisodeState(k).recordProgress(94.99, 100.0).isPlayed)
        val played = EpisodeState(k).recordProgress(95.0, 100.0)
        assertTrue(played.isPlayed)
        assertTrue(played.recordProgress(10.0, 100.0).isPlayed)
        assertFalse(EpisodeState(k).recordProgress(500.0, 0.0).isPlayed)
    }

    @Test fun completionAndReplayReset() {
        val done = EpisodeState(k, positionSeconds = 12.0).completed(300.0)
        assertTrue(done.isPlayed)
        assertEquals(300.0, done.positionSeconds, 0.0)
        val again = done.resetForReplay()
        assertFalse(again.isPlayed)
        assertEquals(0.0, again.positionSeconds, 0.0)
        assertEquals(12.0, EpisodeState(k, positionSeconds = 12.0).completed(null).positionSeconds, 0.0)
    }

    @Test fun explicitPreparationClearsSuppression() {
        val s = EpisodeState(k, automaticPreparationSuppressed = true).requestExplicitPreparation()
        assertTrue(s.explicitPreparationRequested)
        assertFalse(s.automaticPreparationSuppressed)
    }

    @Test fun readinessResolver() {
        val r = EpisodeReadinessResolver
        val base = EpisodeState(k)
        assertEquals(EpisodeReadiness.NotDownloaded, r.resolve(base))
        assertEquals(EpisodeReadiness.WaitingToDownload, r.resolve(base, hasActiveWorkOwner = true))
        assertEquals(EpisodeReadiness.Downloading(0.5), r.resolve(base.copy(download = DownloadState.Downloading(0.5))))
        assertEquals(
            EpisodeReadiness.NeedsAttention(PreparationFailureReason.DownloadFailed),
            r.resolve(base.copy(download = DownloadState.Failed("x"))),
        )
        val local = base.copy(download = DownloadState.Downloaded)
        assertEquals(EpisodeReadiness.DownloadedNotPrepared, r.resolve(local))
        assertEquals(EpisodeReadiness.WaitingToPrepare, r.resolve(local, hasActiveWorkOwner = true))
        assertEquals(EpisodeReadiness.Preparing, r.resolve(local.copy(preparation = PreparationState.Preparing)))
        val ready = local.copy(preparation = PreparationState.Ready)
        assertEquals(EpisodeReadiness.ReadyOffline, r.resolve(ready))
        assertEquals(EpisodeReadiness.DownloadedNotPrepared, r.resolve(ready, requiresFreshPreparation = true))
        // A preparation marked ready without local audio is not ready.
        assertFalse(r.isReadyOffline(base.copy(preparation = PreparationState.Ready)))
        assertTrue(r.isReadyForSeamlessPlay(base, cleaningEnabled = false))
        assertFalse(r.isReadyForSeamlessPlay(base, cleaningEnabled = true))
    }
}
