package com.barrandfarm.podwash.data

import androidx.room.withTransaction
import com.barrandfarm.podwash.data.db.AnalysisJobEntity
import com.barrandfarm.podwash.data.db.AnalysisJobStatus
import com.barrandfarm.podwash.data.db.EpisodeStateEntity
import com.barrandfarm.podwash.data.db.ListeningHistoryEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.db.QueueEntryEntity
import com.barrandfarm.podwash.data.db.QueuedEpisode
import kotlinx.coroutines.flow.Flow

/** Listening state per episode. Storage only: the played/resume rules belong to :core. */
interface EpisodeStateRepository {
    fun observe(episodeId: String): Flow<EpisodeStateEntity?>
    suspend fun get(episodeId: String): EpisodeStateEntity?
    suspend fun savePosition(episodeId: String, positionMs: Long, durationMs: Long? = null)
    suspend fun setPlayed(episodeId: String, played: Boolean)
    suspend fun setDismissed(episodeId: String, dismissed: Boolean)
    suspend fun setCleaningEnabled(episodeId: String, enabled: Boolean?)
}

/** The play queue as an ordered list of episode ids. Ordering policy lives in :core. */
interface QueueRepository {
    fun observe(): Flow<List<QueuedEpisode>>
    suspend fun episodeIds(): List<String>
    /** Appends, or moves an already-queued episode to [index] (end when null). */
    suspend fun add(episodeId: String, index: Int? = null, source: String = "user")
    suspend fun remove(episodeId: String)
    suspend fun move(episodeId: String, toIndex: Int)
    /** Replaces the whole queue; ids not in an episode row are rejected by the foreign key. */
    suspend fun replace(episodeIds: List<String>, source: String = "user")
    suspend fun clear()
}

interface ListeningHistoryRepository {
    fun observeRecent(limit: Int = 100): Flow<List<ListeningHistoryEntity>>
    /** Starts a session row and returns its id; titles are copied from the library. */
    suspend fun begin(episodeId: String, positionMs: Long): Long
    suspend fun finish(sessionId: Long, positionMs: Long, completed: Boolean)
    suspend fun clear()
}

interface AnalysisJobRepository {
    fun observe(episodeId: String): Flow<AnalysisJobEntity?>
    suspend fun get(episodeId: String): AnalysisJobEntity?
    suspend fun enqueue(episodeId: String, sourceFingerprint: String?, pipelineVersion: String?, workId: String?)
    suspend fun update(
        episodeId: String,
        status: AnalysisJobStatus,
        progress: Float? = null,
        failureReason: String? = null,
    )
    /** Jobs that were queued or running, e.g. to re-attach after process death. */
    suspend fun unfinished(): List<AnalysisJobEntity>
    suspend fun delete(episodeId: String)
}

class RoomEpisodeStateRepository(
    private val db: PodWashDatabase,
    private val clock: Clock = Clock.System,
) : EpisodeStateRepository {
    private val dao = db.episodeState()

    override fun observe(episodeId: String) = dao.observe(episodeId)

    override suspend fun get(episodeId: String) = dao.get(episodeId)

    private suspend fun edit(episodeId: String, change: (EpisodeStateEntity) -> EpisodeStateEntity) {
        db.withTransaction {
            val now = clock.now()
            val current = dao.get(episodeId) ?: EpisodeStateEntity(episodeId = episodeId, updatedAt = now)
            dao.upsert(change(current).copy(updatedAt = now))
        }
    }

    override suspend fun savePosition(episodeId: String, positionMs: Long, durationMs: Long?) =
        edit(episodeId) {
            it.copy(
                positionMs = positionMs.coerceAtLeast(0),
                durationMs = durationMs ?: it.durationMs,
                lastPlayedAt = clock.now(),
            )
        }

    override suspend fun setPlayed(episodeId: String, played: Boolean) = edit(episodeId) {
        it.copy(played = played, playedAt = if (played) clock.now() else null)
    }

    override suspend fun setDismissed(episodeId: String, dismissed: Boolean) =
        edit(episodeId) { it.copy(dismissed = dismissed) }

    override suspend fun setCleaningEnabled(episodeId: String, enabled: Boolean?) =
        edit(episodeId) { it.copy(cleaningEnabled = enabled) }
}

