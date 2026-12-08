package com.barrandfarm.podwash

import android.app.Application
import android.app.PendingIntent
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import com.barrandfarm.podwash.app.AppGraph
import com.barrandfarm.podwash.app.WorkerFactories
import com.barrandfarm.podwash.cloud.CloudAdDetection
import com.barrandfarm.podwash.data.PodWashData
import com.barrandfarm.podwash.di.AppStartup
import com.barrandfarm.podwash.playback.PlaybackDependencies
import com.barrandfarm.podwash.ui.components.ArtworkImageLoader
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/**
 * Process entry point. Builds the Hilt graph, gives WorkManager the factory that can create
 * `:data` and `:analysis` workers (the default initializer is removed in the manifest), gives
 * the playback service its dependencies, and runs launch work in the main process only (the
 * debug ASR benchmark runs in its own process). Cloud ad detection is created there too.
 */
@HiltAndroidApp
class PodWashApplication :
    Application(),
    Configuration.Provider,
    PlaybackDependencies.Provider,
    SingletonImageLoader.Factory {

    @Inject lateinit var data: Lazy<PodWashData>

    @Inject lateinit var graph: Lazy<AppGraph>

    @Inject lateinit var startup: Lazy<AppStartup>

    @Inject lateinit var cloud: Lazy<CloudAdDetection>

    override val workManagerConfiguration: Configuration
        get() = WorkerFactories.configuration(data.get())

    override val playbackDependencies: PlaybackDependencies
        get() = graph.get().playbackDependencies(
            PendingIntent.getActivity(
                this,
                0,
                MainActivity.openPlayerIntent(this),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )

    /** Artwork loader for every `AsyncImage` (disk-cached; see [ArtworkImageLoader]). */
    override fun newImageLoader(context: PlatformContext): ImageLoader = ArtworkImageLoader.create(context)

    override fun onCreate() {
        super.onCreate()
        if (getProcessName() == packageName) {
            // Before anything else: WorkManager may start AdDetectionWorker for queued ad
            // checks as soon as the process is up, and it finds the engine through the facade.
            cloud.get()
            startup.get().start()
        }
    }
}
