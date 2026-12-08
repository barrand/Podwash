package com.barrandfarm.podwash.data.listening

import androidx.room.withTransaction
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
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.core.repository.PodcastRepository
import com.barrandfarm.podwash.core.repository.QueueRepository
import com.barrandfarm.podwash.core.repository.SessionRepository
import com.barrandfarm.podwash.core.repository.TransactionRunner
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.db.QueueEntryEntity
import com.barrandfarm.podwash.data.settings.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Room implementations of the :core repository ports (core/repository/Repositories.kt).
// Every update runs in a Room transaction, which serializes writers, so a
// read-modify-write cannot interleave with another write; nested calls join
// the outer transaction. Flows are distinct, so they emit only real changes.

/** Room `withTransaction`; nested calls join the outer transaction. */
class RoomTransactionRunner(private val db: PodWashDatabase) : TransactionRunner {
    override suspend fun <T> inTransaction(block: suspend () -> T): T = db.withTransaction { block() }
}

class RoomPodcastRepository(private val db: PodWashDatabase, private val clock: Clock = Clock.System) :
    PodcastRepository {
    private val podcasts = db.podcasts()
    private val episodes = db.episodes()

    override fun observePodcasts(): Flow<List<Podcast>> =
        podcasts.observeAll().map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override fun observeEpisodes(feedUrl: String): Flow<List<Episode>> =
        episodes.observeForPodcast(feedUrl).map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override fun observeAllEpisodes(): Flow<List<Episode>> =
        episodes.observeAll().map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override suspend fun podcast(feedUrl: String): Podcast? = podcasts.get(feedUrl)?.toModel()

    override suspend fun episode(key: EpisodeKey): Episode? = episodes.get(key.feedUrl, key.episodeId)?.toModel()

    override suspend fun upsertPodcast(podcast: Podcast) = db.withTransaction {
        podcasts.upsert(podcast.toEntity(podcasts.get(podcast.feedUrl), clock.now()))
    }

    override suspend fun mergeEpisodes(feedUrl: String, episodes: List<Episode>) {
        require(episodes.all { it.key.feedUrl == feedUrl }) { "episodes must belong to $feedUrl" }
        db.withTransaction {
            val now = clock.now()
            val existing = episodes.map { it.key.episodeId }.chunked(500)
                .flatMap { this.episodes.getAll(feedUrl, it) }
                .associateBy { it.episodeId }
            this.episodes.upsert(episodes.map { it.toEntity(existing[it.key.episodeId], now) })
        }
    }

    override suspend fun updatePodcast(feedUrl: String, transform: (Podcast) -> Podcast): Podcast? =
        db.withTransaction {
            val current = podcasts.get(feedUrl) ?: return@withTransaction null
            val next = transform(current.toModel())
            require(next.feedUrl == feedUrl) { "feedUrl is the identity and cannot change" }
            podcasts.upsert(next.toEntity(current, clock.now()))
            next
        }

    /** Removes the show, its episodes and refresh state. History, state and queue rows are not touched. */
    override suspend fun removePodcast(feedUrl: String) {
        podcasts.delete(feedUrl)
    }
}

class RoomEpisodeStateRepository(private val db: PodWashDatabase, private val clock: Clock = Clock.System) :
    EpisodeStateRepository {
    private val dao = db.episodeState()

    override fun observeState(key: EpisodeKey): Flow<EpisodeState> = dao.observe(key.feedUrl, key.episodeId)
        .map { it?.toModel() ?: EpisodeState.initial(key) }
        .distinctUntilChanged()

    override fun observeStates(): Flow<Map<EpisodeKey, EpisodeState>> =
        dao.observeAll().map { rows -> rows.associate { row -> row.toModel().let { it.key to it } } }
            .distinctUntilChanged()

    override suspend fun state(key: EpisodeKey): EpisodeState =
        dao.get(key.feedUrl, key.episodeId)?.toModel() ?: EpisodeState.initial(key)

    override suspend fun update(key: EpisodeKey, transform: (EpisodeState) -> EpisodeState): EpisodeState =
        db.withTransaction {
            val next = transform(state(key))
            require(next.key == key) { "the key is the identity and cannot change" }
            dao.upsert(next.toEntity(clock.now()))
            next
        }

    override suspend fun deleteFeed(feedUrl: String) = dao.deleteFeed(feedUrl)
}

