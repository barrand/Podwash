package com.barrandfarm.podwash.data.feed

import android.content.Context
import com.barrandfarm.podwash.core.model.EpisodeKey
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/** Receives episodes that appeared in a background refresh (e.g. to keep the next ones ready). */
fun interface NewEpisodesHandler {
    suspend fun onNewEpisodes(episodes: List<EpisodeKey>)
}

/**
 * Background refresh of every due subscription (iOS `BGAppRefreshTask` path).
 * Retries only when every attempted feed failed, so one bad feed cannot keep
 * the whole job in backoff.
 */
class FeedRefreshWorker(
    context: Context,
    params: WorkerParameters,
    private val feeds: FeedRepository,
    private val newEpisodes: NewEpisodesHandler = NewEpisodesHandler { },
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val report = feeds.refreshAll(force = inputData.getBoolean(KEY_FORCE, false))
        if (report.newEpisodes.isNotEmpty()) newEpisodes.onNewEpisodes(report.newEpisodes)
        val attempted = report.outcomes.values.count { it.result != FeedRefreshResult.Skipped }
        val failed = report.count(FeedRefreshResult.Failed)
        val summary = workDataOf(
            KEY_REFRESHED to report.count(FeedRefreshResult.Refreshed),
            KEY_FAILED to failed,
            KEY_NEW_EPISODES to report.newEpisodes.size,
        )
        return if (attempted > 0 && failed == attempted) Result.retry() else Result.success(summary)
    }

    companion object {
        const val KEY_FORCE = "force"
        const val KEY_REFRESHED = "refreshed"
        const val KEY_FAILED = "failed"
        const val KEY_NEW_EPISODES = "newEpisodes"
        const val PERIODIC_NAME = "feed-refresh-periodic"
        const val ONE_TIME_NAME = "feed-refresh-now"

        private val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        /** Hourly at most, as on iOS. Safe to call on every launch. */
        fun schedulePeriodic(workManager: WorkManager, intervalHours: Long = 1) {
            val request = PeriodicWorkRequestBuilder<FeedRefreshWorker>(intervalHours, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            workManager.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        /** Pull-to-refresh or launch refresh that should survive the screen going away. */
        fun refreshNow(workManager: WorkManager, force: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<FeedRefreshWorker>()
                .setInputData(workDataOf(KEY_FORCE to force))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            workManager.enqueueUniqueWork(ONE_TIME_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
