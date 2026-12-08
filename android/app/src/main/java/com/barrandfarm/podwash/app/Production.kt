package com.barrandfarm.podwash.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Configuration
import androidx.work.DelegatingWorkerFactory
import androidx.work.ForegroundInfo
import com.barrandfarm.podwash.analysis.CommittedArtifacts
import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.analysis.work.EpisodeAnalysis
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.queue.NetworkConditions
import com.barrandfarm.podwash.data.PodWashData
import com.barrandfarm.podwash.data.download.DownloadForegroundInfo
import com.barrandfarm.podwash.data.feed.FeedRefreshResult
import com.barrandfarm.podwash.data.feed.FeedRepository
import com.barrandfarm.podwash.data.itunes.ITunesClient
import com.barrandfarm.podwash.data.itunes.PodcastSearchResult
import com.barrandfarm.podwash.playback.PlaybackController
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import com.barrandfarm.podwash.ui.data.CatalogShow
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** `:analysis`'s `EpisodeAnalysis` over WorkManager and the app's files directory. */
class WorkManagerAnalysisGateway(private val context: Context) : AnalysisGateway {
    override suspend fun enqueue(key: EpisodeKey, audio: File, words: Set<String>, title: String?) {
        withContext(Dispatchers.IO) {
            EpisodeAnalysis.enqueue(context, key, audio, words, title)
        }
    }

    override fun observe(key: EpisodeKey): Flow<AnalysisStatus> = EpisodeAnalysis.observe(context, key)

    override suspend fun result(key: EpisodeKey): CommittedArtifacts? = EpisodeAnalysis.readResult(context, key)

    override suspend fun cancel(key: EpisodeKey) = EpisodeAnalysis.cancel(context, key)

    override suspend fun delete(key: EpisodeKey) = EpisodeAnalysis.delete(context, key)
}

class ControllerPlaybackPort(private val controller: PlaybackController) : PlaybackPort {
    override val state: StateFlow<PlaybackState> get() = controller.state
    override fun play(episodeId: String, startPositionMs: Long?) = controller.play(episodeId, startPositionMs)
    override fun togglePlayPause() = controller.togglePlayPause()
    override fun pause() = controller.pause()
    override fun seekTo(positionMs: Long) = controller.seekTo(positionMs)
    override fun skipToNext() = controller.skipToNext()
    override fun jumpBack() = controller.jumpBack()
    override fun jumpForward() = controller.jumpForward()
    override fun setSpeed(speed: Float) = controller.setSpeed(speed)
    override fun setSleepTimer(request: SleepTimerRequest) = controller.setSleepTimer(request)
    override fun stop() = controller.stop()
    override fun replayLastSkip() {
        controller.replayLastSkip()
    }
}

class RepositoryFeedOps(private val feeds: FeedRepository) : FeedOps {
    override val authors: Flow<Map<String, String>> = feeds.observeSubscriptions()
        .map { list -> list.mapNotNull { p -> p.author?.let { p.feedUrl to it } }.toMap() }
        .distinctUntilChanged()

    /** Discover rows carry the iTunes collection id; the directory's title and artwork win (iOS). */
    override suspend fun subscribe(show: CatalogShow) {
        val from = show.collectionId?.let {
            PodcastSearchResult(it, show.title, show.feedUrl, show.artworkUrl, show.author.ifBlank { null })
        }
        feeds.subscribe(show.feedUrl, from)
    }

    override suspend fun unsubscribe(feedUrl: String) = feeds.unsubscribe(feedUrl)

    override suspend fun refresh(feedUrl: String): Boolean =
        feeds.refresh(feedUrl, force = true).result != FeedRefreshResult.Failed

    override suspend fun refreshAll(): Set<String> = feeds.refreshAll(force = true).outcomes
        .filterValues { it.result == FeedRefreshResult.Failed }.keys
}

class ITunesCatalog(private val client: ITunesClient) : Catalog {
    override suspend fun top(): List<CatalogShow> = client.topCharts().map { it.toCatalog() }
    override suspend fun search(term: String): List<CatalogShow> = client.search(term).map { it.toCatalog() }

    private fun PodcastSearchResult.toCatalog() =
        CatalogShow(feedUrl, title, author.orEmpty(), artworkUrl, collectionId = collectionId)
}

class ConnectivityNetworkMonitor(context: Context) : NetworkMonitor {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    override fun current(): NetworkConditions {
        val caps = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities)
            ?: return NetworkConditions.OFFLINE
        return NetworkConditions(
            connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            constrained =
            connectivity.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        )
    }
}

/** Notification channels the app owns (the analysis worker creates its own). */
object Notifications {
    const val DOWNLOADS_CHANNEL = "downloads"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(DOWNLOADS_CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of episode downloads"
            }
        )
    }

    /** Foreground notification for downloads that run longer than WorkManager's 10 minutes. */
    val downloadForegroundInfo = DownloadForegroundInfo { context, key, title, bytes, total ->
        val notification = Notification.Builder(context, DOWNLOADS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading episode")
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .apply {
                if (total != null && total > 0) {
                    setProgress(1000, (bytes * 1000 / total).toInt().coerceIn(0, 1000), false)
                } else {
                    setProgress(0, 0, true)
                }
            }
            .build()
        ForegroundInfo(notificationId(key), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    fun notificationId(key: EpisodeKey): Int = 0x1000 + (EpisodeIds.encode(key).hashCode() and 0x0fff_ffff)
}

/**
 * WorkManager's factory: `:data`'s workers (download, feed refresh) need constructor arguments.
 * `:analysis`'s worker has the default constructor, so WorkManager's reflective fallback creates it.
 */
object WorkerFactories {
    fun delegating(data: PodWashData): DelegatingWorkerFactory = DelegatingWorkerFactory().apply {
        addFactory(data.workerFactory)
    }

    fun configuration(data: PodWashData): Configuration = Configuration.Builder()
        .setWorkerFactory(delegating(data))
        .build()
}
