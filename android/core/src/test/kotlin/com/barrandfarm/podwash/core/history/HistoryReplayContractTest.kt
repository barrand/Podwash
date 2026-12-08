package com.barrandfarm.podwash.core.history

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.core.queue.AdvanceDecision
import com.barrandfarm.podwash.core.queue.TestLibrary
import com.barrandfarm.podwash.core.queue.episode
import java.io.File
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Executes `contracts/phase0/history-replay.v1.json` against the Android rules. */
class HistoryReplayContractTest {
    private val contract = JSONObject(
        File(File(requireNotNull(System.getProperty("podwash.contracts"))), "phase0/history-replay.v1.json").readText()
    )
    private val given = contract.getJSONObject("given")
    private val entryJson = given.getJSONObject("queueEntry")
    private val replayKey = EpisodeKey(entryJson.getString("feedId"), entryJson.getString("episodeId"))
    private val previous = EpisodeKey("other-feed", "the-episode-that-just-ended")
    private val resume = given.getDouble("resumePositionSeconds")
    private val lastCompleted = Instant.parse(given.getString("lastCompletedAt"))

    private fun library(replayReady: Boolean): TestLibrary {
        assertEquals("historyReplay", entryJson.getString("intent"))
        val podcasts = listOf(Podcast(replayKey.feedUrl, "Test Feed"), Podcast(previous.feedUrl, "Other"))
        val episodes =
            listOf(episode(replayKey.feedUrl, replayKey.episodeId, 1), episode(previous.feedUrl, previous.episodeId, 2))
        val played = EpisodeState(replayKey, positionSeconds = resume, isPlayed = true).let {
            if (replayReady) {
                it.copy(download = DownloadState.Downloaded, preparation = PreparationState.Ready)
            } else {
                it.copy(download = DownloadState.Downloaded, preparation = PreparationState.Preparing)
            }
        }
        val lib = TestLibrary(
            podcasts,
            episodes,
            listOf(played),
            listOf(QueueEntry(replayKey, QueueIntent.REPLAY)),
            ListeningSettings(smartAutoplayEnabled = false)
        )
        runBlocking {
            lib.history.update(replayKey) {
                HistoryEntry(
                    replayKey,
                    "Title",
                    "Test Feed",
                    Instant.EPOCH,
                    completedAt = lastCompleted,
                    completedRunId = "first-run"
                )
            }
            lib.session.set(NowPlayingSession(previous, "previous-run"))
        }
        return lib
    }

    private fun assertExpect(lib: TestLibrary, expect: JSONObject) = runBlocking {
        if (expect.has("queueEntryPresent")) {
            assertEquals(expect.getBoolean("queueEntryPresent"), lib.queue.entries().any { it.key == replayKey })
        }
        if (expect.has("resumePositionSeconds")) {
            assertEquals(expect.getDouble("resumePositionSeconds"), lib.state(replayKey).positionSeconds, 0.0)
        }
        if (expect.has("startPositionSeconds")) {
            assertEquals(expect.getDouble("startPositionSeconds"), lib.state(replayKey).positionSeconds, 0.0)
        }
        if (expect.has("lastCompletedAt")) {
            assertEquals(Instant.parse(expect.getString("lastCompletedAt")), lib.history.entry(replayKey)?.completedAt)
        }
        if (expect.has("historyRowsForEpisode")) {
            val rows = lib.history.observeEntries().first().count { it.key == replayKey }
            assertEquals(expect.getInt("historyRowsForEpisode"), rows)
        }
    }

    /** Runs every transition; [pendingVariant] chooses how the first event is produced. */
    private fun run(pendingVariant: String) = runBlocking {
        val lib = library(replayReady = pendingVariant == "rejected")
        var staged: AdvanceDecision.Play? = null
        val transitions = contract.getJSONArray("transitions")
        for (i in 0 until transitions.length()) {
            val t = transitions.getJSONObject(i)
            when (val event = t.getString("event")) {
                "replayPreparationPendingOrRejected" -> {
                    val decision = lib.advancer.onPlaybackEnded(previous, 1200.0, "previous-run")
                    if (pendingVariant == "pending") {
                        assertEquals(AdvanceDecision.Waiting(replayKey), decision)
                        lib.setState(lib.state(replayKey).copy(preparation = PreparationState.Ready))
                        staged = lib.advancer.resumePendingAdvance() as AdvanceDecision.Play
                    } else {
                        staged = decision as AdvanceDecision.Play
                        lib.advancer.reject(staged)
                    }
                    assertTrue(staged.startsFromBeginning)
                }
                "playbackAcceptsExactQueuedReplay" -> assertTrue(
                    lib.advancer.accept(requireNotNull(staged), "replay-run")
                )
                "replayNaturallyFinishes" -> {
                    lib.clock.now = Instant.parse(t.getString("at"))
                    lib.advancer.onPlaybackEnded(replayKey, 1800.0, "replay-run")
                }
                else -> error("Unknown contract event $event")
            }
            assertExpect(lib, t.getJSONObject("expect"))
        }
    }

    @Test fun pendingReplayKeepsEntryUntilAccepted() = run("pending")

    @Test fun rejectedReplayKeepsEntryUntilAccepted() = run("rejected")
}
