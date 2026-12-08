package com.barrandfarm.podwash.playback.queue

import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.library.PlaybackLibrary
import com.barrandfarm.podwash.playback.library.PlaybackPodcast
import com.barrandfarm.podwash.playback.library.ResumableEpisode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpNextOrderQueueTest {
    private fun ep(id: String) = PlaybackEpisode(id, id, mediaUri = "file:///$id.mp3")

    private class Library(var upNext: List<PlaybackEpisode>) : PlaybackLibrary {
        override suspend fun podcasts(): List<PlaybackPodcast> = emptyList()
        override suspend fun episodes(podcastId: String): List<PlaybackEpisode> = emptyList()
        override suspend fun queue(): List<PlaybackEpisode> = upNext
        override suspend fun recent(limit: Int): List<PlaybackEpisode> = emptyList()
        override suspend fun episode(id: String): PlaybackEpisode? = upNext.firstOrNull { it.id == id }
        override suspend fun lastPlayed(): ResumableEpisode? = null
    }

    @Test
    fun followsUpNextOrder() = runBlocking {
        val queue = UpNextOrderQueue(Library(listOf(ep("a"), ep("b"), ep("c"))))
        assertEquals("b", queue.next("a")?.episode?.id)
        assertEquals("c", queue.next("b")?.episode?.id)
        assertNull(queue.next("c"))
    }

    @Test
    fun anEpisodeOutsideUpNextIsFollowedByItsHead() = runBlocking {
        val queue = UpNextOrderQueue(Library(listOf(ep("a"), ep("b"))))
        assertEquals("a", queue.next("x")?.episode?.id)
        assertNull(UpNextOrderQueue(Library(emptyList())).next("x"))
        assertNull(UpNextOrderQueue(Library(listOf(ep("x")))).next("x"))
    }
}
