package com.barrandfarm.podwash.data

import androidx.room.withTransaction
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.data.db.AnalysisJobEntity
import com.barrandfarm.podwash.data.db.AnalysisJobStatus
import com.barrandfarm.podwash.data.db.PodWashDatabase
import kotlinx.coroutines.flow.Flow

/** Durable bookkeeping for analysis jobs; :core has no port for this yet. */
interface AnalysisJobRepository {
    fun observe(key: EpisodeKey): Flow<AnalysisJobEntity?>
    suspend fun get(key: EpisodeKey): AnalysisJobEntity?
    suspend fun enqueue(key: EpisodeKey, sourceFingerprint: String?, pipelineVersion: String?, workId: String?)
    suspend fun update(key: EpisodeKey, status: AnalysisJobStatus, progress: Float? = null, failureReason: String? = null)
    /** Jobs that were queued or running, e.g. to re-attach after process death. */
    suspend fun unfinished(): List<AnalysisJobEntity>
    suspend fun delete(key: EpisodeKey)
}

class RoomAnalysisJobRepository(
    private val db: PodWashDatabase,
    private val clock: Clock = Clock.System,
) : AnalysisJobRepository {
    private val dao = db.analysisJobs()

    override fun observe(key: EpisodeKey) = dao.observe(key.feedUrl, key.episodeId)

    override suspend fun get(key: EpisodeKey) = dao.get(key.feedUrl, key.episodeId)

    override suspend fun enqueue(key: EpisodeKey, sourceFingerprint: String?, pipelineVersion: String?, workId: String?) =
        db.withTransaction {
            val now = clock.now()
            val previous = get(key)
            dao.upsert(
                AnalysisJobEntity(
                    feedUrl = key.feedUrl,
                    episodeId = key.episodeId,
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

    override suspend fun update(key: EpisodeKey, status: AnalysisJobStatus, progress: Float?, failureReason: String?) =
        db.withTransaction {
            val job = get(key) ?: return@withTransaction
            val now = clock.now()
            val starting = status == AnalysisJobStatus.Running && job.status != status.name
            dao.upsert(
                job.copy(
                    status = status.name,
                    progress = progress ?: if (status == AnalysisJobStatus.Completed) 1f else job.progress,
                    attempts = if (starting) job.attempts + 1 else job.attempts,
                    failureReason = if (status == AnalysisJobStatus.Failed) failureReason else null,
                    updatedAt = now,
                    completedAt = if (status == AnalysisJobStatus.Completed) now else null,
                ),
            )
        }

    override suspend fun unfinished() =
        dao.withStatus(listOf(AnalysisJobStatus.Queued.name, AnalysisJobStatus.Running.name))

    override suspend fun delete(key: EpisodeKey) = dao.delete(key.feedUrl, key.episodeId)
}
