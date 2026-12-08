package com.barrandfarm.podwash.data.db

import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.RoomAnalysisJobRepository
import com.barrandfarm.podwash.data.RoomEpisodeStateRepository
import com.barrandfarm.podwash.data.RoomListeningHistoryRepository
import com.barrandfarm.podwash.data.RoomQueueRepository
import com.barrandfarm.podwash.data.episode
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.seed
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseTest {
    private val db = inMemoryDatabase()
    private val clock = FakeClock()
    private val state = RoomEpisodeStateRepository(db, clock)
    private val queue = RoomQueueRepository(db, clock)
    private val history = RoomListeningHistoryRepository(db, clock)
    private val jobs = RoomAnalysisJobRepository(db, clock)

    @After
    fun tearDown() = db.close()

    @Test
    fun `episode metadata upsert keeps listening state`() = runBlocking {
        db.seed(ids = arrayOf("a"))
        state.savePosition("a", 42_000, durationMs = 90_000)
        state.setPlayed("a", true)
        db.episodes().upsert(listOf(episode("a", title = "Renamed")))

        val row = db.episodes().getWithState("a")!!
        assertEquals("Renamed", row.episode.title)
        assertEquals(42_000L, row.state!!.positionMs)
        assertEquals(90_000L, row.state!!.durationMs)
        assertTrue(row.state!!.played)
        assertEquals(clock.nowMs, row.state!!.playedAt)
    }

    @Test
    fun `episode state edits merge and unplaying clears the played time`() = runBlocking {
        db.seed(ids = arrayOf("a"))
        state.setPlayed("a", true)
        state.setDismissed("a", true)
        state.setCleaningEnabled("a", false)
        state.setPlayed("a", false)
        val row = state.get("a")!!
        assertFalse(row.played)
        assertNull(row.playedAt)
        assertTrue(row.dismissed)
        assertEquals(false, row.cleaningEnabled)
    }

    @Test
    fun `episodes list newest first with undated last`() = runBlocking {
        db.podcasts().insert(com.barrandfarm.podwash.data.podcast())
        db.episodes().upsert(listOf(episode("old", pubDate = 1), episode("none", pubDate = null), episode("new", pubDate = 9)))
        assertEquals(listOf("new", "old", "none"), db.episodes().getForPodcast("https://x/feed").map { it.episode.id })
    }

    @Test
    fun `new episodes exclude played and dismissed`() = runBlocking {
        db.seed(ids = arrayOf("a", "b", "c"))
        state.setPlayed("a", true)
        state.setDismissed("b", true)
        assertEquals(listOf("c"), db.episodes().observeNewEpisodes(10).first().map { it.episode.id })
    }

    @Test
    fun `deleting a podcast cascades to its rows but history survives`() = runBlocking {
        db.seed(ids = arrayOf("a", "b"))
        state.savePosition("a", 1)
        queue.add("a")
        jobs.enqueue("a", "fp", "v1", null)
        db.downloads().upsert(
            DownloadEntity(episodeId = "a", remoteUrl = "u", status = "Completed", fileName = "a.mp3", createdAt = 1, updatedAt = 1),
        )
        db.feedRefresh().upsert(FeedRefreshStateEntity(feedUrl = "https://x/feed", etag = "e"))
        val session = history.begin("a", 0)

        db.podcasts().delete("https://x/feed")

        assertNull(db.episodes().get("a"))
        assertNull(state.get("a"))
        assertTrue(queue.episodeIds().isEmpty())
        assertNull(jobs.get("a"))
        assertNull(db.downloads().get("a"))
        assertNull(db.feedRefresh().get("https://x/feed"))
        val kept = history.observeRecent().first().single()
        assertEquals(session, kept.id)
        assertEquals("Episode a", kept.episodeTitle)
        assertEquals("Show", kept.podcastTitle)
    }

    @Test
    fun `queue add, move, remove and replace keep a dense order`() = runBlocking {
        db.seed(ids = arrayOf("a", "b", "c", "d"))
        queue.add("a")
        queue.add("b")
        queue.add("c", index = 0)
        assertEquals(listOf("c", "a", "b"), queue.episodeIds())
        queue.add("b", index = 0) // already queued: moves
        assertEquals(listOf("b", "c", "a"), queue.episodeIds())
        queue.move("b", 99)
        assertEquals(listOf("c", "a", "b"), queue.episodeIds())
        queue.remove("a")
        assertEquals(listOf("c", "b"), queue.episodeIds())
        queue.replace(listOf("d", "c", "d"), source = "smart")
        assertEquals(listOf("d", "c"), queue.episodeIds())
        val entries = db.queue().entries()
        assertEquals(listOf(0, 1), entries.map { it.sortOrder })
        assertEquals(listOf("smart", "user"), entries.map { it.source })
        val observed = queue.observe().first()
        assertEquals(listOf("d", "c"), observed.map { it.episode.id })
    }

    @Test
    fun `history sessions record start and finish`() = runBlocking {
        db.seed(ids = arrayOf("a"))
        val id = history.begin("a", 5_000)
        clock.advanceMinutes(10)
        history.finish(id, 605_000, completed = true)
        val row = history.observeRecent().first().single()
        assertEquals(5_000L, row.startPositionMs)
        assertEquals(605_000L, row.endPositionMs)
        assertEquals(clock.nowMs, row.endedAt)
        assertTrue(row.completed)
        history.clear()
        assertTrue(history.observeRecent().first().isEmpty())
    }

    @Test
    fun `analysis job lifecycle`() = runBlocking {
        db.seed(ids = arrayOf("a", "b"))
        jobs.enqueue("a", "sha", "vosk-1", "work-1")
        jobs.enqueue("b", "sha2", "vosk-1", null)
        jobs.update("a", AnalysisJobStatus.Running, progress = 0.5f)
        assertEquals(setOf("a", "b"), jobs.unfinished().map { it.episodeId }.toSet())
        jobs.update("a", AnalysisJobStatus.Failed, failureReason = "storage")
        assertEquals("storage", jobs.get("a")!!.failureReason)
        jobs.enqueue("a", "sha", "vosk-1", "work-2")
        jobs.update("a", AnalysisJobStatus.Running)
        jobs.update("a", AnalysisJobStatus.Completed)
        val done = jobs.get("a")!!
        assertEquals(2, done.attempts)
        assertEquals(1f, done.progress)
        assertNotNull(done.completedAt)
        assertNull(done.failureReason)
        assertEquals(listOf("b"), jobs.unfinished().map { it.episodeId })
    }

    @Test
    fun `schema for the current version is exported`() {
        val schema = File("schemas/${PodWashDatabase::class.qualifiedName}/${PodWashDatabase.VERSION}.json")
        assertTrue("Run a build to export ${schema.path}", schema.isFile)
        val text = schema.readText()
        listOf("podcasts", "episodes", "episode_state", "queue_entries", "listening_history",
            "analysis_jobs", "downloads", "feed_refresh_state").forEach {
            assertTrue(it, text.contains("\"tableName\": \"$it\""))
        }
    }
}
