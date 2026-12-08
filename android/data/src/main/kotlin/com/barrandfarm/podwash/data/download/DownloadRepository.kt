package com.barrandfarm.podwash.data.download

import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.DownloadEntity
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.feed.EpisodeRemovalListener
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow

interface DownloadRepository : EpisodeRemovalListener {
    fun observe(episodeId: String): Flow<DownloadEntity?>
    fun observeAll(): Flow<List<DownloadEntity>>

    /**
     * Queues a download of the episode's current enclosure. [automatic]
     * downloads wait for an unmetered network when [requireUnmeteredForAutomatic].
     * A download already queued or running is left alone.
     */
    suspend fun enqueue(
        episodeId: String,
        automatic: Boolean = false,
        requireUnmeteredForAutomatic: Boolean = true,
        expectedSha256: String? = null,
    ): DownloadEntity

    /** Stops a download and discards its partial file. */
    suspend fun cancel(episodeId: String)

    /** Re-queues a failed download, resuming from any partial file. */
    suspend fun retry(episodeId: String): DownloadEntity?

    /** Deletes the audio file and the download record. Listening state is not touched. */
    suspend fun remove(episodeId: String)

    /** The completed file, if it is still on disk. */
    suspend fun localFile(episodeId: String): File?

    /**
     * After process death or app update: drops records whose file vanished and
     * re-queues downloads that were in flight.
     */
    suspend fun reconcile()
}

class WorkManagerDownloadRepository(
    private val db: PodWashDatabase,
    private val workManager: WorkManager,
    private val downloader: EpisodeDownloader,
    private val directory: File,
    private val clock: Clock = Clock.System,
) : DownloadRepository {
    private val dao = db.downloads()

    override fun observe(episodeId: String) = dao.observe(episodeId)
    override fun observeAll() = dao.observeAll()

    override suspend fun enqueue(
        episodeId: String,
        automatic: Boolean,
        requireUnmeteredForAutomatic: Boolean,
        expectedSha256: String?,
    ): DownloadEntity {
        val record = db.withTransaction {
            val episode = db.episodes().get(episodeId)
                ?: throw IllegalArgumentException("Unknown episode $episodeId")
            val url = episode.audioUrl ?: throw IllegalArgumentException("Episode $episodeId has no enclosure")
            val existing = dao.get(episodeId)
            val active = existing?.status == DownloadStatus.Queued.name ||
                existing?.status == DownloadStatus.Downloading.name
            if (existing != null && (active || existing.status == DownloadStatus.Completed.name)) {
                return@withTransaction existing
            }
            val now = clock.now()
            DownloadEntity(
                episodeId = episodeId,
                remoteUrl = url,
                status = DownloadStatus.Queued.name,
                fileName = null,
                bytesDownloaded = existing?.bytesDownloaded ?: 0,
                totalBytes = existing?.totalBytes,
                expectedSha256 = expectedSha256,
                requireUnmetered = automatic && requireUnmeteredForAutomatic,
                attempts = existing?.attempts ?: 0,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now,
            ).also { dao.upsert(it) }
        }
        if (record.status == DownloadStatus.Queued.name) schedule(record, ExistingWorkPolicy.KEEP)
        return dao.get(episodeId) ?: record
    }

    override suspend fun cancel(episodeId: String) {
        workManager.cancelUniqueWork(workName(episodeId))
        val record = dao.get(episodeId) ?: return
        if (record.status != DownloadStatus.Completed.name) {
            dao.delete(episodeId)
            downloader.deleteFiles(episodeId)
        }
    }

    override suspend fun retry(episodeId: String): DownloadEntity? {
        val record = dao.get(episodeId)?.takeIf { it.status == DownloadStatus.Failed.name } ?: return null
        val queued = record.copy(status = DownloadStatus.Queued.name, failureReason = null, updatedAt = clock.now())
        dao.upsert(queued)
        schedule(queued, ExistingWorkPolicy.REPLACE)
        return queued
    }

    override suspend fun remove(episodeId: String) {
        workManager.cancelUniqueWork(workName(episodeId))
        dao.delete(episodeId)
        downloader.deleteFiles(episodeId)
    }

    override suspend fun onEpisodesRemoved(episodeIds: List<String>) = episodeIds.forEach { remove(it) }

    override suspend fun localFile(episodeId: String): File? {
        val record = dao.get(episodeId)?.takeIf { it.status == DownloadStatus.Completed.name } ?: return null
        return record.fileName?.let { File(directory, it) }?.takeIf { it.isFile }
    }

    override suspend fun reconcile() {
        for (record in dao.withStatus(DownloadStatus.Completed.name)) {
            if (record.fileName == null || !File(directory, record.fileName).isFile) dao.delete(record.episodeId)
        }
        val inFlight = dao.withStatus(DownloadStatus.Queued.name) + dao.withStatus(DownloadStatus.Downloading.name)
        for (record in inFlight) schedule(record, ExistingWorkPolicy.KEEP)
    }

    private fun schedule(record: DownloadEntity, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<EpisodeDownloadWorker>()
            .setInputData(workDataOf(EpisodeDownloadWorker.KEY_EPISODE_ID to record.episodeId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (record.requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(workName(record.episodeId), policy, request)
    }

    companion object {
        const val TAG = "podwash-download"
        fun workName(episodeId: String) = "download:$episodeId"
    }
}
