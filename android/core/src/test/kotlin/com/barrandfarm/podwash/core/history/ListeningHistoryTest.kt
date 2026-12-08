package com.barrandfarm.podwash.core.history

import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.queue.FEED_A
import com.barrandfarm.podwash.core.queue.FEED_B
import com.barrandfarm.podwash.core.queue.TestLibrary
import com.barrandfarm.podwash.core.queue.episode
import com.barrandfarm.podwash.core.queue.key
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningHistoryTest {
    private val zone = ZoneId.of("America/New_York")
    private val now = Instant.parse("2026-08-24T14:00:00Z") // 10:00 local
    private fun row(feed: String, id: String, at: Instant?, show: String = "Show") =
        HistoryEntry(key(feed, id), "Title $id", show, Instant.EPOCH, completedAt = at)

    @Test fun groupsByLocalDateNewestFirstWithUndatedLast() {
        val rows = listOf(
            row(FEED_A, "old", Instant.parse("2026-08-10T12:00:00Z")),
            row(FEED_A, "undated", null),
            row(FEED_A, "today", Instant.parse("2026-08-24T05:00:00Z")), // 01:00 local, today
            row(FEED_B, "lateYesterday", Instant.parse("2026-08-24T03:30:00Z")) // 23:30 local, yesterday
        )
        val groups = HistoryGrouping.group(rows, zone, now)
        assertEquals(
            listOf(
                HistorySection.Today,
                HistorySection.Yesterday,
                HistorySection.Day(LocalDate.of(2026, 8, 10)),
                HistorySection.PreviouslyMarkedPlayed
            ),
            groups.map { it.section }
        )
        assertEquals(listOf("lateYesterday"), groups[1].entries.map { it.key.episodeId })
    }

    @Test fun sameEpisodeIdInTwoFeedsIsTwoRows() {
        val at = Instant.parse("2026-08-24T12:00:00Z")
        val groups = HistoryGrouping.group(listOf(row(FEED_A, "ep", at, "A"), row(FEED_B, "ep", at, "B")), zone, now)
        assertEquals(2, groups.single().entries.size)
    }

    @Test fun finishingAReplayRedatesTheOneRow() {
        val e = episode(FEED_A, "ep", 1)
        val first = ListeningHistory.recordCompletion(null, e, "Show", "run-1", Instant.parse("2026-08-01T00:00:00Z"))!!
        assertNull(ListeningHistory.recordCompletion(first, e, "Show", "run-1", Instant.parse("2026-08-09T00:00:00Z")))
        val replay = ListeningHistory.recordCompletion(
            first,
            e,
            "Show",
            "run-2",
            Instant.parse("2026-08-09T00:00:00Z")
        )!!
        assertEquals(first.key, replay.key)
        assertEquals(Instant.parse("2026-08-09T00:00:00Z"), replay.completedAt)
    }

    private fun library() = TestLibrary(
        listOf(Podcast(FEED_A, "Alpha")),
        listOf(episode(FEED_A, "ep", 1), episode(FEED_A, "other", 2)),
        queue = listOf(QueueEntry(key(FEED_A, "other")), QueueEntry(key(FEED_A, "ep")))
    )

    @Test fun markPlayedThenUndoRestoresEverythingButKeepsLaterQueueChanges() = runBlocking {
        val lib = library()
        val k = key(FEED_A, "ep")
        val action = MarkPlayedAction(lib.stores, lib.clock) { "mark-1" }
        val receipt = action.markPlayed(k)
        assertTrue(lib.state(k).isPlayed)
        assertEquals(lib.clock.now, lib.history.entry(k)!!.completedAt)
        assertEquals(listOf(key(FEED_A, "other")), lib.queueKeys())
        lib.queue.update { it + QueueEntry(key(FEED_A, "new")) }

        action.undo(receipt)
        assertFalse(lib.state(k).isPlayed)
        assertNull(lib.history.entry(k))
        assertEquals(listOf(key(FEED_A, "other"), k, key(FEED_A, "new")), lib.queueKeys())
    }

    @Test fun undoMarkPlayedRestoresPreviousDateAndIgnoresALaterReplayFinish() = runBlocking {
        val lib = library()
        val k = key(FEED_A, "ep")
        val earlier = Instant.parse("2026-07-01T00:00:00Z")
        lib.history.update(k) {
            HistoryEntry(k, "Title ep", "Alpha", Instant.EPOCH, completedAt = earlier, completedRunId = "old")
        }
        val action = MarkPlayedAction(lib.stores, lib.clock) { "mark-1" }
        action.undo(action.markPlayed(k))
        assertEquals(earlier, lib.history.entry(k)!!.completedAt)

        val receipt = action.markPlayed(k)
        lib.session.set(NowPlayingSession(k, "replay-run"))
        lib.clock.now = lib.clock.now.plusSeconds(60)
        lib.advancer.onPlaybackEnded(k, 100.0, "replay-run")
        action.undo(receipt)
        assertEquals(lib.clock.now, lib.history.entry(k)!!.completedAt)
        assertTrue(lib.state(k).isPlayed)
    }
}
