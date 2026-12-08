package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.repository.Clock
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.core.repository.memory.InMemoryEpisodeStateRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryHistoryRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryListeningSettingsRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryPodcastRepository
import com.barrandfarm.podwash.core.repository.memory.InMemoryQueueRepository
import com.barrandfarm.podwash.core.repository.memory.InMemorySessionRepository
import java.time.Instant
import kotlinx.coroutines.runBlocking

const val FEED_A = "https://a.example/feed"
const val FEED_B = "https://b.example/feed"
const val FEED_C = "https://c.example/feed"

fun key(feed: String, id: String) = EpisodeKey(feed, id)

fun day(n: Long): Instant = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(n * 86_400)

fun episode(feed: String, id: String, published: Long, audio: String? = "https://cdn.example/$id.mp3") =
    Episode(key(feed, id), "Title $id", day(published), audio)

/** Ready offline: verified download + preparation done. */
fun ready(k: EpisodeKey, position: Double = 0.0) = EpisodeState(
    k,
    positionSeconds = position,
    download = DownloadState.Downloaded,
    preparation = PreparationState.Ready
)

fun stateOf(k: EpisodeKey) = EpisodeState(k)

class MutableClock(var now: Instant = Instant.parse("2026-08-23T12:00:00Z")) : Clock {
    override fun now(): Instant = now
}

/** In-memory world for advancer / history tests. */
class TestLibrary(
    podcasts: List<Podcast>,
    episodes: List<Episode>,
    states: List<EpisodeState> = emptyList(),
    queue: List<QueueEntry> = emptyList(),
    settings: ListeningSettings = ListeningSettings()
) {
    val podcasts = InMemoryPodcastRepository(podcasts, episodes)
    val states = InMemoryEpisodeStateRepository(states)
    val queue = InMemoryQueueRepository(queue)
    val history = InMemoryHistoryRepository()
    val session = InMemorySessionRepository()
    val settings = InMemoryListeningSettingsRepository(settings)
    val stores = ListeningStores(this.podcasts, this.states, this.queue, this.history, this.session, this.settings)
    val clock = MutableClock()
    private var runs = 0
    val advancer = QueueAdvancer(stores, clock) { "run-${++runs}" }

    fun queueKeys() = runBlocking { queue.entries().map { it.key } }
    fun state(k: EpisodeKey) = runBlocking { states.state(k) }
    fun setState(s: EpisodeState) = runBlocking { states.update(s.key) { s } }
}
