package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.queue.QueueAdvance
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackCoordinatorTest {
    private val a1 = episode(FEED_A, "a1", 1)
    private val a2 = episode(FEED_A, "a2", 2)
    private val b1 = episode(FEED_B, "b1", 3)

    private class Env(val t: TestStores, val player: FakePlayer, val graph: AppGraph)

    /** Smart Autoplay and automatic preparation off, so only Up Next drives handoffs. */
    private fun TestScope.env(): Env {
        val t = TestStores(
            listOf(Podcast(FEED_A, "Show A"), Podcast(FEED_B, "Show B")),
            listOf(a1, a2, b1),
            FakeSettingsRepository(AppSettings(smartAutoplayEnabled = false, autoDownloadEnabled = false))
        )
        val player = FakePlayer()
        return Env(t, player, testGraph(t, backgroundScope, player = player))
    }

    /** What the service does when it moves onto its planned item: report, then publish. */
    private fun Env.serviceMovesTo(to: EpisodeKey, reason: QueueAdvance.Reason, fromPositionMs: Long = 600_000) {
        val from = player.state.value.episode!!.id
        val toId = EpisodeIds.encode(to)
        graph.playbackQueue.onAdvanced(QueueAdvance(from, toId, reason, fromPositionMs, 600_000))
        player.mutableState.value = PlaybackState(
            episode = PlaybackEpisode(toId, to.episodeId, mediaUri = "file:///x"),
            durationMs = 600_000,
            isPlaying = true,
            playWhenReady = true
        )
    }

    private suspend fun TestStores.ready(key: EpisodeKey) =
        states.update(key) { it.copy(download = DownloadState.Downloaded, preparation = PreparationState.Ready) }

    @Test
    fun directPlayStartsASessionAndLoadsTheEpisode() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.graph.playback.play(a1.key)
        assertEquals(listOf(EpisodeIds.encode(a1.key) to null), e.player.played)
        assertEquals(a1.key, e.t.session.session()?.key)
    }

    @Test
    fun replayStartsFromTheBeginning() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.states.update(a1.key) { it.copy(positionSeconds = 300.0, isPlayed = true) }
        e.graph.playback.play(a1.key, QueueIntent.REPLAY)
        assertEquals(0L, e.player.played.single().second)
        assertEquals(0.0, e.t.states.state(a1.key).positionSeconds, 0.0)
    }

    @Test
    fun naturalEndDatesHistoryAndAdvancesToTheReadyUpNextEntry() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)

        e.player.end()

        assertTrue(e.t.states.state(a1.key).isPlayed)
        assertEquals(a1.key, e.t.history.entry(a1.key)?.key)
        assertEquals(EpisodeIds.encode(a2.key), e.player.played.last().first)
        assertEquals(a2.key, e.t.session.session()?.key)
        assertTrue(e.t.queue.entries().isEmpty())
    }

    @Test
    fun aHandoffWaitsForPreparationThenContinues() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)

        e.player.end()
        assertEquals(1, e.player.played.size)
        assertEquals(listOf(QueueEntry(a2.key)), e.t.queue.entries())

        e.t.ready(a2.key)
        e.graph.playback.resumePending()
        assertEquals(EpisodeIds.encode(a2.key), e.player.played.last().first)
    }

    @Test
    fun nothingLeftStopsAndClearsTheSession() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.graph.playback.play(a1.key)
        e.player.end()
        assertTrue("stop" in e.player.commands)
        assertNull(e.t.session.session())
    }

    @Test
    fun endOfEpisodeSleepRecordsCompletionButDoesNotAdvance() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)
        e.player.setSleepTimer(SleepTimerRequest.EndOfEpisode)

        e.player.end()
        assertTrue(e.t.states.state(a1.key).isPlayed)
        assertEquals(1, e.player.played.size)
        assertEquals(listOf(QueueEntry(a2.key)), e.t.queue.entries())
    }

    @Test
    fun nextKeepsThePositionAndPlaysTheNextReadyEntry() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)
        e.player.mutableState.value = e.player.state.value.copy(positionMs = 42_000)

        e.graph.playback.next()
        assertEquals(42.0, e.t.states.state(a1.key).positionSeconds, 0.0)
        assertEquals(EpisodeIds.encode(a2.key), e.player.played.last().first)
    }

    @Test
    fun launchRestoresTheSessionPausedWithoutLoadingThePlayer() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.states.update(a1.key) { it.copy(positionSeconds = 120.0) }
        e.t.session.set(NowPlayingSession(a1.key, "run-1"))

        e.graph.playback.restoreSession()
        assertEquals(RestoredEpisode(a1.key, 120.0), e.graph.playback.restored.value)
        assertTrue(e.player.played.isEmpty())

        e.graph.playback.togglePlayPause()
        assertEquals(listOf(EpisodeIds.encode(a1.key) to null), e.player.played)
        assertNull(e.graph.playback.restored.value)
    }

    @Test
    fun anEndedSessionAwaitingPreparationResumesItsHandoffWithoutDatingHistoryTwice() =
        runTest(UnconfinedTestDispatcher()) {
            val e = env()
            e.t.states.update(a1.key) { it.completed(600.0) }
            e.t.session.set(NowPlayingSession(a1.key, "run-1"))
            e.t.queue.update { listOf(QueueEntry(a2.key)) }
            e.t.ready(a2.key)
            e.t.history.update(a1.key) {
                com.barrandfarm.podwash.core.model.HistoryEntry(
                    a1.key,
                    a1.title,
                    "Show A",
                    a1.publishedAt,
                    completedAt = a1.publishedAt,
                    completedRunId = "run-1"
                )
            }

            e.graph.playback.restoreSession()

            assertEquals(a2.key, e.t.session.session()?.key)
            assertEquals(a2.key, e.graph.playback.restored.value?.key)
            assertTrue("never autoplays on launch", e.player.played.isEmpty())
            assertEquals(a1.publishedAt, e.t.history.entry(a1.key)?.completedAt)
        }

    @Test
    fun anEpisodeTheServiceLoadedOnItsOwnBecomesTheSession() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.player.play(EpisodeIds.encode(b1.key))
        assertEquals(b1.key, e.t.session.session()?.key)
    }

    @Test
    fun theServicePlansTheReadyUpNextEntryWithoutConsumingIt() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(b1.key), QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)

        // b1 is not prepared yet, so the ready a2 is planned (the rules play it first too).
        val next = e.graph.playbackQueue.next(EpisodeIds.encode(a1.key))
        assertEquals(EpisodeIds.encode(a2.key), next?.episode?.id)
        assertFalse(next!!.fromStart)
        assertEquals(listOf(QueueEntry(b1.key), QueueEntry(a2.key)), e.t.queue.entries())
        assertEquals(a1.key, e.t.session.session()?.key)
    }

    @Test
    fun nothingIsPlannedWhileTheHandoffWouldWait() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)
        assertNull(e.graph.playbackQueue.next(EpisodeIds.encode(a1.key)))
    }

    @Test
    fun aQueuedReplayIsPlannedFromTheStart() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key, QueueIntent.REPLAY)) }
        e.graph.playback.play(a1.key)
        assertTrue(e.graph.playbackQueue.next(EpisodeIds.encode(a1.key))!!.fromStart)
    }

    @Test
    fun aGaplessEndIsCommittedLikeAnEndedHandoff() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)

        e.serviceMovesTo(a2.key, QueueAdvance.Reason.ENDED)

        assertTrue(e.t.states.state(a1.key).isPlayed)
        assertEquals(a1.key, e.t.history.entry(a1.key)?.key)
        assertEquals(a2.key, e.t.session.session()?.key)
        assertTrue(e.t.queue.entries().isEmpty())
        assertEquals("the player was not reloaded", 1, e.player.played.size)
    }

    @Test
    fun nextFromAnotherControllerKeepsThePositionAndConsumesTheEntry() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)

        e.serviceMovesTo(a2.key, QueueAdvance.Reason.SKIPPED, fromPositionMs = 42_000)

        assertEquals(42.0, e.t.states.state(a1.key).positionSeconds, 0.0)
        assertFalse(e.t.states.state(a1.key).isPlayed)
        assertNull(e.t.history.entry(a1.key))
        assertEquals(a2.key, e.t.session.session()?.key)
        assertTrue(e.t.queue.entries().isEmpty())
    }

    @Test
    fun aMoveTheRulesNoLongerPickStillBecomesTheSession() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.graph.playback.play(a1.key)

        // Up Next was emptied after the plan was made; the player is already on b1.
        e.serviceMovesTo(b1.key, QueueAdvance.Reason.ENDED)

        assertTrue(e.t.states.state(a1.key).isPlayed)
        assertEquals(b1.key, e.t.session.session()?.key)
        assertEquals(1, e.player.played.size)
    }

    @Test
    fun appNextUsesThePlannedEpisodeWhenItIsStillTheRulesPick() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)
        e.player.mutableState.value = e.player.state.value.copy(upNext = listOf(EpisodeIds.encode(a2.key)))

        e.graph.playback.next()

        assertEquals(listOf("play", "next"), e.player.commands)
        assertEquals(listOf(QueueEntry(a2.key)), e.t.queue.entries())
    }

    @Test
    fun appNextIgnoresAStalePlan() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.playback.start()
        e.t.ready(a2.key)
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.graph.playback.play(a1.key)
        e.player.mutableState.value = e.player.state.value.copy(upNext = listOf(EpisodeIds.encode(b1.key)))

        e.graph.playback.next()

        assertFalse("next" in e.player.commands)
        assertEquals(EpisodeIds.encode(a2.key), e.player.played.last().first)
    }
}
