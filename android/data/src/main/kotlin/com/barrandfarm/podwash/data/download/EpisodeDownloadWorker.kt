package com.barrandfarm.podwash.data.download

import android.content.Context
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.repository.EpisodeStateRepository
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.DownloadEntity
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.db.PodWashDatabase

/** Builds the notification for a long download; the app owns channels and icons. */
fun interface DownloadForegroundInfo {
    fun create(context: Context, key: EpisodeKey, title: String, bytes: Long, total: Long?): ForegroundInfo
}

/**
 * Runs one [EpisodeDownloader] attempt for the input key. Progress goes to
 * WorkManager ([KEY_BYTES], [KEY_TOTAL]), the download row and
 * `EpisodeState.download`. Transport failures retry with WorkManager backoff up
 * to [maxAttempts]; a stop by the system keeps the partial file for next time.
 */
class EpisodeDownloadWorker(
    context: Context,
    params: WorkerParameters,
    private val db: PodWashDatabase,
    private val downloader: EpisodeDownloader,
    private val states: EpisodeStateRepository,
    private val clock: Clock = Clock.System,
    private val foregroundInfo: DownloadForegroundInfo? = null,
    private val maxAttempts: Int = 5
) : CoroutineWorker(context, params) {
    private val dao = db.downloads()

    override suspend fun doWork(): Result {
        val feedUrl = inputData.getString(KEY_FEED_URL) ?: return Result.failure()
        val episodeId = inputData.getString(KEY_EPISODE_ID) ?: return Result.failure()
        val key = EpisodeKey(feedUrl, episodeId)
        val record = dao.get(feedUrl, episodeId) ?: return Result.success() // removed meanwhile
        if (record.status == DownloadStatus.Completed.name) return Result.success()
        val title = db.episodes().get(feedUrl, episodeId)?.title ?: episodeId
        foregroundInfo?.let {
            try {
                setForeground(it.create(applicationContext, key, title, record.bytesDownloaded, record.totalBytes))
            } catch (_: IllegalStateException) {
                // Not allowed from the background on this OS version; run as normal work.
            }
        }
        dao.upsert(
            record.copy(
                status = DownloadStatus.Downloading.name,
                attempts = record.attempts + 1,
                updatedAt = clock.now()
            )
        )

        var lastDbWrite = 0L
        val stem = DownloadPaths.fileNameStem(key)
        val result = downloader.download(DownloadRequest(stem, record.remoteUrl, record.expectedSha256)) {
                bytes,
                total
            ->
            setProgress(workDataOf(KEY_BYTES to bytes, KEY_TOTAL to (total ?: -1L)))
            val now = clock.now()
            if (now - lastDbWrite >= DB_PROGRESS_INTERVAL_MS || bytes == total) {
                lastDbWrite = now
                db.withTransaction {
                    if (dao.get(feedUrl, episodeId) == null) return@withTransaction
                    dao.updateProgress(feedUrl, episodeId, DownloadStatus.Downloading.name, bytes, total, now)
                    val fraction = total?.takeIf { it > 0 }?.let { bytes.toDouble() / it }
                    states.update(key) { it.copy(download = DownloadState.Downloading(fraction)) }
                }
            }
        }

        return db.withTransaction {
            val current = dao.get(feedUrl, episodeId) ?: run {
                downloader.deleteFiles(stem) // removed while running
                return@withTransaction Result.success()
            }
            finish(key, current, result)
        }
    }

    private suspend fun finish(key: EpisodeKey, current: DownloadEntity, result: DownloadResult): Result {
        val now = clock.now()
        suspend fun fail(reason: String): Result {
            dao.upsert(current.copy(status = DownloadStatus.Failed.name, failureReason = reason, updatedAt = now))
            states.update(key) { it.copy(download = DownloadState.Failed(reason)) }
            return Result.failure(workDataOf(KEY_FAILURE to reason))
        }
        return when (result) {
            is DownloadResult.Completed -> {
                dao.upsert(
                    current.copy(
                        status = DownloadStatus.Completed.name,
                        fileName = result.file.name,
                        bytesDownloaded = result.bytes,
                        totalBytes = result.bytes,
                        sha256 = result.sha256,
                        failureReason = null,
                        updatedAt = now,
                        completedAt = now
                    )
                )
                states.update(key) { it.copy(download = DownloadState.Downloaded) }
                Result.success(workDataOf(KEY_BYTES to result.bytes))
            }
            is DownloadResult.Retryable -> if (runAttemptCount + 1 < maxAttempts) {
                dao.upsert(
                    current.copy(status = DownloadStatus.Queued.name, failureReason = result.reason, updatedAt = now)
                )
                Result.retry()
            } else {
                fail(result.reason)
            }
            is DownloadResult.Failed -> fail(result.reason)
        }
    }

    companion object {
        const val KEY_FEED_URL = "feedUrl"
        const val KEY_EPISODE_ID = "episodeId"
        const val KEY_BYTES = "bytes"
        const val KEY_TOTAL = "total"
        const val KEY_FAILURE = "failure"
        private const val DB_PROGRESS_INTERVAL_MS = 1_000L
    }
}
