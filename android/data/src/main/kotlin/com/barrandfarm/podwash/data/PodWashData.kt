package com.barrandfarm.podwash.data

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.data.activity.ActivityDismissals
import com.barrandfarm.podwash.data.activity.RoomActivityDismissals
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.download.DownloadForegroundInfo
import com.barrandfarm.podwash.data.download.DownloadPaths
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.download.EpisodeDownloadWorker
import com.barrandfarm.podwash.data.download.EpisodeDownloader
import com.barrandfarm.podwash.data.download.WorkManagerDownloadRepository
import com.barrandfarm.podwash.data.feed.FeedRefreshWorker
import com.barrandfarm.podwash.data.feed.FeedRepository
import com.barrandfarm.podwash.data.feed.NewEpisodesHandler
import com.barrandfarm.podwash.data.feed.OkHttpFeedFetcher
import com.barrandfarm.podwash.data.feed.RoomFeedRepository
import com.barrandfarm.podwash.data.itunes.ITunesClient
import com.barrandfarm.podwash.data.listening.roomListeningStores
import com.barrandfarm.podwash.data.settings.DataStoreSettingsRepository
import com.barrandfarm.podwash.data.settings.SettingsRepository
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * The data layer's object graph; create one per process (in `Application`).
 *
 * The app must make WorkManager use [workerFactory] (implement
 * `Configuration.Provider` and remove the default initializer); the workers
 * here have no no-arg constructor.
 */
class PodWashData(
    context: Context,
    val database: PodWashDatabase = PodWashDatabase.create(context),
    val http: OkHttpClient = defaultHttpClient(),
    private val workManagerProvider: () -> WorkManager = { WorkManager.getInstance(context.applicationContext) },
    val clock: Clock = Clock.System,
    /** Set by the app to show a notification for long downloads. */
    var downloadForegroundInfo: DownloadForegroundInfo? = null,
    /** Set by the app (queue/preparation rules) to act on newly published episodes. */
    var newEpisodesHandler: NewEpisodesHandler = NewEpisodesHandler { },
    /** Root for downloaded audio. Fixture launches pass a per-run directory. */
    filesDir: java.io.File = context.applicationContext.filesDir,
    /** Settings store; defaults to the app's DataStore file. Fixture launches pass their own. */
    settingsRepository: SettingsRepository? = null
) {
    private val appContext = context.applicationContext
    val downloadsDirectory = DownloadPaths.directory(filesDir)
    val downloader = EpisodeDownloader(http, downloadsDirectory)

    val settings: SettingsRepository by lazy { settingsRepository ?: DataStoreSettingsRepository.create(appContext) }

    /** The :core repository ports, on Room and DataStore. */
    val listening: ListeningStores by lazy { roomListeningStores(database, settings, clock) }

    val iTunes: ITunesClient by lazy { ITunesClient(http) }
    val downloads: DownloadRepository by lazy {
        WorkManagerDownloadRepository(
            database,
            workManagerProvider(),
            downloader,
            downloadsDirectory,
            listening.states,
            clock
        )
    }
    val feeds: FeedRepository by lazy {
        RoomFeedRepository(database, OkHttpFeedFetcher(http), clock = clock, removalListener = downloads)
    }
    val analysisJobs: AnalysisJobRepository by lazy { RoomAnalysisJobRepository(database, clock) }

    /** Activity failures the listener dismissed. */
    val activityDismissals: ActivityDismissals by lazy { RoomActivityDismissals(database, clock) }

    val workerFactory: WorkerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters
        ): ListenableWorker? = when (workerClassName) {
            EpisodeDownloadWorker::class.java.name -> EpisodeDownloadWorker(
                appContext,
                workerParameters,
                database,
                downloader,
                listening.states,
                clock,
                downloadForegroundInfo
            )
            FeedRefreshWorker::class.java.name ->
                FeedRefreshWorker(appContext, workerParameters, feeds) { newEpisodesHandler.onNewEpisodes(it) }
            else -> null // let other modules' factories (e.g. :analysis) handle theirs
        }
    }

    companion object {
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
