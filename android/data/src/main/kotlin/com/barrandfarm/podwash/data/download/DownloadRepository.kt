package com.barrandfarm.podwash.data.download

import androidx.room.withTransaction
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.repository.EpisodeStateRepository
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.DownloadEntity
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.feed.FeedRemovalListener
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow

/**
 * Episode downloads. The `downloads` row is the transfer record; every change
 * is mirrored into `EpisodeState.download` for the :core rules.
 */
interface DownloadRepository : FeedRemovalListener {
    fun observe(key: EpisodeKey): Flow<DownloadEntity?>
    fun observeAll(): Flow<List<DownloadEntity>>

    /**
     * Queues a download of the episode's current enclosure. [automatic]
     * downloads wait for an unmetered network when [requireUnmeteredForAutomatic].
     * A download already queued, running or complete is left alone, except that a
     * listener request (`automatic = false`) takes over an automatic one in flight: it
     * is no longer automatic and no longer waits for Wi-Fi.
     */
    suspend fun enqueue(
        key: EpisodeKey,
        automatic: Boolean = false,
        requireUnmeteredForAutomatic: Boolean = true,
        expectedSha256: String? = null
    ): DownloadEntity

    /** Stops a download and discards its partial file. A completed download is kept. */
    suspend fun cancel(key: EpisodeKey)

    /**
     * Re-queues a failed download, resuming from any partial file. A Retry is the
     * listener's, so the download is no longer automatic (its network rule is kept).
     */
    suspend fun retry(key: EpisodeKey): DownloadEntity?

    /** Deletes the audio file and the download record. Position and played state are kept. */
    suspend fun remove(key: EpisodeKey)

    /** The completed file, if it is still on disk. */
    suspend fun localFile(key: EpisodeKey): File?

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
    private val states: EpisodeStateRepository,
    private val clock: Clock = Clock.System
) : DownloadRepository {
    private val dao = db.downloads()

    override fun observe(key: EpisodeKey) = dao.observe(key.feedUrl, key.episodeId)
    override fun observeAll() = dao.observeAll()

    override suspend fun enqueue(
        key: EpisodeKey,
        automatic: Boolean,
        requireUnmeteredForAutomatic: Boolean,
        expectedSha256: String?
    ): DownloadEntity {
        var takenOverFromWifiWait = false
        val record = db.withTransaction {
            val episode = db.episodes().get(key.feedUrl, key.episodeId)
                ?: throw IllegalArgumentException("Unknown episode $key")
            val url = episode.audioUrl ?: throw IllegalArgumentException("Episode $key has no enclosure")
            val existing = dao.get(key.feedUrl, key.episodeId)
            if (existing != null && existing.status != DownloadStatus.Failed.name) {
                if (automatic || !existing.automatic || existing.status == DownloadStatus.Completed.name) {
                    return@withTransaction existing
                }
                // The listener asked for an episode the window was already fetching.
                takenOverFromWifiWait = existing.requireUnmetered
                return@withTransaction existing.copy(
                    automatic = false,
                    requireUnmetered = false,
                    updatedAt = clock.now()
                )
                    .also { dao.upsert(it) }
            }
            val now = clock.now()
            DownloadEntity(
                feedUrl = key.feedUrl,
                episodeId = key.episodeId,
                remoteUrl = url,
                status = DownloadStatus.Queued.name,
                fileName = null,
                bytesDownloaded = existing?.bytesDownloaded ?: 0,
                totalBytes = existing?.totalBytes,
                expectedSha256 = expectedSha256,
                requireUnmetered = automatic && requireUnmeteredForAutomatic,
                automatic = automatic,
                attempts = existing?.attempts ?: 0,
                createdAt = existing?.createdAt ?: now,
                updatedAt = now
            ).also {
                dao.upsert(it)
                states.update(key) { s -> s.copy(download = DownloadState.Downloading(null)) }
            }
        }
        when {
            // Drop the Wi-Fi constraint; the worker resumes from the partial file.
            takenOverFromWifiWait -> schedule(record, ExistingWorkPolicy.REPLACE)
            record.status == DownloadStatus.Queued.name -> schedule(record, ExistingWorkPolicy.KEEP)
        }
        return dao.get(key.feedUrl, key.episodeId) ?: record
    }

    override suspend fun cancel(key: EpisodeKey) {
        workManager.cancelUniqueWork(workName(key))
        db.withTransaction {
            val record = dao.get(key.feedUrl, key.episodeId) ?: return@withTransaction
            if (record.status != DownloadStatus.Completed.name) {
                dao.delete(key.feedUrl, key.episodeId)
                states.update(key) { it.copy(download = DownloadState.NotDownloaded) }
                downloader.deleteFiles(DownloadPaths.fileNameStem(key))
            }
        }
    }

    override suspend fun retry(key: EpisodeKey): DownloadEntity? {
        val queued = db.withTransaction {
            val record = dao.get(key.feedUrl, key.episodeId)
                ?.takeIf { it.status == DownloadStatus.Failed.name } ?: return@withTransaction null
            record.copy(
                status = DownloadStatus.Queued.name,
                failureReason = null,
                automatic = false,
                updatedAt = clock.now()
            ).also {
                dao.upsert(it)
                states.update(key) { s -> s.copy(download = DownloadState.Downloading(null)) }
            }
        } ?: return null
        schedule(queued, ExistingWorkPolicy.REPLACE)
        return queued
    }

    override suspend fun remove(key: EpisodeKey) {
        workManager.cancelUniqueWork(workName(key))
        db.withTransaction {
            dao.delete(key.feedUrl, key.episodeId)
            if (states.state(key).download != DownloadState.NotDownloaded) {
                states.update(key) { it.copy(download = DownloadState.NotDownloaded) }
            }
        }
        downloader.deleteFiles(DownloadPaths.fileNameStem(key))
    }

    override suspend fun onFeedRemoved(feedUrl: String) {
        for (record in dao.forPodcast(feedUrl)) remove(EpisodeKey(record.feedUrl, record.episodeId))
    }

    override suspend fun localFile(key: EpisodeKey): File? {
        val record = dao.get(key.feedUrl, key.episodeId)
            ?.takeIf { it.status == DownloadStatus.Completed.name } ?: return null
        return record.fileName?.let { File(directory, it) }?.takeIf { it.isFile }
    }

    override suspend fun reconcile() {
        for (record in dao.withStatus(DownloadStatus.Completed.name)) {
            if (record.fileName == null || !File(directory, record.fileName).isFile) {
                remove(EpisodeKey(record.feedUrl, record.episodeId))
            }
        }
        val inFlight = dao.withStatus(DownloadStatus.Queued.name) + dao.withStatus(DownloadStatus.Downloading.name)
        for (record in inFlight) schedule(record, ExistingWorkPolicy.KEEP)
    }

    private fun schedule(record: DownloadEntity, policy: ExistingWorkPolicy) {
        val key = EpisodeKey(record.feedUrl, record.episodeId)
        val request = OneTimeWorkRequestBuilder<EpisodeDownloadWorker>()
            .setInputData(
                workDataOf(
                    EpisodeDownloadWorker.KEY_FEED_URL to record.feedUrl,
                    EpisodeDownloadWorker.KEY_EPISODE_ID to record.episodeId
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(
                        if (record.requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED
                    )
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(workName(key), policy, request)
    }

    companion object {
        const val TAG = "podwash-download"
        fun workName(key: EpisodeKey) = "download:" + DownloadPaths.fileNameStem(key)
    }
}
