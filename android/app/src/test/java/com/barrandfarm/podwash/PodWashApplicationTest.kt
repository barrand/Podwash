package com.barrandfarm.podwash

import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.barrandfarm.podwash.app.Notifications
import com.barrandfarm.podwash.data.feed.FeedRefreshWorker
import com.barrandfarm.podwash.playback.PlaybackDependencies
import com.barrandfarm.podwash.playback.library.EmptyPlaybackLibrary
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The real Application class: what it gives WorkManager and the playback service, and launch work. */
@RunWith(RobolectricTestRunner::class)
@Config(application = PodWashApplication::class)
class PodWashApplicationTest {
    private val app = ApplicationProvider.getApplicationContext<Context>() as PodWashApplication

    @Test
    fun providesWorkManagerConfigurationAndPlaybackDependencies() {
        assertTrue(app is Configuration.Provider)
        assertTrue(app is PlaybackDependencies.Provider)
        val deps = app.playbackDependencies
        assertNotSame(EmptyPlaybackLibrary, deps.library)
        assertNotNull(deps.sessionActivity)
        assertNotNull(app.workManagerConfiguration.workerFactory)
    }

    @Test
    fun launchSchedulesRefreshCreatesChannelAndSetsDownloadNotification() {
        shadowOf(Looper.getMainLooper()).idle()
        val periodic = WorkManager.getInstance(app).getWorkInfosForUniqueWork(FeedRefreshWorker.PERIODIC_NAME).get()
        assertTrue(periodic.isNotEmpty())
        val manager = app.getSystemService(NotificationManager::class.java)
        assertNotNull(manager.getNotificationChannel(Notifications.DOWNLOADS_CHANNEL))
        assertNotNull(app.data.get().downloadForegroundInfo)
    }
}
