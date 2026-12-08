package com.barrandfarm.podwash.data.db

import com.barrandfarm.podwash.data.FEED
import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.RoomAnalysisJobRepository
import com.barrandfarm.podwash.data.episode
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.key
import com.barrandfarm.podwash.data.podcast
import com.barrandfarm.podwash.data.seed
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SchemaTest {
    private val db = inMemoryDatabase()
    private val clock = FakeClock()
    private val jobs = RoomAnalysisJobRepository(db, clock)

    @After
    fun tearDown() = db.close()

    @Test
    fun `the same episode id in two feeds is two episodes`() = runBlocking {
        db.seed(FEED, "shared")
        db.seed("https://y/feed", "shared")
        assertEquals("https://x/shared.mp3", db.episodes().get(FEED, "shared")!!.audioUrl)
        assertNotNull(db.episodes().get("https://y/feed", "shared"))
    }

    @Test
    fun `episodes order newest first with undated by first seen`() = runBlocking {
        db.podcasts().insert(podcast())
        db.episodes().upsert(
            listOf(
                episode("old", pubDate = 10),
                episode("undated", pubDate = null).copy(firstSeenAt = 50),
                episode("new", pubDate = 90),
            ),
        )
        assertEquals(listOf("new", "undated", "old"), db.episodes().getForPodcast(FEED).map { it.episodeId })
    }

    @Test
    fun `deleting a podcast cascades only to its catalog`() = runBlocking {
        db.seed(ids = arrayOf("a"))
        db.feedRefresh().upsert(FeedRefreshStateEntity(feedUrl = FEED, etag = "e"))
        db.podcasts().delete(FEED)
        assertNull(db.episodes().get(FEED, "a"))
        assertNull(db.feedRefresh().get(FEED))
    }

    @Test
    fun `analysis job lifecycle`() = runBlocking {
        db.seed(ids = arrayOf("a", "b"))
        jobs.enqueue(key("a"), "sha", "vosk-1", "work-1")
        jobs.enqueue(key("b"), "sha2", "vosk-1", null)
        jobs.update(key("a"), AnalysisJobStatus.Running, progress = 0.5f)
        assertEquals(setOf("a", "b"), jobs.unfinished().map { it.episodeId }.toSet())
        jobs.update(key("a"), AnalysisJobStatus.Failed, failureReason = "storage")
        assertEquals("storage", jobs.get(key("a"))!!.failureReason)
        jobs.enqueue(key("a"), "sha", "vosk-1", "work-2")
        jobs.update(key("a"), AnalysisJobStatus.Running)
        jobs.update(key("a"), AnalysisJobStatus.Completed)
        val done = jobs.get(key("a"))!!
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
        listOf(
            "podcasts", "episodes", "episode_state", "queue_entries", "listening_history",
            "now_playing_session", "analysis_jobs", "downloads", "feed_refresh_state",
        ).forEach { assertTrue(it, text.contains("\"tableName\": \"$it\"")) }
    }
}
