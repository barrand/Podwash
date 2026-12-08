package com.barrandfarm.podwash.core.repository

import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.queue.FEED_A
import com.barrandfarm.podwash.core.queue.FEED_B
import com.barrandfarm.podwash.core.queue.episode
import com.barrandfarm.podwash.core.queue.key
import com.barrandfarm.podwash.core.repository.memory.InMemoryEpisodeStateRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryHistoryRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryPodcastRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryQueueRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InMemoryRepositoriesTest {
    @Test fun missingStateReadsAsInitialAndUpdatesAreObserved() = runBlocking {
        val repo = InMemoryEpisodeStateRepository()
        val k = key(FEED_A, "e")
        assertEquals(EpisodeState.initial(k), repo.state(k))
        repo.update(k) { it.copy(positionSeconds = 5.0) }
        assertEquals(5.0, repo.observeState(k).first().positionSeconds, 0.0)
        repo.deleteFeed(FEED_A)
        assertEquals(emptyMap<Any, Any>(), repo.observeStates().first())
    }

    @Test fun mergeKeepsOmittedEpisodesAndUnsubscribeHidesCatalog() = runBlocking {
        val repo = InMemoryPodcastRepository(listOf(Podcast(FEED_A, "A")))
        repo.mergeEpisodes(FEED_A, listOf(episode(FEED_A, "1", 1), episode(FEED_A, "2", 2)))
        repo.mergeEpisodes(FEED_A, listOf(episode(FEED_A, "2", 2).copy(title = "renamed")))
        assertEquals(
            setOf("1", "renamed"),
            repo.observeEpisodes(FEED_A).first().map {
                if (it.key.episodeId ==
                    "1"
                ) {
                    "1"
                } else {
                    it.title
                }
            }.toSet()
        )
        repo.removePodcast(FEED_A)
        assertNull(repo.episode(key(FEED_A, "1")))
        assertNull(repo.updatePodcast(FEED_B) { it })
    }

    @Test fun queueAndHistoryUpdatesAreAtomicTransforms() = runBlocking {
        val queue = InMemoryQueueRepository()
        queue.replace(listOf(QueueEntry(key(FEED_A, "1"))))
        assertEquals(1, queue.observeQueue().first().size)
        val history = InMemoryHistoryRepository()
        val k = key(FEED_A, "1")
        history.update(k) { com.barrandfarm.podwash.core.model.HistoryEntry(k, "t", "s", java.time.Instant.EPOCH) }
        history.update(k) { null }
        assertNull(history.entry(k))
    }
}
