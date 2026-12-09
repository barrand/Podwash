package com.barrandfarm.podwash.app

import android.app.PendingIntent
import com.barrandfarm.podwash.core.history.MarkPlayedAction
import com.barrandfarm.podwash.core.queue.QueueAdvancer
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.data.activity.ActivityDismissals
import com.barrandfarm.podwash.data.activity.InMemoryActivityDismissals
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.settings.SettingsRepository
import com.barrandfarm.podwash.playback.PlaybackDependencies
import com.barrandfarm.podwash.ui.data.DeviceTransferSource
import com.barrandfarm.podwash.ui.data.UiSources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The app's object graph above the modules, as plain Kotlin so JVM tests build it with fakes.
 * Hilt (`di.AppModule`) creates one per process from the production ports.
 */
class AppGraph(
    val stores: ListeningStores,
    val feeds: FeedOps,
    val directory: Catalog,
    val downloads: DownloadRepository,
    val settings: SettingsRepository,
    val analysis: AnalysisGateway,
    val player: PlaybackPort,
    val network: NetworkMonitor,
    val scope: CoroutineScope,
    val buildId: String,
    /** Optional cloud ad detection; [NoCloudAds] leaves playback and cleaning exactly as without it. */
    val cloud: CloudAds = NoCloudAds,
    /** Activity failures the listener dismissed; Room in the app, in memory in tests. */
    val dismissals: ActivityDismissals = InMemoryActivityDismissals(),
    /** The one-time iPhone import shown in Settings; null hides it. */
    val deviceTransfer: DeviceTransferSource? = null
) {
    val advancer = QueueAdvancer(stores)
    val markPlayed = MarkPlayedAction(stores)
    val overrides = PlaybackOverrides()

    val playback = PlaybackCoordinator(stores, advancer, player, overrides, scope)
    val preparation = PreparationCoordinator(
        stores,
        advancer,
        downloads,
        settings,
        analysis,
        network,
        scope,
        onPreparationChanged = { playback.resumePending() },
        cloud = cloud
    )

    val cleaningSummaries = CleaningSummaries(stores.states, analysis, scope, settings.settings) { cloud.segments(it) }

    val catalog: StateFlow<CatalogSnapshot> =
        EpisodeRows.snapshots(stores, preparation.windowOwned, cleaningSummaries.summaries)
            .stateIn(scope, SharingStarted.Eagerly, CatalogSnapshot.EMPTY)

    val censorSpans = AnalysisCensorSpans(analysis, settings.settings, overrides) { cloud.segments(it) }
    val consentGate = CloudConsentGate(cloud)
    val library = StoresPlaybackLibrary(stores, downloads)
    val positions = StatesPositionStore(stores, scope)
    val playbackQueue = CoordinatorPlaybackQueue(stores, playback, library)

    val actions = StoresEpisodeActions(stores, preparation, playback, markPlayed, scope, consentGate)

    val ui = UiSources(
        library = StoresLibrarySource(stores, catalog, feeds, preparation, cloud),
        actions = actions,
        discover = CatalogDiscoverSource(catalog, directory, feeds),
        queue = StoresQueueSource(stores, catalog, advancer, scope),
        player = CoordinatedPlayerSource(stores, catalog, player, playback, censorSpans, analysis, scope),
        transcripts = AnalysisTranscriptSource(analysis, settings.settings) { cloud.segments(it) },
        settings = RepositorySettingsSource(settings, buildId, scope, cloud, consentGate, deviceTransfer),
        history = StoresHistorySource(stores, catalog),
        activity = StoresActivitySource(catalog, preparation, actions, dismissals, scope)
    )

    fun playbackDependencies(sessionActivity: PendingIntent?) = PlaybackDependencies(
        library = library,
        censorSpans = censorSpans,
        positions = positions,
        queue = playbackQueue,
        overlayMode = settings.settings.map { it.overlayMode() }.distinctUntilChanged(),
        sessionActivity = sessionActivity
    )

    /**
     * Launch work: drop download records whose file vanished and resume transfers, restore the
     * session paused, then start the preparation and playback observers.
     */
    suspend fun onLaunch() {
        downloads.reconcile()
        playback.restoreSession()
        playback.start()
        preparation.start()
    }
}
