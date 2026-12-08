package com.barrandfarm.podwash.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.barrandfarm.podwash.analysis.work.EpisodeAnalysisWorker
import com.barrandfarm.podwash.cloud.AdDetectionWorker
import com.barrandfarm.podwash.cloud.CloudAdDetection
import com.barrandfarm.podwash.data.PodWashData
import com.barrandfarm.podwash.data.download.EpisodeDownloadWorker
import com.barrandfarm.podwash.data.feed.FeedRefreshWorker
import com.barrandfarm.podwash.fixtures.DebugFixtureProcess
import com.barrandfarm.podwash.testing.FixtureLaunch
import com.barrandfarm.podwash.ui.data.UiSources
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import java.io.File
import javax.inject.Inject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The production Hilt graph, built under Robolectric. */
@HiltAndroidTest
@RunWith(RobolectricTestRunner::class)
@Config(application = HiltTestApplication::class)
class AppGraphHiltTest {
    @get:Rule val hilt = HiltAndroidRule(this)

    @Inject lateinit var data: PodWashData

    @Inject lateinit var graph: AppGraph

    @Inject lateinit var sources: UiSources

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The graph creates cloud ad detection, which schedules through WorkManager. */
    @Before
    fun initWorkManager() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After
    fun clearFixture() {
        DebugFixtureProcess.override = null
    }

    @Test
    fun graphIsSingleAndUiSourcesComeFromIt() {
        hilt.inject()
        assertSame(graph.ui, sources)
        assertSame(data.listening, graph.stores)
        assertTrue(File(data.downloadsDirectory.path).startsWith(context.filesDir))
    }

    @Test
    fun workerFactoryCreatesDataAndAnalysisWorkers() {
        hilt.inject()
        val factory = WorkerFactories.delegating(data)
        fun build(worker: Class<out ListenableWorker>) =
            TestListenableWorkerBuilder.from(context, worker).setWorkerFactory(factory).build()
        assertTrue(build(FeedRefreshWorker::class.java) is FeedRefreshWorker)
        assertTrue(build(EpisodeDownloadWorker::class.java) is EpisodeDownloadWorker)
        assertTrue(build(EpisodeAnalysisWorker::class.java) is EpisodeAnalysisWorker)
    }

    @Test
    fun cloudAdDetectionIsWiredAndItsWorkerCanBeCreated() {
        hilt.inject()
        assertTrue(graph.cloud is FacadeCloudAds)
        // Without google-services.json nothing can be sent, so no disclosure is offered.
        assertEquals(com.barrandfarm.podwash.BuildConfig.FIREBASE_CONFIGURED, graph.cloud.available)
        assertNotNull(CloudAdDetection.installedEngine)
        val worker = TestListenableWorkerBuilder.from(context, AdDetectionWorker::class.java)
            .setWorkerFactory(WorkerFactories.delegating(data))
            .build()
        assertTrue(worker is AdDetectionWorker)
    }

    @Test
    fun playbackDependenciesUseTheGraph() {
        hilt.inject()
        val deps = graph.playbackDependencies(null)
        assertSame(graph.library, deps.library)
        assertSame(graph.censorSpans, deps.censorSpans)
        assertSame(graph.positions, deps.positions)
        assertNotSame(com.barrandfarm.podwash.playback.NoOpPlaybackPositionStore, deps.positions)
    }

    @Test
    fun fixtureLaunchGetsItsOwnDatabaseAndFiles() {
        DebugFixtureProcess.override = FixtureLaunch("graph-test", "run-7")
        hilt.inject()
        val dbName = File(data.database.openHelper.databaseName ?: "").name
        assertEquals("fixture-run-7-podwash.db", dbName)
        val fixtures = File(File(context.filesDir, "fixtures"), "fixture-run-7")
        assertTrue(data.downloadsDirectory.path, data.downloadsDirectory.startsWith(fixtures))
    }
}