class RoomQueueRepository(
    private val db: PodWashDatabase,
    private val clock: Clock = Clock.System,
) : QueueRepository {
    private val dao = db.queue()

    override fun observe() = dao.observe()

    override suspend fun episodeIds() = dao.entries().map { it.episodeId }

    private suspend fun rewrite(change: (MutableList<QueueEntryEntity>) -> Unit) {
        db.withTransaction {
            val entries = dao.entries().toMutableList()
            change(entries)
            dao.clear()
            dao.insertAll(entries.mapIndexed { index, entry -> entry.copy(sortOrder = index) })
        }
    }

    override suspend fun add(episodeId: String, index: Int?, source: String) = rewrite { entries ->
        val existing = entries.indexOfFirst { it.episodeId == episodeId }
        val entry = if (existing >= 0) {
            entries.removeAt(existing)
        } else {
            QueueEntryEntity(episodeId = episodeId, sortOrder = 0, addedAt = clock.now(), source = source)
        }
        entries.add((index ?: entries.size).coerceIn(0, entries.size), entry)
    }

    override suspend fun remove(episodeId: String) = rewrite { entries ->
        entries.removeAll { it.episodeId == episodeId }
    }

    override suspend fun move(episodeId: String, toIndex: Int) = rewrite { entries ->
        val from = entries.indexOfFirst { it.episodeId == episodeId }
        if (from >= 0) entries.add(toIndex.coerceIn(0, entries.size - 1), entries.removeAt(from))
    }

    override suspend fun replace(episodeIds: List<String>, source: String) = rewrite { entries ->
        val previous = entries.associateBy { it.episodeId }
        val now = clock.now()
        entries.clear()
        episodeIds.distinct().forEach { id ->
            entries.add(previous[id] ?: QueueEntryEntity(episodeId = id, sortOrder = 0, addedAt = now, source = source))
        }
    }

    override suspend fun clear() = dao.clear()
}

class RoomListeningHistoryRepository(
    private val db: PodWashDatabase,
    private val clock: Clock = Clock.System,
) : ListeningHistoryRepository {
    private val dao = db.history()

    override fun observeRecent(limit: Int) = dao.observeRecent(limit)

    override suspend fun begin(episodeId: String, positionMs: Long): Long {
        val episode = db.episodes().get(episodeId)
        val podcast = episode?.let { db.podcasts().get(it.podcastFeedUrl) }
        return dao.insert(
            ListeningHistoryEntity(
                episodeId = episodeId,
                episodeTitle = episode?.title ?: episodeId,
                podcastFeedUrl = episode?.podcastFeedUrl,
                podcastTitle = podcast?.title,
                startedAt = clock.now(),
                endedAt = null,
                startPositionMs = positionMs,
                endPositionMs = null,
            ),
        )
    }

    override suspend fun finish(sessionId: Long, positionMs: Long, completed: Boolean) =
        dao.finish(sessionId, clock.now(), positionMs, completed)

    override suspend fun clear() = dao.clear()
}

class RoomAnalysisJobRepository(
    private val db: PodWashDatabase,
    private val clock: Clock = Clock.System,
) : AnalysisJobRepository {
    private val dao = db.analysisJobs()

    override fun observe(episodeId: String) = dao.observe(episodeId)

    override suspend fun get(episodeId: String) = dao.get(episodeId)

    override suspend fun enqueue(
        episodeId: String,
        sourceFingerprint: String?,
        pipelineVersion: String?,
        workId: String?,
    ) = db.withTransaction {
        val now = clock.now()
        val previous = dao.get(episodeId)
        dao.upsert(
            AnalysisJobEntity(
                episodeId = episodeId,
                status = AnalysisJobStatus.Queued.name,
                sourceFingerprint = sourceFingerprint,
                pipelineVersion = pipelineVersion,
                attempts = previous?.attempts ?: 0,
                workId = workId,
                createdAt = previous?.createdAt ?: now,
                updatedAt = now,
            ),
        )
    }

    override suspend fun update(
        episodeId: String,
        status: AnalysisJobStatus,
        progress: Float?,
        failureReason: String?,
    ) = db.withTransaction {
        val job = dao.get(episodeId) ?: return@withTransaction
        val now = clock.now()
        dao.upsert(
            job.copy(
                status = status.name,
                progress = progress ?: if (status == AnalysisJobStatus.Completed) 1f else job.progress,
                attempts = if (status == AnalysisJobStatus.Running && job.status != status.name) job.attempts + 1 else job.attempts,
                failureReason = if (status == AnalysisJobStatus.Failed) failureReason else null,
                updatedAt = now,
                completedAt = if (status == AnalysisJobStatus.Completed) now else null,
            ),
        )
    }

    override suspend fun unfinished() =
        dao.withStatus(listOf(AnalysisJobStatus.Queued.name, AnalysisJobStatus.Running.name))

    override suspend fun delete(episodeId: String) = dao.delete(episodeId)
}
