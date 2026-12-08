package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueAdvancerTest {
    private val cur = key(FEED_A, "current")
    private val m1 = key(FEED_A, "m1")
    private val m2 = key(FEED_A, "m2")
    private val auto1 = key(FEED_B, "b-new")
    private val auto2 = key(FEED_C, "c-new")

    private val podcasts = listOf(
        Podcast(FEED_A, "Alpha", lastHeardAt = day(10)),
        Podcast(FEED_B, "Beta", lastHeardAt = day(1)),
        Podcast(FEED_C, "Gamma", lastHeardAt = day(2))
    )
    private val episodes = listOf(
        episode(FEED_A, "current", 1),
        episode(FEED_A, "m1", 2),
        episode(FEED_A, "m2", 3),
        episode(FEED_B, "b-new", 5),
        episode(FEED_C, "c-new", 5)
    )

    private fun lib(
        queue: List<QueueEntry> = emptyList(),
        states: List<com.barrandfarm.podwash.core.model.EpisodeState> = emptyList(),
        settings: ListeningSettings = ListeningSettings()
    ) = TestLibrary(podcasts, episodes, states, queue, settings).also {
        runBlocking { it.session.set(NowPlayingSession(cur, "run-0")) }
    }

    @Test fun readyManualEntryPlaysFirstAndIsConsumedOnlyOnAccept() = runBlocking {
        val lib = lib(queue = listOf(QueueEntry(m1)), states = listOf(ready(m1), ready(auto1)))
        val decision = lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play
        assertEquals(m1, decision.key)
        assertEquals(listOf(m1), lib.queueKeys()) // not consumed yet
        assertTrue(lib.advancer.accept(decision, "run-1"))
        assertEquals(emptyList<Any>(), lib.queueKeys())
        assertEquals(NowPlayingSession(m1, "run-1"), lib.session.session())
    }

    @Test fun unreadyEntryStaysWhileLaterReadyEntryStarts() = runBlocking {
        val lib = lib(
            queue = listOf(QueueEntry(m1), QueueEntry(m2)),
            states = listOf(
                stateOf(m1).copy(positionSeconds = 42.0, download = DownloadState.Downloading(0.3)),
                ready(m2)
            )
        )
        val decision = lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play
        assertEquals(m2, decision.key)
        lib.advancer.accept(decision)
        assertEquals(listOf(m1), lib.queueKeys())
        assertEquals(42.0, lib.state(m1).positionSeconds, 0.0)
    }

    @Test fun readyAutoplayPlaysWhileOnlyManualEntryPrepares() = runBlocking {
        val lib =
            lib(
                queue = listOf(QueueEntry(m1)),
                states = listOf(stateOf(m1).copy(download = DownloadState.Downloading()), ready(auto1))
            )
        // m1 is preparing and no later manual entry is ready: the forecast's ready item plays,
        // and m1 keeps its place.
        val decision = lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play
        assertEquals(auto1, decision.key)
        assertNull(decision.manualEntry)
        lib.advancer.accept(decision)
        assertEquals(listOf(m1), lib.queueKeys())
    }

    @Test fun naturalCompletionMarksPlayedAndDatesHistoryOnce() = runBlocking {
        val lib = lib(states = listOf(stateOf(cur).copy(positionSeconds = 590.0)))
        lib.advancer.onPlaybackEnded(cur, 600.0, "run-0")
        val s = lib.state(cur)
        assertTrue(s.isPlayed)
        assertEquals(600.0, s.positionSeconds, 0.0)
        val row = lib.history.entry(cur)!!
        assertEquals(lib.clock.now, row.completedAt)
        assertEquals("Alpha", row.showTitle)
    }

    @Test fun nextKeepsOutgoingProgressAndLeavesItResumable() = runBlocking {
        val lib = lib(states = listOf(ready(auto1)))
        val decision = lib.advancer.onSkipToNext(cur, 321.5) as AdvanceDecision.Play
        val s = lib.state(cur)
        assertFalse(s.isPlayed)
        assertEquals(321.5, s.positionSeconds, 0.0)
        assertNull(lib.history.entry(cur))
        lib.advancer.accept(decision)
        // The skipped episode is still eligible for Smart Autoplay later.
        val shows = SmartOrderShow.build(podcasts, episodes, mapOf(cur to s))
        assertTrue(shows.flatMap { it.episodes }.single { it.key == cur }.let(SmartOrderEngine::isEligible))
        // And its run's late end callback is stale.
        assertEquals(AdvanceDecision.Stale, lib.advancer.onPlaybackEnded(cur, 600.0, "run-0"))
    }

    @Test fun rejectedHandoffLeavesEntriesAndStateIntact() = runBlocking {
        val entry = QueueEntry(m1, QueueIntent.REPLAY)
        val lib = lib(queue = listOf(entry), states = listOf(ready(m1).copy(isPlayed = true, positionSeconds = 90.0)))
        val decision = lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play
        assertTrue(decision.startsFromBeginning)
        lib.advancer.reject(decision)
        assertEquals(listOf(entry), lib.queue.entries())
        assertEquals(90.0, lib.state(m1).positionSeconds, 0.0)
        assertEquals(cur, lib.advancer.pendingAdvanceFrom)
    }

    @Test fun staleAcceptAfterEntryRemovedDoesNothing() = runBlocking {
        val lib = lib(queue = listOf(QueueEntry(m1)), states = listOf(ready(m1)))
        val decision = lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play
        lib.queue.update { ManualQueue.remove(it, m1) }
        assertFalse(lib.advancer.accept(decision))
        assertEquals(NowPlayingSession(cur, "run-0"), lib.session.session())
        // A re-added entry with a different intent is not the staged one either.
        lib.queue.update { ManualQueue.add(it, m1, QueueIntent.REPLAY) }
        assertFalse(lib.advancer.accept(decision))
    }

    @Test fun waitsForPreparingEntryThenResumes() = runBlocking {
        val lib = lib(
            queue = listOf(QueueEntry(m1)),
            states = listOf(
                stateOf(m1).copy(download = DownloadState.Downloaded, preparation = PreparationState.Preparing)
            ),
            settings = ListeningSettings(smartAutoplayEnabled = false)
        )
        assertEquals(AdvanceDecision.Waiting(m1), lib.advancer.onPlaybackEnded(cur, 600.0, "run-0"))
        assertNotNull(lib.session.session()) // session kept while waiting
        lib.setState(ready(m1))
        val resumed = lib.advancer.resumePendingAdvance() as AdvanceDecision.Play
        assertEquals(m1, resumed.key)
        assertTrue(lib.advancer.accept(resumed))
        assertNull(lib.advancer.pendingAdvanceFrom)
    }

    @Test fun duplicateEndCallbackDoesNotRedateButStillResolves() = runBlocking {
        val lib =
            lib(
                queue = listOf(QueueEntry(m1)),
                states = listOf(stateOf(m1).copy(download = DownloadState.Downloading())),
                settings = ListeningSettings(smartAutoplayEnabled = false)
            )
        lib.advancer.onPlaybackEnded(cur, 600.0, "run-0")
        val first = lib.history.entry(cur)!!.completedAt
        lib.clock.now = lib.clock.now.plusSeconds(3600)
        assertEquals(AdvanceDecision.Waiting(m1), lib.advancer.onPlaybackEnded(cur, 600.0, "run-0"))
        assertEquals(first, lib.history.entry(cur)!!.completedAt)
    }

    @Test fun callbackFromReplacedRunIsStale() = runBlocking {
        val lib = lib()
        assertEquals(AdvanceDecision.Stale, lib.advancer.onPlaybackEnded(cur, 600.0, "old-run"))
        assertFalse(lib.state(cur).isPlayed)
        assertEquals(AdvanceDecision.Stale, lib.advancer.onPlaybackEnded(m1, 600.0, "run-0"))
    }

    @Test fun nothingLeftStopsAndClearsSession() = runBlocking {
        val lib = lib(settings = ListeningSettings(smartAutoplayEnabled = false), states = listOf(ready(auto1)))
        assertEquals(AdvanceDecision.Stop, lib.advancer.onPlaybackEnded(cur, 600.0, "run-0"))
        assertNull(lib.session.session())
    }

    @Test fun smartAutoplayFillsWhenQueueEmpty() = runBlocking {
        val lib = lib(states = listOf(ready(auto2)))
        val plan = lib.advancer.playbackPlan(cur)
        // Two-item forecast: Beta (heard longest ago) then Gamma.
        assertEquals(listOf(auto1, auto2), plan.autoplay.map { it.key })
        // auto1 is not ready, auto2 is: the first ready forecast item plays.
        val decision = lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play
        assertEquals(auto2, decision.key)
        lib.advancer.accept(decision)
        assertEquals(lib.clock.now, lib.podcasts.podcast(FEED_C)!!.lastHeardAt)
    }

    @Test fun terminalFailureIsNotWaitedOn() = runBlocking {
        val failed = stateOf(
            m1
        ).copy(preparation = PreparationState.NeedsAttention(PreparationFailureReason.DownloadFailed))
        val lib =
            lib(
                queue = listOf(QueueEntry(m1)),
                states = listOf(failed),
                settings = ListeningSettings(smartAutoplayEnabled = false)
            )
        assertEquals(AdvanceDecision.Stop, lib.advancer.onPlaybackEnded(cur, 600.0, "run-0"))
        assertEquals(listOf(m1), lib.queueKeys()) // kept for Retry / removal
    }

    @Test fun cleaningOffChannelPlaysWithoutPreparation() = runBlocking {
        val lib = TestLibrary(
            podcasts.map {
                if (it.feedUrl ==
                    FEED_A
                ) {
                    it.copy(cleaningEnabled = false)
                } else {
                    it
                }
            },
            episodes,
            queue = listOf(QueueEntry(m1))
        )
        runBlocking { lib.session.set(NowPlayingSession(cur, "run-0")) }
        assertEquals(m1, (lib.advancer.onPlaybackEnded(cur, 600.0, "run-0") as AdvanceDecision.Play).key)
    }

    @Test fun bingeShowIsEnteredAndKept() = runBlocking {
        val binge = podcasts.map { if (it.feedUrl == FEED_A) it.copy(isBinge = true) else it }
        val lib = TestLibrary(binge, episodes, states = listOf(ready(m1)))
        lib.advancer.startImmediately(cur)
        assertEquals(FEED_A, lib.advancer.activeBingeFeedUrl)
        // Oldest eligible after current: m1 then m2, ahead of other shows.
        assertEquals(listOf(m1, m2), lib.advancer.playbackPlan(cur).autoplay.map { it.key })
    }

    @Test fun startingImmediatelyKeepsInterruptedEpisodeFirst() = runBlocking {
        val lib = lib(queue = listOf(QueueEntry(m1), QueueEntry(m2)))
        lib.advancer.startImmediately(m2, interruptedPositionSeconds = 77.0)
        assertEquals(listOf(cur, m1), lib.queueKeys())
        assertEquals(77.0, lib.state(cur).positionSeconds, 0.0)
        assertEquals(m2, lib.session.session()!!.key)
    }

    @Test fun startingImmediatelyAfterFinishDoesNotRequeueFinishedEpisode() = runBlocking {
        val lib = lib(states = listOf(stateOf(cur).copy(isPlayed = true)))
        lib.advancer.startImmediately(m1)
        assertEquals(emptyList<Any>(), lib.queueKeys())
    }

    @Test fun replayStartResetsProgress() = runBlocking {
        val lib = lib(states = listOf(ready(m1).copy(isPlayed = true, positionSeconds = 500.0)))
        val session = lib.advancer.startImmediately(m1, QueueIntent.REPLAY)
        assertTrue(session.isReplay)
        assertEquals(0.0, lib.state(m1).positionSeconds, 0.0)
        assertFalse(lib.state(m1).isPlayed)
    }
}