class RoomQueueRepository(private val db: PodWashDatabase) : QueueRepository {
    private val dao = db.queue()

    override fun observeQueue(): Flow<List<QueueEntry>> =
        dao.observe().map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override suspend fun entries(): List<QueueEntry> = dao.entries().map { it.toModel() }

    /**
     * Stores exactly the transform's list. The table's key allows each episode
     * once, so a list with a repeated key is rejected (core's `ManualQueue`
     * never produces one).
     */
    override suspend fun update(transform: (List<QueueEntry>) -> List<QueueEntry>): List<QueueEntry> =
        db.withTransaction {
            val next = transform(entries())
            require(next.map { it.key }.toSet().size == next.size) { "a queue holds each episode once" }
            dao.clear()
            dao.insertAll(
                next.mapIndexed { index, entry ->
                    QueueEntryEntity(entry.key.feedUrl, entry.key.episodeId, index, entry.intent.name)
                }
            )
            next
        }
}

class RoomHistoryRepository(private val db: PodWashDatabase) : HistoryRepository {
    private val dao = db.history()

    override fun observeEntries(): Flow<List<HistoryEntry>> =
        dao.observeAll().map { rows -> rows.map { it.toModel() } }.distinctUntilChanged()

    override suspend fun entry(key: EpisodeKey): HistoryEntry? = dao.get(key.feedUrl, key.episodeId)?.toModel()

    override suspend fun update(key: EpisodeKey, transform: (HistoryEntry?) -> HistoryEntry?): HistoryEntry? =
        db.withTransaction {
            val next = transform(entry(key))
            if (next == null) {
                dao.delete(key.feedUrl, key.episodeId)
            } else {
                require(next.key == key) { "the key is the identity and cannot change" }
                dao.upsert(next.toEntity())
            }
            next
        }
}

class RoomSessionRepository(private val db: PodWashDatabase) : SessionRepository {
    private val dao = db.session()

    override fun observeSession(): Flow<NowPlayingSession?> = dao.observe().map { it?.toModel() }.distinctUntilChanged()

    override suspend fun session(): NowPlayingSession? = dao.get()?.toModel()

    override suspend fun set(session: NowPlayingSession?) {
        if (session == null) dao.clear() else dao.upsert(session.toEntity())
    }
}

/** The two queue-relevant switches, stored in the app's DataStore settings. */
class DataStoreListeningSettingsRepository(private val settings: SettingsRepository) : ListeningSettingsRepository {
    override fun observeSettings(): Flow<ListeningSettings> = settings.settings.map {
        ListeningSettings(it.smartAutoplayEnabled, it.autoDownloadEnabled)
    }.distinctUntilChanged()

    override suspend fun settings(): ListeningSettings =
        settings.current().let { ListeningSettings(it.smartAutoplayEnabled, it.autoDownloadEnabled) }

    override suspend fun update(transform: (ListeningSettings) -> ListeningSettings): ListeningSettings {
        var result = ListeningSettings()
        settings.update { app ->
            val next = transform(ListeningSettings(app.smartAutoplayEnabled, app.autoDownloadEnabled))
            result = next
            app.copy(
                smartAutoplayEnabled = next.smartAutoplayEnabled,
                autoDownloadEnabled = next.automaticPreparationEnabled
            )
        }
        return result
    }
}

fun roomListeningStores(db: PodWashDatabase, settings: SettingsRepository, clock: Clock = Clock.System) =
    ListeningStores(
        podcasts = RoomPodcastRepository(db, clock),
        states = RoomEpisodeStateRepository(db, clock),
        queue = RoomQueueRepository(db),
        history = RoomHistoryRepository(db),
        session = RoomSessionRepository(db),
        settings = DataStoreListeningSettingsRepository(settings),
        transactions = RoomTransactionRunner(db)
    )
