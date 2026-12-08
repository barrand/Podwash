package com.barrandfarm.podwash.analysis.work

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.PowerManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.barrandfarm.podwash.analysis.AnalysisArtifactStore
import com.barrandfarm.podwash.analysis.AnalysisJob
import com.barrandfarm.podwash.analysis.AnalysisOutcome
import com.barrandfarm.podwash.analysis.AnalysisProgress
import com.barrandfarm.podwash.analysis.AnalysisRequest
import com.barrandfarm.podwash.analysis.SourceUnavailableException
import com.barrandfarm.podwash.analysis.StorageProbe
import com.barrandfarm.podwash.analysis.WavPcmSource
import com.barrandfarm.podwash.analysis.vosk.VoskRecognizerEngine
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Runs [AnalysisJob] for one episode as a long-running (foreground) worker, so analysis continues
 * with the screen off and survives the app leaving the foreground.
 *
 * Foreground service type: `dataSync`, the type the Phase 1 benchmark service used. Before shipping,
 * revisit it (checked against developer.android.com on 2026-12-08):
 * - Apps targeting Android 15+ (API 35) may run `dataSync` foreground services for 6 hours in any
 *   24 hours. At the limit the system calls `Service.onTimeout`, the service is no longer
 *   foreground, and further starts throw `ForegroundServiceStartNotAllowedException` until the user
 *   brings the app to the foreground. A 60-minute episode took about 6.4 minutes on the OnePlus 9,
 *   so a full queue of long episodes could still reach the cap.
 * - API 35 added `mediaProcessing` ("time-consuming operations on media assets"), with its own,
 *   separate 6-hour budget and the `FOREGROUND_SERVICE_MEDIA_PROCESSING` permission. Transcribing a
 *   downloaded episode fits that description better than `dataSync`; on API 35+ it is probably the
 *   right type (declare both in the manifest and pick at runtime).
 * - Android 16+ also counts long-running workers against the app's job quota.
 *
 * Cancellation: [WorkManager.cancelUniqueWork] (see [cancel]) means the user gave up, so the job's
 * checkpoint is deleted. Any other stop (constraints, quota, system pressure, the foreground-time
 * limit) keeps the checkpoint so the rescheduled run resumes. Committed artifacts are never touched.
 */
class EpisodeAnalysisWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val episodeId = inputData.getString(KEY_EPISODE_ID) ?: return Result.failure(reason("missing_input"))
        val audio = inputData.getString(KEY_AUDIO_PATH)?.let(::File) ?: return Result.failure(reason("missing_input"))
        val words = inputData.getStringArray(KEY_WORDS)?.toSet() ?: emptySet()

        try {
            setForeground(foregroundInfo(percent = null))
        } catch (error: ForegroundServiceStartNotAllowedException) {
            // Background-start restrictions or an exhausted foreground-time budget: try again later.
            return Result.retry()
        }

        val source = try {
            WavPcmSource(audio)
        } catch (error: SourceUnavailableException) {
            return Result.failure(reason("source_unavailable"))
        }

        // WorkManager's foreground service keeps the process alive; the partial wake lock keeps the
        // CPU running under Doze while decoding. The timeout is a backstop in case release is missed.
        val wakeLock = applicationContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PodWash:episode-analysis")
            .apply { setReferenceCounted(false); acquire(WAKE_LOCK_TIMEOUT_MS) }
        try {
            VoskRecognizerEngine(File(applicationContext.filesDir, VoskRecognizerEngine.MODEL_DIRECTORY)).use { engine ->
                val job = AnalysisJob(
                    store = AnalysisArtifactStore(File(applicationContext.filesDir, STORE_DIRECTORY)),
                    engine = engine,
                    storage = StorageProbe.UsableSpace,
                    progress = progressReporter(),
                )
                val outcome = job.run(
                    AnalysisRequest(episodeId, source, words),
                    discardPartialsOnCancel = { stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP },
                )
                return when (outcome) {
                    is AnalysisOutcome.Completed -> Result.success(
                        workDataOf(
                            KEY_WORD_COUNT to outcome.artifacts.words.size,
                            KEY_INTERVAL_COUNT to outcome.artifacts.intervals.size,
                        ),
                    )
                    is AnalysisOutcome.RetryableFailure ->
                        if (runAttemptCount + 1 < MAX_ATTEMPTS) Result.retry() else Result.failure(reason("retries_exhausted"))
                    is AnalysisOutcome.PermanentFailure -> Result.failure(reason("permanent"))
                    // Retrying cannot free space; the app surfaces this and re-enqueues once the
                    // user has. The storage-not-low constraint also holds back the next attempt.
                    is AnalysisOutcome.InsufficientStorage -> Result.failure(
                        workDataOf(KEY_FAILURE to "low_storage", KEY_REQUIRED_BYTES to outcome.required),
                    )
                }
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(percent = null)

    private fun progressReporter(): AnalysisProgress {
        var lastPercent = -1
        return AnalysisProgress { decoded, total ->
            val percent = if (total > 0) (decoded * 100 / total).toInt() else 0
            if (percent != lastPercent) {
                lastPercent = percent
                setProgressAsync(workDataOf(KEY_PROGRESS_PERCENT to percent))
                setForegroundAsync(foregroundInfo(percent))
            }
        }
    }

    private fun foregroundInfo(percent: Int?): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Episode cleaning", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Preparing episode")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (percent == null) setProgress(0, 0, true) else setProgress(100, percent, false) }
            .build()
        // Distinct per episode so two queued episodes do not share one notification.
        return ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun reason(value: String) = workDataOf(KEY_FAILURE to value)

    companion object {
        const val KEY_EPISODE_ID = "episode_id"
        const val KEY_AUDIO_PATH = "audio_path"
        const val KEY_WORDS = "words"
        const val KEY_PROGRESS_PERCENT = "progress_percent"
        const val KEY_WORD_COUNT = "word_count"
        const val KEY_INTERVAL_COUNT = "interval_count"
        const val KEY_FAILURE = "failure"
        const val KEY_REQUIRED_BYTES = "required_bytes"
        const val STORE_DIRECTORY = "analysis"
        private const val CHANNEL_ID = "episode-analysis"
        private const val MAX_ATTEMPTS = 5
        private const val WAKE_LOCK_TIMEOUT_MS = 2L * 60 * 60 * 1_000

        fun uniqueWorkName(episodeId: String) = "episode-analysis:$episodeId"

        /** Enqueues analysis of [audio], a 16 kHz mono WAV, keeping any run already queued for the episode. */
        fun enqueue(context: Context, episodeId: String, audio: File, words: Set<String>): Operation {
            val request = OneTimeWorkRequestBuilder<EpisodeAnalysisWorker>()
                .setInputData(
                    workDataOf(
                        KEY_EPISODE_ID to episodeId,
                        KEY_AUDIO_PATH to audio.absolutePath,
                        KEY_WORDS to words.toTypedArray(),
                    ),
                )
                .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            return WorkManager.getInstance(context)
                .enqueueUniqueWork(uniqueWorkName(episodeId), ExistingWorkPolicy.KEEP, request)
        }

        /**
         * The user cancelled: stops the worker, which deletes its partial progress on the way out.
         * A run that is only queued never starts, so its leftover checkpoint is deleted here.
         */
        suspend fun cancel(context: Context, episodeId: String) {
            WorkManager.getInstance(context).cancelUniqueWork(uniqueWorkName(episodeId)).await()
            withContext(Dispatchers.IO) {
                AnalysisArtifactStore(File(context.filesDir, STORE_DIRECTORY)).discardPartials(episodeId)
            }
        }

        const val TAG = "episode-analysis"
    }
}
