package com.barrandfarm.podwash.analysis.model

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The app's entry point to the speech model: whether it is installed, installing it on first use,
 * and its install state for the UI.
 *
 * The model lives at `filesDir/<id>` (where the Phase 1 benchmarks pushed it); downloads go under
 * `noBackupFilesDir`, so a half-downloaded zip is never backed up.
 */
object SpeechModelDelivery {
    val spec: ModelSpec = SpeechModels.VoskSmallEnUs

    /**
     * Where [ensureInstalled] downloads from. Set it in `Application.onCreate` to use a mirror; the
     * pinned checksum still applies. Work already enqueued keeps the URL it was enqueued with.
     */
    @Volatile
    var downloadUrl: String = spec.url

    const val UNIQUE_WORK_NAME = "speech-model-install"

    @Volatile
    private var instance: ModelInstaller? = null

    fun installer(context: Context): ModelInstaller = instance ?: synchronized(this) {
        instance ?: run {
            val app = context.applicationContext
            ModelInstaller(spec, app.filesDir, File(app.noBackupFilesDir, "model-downloads"))
        }.also { instance = it }
    }

    fun modelDirectory(context: Context): File = installer(context).modelDirectory

    fun isInstalled(context: Context): Boolean = installer(context).isInstalled()

    /**
     * Enqueues the download unless the model is installed or a download is already queued or
     * running. Safe to call repeatedly, from any thread. Needs any network (not only Wi-Fi) and
     * storage that is not low.
     */
    fun ensureInstalled(context: Context): Operation? {
        if (isInstalled(context)) return null
        val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setInputData(workDataOf(ModelDownloadWorker.KEY_URL to downloadUrl))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        return WorkManager.getInstance(context)
            .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * The install state for the UI. In-process progress comes from the installer; after a process
     * restart a failed download is read back from WorkManager's record.
     */
    fun observe(context: Context): Flow<ModelInstallState> = combine(
        installer(context).state,
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(UNIQUE_WORK_NAME)
    ) { state, infos ->
        val info = infos.lastOrNull()
        if (state == ModelInstallState.NotInstalled && info?.state == WorkInfo.State.FAILED) {
            failedFrom(info)
        } else {
            state
        }
    }.distinctUntilChanged()

    private fun failedFrom(info: WorkInfo): ModelInstallState.Failed {
        val reason = info.outputData.getString(ModelDownloadWorker.KEY_FAILURE)
            ?.let { name -> ModelInstallFailure.entries.firstOrNull { it.name == name } }
            ?: ModelInstallFailure.Network
        val required = info.outputData.getLong(ModelDownloadWorker.KEY_REQUIRED_BYTES, -1).takeIf { it >= 0 }
        return ModelInstallState.Failed(
            reason,
            info.outputData.getString(ModelDownloadWorker.KEY_MESSAGE) ?: "",
            required
        )
    }
}

/**
 * Runs [ModelInstaller.install] once per attempt. Network and storage errors retry with backoff (an
 * interrupted download resumes); a checksum mismatch retries a few times in case of corruption in
 * transit; a bad archive or too little space fails, and the next [SpeechModelDelivery.ensureInstalled]
 * (for example from a waiting analysis) starts again.
 *
 * Not a foreground worker: the zip is about 40 MB, and an attempt stopped at WorkManager's
 * 10-minute limit resumes where it stopped.
 */
class ModelDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_URL) ?: SpeechModelDelivery.spec.url
        return when (val state = SpeechModelDelivery.installer(applicationContext).install(url)) {
            ModelInstallState.Installed -> Result.success()
            is ModelInstallState.Failed -> when (state.reason) {
                ModelInstallFailure.Network, ModelInstallFailure.Storage -> Result.retry()
                ModelInstallFailure.ChecksumMismatch ->
                    if (runAttemptCount + 1 < MAX_CHECKSUM_ATTEMPTS) Result.retry() else Result.failure(output(state))
                ModelInstallFailure.CorruptArchive, ModelInstallFailure.InsufficientStorage -> Result.failure(
                    output(state)
                )
            }
            else -> Result.retry()
        }
    }

    private fun output(state: ModelInstallState.Failed) = workDataOf(
        KEY_FAILURE to state.reason.name,
        KEY_MESSAGE to state.message.take(500),
        KEY_REQUIRED_BYTES to (state.requiredBytes ?: -1L)
    )

    companion object {
        const val KEY_URL = "url"
        const val KEY_FAILURE = "failure"
        const val KEY_MESSAGE = "message"
        const val KEY_REQUIRED_BYTES = "required_bytes"
        private const val MAX_CHECKSUM_ATTEMPTS = 3
    }
}
