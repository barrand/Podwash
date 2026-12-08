package com.barrandfarm.podwash.data.download

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.db.PodWashDatabase

/** Builds the notification for a long download; the app owns channels and icons. */
fun interface DownloadForegroundInfo {
    fun create(context: Context, episodeId: String, title: String, bytes: Long, total: Long?): ForegroundInfo
}

/**
 * Runs one [EpisodeDownloader] attempt for the `episodeId` input. Progress goes
 * to WorkManager ([KEY_BYTES], [KEY_TOTAL]) and to the download row. Transport
 * failures retry with WorkManager backoff up to [maxAttempts]; a stop by the
 * system keeps the partial file for the next attempt.
 */
class EpisodeDownloadWorker(
    context: Context,
    params: WorkerParameters,
    private val db: PodWashDatabase,
    private val downloader: EpisodeDownloader,
    private val clock: Clock = Clock.System,
    private val foregroundInfo: DownloadForegroundInfo? = null,
    private val maxAttempts: Int = 5,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val episodeId = inputData.getString(KEY_EPISODE_ID) ?: return Result.failure()
        val dao = db.downloads()
        val record = dao.get(episodeId) ?: return Result.success() // removed meanwhile
        if (record.status == DownloadStatus.Completed.name) return Result.success()
        val title = db.episodes().get(episodeId)?.title ?: episodeId
        foregroundInfo?.let {
            try {
                setForeground(it.create(applicationContext, episodeId, title, record.bytesDownloaded, record.totalBytes))
            } catch (_: IllegalStateException) {
                // Not allowed from the background on this OS version; run as normal work.
            }
        }
        dao.upsert(
            record.copy(status = DownloadStatus.Downloading.name, attempts = record.attempts + 1, updatedAt = clock.now()),
        )

        var lastDbWrite = 0L
        val result = downloader.download(
            DownloadRequest(episodeId, record.remoteUrl, record.expectedSha256),
        ) { bytes, total ->
            setProgress(workDataOf(KEY_BYTES to bytes, KEY_TOTAL to (total ?: -1L)))
            val now = clock.now()
            if (now - lastDbWrite >= DB_PROGRESS_INTERVAL_MS || bytes == total) {
                lastDbWrite = now
                dao.updateProgress(episodeId, DownloadStatus.Downloading.name, bytes, total, now)
            }
        }

        val current = dao.get(episodeId) ?: run {
            downloader.deleteFiles(episodeId) // removed while running
            return Result.success()
        }
        val now = clock.now()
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
                        completedAt = now,
                    ),
                )
                Result.success(workDataOf(KEY_BYTES to result.bytes))
            }
            is DownloadResult.Retryable -> if (runAttemptCount + 1 < maxAttempts) {
                dao.upsert(current.copy(status = DownloadStatus.Queued.name, failureReason = result.reason, updatedAt = now))
                Result.retry()
            } else {
                dao.upsert(current.copy(status = DownloadStatus.Failed.name, failureReason = result.reason, updatedAt = now))
                Result.failure(workDataOf(KEY_FAILURE to result.reason))
            }
            is DownloadResult.Failed -> {
                dao.upsert(current.copy(status = DownloadStatus.Failed.name, failureReason = result.reason, updatedAt = now))
                Result.failure(workDataOf(KEY_FAILURE to result.reason))
            }
        }
    }

    companion object {
        const val KEY_EPISODE_ID = "episodeId"
        const val KEY_BYTES = "bytes"
        const val KEY_TOTAL = "total"
        const val KEY_FAILURE = "failure"
        private const val DB_PROGRESS_INTERVAL_MS = 1_000L
    }
}
