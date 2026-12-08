package com.barrandfarm.podwash.cloud

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * Runs one [AdDetectionJob] through [AdDetectionEngine]. Unique work per episode: a request
 * for the same transcript keeps the queued job (idempotent), a new transcript replaces it.
 * Requires a network connection; transient failures retry with exponential backoff from
 * [BACKOFF_SECONDS], bounded by [AdDetectionEngine.DEFAULT_MAX_ATTEMPTS].
 *
 * WorkManager's default factory uses the two-argument constructor, which finds the engine
 * of the [CloudAdDetection] created in `Application.onCreate`. Apps with a custom
 * WorkerFactory can add [CloudWorkerFactory].
 */
class AdDetectionWorker(context: Context, params: WorkerParameters, private val engine: () -> AdDetectionEngine?) :
    CoroutineWorker(context, params) {
    constructor(
        context: Context,
        params: WorkerParameters
    ) : this(context, params, { CloudAdDetection.installedEngine })

    override suspend fun doWork(): Result {
        val job = jobFrom(inputData) ?: return Result.failure()
        // The facade is created in Application.onCreate, which always runs first; retry if not.
        val engine = engine() ?: return Result.retry()
        return when (engine.run(job, attempt = runAttemptCount + 1)) {
            EngineResult.SUCCESS -> Result.success()
            EngineResult.RETRY -> Result.retry()
            EngineResult.FAILURE -> Result.failure()
        }
    }

    companion object {
        const val TAG = "podwash-ad-detection"
        const val BACKOFF_SECONDS = 30L
        private const val KEY_EPISODE = "episode_key"
        private const val KEY_FINGERPRINT = "transcript_fingerprint"
        private const val KEY_REVISION = "consent_revision"

        fun uniqueName(episodeKey: String) = "ad-detection:" + sha256(episodeKey)

        fun inputData(job: AdDetectionJob): Data = workDataOf(
            KEY_EPISODE to job.episodeKey,
            KEY_FINGERPRINT to job.transcriptFingerprint,
            KEY_REVISION to job.consentRevision
        )

        fun jobFrom(data: Data): AdDetectionJob? {
            val episode = data.getString(KEY_EPISODE) ?: return null
            val fingerprint = data.getString(KEY_FINGERPRINT) ?: return null
            val revision = data.keyValueMap[KEY_REVISION] as? Long ?: return null
            return AdDetectionJob(episode, fingerprint, revision)
        }
    }
}

/** Supplies [AdDetectionWorker] with an explicit engine, for custom WorkerFactory setups and tests. */
class CloudWorkerFactory(private val engine: () -> AdDetectionEngine?) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters
    ): ListenableWorker? = if (workerClassName == AdDetectionWorker::class.java.name) {
        AdDetectionWorker(appContext, workerParameters, engine)
    } else {
        null
    }
}

/** Where jobs run. WorkManager in the app; tests substitute a direct runner. */
interface AdDetectionScheduler {
    /** @param replace false keeps an already-queued job for the same transcript. */
    fun enqueue(job: AdDetectionJob, replace: Boolean)
    fun cancel(episodeKey: String)
    fun cancelAll()
}

class WorkManagerAdDetectionScheduler(private val workManager: WorkManager) : AdDetectionScheduler {
    override fun enqueue(job: AdDetectionJob, replace: Boolean) {
        val request = OneTimeWorkRequestBuilder<AdDetectionWorker>()
            .setInputData(AdDetectionWorker.inputData(job))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, AdDetectionWorker.BACKOFF_SECONDS, TimeUnit.SECONDS)
            .addTag(AdDetectionWorker.TAG)
            .build()
        workManager.enqueueUniqueWork(
            AdDetectionWorker.uniqueName(job.episodeKey),
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    override fun cancel(episodeKey: String) {
        workManager.cancelUniqueWork(AdDetectionWorker.uniqueName(episodeKey))
    }

    override fun cancelAll() {
        workManager.cancelAllWorkByTag(AdDetectionWorker.TAG)
    }
}
