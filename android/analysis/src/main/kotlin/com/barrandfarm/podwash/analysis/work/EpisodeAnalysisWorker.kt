package com.barrandfarm.podwash.analysis.work

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.os.SystemClock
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
import com.barrandfarm.podwash.analysis.decode.DecodedAudioCache
import com.barrandfarm.podwash.analysis.model.SpeechModelDelivery
import com.barrandfarm.podwash.analysis.vosk.RecognizerProcessException
import com.barrandfarm.podwash.analysis.vosk.RemoteVoskRecognizerEngine
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
        val words = readWords(File(applicationContext.filesDir, STORE_DIRECTORY), episodeId)
            ?: inputData.getStringArray(KEY_WORDS)?.toSet()
            ?: return Result.failure(reason("missing_input"))

        val started = SystemClock.elapsedRealtimeNanos()
        val store = AnalysisArtifactStore(File(applicationContext.filesDir, STORE_DIRECTORY))
        val diagnostics = Diagnostics(store, episodeId, runAttemptCount)
        diagnostics.checkpointBytesAtStart = store.readCheckpoint(episodeId)?.resumeByteOffset ?: 0

        // The speech model is downloaded on first use: start that and wait for it, rather than fail.
        if (!SpeechModelDelivery.isInstalled(applicationContext)) {
            SpeechModelDelivery.ensureInstalled(applicationContext)
            diagnostics.write("model_not_installed", started)
            return Result.retry()
        }

        try {
            setForeground(foregroundInfo(percent = null))
        } catch (error: ForegroundServiceStartNotAllowedException) {
            // Background-start restrictions or an exhausted foreground-time budget: try again later.
            diagnostics.write("foreground_not_allowed", started)
            return Result.retry()
        }

        // MP3/AAC is decoded into a cached 16 kHz WAV inside the job directory while the recognizer
        // reads it (see StreamingDecodedSource). A retry or a recreated process reuses a finished
        // decode; the source fingerprint comes from the original file, so checkpoints stay valid.
        val decodeCache = DecodedAudioCache(File(store.jobDirectory(episodeId), "decoded"))
        val opened = try {
            withContext(Dispatchers.IO) { decodeCache.open(audio) }
        } catch (error: DecodedAudioCache.InsufficientSpaceException) {
            diagnostics.write("low_storage", started)
            return Result.failure(workDataOf(KEY_FAILURE to "low_storage", KEY_REQUIRED_BYTES to error.required))
        } catch (error: SourceUnavailableException) {
            diagnostics.write("source_unavailable", started)
            return Result.failure(reason("source_unavailable"))
        }
        diagnostics.decodeReused = opened.reused
        diagnostics.decoded = opened.decoded
        diagnostics.streaming = opened.streaming
        val source = opened.source

        // WorkManager's foreground service keeps the process alive; the partial wake lock keeps the
        // CPU running under Doze while decoding. The timeout is a backstop in case release is missed.
        val wakeLock = applicationContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PodWash:episode-analysis")
            .apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        try {
            RemoteVoskRecognizerEngine(applicationContext).use { engine ->
                val job = AnalysisJob(
                    store = store,
                    engine = engine,
                    storage = StorageProbe.UsableSpace,
                    progress = progressReporter()
                )
                val outcome = try {
                    engine.connect()
                    job.run(
                        AnalysisRequest(episodeId, source, words),
                        discardPartialsOnCancel = { stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP }
                    )
                } catch (error: RecognizerProcessException) {
                    AnalysisOutcome.RetryableFailure(error)
                } catch (stop: kotlin.coroutines.cancellation.CancellationException) {
                    withContext(kotlinx.coroutines.NonCancellable) { diagnostics.write("stopped:$stopReason", started) }
                    throw stop
                }
                diagnostics.write(outcome, started)
                if (outcome is AnalysisOutcome.Completed && opened.decoded) decodeCache.discard()
                return when (outcome) {
                    is AnalysisOutcome.Completed -> Result.success(
                        workDataOf(
                            KEY_WORD_COUNT to outcome.artifacts.words.size,
                            KEY_INTERVAL_COUNT to outcome.artifacts.intervals.size
                        )
                    )
                    is AnalysisOutcome.RetryableFailure ->
                        if (runAttemptCount + 1 <
                            MAX_ATTEMPTS
                        ) {
                            Result.retry()
                        } else {
                            Result.failure(reason("retries_exhausted"))
                        }
                    is AnalysisOutcome.PermanentFailure -> Result.failure(reason("permanent"))
                    // Retrying cannot free space; the app surfaces this and re-enqueues once the
                    // user has. The storage-not-low constraint also holds back the next attempt.
                    is AnalysisOutcome.InsufficientStorage -> Result.failure(
                        workDataOf(KEY_FAILURE to "low_storage", KEY_REQUIRED_BYTES to outcome.required)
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
            NotificationChannel(CHANNEL_ID, "Episode cleaning", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Cleaning episode")
            .apply { inputData.getString(KEY_TITLE)?.let(::setContentText) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply { if (percent == null) setProgress(0, 0, true) else setProgress(100, percent, false) }
            .build()
        // Distinct per episode so two queued episodes do not share one notification.
        return ForegroundInfo(id.hashCode(), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun reason(value: String) = workDataOf(KEY_FAILURE to value)

    /**
     * Writes `<job dir>/last-run.json` after each attempt: timings and outcome for diagnostics and
     * the on-device benchmark. Never read by playback.
     */
    private class Diagnostics(val store: AnalysisArtifactStore, val episodeId: String, val attempt: Int) {
        var decodeNanos = 0L
        var decodeReused = false
        var resampleNanos = 0L
        var trimmedPrimingFrames = 0L
        var checkpointBytesAtStart = 0L
        var streaming: com.barrandfarm.podwash.analysis.decode.StreamingDecodedSource? = null
        var decoded = false

        fun write(outcome: AnalysisOutcome, started: Long) = write(
            when (outcome) {
                is AnalysisOutcome.Completed -> "completed"
                is AnalysisOutcome.RetryableFailure ->
                    if (outcome.cause is RecognizerProcessException) "recognizer_process_lost" else "retryable_failure"
                is AnalysisOutcome.PermanentFailure -> "permanent_failure:${outcome.reason}"
                is AnalysisOutcome.InsufficientStorage -> "low_storage:${outcome.stage}"
            },
            started,
            (outcome as? AnalysisOutcome.Completed)?.artifacts
        )

        fun write(
            outcome: String,
            started: Long,
            artifacts: com.barrandfarm.podwash.analysis.CommittedArtifacts? = null
        ) {
            val elapsed = SystemClock.elapsedRealtimeNanos() - started
            streaming?.stats()?.let {
                decodeNanos = it.decodeNanos
                resampleNanos = it.resampleNanos
                trimmedPrimingFrames = it.trimmedPrimingFrames
            }
            val json = buildJsonObject {
                put("episode_id", episodeId)
                put("attempt", attempt)
                put("outcome", outcome)
                put("finished_wall_ms", System.currentTimeMillis())
                put("elapsed_ms", elapsed / 1e6)
                put("decoded", decoded)
                put("decode_reused", decodeReused)
                put("decode_ms", decodeNanos / 1e6)
                put("resample_ms", resampleNanos / 1e6)
                // Decoding overlaps recognition when streaming, so the two do not sum to elapsed_ms.
                // False when a committed transcript was reused and nothing was decoded.
                put("decode_streamed", streaming != null && decodeNanos > 0)
                put("trimmed_priming_frames", trimmedPrimingFrames)
                // Non-zero when this attempt resumed recognition from an earlier attempt's checkpoint.
                put("checkpoint_bytes_at_start", checkpointBytesAtStart)
                if (artifacts != null) {
                    put("word_count", artifacts.words.size)
                    put("interval_count", artifacts.intervals.size)
                }
            }
            try {
                val bytes = json.toString().toByteArray()
                val dir = store.jobDirectory(episodeId)
                AnalysisArtifactStore.writeAtomically(File(dir, "last-run.json"), bytes)
                // One file per attempt as well, so an attempt that failed fast is not overwritten.
                AnalysisArtifactStore.writeAtomically(File(dir, "runs/attempt-$attempt.json"), bytes)
            } catch (error: IOException) {
                // Diagnostics are best-effort.
            }
        }
    }

    companion object {
        const val KEY_EPISODE_ID = "episode_id"
        const val KEY_AUDIO_PATH = "audio_path"
        const val KEY_TITLE = "title"

        /** Legacy: work enqueued before the word list moved to `words.json`. */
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

        private const val WORDS_FILE = "words.json"

        /** The word list [enqueue] stored for [episodeId], or null if there is none or it is unreadable. */
        internal fun readWords(root: File, episodeId: String): Set<String>? = try {
            val file = File(AnalysisArtifactStore(root).jobDirectory(episodeId), WORDS_FILE)
            kotlinx.serialization.json.Json.parseToJsonElement(file.readText())
                .let { it as kotlinx.serialization.json.JsonArray }
                .map { (it as kotlinx.serialization.json.JsonPrimitive).also { p -> require(p.isString) }.content }
                .toSet()
        } catch (_: Exception) {
            null
        }

        fun uniqueWorkName(episodeId: String) = "episode-analysis:$episodeId"

        /**
         * Enqueues analysis of [audio] (MP3, AAC/M4A, or 16 kHz mono WAV), keeping any run already
         * queued for the episode.
         *
         * [words] are written to `<job dir>/words.json` rather than into the request: WorkManager
         * input data is limited to 10 KB, which a large custom profile exceeds. A run that is only
         * queued picks up the latest list. Writes a small file; call it off the main thread.
         */
        fun enqueue(
            context: Context,
            episodeId: String,
            audio: File,
            words: Set<String>,
            title: String? = null
        ): Operation {
            val store = AnalysisArtifactStore(File(context.filesDir, STORE_DIRECTORY))
            val json = kotlinx.serialization.json.buildJsonArray {
                words.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            }
            AnalysisArtifactStore.writeAtomically(
                File(store.jobDirectory(episodeId), WORDS_FILE),
                json.toString().toByteArray()
            )
            val request = OneTimeWorkRequestBuilder<EpisodeAnalysisWorker>()
                .setInputData(
                    workDataOf(
                        KEY_EPISODE_ID to episodeId,
                        KEY_AUDIO_PATH to audio.absolutePath,
                        // Shown in the notification; truncated well under the 10 KB input limit.
                        KEY_TITLE to title?.take(200)
                    )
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
                val store = AnalysisArtifactStore(File(context.filesDir, STORE_DIRECTORY))
                store.discardPartials(episodeId)
                DecodedAudioCache(File(store.jobDirectory(episodeId), "decoded")).discard()
            }
        }

        const val TAG = "episode-analysis"
    }
}
