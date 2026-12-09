package com.barrandfarm.podwash.di

import android.content.Context
import androidx.room.Room
import androidx.work.WorkManager
import com.barrandfarm.podwash.BuildConfig
import com.barrandfarm.podwash.app.AppGraph
import com.barrandfarm.podwash.app.ConnectivityNetworkMonitor
import com.barrandfarm.podwash.app.ControllerPlaybackPort
import com.barrandfarm.podwash.app.DeviceTransferController
import com.barrandfarm.podwash.app.FacadeCloudAds
import com.barrandfarm.podwash.app.ITunesCatalog
import com.barrandfarm.podwash.app.Notifications
import com.barrandfarm.podwash.app.RepositoryFeedOps
import com.barrandfarm.podwash.app.WorkManagerAnalysisGateway
import com.barrandfarm.podwash.cloud.CloudAdDetection
import com.barrandfarm.podwash.cloud.CloudConfig
import com.barrandfarm.podwash.cloud.CloudFirebase
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.PodWashData
import com.barrandfarm.podwash.data.db.Migrations
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.feed.FeedRefreshWorker
import com.barrandfarm.podwash.data.feed.NewEpisodesHandler
import com.barrandfarm.podwash.data.settings.DataStoreSettingsRepository
import com.barrandfarm.podwash.data.transfer.OkHttpTransferRelay
import com.barrandfarm.podwash.data.transfer.TransferExporter
import com.barrandfarm.podwash.data.transfer.TransferImporter
import com.barrandfarm.podwash.playback.PlaybackController
import com.barrandfarm.podwash.ui.data.UiSources
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import java.io.File
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl

/** The process-wide scope for app work that outlives any screen. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppScope

/**
 * Where the app keeps its data. Release has none, so production storage is the only option.
 * The debug source set contributes one for deterministic fixture launches
 * (android/testing/README.md); src/main never asks whether it is under test.
 */
data class AppEnvironmentOverride(
    val databaseName: String,
    /** Root for downloads and settings of this launch. */
    val filesRoot: File,
    val clockMillis: () -> Long
)

@Module
@InstallIn(SingletonComponent::class)
abstract class EnvironmentDeclarations {
    @Multibinds
    abstract fun environmentOverrides(): Set<AppEnvironmentOverride>
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides
    @Singleton
    @AppScope
    fun appScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides
    @Singleton
    fun podWashData(
        @ApplicationContext context: Context,
        overrides: Set<@JvmSuppressWildcards AppEnvironmentOverride>
    ): PodWashData {
        val override = overrides.firstOrNull() ?: return PodWashData(context)
        override.filesRoot.mkdirs()
        return PodWashData(
            context,
            database = Room.databaseBuilder(context, PodWashDatabase::class.java, override.databaseName)
                .addMigrations(*Migrations.ALL)
                .build(),
            clock = Clock { override.clockMillis() },
            filesDir = override.filesRoot,
            settingsRepository = DataStoreSettingsRepository.create(CoroutineScope(Dispatchers.IO + SupervisorJob())) {
                File(override.filesRoot, "settings.preferences_pb")
            }
        )
    }

    @Provides
    @Singleton
    fun playbackController(@ApplicationContext context: Context): PlaybackController = PlaybackController(context)

    /**
     * Optional cloud ad detection, one per process (its consent DataStore allows no second
     * instance). The Application creates it in `onCreate` so `AdDetectionWorker` finds the engine.
     */
    @Provides
    @Singleton
    fun cloudAdDetection(@ApplicationContext context: Context): CloudAdDetection = CloudAdDetection.create(
        context,
        CloudConfig(BuildConfig.FIREBASE_CONFIGURED, BuildConfig.APP_CHECK_DEBUG_PROVIDER)
    )

    @Provides
    @Singleton
    fun appGraph(
        @ApplicationContext context: Context,
        data: PodWashData,
        controller: PlaybackController,
        cloud: CloudAdDetection,
        @AppScope scope: CoroutineScope
    ): AppGraph = AppGraph(
        stores = data.listening,
        feeds = RepositoryFeedOps(data.feeds),
        directory = ITunesCatalog(data.iTunes),
        downloads = data.downloads,
        settings = data.settings,
        analysis = WorkManagerAnalysisGateway(context),
        player = ControllerPlaybackPort(controller),
        network = ConnectivityNetworkMonitor(context),
        scope = scope,
        buildId = "${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_STAMP}, ${BuildConfig.GIT_SHA})",
        cloud = FacadeCloudAds(cloud, available = BuildConfig.FIREBASE_CONFIGURED),
        dismissals = data.activityDismissals,
        deviceTransfer = DeviceTransferController(
            exporter = TransferExporter(data.database, data.settings, BuildConfig.VERSION_NAME, data.clock),
            importer = TransferImporter(data.database, data.feeds, data.settings, data.clock),
            relay = OkHttpTransferRelay(
                CloudConfig.PRODUCTION_ENDPOINT.toHttpUrl(),
                CloudFirebase.credentialProvider(
                    context,
                    BuildConfig.FIREBASE_CONFIGURED,
                    BuildConfig.APP_CHECK_DEBUG_PROVIDER
                )
            ),
            downloads = data.downloads,
            scope = scope,
            hasSubscriptions = { data.database.podcasts().getAll().isNotEmpty() }
        )
    )

    @Provides
    fun uiSources(graph: AppGraph): UiSources = graph.ui
}

/** What the Application does once per main-process start. */
@Singleton
class AppStartup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val data: PodWashData,
    private val graph: AppGraph,
    @AppScope private val scope: CoroutineScope
) {
    @Volatile var started = false
        private set

    fun start() {
        if (started) return
        started = true
        Notifications.createChannels(context)
        data.downloadForegroundInfo = Notifications.downloadForegroundInfo
        data.newEpisodesHandler = NewEpisodesHandler { graph.preparation.replan() }
        FeedRefreshWorker.schedulePeriodic(WorkManager.getInstance(context))
        scope.launch { graph.onLaunch() }
    }
}
