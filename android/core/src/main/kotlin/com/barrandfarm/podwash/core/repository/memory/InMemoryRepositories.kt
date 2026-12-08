package com.barrandfarm.podwash.core.repository.memory

import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.repository.EpisodeStateRepository
import com.barrandfarm.podwash.core.repository.HistoryRepository
import com.barrandfarm.podwash.core.repository.ListeningSettingsRepository
import com.barrandfarm.podwash.core.repository.PodcastRepository
import com.barrandfarm.podwash.core.repository.QueueRepository
import com.barrandfarm.podwash.core.repository.SessionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet

/*
 * Thread-safe in-memory implementations of the core repository ports, for unit tests in
 * any module and for previews. Each write is an atomic compare-and-set on a StateFlow.
 */

class InMemoryPodcastRepository(podcasts: List<Podcast> = emptyList(), episodes: List<Episode> = emptyList()) :
    PodcastRepository {
    private val shows = MutableStateFlow(podcasts.associateBy { it.feedUrl })
    private val catalog = MutableStateFlow(episodes.associateBy { it.key })

    override fun observePodcasts(): Flow<List<Podcast>> = shows.map { it.values.toList() }.distinctUntilChanged()

    override fun observeEpisodes(feedUrl: String): Flow<List<Episode>> =
        catalog.map { all -> all.values.filter { it.key.feedUrl == feedUrl } }.distinctUntilChanged()

    override fun observeAllEpisodes(): Flow<List<Episode>> = catalog.map { it.values.toList() }.distinctUntilChanged()

    override suspend fun podcast(feedUrl: String): Podcast? = shows.value[feedUrl]

    override suspend fun episode(key: EpisodeKey): Episode? =
        catalog.value[key]?.takeIf { shows.value.containsKey(key.feedUrl) }

    override suspend fun upsertPodcast(podcast: Podcast) {
        shows.updateAndGet { it + (podcast.feedUrl to podcast) }
    }

    override suspend fun mergeEpisodes(feedUrl: String, episodes: List<Episode>) {
        require(episodes.all { it.key.feedUrl == feedUrl }) { "episodes must belong to $feedUrl" }
        catalog.updateAndGet { it + episodes.associateBy { e -> e.key } }
    }

    override suspend fun updatePodcast(feedUrl: String, transform: (Podcast) -> Podcast): Podcast? {
        var result: Podcast? = null
        shows.updateAndGet { all ->
            val current = all[feedUrl] ?: return@updateAndGet all.also { result = null }
            val next = transform(current)
            require(next.feedUrl == feedUrl) { "feedUrl is the identity and cannot change" }
            result = next
            all + (feedUrl to next)
        }
        return result
    }

    override suspend fun removePodcast(feedUrl: String) {
        shows.updateAndGet { it - feedUrl }
        catalog.updateAndGet { all -> all.filterKeys { it.feedUrl != feedUrl } }
    }
}

class InMemoryEpisodeStateRepository(initial: List<EpisodeState> = emptyList()) : EpisodeStateRepository {
    private val states = MutableStateFlow(initial.associateBy { it.key })

    override fun observeState(key: EpisodeKey): Flow<EpisodeState> =
        states.map { it[key] ?: EpisodeState.initial(key) }.distinctUntilChanged()

    override fun observeStates(): Flow<Map<EpisodeKey, EpisodeState>> = states

    override suspend fun state(key: EpisodeKey): EpisodeState = states.value[key] ?: EpisodeState.initial(key)

    override suspend fun update(key: EpisodeKey, transform: (EpisodeState) -> EpisodeState): EpisodeState {
        var result: EpisodeState? = null
        states.updateAndGet { all ->
            val next = transform(all[key] ?: EpisodeState.initial(key))
            require(next.key == key) { "key is the identity and cannot change" }
            result = next
            all + (key to next)
        }
        return result!!
    }

    override suspend fun deleteFeed(feedUrl: String) {
        states.updateAndGet { all -> all.filterKeys { it.feedUrl != feedUrl } }
    }
}

class InMemoryQueueRepository(initial: List<QueueEntry> = emptyList()) : QueueRepository {
    private val queue = MutableStateFlow(initial)

    override fun observeQueue(): Flow<List<QueueEntry>> = queue

    override suspend fun entries(): List<QueueEntry> = queue.value

    override suspend fun update(transform: (List<QueueEntry>) -> List<QueueEntry>): List<QueueEntry> =
        queue.updateAndGet(transform)
}

class InMemoryHistoryRepository(initial: List<HistoryEntry> = emptyList()) : HistoryRepository {
    private val rows = MutableStateFlow(initial.associateBy { it.key })

    override fun observeEntries(): Flow<List<HistoryEntry>> = rows.map { it.values.toList() }.distinctUntilChanged()

    override suspend fun entry(key: EpisodeKey): HistoryEntry? = rows.value[key]

    override suspend fun update(key: EpisodeKey, transform: (HistoryEntry?) -> HistoryEntry?): HistoryEntry? {
        var result: HistoryEntry? = null
        rows.updateAndGet { all ->
            val next = transform(all[key])
            result = next
            if (next == null) {
                all - key
            } else {
                require(next.key == key) { "key is the identity and cannot change" }
                all + (key to next)
            }
        }
        return result
    }
}

class InMemorySessionRepository(initial: NowPlayingSession? = null) : SessionRepository {
    private val session = MutableStateFlow(initial)

    override fun observeSession(): Flow<NowPlayingSession?> = session

    override suspend fun session(): NowPlayingSession? = session.value

    override suspend fun set(session: NowPlayingSession?) {
        this.session.value = session
    }
}

class InMemoryListeningSettingsRepository(initial: ListeningSettings = ListeningSettings()) :
    ListeningSettingsRepository {
    private val settings = MutableStateFlow(initial)

    override fun observeSettings(): Flow<ListeningSettings> = settings

    override suspend fun settings(): ListeningSettings = settings.value

    override suspend fun update(transform: (ListeningSettings) -> ListeningSettings): ListeningSettings =
        settings.updateAndGet(transform)
}
