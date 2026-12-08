package com.barrandfarm.podwash.ui

import com.barrandfarm.podwash.ui.components.MenuAction
import com.barrandfarm.podwash.ui.components.PrimaryAction
import com.barrandfarm.podwash.ui.components.PrimarySlot
import com.barrandfarm.podwash.ui.components.RowContext
import com.barrandfarm.podwash.ui.components.SuperSeekBarModel
import com.barrandfarm.podwash.ui.components.cleaningSummaryText
import com.barrandfarm.podwash.ui.components.formatClock
import com.barrandfarm.podwash.ui.components.menuActions
import com.barrandfarm.podwash.ui.components.normalizedProgress
import com.barrandfarm.podwash.ui.components.presentReadiness
import com.barrandfarm.podwash.ui.components.speedLabel
import com.barrandfarm.podwash.ui.data.CleaningSummary
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.HistoryEntry
import com.barrandfarm.podwash.ui.data.Readiness
import com.barrandfarm.podwash.ui.data.TimeSpan
import com.barrandfarm.podwash.ui.data.TranscriptWord
import com.barrandfarm.podwash.ui.history.HistoryGrouping
import com.barrandfarm.podwash.ui.transcript.TranscriptModel
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresentationTest {
    private fun episode(readiness: Readiness = Readiness.NotDownloaded, id: String = "e1", feed: String = "f") =
        Episode(EpisodeKey(feed, id), "Title $id", "Show", readiness = readiness)

    @Test
    fun readinessMapsToExactCopyAndOneSlot() {
        assertEquals("Not downloaded", presentReadiness(Readiness.NotDownloaded).status)
        assertEquals(PrimarySlot.Action(PrimaryAction.Download), presentReadiness(Readiness.NotDownloaded).slot)
        assertEquals("Downloading · 42%", presentReadiness(Readiness.Downloading(0.42)).status)
        assertEquals("Downloading", presentReadiness(Readiness.Downloading(Double.NaN)).status)
        assertEquals(PrimarySlot.Progress(null), presentReadiness(Readiness.Downloading(null)).slot)
        assertEquals(PrimarySlot.Action(PrimaryAction.Prepare), presentReadiness(Readiness.DownloadedNotPrepared).slot)
        assertEquals("Ready to play offline", presentReadiness(Readiness.ReadyOffline).status)
        assertEquals(PrimarySlot.Action(PrimaryAction.Play), presentReadiness(Readiness.ReadyOffline).slot)
        assertEquals(PrimarySlot.Action(PrimaryAction.Retry), presentReadiness(Readiness.DownloadFailed).slot)
        assertEquals(PrimarySlot.Waiting, presentReadiness(Readiness.WaitingToPrepare).slot)
    }

    @Test
    fun progressIsClampedAndNonFiniteIsIndeterminate() {
        assertEquals(1f, normalizedProgress(1.7))
        assertEquals(0f, normalizedProgress(-2.0))
        assertNull(normalizedProgress(Double.POSITIVE_INFINITY))
        assertNull(normalizedProgress(null))
    }

    @Test
    fun adCheckDelayCountdownUsesInjectedClock() {
        val now = Instant.parse("2026-12-08T10:00:00Z")
        fun status(retry: Instant?) = presentReadiness(Readiness.AdCheckDelayed(retry), now).status
        assertEquals("Ad check delayed · Retrying automatically", status(null))
        assertEquals("Ad check delayed · Retrying now", status(now.minusSeconds(5)))
        assertEquals("Ad check delayed · Retrying in under 1 min", status(now.plusSeconds(30)))
        assertEquals("Ad check delayed · Retrying in ~5 min", status(now.plusSeconds(270)))
        assertEquals("Ad check delayed · Retrying in ~2 hr", status(now.plusSeconds(4_000)))
    }

    @Test
    fun menuOmitsInapplicableActionsAndOrdersQueueFirst() {
        val ready = episode(Readiness.ReadyOffline).copy(hasLocalAudio = true, hasTranscript = true, inUpNext = true)
        assertEquals(
            listOf(
                MenuAction.PlayNext,
                MenuAction.RemoveFromUpNext,
                MenuAction.ViewTranscript,
                MenuAction.MarkPlayed,
                MenuAction.RemoveDownload
            ),
            menuActions(ready, RowContext.Library)
        )
        val played = ready.copy(isPlayed = true, inUpNext = false)
        assertFalse(MenuAction.MarkPlayed in menuActions(played, RowContext.Library))
        assertFalse(MenuAction.RemoveDownload in menuActions(played, RowContext.Library))
        val failed = episode(Readiness.PreparationFailed).copy(hasLocalAudio = true, canPlayOriginal = true)
        assertTrue(MenuAction.PlayOriginal in menuActions(failed, RowContext.Queue))
        val downloading = episode(Readiness.Downloading(0.3)).copy(isCancellable = true)
        assertTrue(MenuAction.CancelDownload in menuActions(downloading, RowContext.Library))
        assertFalse(MenuAction.CancelDownload in menuActions(downloading, RowContext.Library, isNowPlaying = true))
        val history = menuActions(ready.copy(inUpNext = false), RowContext.History, isNowPlaying = true)
        assertFalse(MenuAction.PlayNext in history)
        assertFalse(MenuAction.MarkPlayed in history)
    }

    @Test
    fun cleaningSummaryFormatsHalfUpMinutes() {
        val e = episode().copy(cleaningSummary = CleaningSummary(3, 1, 45.0))
        assertEquals("3 profanity · 1 ad · 0.8 min ads", cleaningSummaryText(e))
        assertEquals("1.5 min", CleaningSummary(0, 2, 90.0).formattedAdMinutes)
        assertEquals("0.0 min", CleaningSummary(0, 0, 0.0).formattedAdMinutes)
    }

    @Test
    fun clockAndSpeedLabels() {
        assertEquals("0:05", formatClock(5.4))
        assertEquals("1:02:03", formatClock(3_723.0))
        assertEquals("0:00", formatClock(Double.NaN))
        assertEquals("1.0×", speedLabel(1.0f))
        assertEquals("0.75×", speedLabel(0.75f))
        assertEquals("1.25×", speedLabel(1.25f))
    }

    @Test
    fun adBandsAreTimestampProportional() {
        val bands = SuperSeekBarModel.bands(listOf(TimeSpan(0.0, 30.0), TimeSpan(5.0, 5.0)), 3_600.0)
        assertEquals(1, bands.size)
        assertEquals(30f / 3_600f, bands[0].end, 0.002f)
        assertEquals("adBands:1,0.0000-0.0083,muteMarkers:0", SuperSeekBarModel.completeValue(bands, 0))
        assertTrue(SuperSeekBarModel.bands(listOf(TimeSpan(0.0, 30.0)), 0.0).isEmpty())
        assertEquals(1f, SuperSeekBarModel.playhead(9_999.0, 100.0))
    }

    @Test
    fun transcriptActiveWordAndBlocks() {
        val words = (0 until 100).map { TranscriptWord("w$it", it.toDouble(), it + 0.5) }
        val blocks = TranscriptModel.blocks(words)
        assertEquals(3, blocks.size)
        assertEquals(40, blocks[1].firstWordIndex)
        assertEquals(-1, TranscriptModel.activeWordIndex(words, -1.0))
        assertEquals(41, TranscriptModel.activeWordIndex(words, 41.7))
        assertEquals(1, TranscriptModel.blockFor(blocks, 41))
        val paused = listOf(TranscriptWord("a", 0.0, 0.5), TranscriptWord("b", 10.0, 10.5))
        assertEquals(2, TranscriptModel.blocks(paused).size)
    }

    @Test
    fun historyGroupsByDayAndKeepsOneRowPerEpisodePerFeed() {
        val today = LocalDate.of(2026, 12, 8)
        val a = episode(id = "a")
        val sameIdOtherFeed = episode(id = "a", feed = "other")
        val b = episode(id = "b")
        val sections = HistoryGrouping.group(
            listOf(
                HistoryEntry(a, today.minusDays(3)),
                HistoryEntry(a, today),
                HistoryEntry(sameIdOtherFeed, today.minusDays(1)),
                HistoryEntry(b, null)
            ),
            today
        )
        assertEquals(listOf("Today", "Yesterday", "Previously marked played"), sections.map { it.title })
        assertEquals(listOf(a), sections[0].episodes)
        assertEquals(listOf(sameIdOtherFeed), sections[1].episodes)
        val older = HistoryGrouping.group(listOf(HistoryEntry(b, LocalDate.of(2026, 11, 2))), today)
        assertEquals("Nov 2, 2026", older.single().title)
    }
}
