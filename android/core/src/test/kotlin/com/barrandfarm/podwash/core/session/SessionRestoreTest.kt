package com.barrandfarm.podwash.core.session

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.queue.AdvanceDecision
import com.barrandfarm.podwash.core.queue.FEED_A
import com.barrandfarm.podwash.core.queue.TestLibrary
import com.barrandfarm.podwash.core.queue.episode
import com.barrandfarm.podwash.core.queue.key
import com.barrandfarm.podwash.core.queue.ready
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRestoreTest {
    private val k = key(FEED_A, "ep")
    private val next = key(FEED_A, "next")

    private fun lib(
        states: List<EpisodeState> = emptyList(),
        audio: String? = "https://cdn.example/ep.mp3",
        inCatalog: Boolean = true,
        queue: List<QueueEntry> = emptyList()
    ) = TestLibrary(
        listOf(Podcast(FEED_A, "Alpha")),
        listOfNotNull(episode(FEED_A, "ep", 1, audio).takeIf { inCatalog }, episode(FEED_A, "next", 2)),
        states,
        queue,
        ListeningSettings(smartAutoplayEnabled = false)
    ).also { runBlocking { it.session.set(NowPlayingSession(k, "run-7")) } }

    /** contracts/phase0/core-loop.v1.json `playback.resume.downloaded-episode`. */
    @Test fun downloadedEpisodeRestoresPausedAtSavedPositionOffline() = runBlocking {
        val rules = JSONObject(
            File(System.getProperty("podwash.contracts"), "phase0/core-loop.v1.json").readText()
        ).getJSONArray("rules")
        val rule = (0 until rules.length()).map(rules::getJSONObject).single {
            it.getString("id") ==
                "playback.resume.downloaded-episode"
        }
        val given = rule.getJSONObject("given")
        val expect = rule.getJSONObject("expect")
        val ek = key(FEED_A, given.getString("episodeId"))
        val lib = TestLibrary(
            listOf(Podcast(FEED_A, "Alpha")),
            listOf(episode(FEED_A, ek.episodeId, 1)),
            listOf(
                ready(
                    ek,
                    given.getDouble("positionSeconds")
                ).copy(
                    download = if (given.getBoolean(
                            "downloadPresent"
                        )
                    ) {
                        DownloadState.Downloaded
                    } else {
                        DownloadState.NotDownloaded
                    }
                )
            )
        )
        lib.session.set(NowPlayingSession(ek, "run"))
        val outcome = SessionRestore.restore(lib.stores) as RestoreOutcome.Restore
        assertEquals(expect.getString("episodeId"), outcome.episode.key.episodeId)
        assertEquals(expect.getDouble("positionSeconds"), outcome.positionSeconds, 0.0)
        assertEquals(expect.getBoolean("playWhenReady"), outcome.playWhenReady)
        // networkAvailable=false: only a local source can satisfy the rule.
        assertFalse(given.getBoolean("networkAvailable"))
        assertEquals(RestoreSource.LocalFile, outcome.source)
    }

    @Test fun noSession() = runBlocking {
        val lib = lib()
        lib.session.set(null)
        assertEquals(RestoreOutcome.NoSession, SessionRestore.restore(lib.stores))
    }

    @Test fun restoresActiveEpisodePositionRunAndQueueSnapshot() = runBlocking {
        val lib = lib(states = listOf(EpisodeState(k, positionSeconds = 127.5)), queue = listOf(QueueEntry(next)))
        val r = SessionRestore.restore(lib.stores) as RestoreOutcome.Restore
        assertEquals(127.5, r.positionSeconds, 0.0)
        assertEquals("run-7", r.playbackRunId)
        assertEquals(RestoreSource.Stream("https://cdn.example/ep.mp3"), r.source)
        assertEquals(listOf(QueueEntry(next)), r.upNext)
        assertFalse(r.endedAwaitingAdvance)
        assertFalse(r.playWhenReady)
    }

    @Test fun missingLocalFileFallsBackToStreamAndNoSourceClears() = runBlocking {
        val noAudio = lib(audio = null)
        assertEquals(RestoreOutcome.Cleared(ClearReason.NO_PLAYABLE_SOURCE), SessionRestore.restore(noAudio.stores))
        assertNull(noAudio.session.session())
        val localOnly = lib(states = listOf(EpisodeState(k, download = DownloadState.Downloaded)), audio = null)
        assertEquals(
            RestoreSource.LocalFile,
            (SessionRestore.restore(localOnly.stores) as RestoreOutcome.Restore).source
        )
    }

    @Test fun missingEpisodeClearsUnlessHistoryCanSupplyASubscribedSource() = runBlocking {
        val gone = lib(inCatalog = false)
        assertEquals(RestoreOutcome.Cleared(ClearReason.EPISODE_MISSING), SessionRestore.restore(gone.stores))
        assertNull(gone.session.session())

        val viaHistory = lib(inCatalog = false)
        viaHistory.history.update(k) { HistoryEntry(k, "From history", "Alpha", Instant.EPOCH, "https://cdn/h.mp3") }
        val r = SessionRestore.restore(viaHistory.stores) as RestoreOutcome.Restore
        assertEquals("From history", r.episode.title)

        val unsubscribed = SessionRestore.decide(
            NowPlayingSession(k),
            null,
            null,
            HistoryEntry(k, "t", "s", Instant.EPOCH, "https://cdn/h.mp3"),
            null,
            emptyList()
        )
        assertEquals(RestoreOutcome.Cleared(ClearReason.EPISODE_MISSING), unsubscribed)
    }

    @Test fun positionIsClampedToDuration() {
        val r = SessionRestore.decide(
            NowPlayingSession(k),
            Podcast(FEED_A, "Alpha"),
            episode(FEED_A, "ep", 1),
            null,
            EpisodeState(k, positionSeconds = 999.0, durationSeconds = 600.0),
            emptyList()
        ) as RestoreOutcome.Restore
        assertEquals(600.0, r.positionSeconds, 0.0)
    }

    @Test fun completedEpisodeWaitingForUpNextRestoresWithoutRedatingAndThenAdvances() = runBlocking {
        val lib = lib(
            queue = listOf(QueueEntry(next)),
            states = listOf(EpisodeState(next, download = DownloadState.Downloading()))
        )
        // Finishes while the next entry is still downloading: handoff waits, session kept.
        assertEquals(AdvanceDecision.Waiting(next), lib.advancer.onPlaybackEnded(k, 600.0, "run-7"))
        val dated = lib.history.entry(k)!!.completedAt

        // "Relaunch": a fresh advancer over the same stores.
        val r = SessionRestore.restore(lib.stores) as RestoreOutcome.Restore
        assertTrue(r.endedAwaitingAdvance)
        assertEquals("run-7", r.playbackRunId)
        lib.setState(ready(next))
        lib.clock.now = lib.clock.now.plusSeconds(86_400)
        val fresh = com.barrandfarm.podwash.core.queue.QueueAdvancer(lib.stores, lib.clock)
        val decision = fresh.onPlaybackEnded(k, 600.0, r.playbackRunId!!) as AdvanceDecision.Play
        assertEquals(next, decision.key)
        assertEquals(dated, lib.history.entry(k)!!.completedAt)
    }

    @Test fun finishedWithNothingNextClearsSoNothingRestores() = runBlocking {
        val lib = lib()
        assertEquals(AdvanceDecision.Stop, lib.advancer.onPlaybackEnded(k, 600.0, "run-7"))
        assertEquals(RestoreOutcome.NoSession, SessionRestore.restore(lib.stores))
    }
}
