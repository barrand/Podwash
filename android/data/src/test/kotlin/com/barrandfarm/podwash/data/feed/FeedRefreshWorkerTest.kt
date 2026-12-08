package com.barrandfarm.podwash.data.feed

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.barrandfarm.podwash.data.PodWashData
import com.barrandfarm.podwash.data.db.FeedRefreshFailure
import com.barrandfarm.podwash.data.download.EpisodeDownloadWorker
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.itunes.PodcastSearchResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FeedRefreshWorkerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private class StubFeeds(private val report: FeedRefreshReport) : FeedRepository {
        var forced: Boolean? = null
        override fun observeSubscriptions() = emptyFlow<List<com.barrandfarm.podwash.data.db.PodcastEntity>>()
        override fun observeEpisodes(feedUrl: String): Flow<List<com.barrandfarm.podwash.data.db.EpisodeEntity>> =
            emptyFlow()
        override suspend fun subscribe(feedUrl: String, from: PodcastSearchResult?) = error("unused")
        override suspend fun unsubscribe(feedUrl: String) = error("unused")
        override suspend fun refresh(feedUrl: String, force: Boolean) = error("unused")
        override suspend fun refreshAll(force: Boolean): FeedRefreshReport = report.also { forced = force }
    }

    private fun worker(
        feeds: FeedRepository,
        handler: NewEpisodesHandler = NewEpisodesHandler {
        },
        force: Boolean = false
    ) = TestListenableWorkerBuilder<FeedRefreshWorker>(context)
        .setInputData(workDataOf(FeedRefreshWorker.KEY_FORCE to force))
        .setWorkerFactory(
            object : WorkerFactory() {
                override fun createWorker(c: Context, name: String, p: WorkerParameters) =
                    FeedRefreshWorker(c, p, feeds, handler)
            }
        ).build()

    private val failed = FeedRefreshOutcome(FeedRefreshResult.Failed, failure = FeedRefreshFailure.Network)

    @Test
    fun `partial failure succeeds and hands new episodes on`() = runBlocking {
        val feeds = StubFeeds(
            FeedRefreshReport(
                mapOf(
                    "a" to FeedRefreshOutcome(FeedRefreshResult.Refreshed, listOf("new-1", "new-2")),
                    "b" to failed,
                    "c" to FeedRefreshOutcome(FeedRefreshResult.Skipped)
                )
            )
        )
        val handed = mutableListOf<com.barrandfarm.podwash.core.model.EpisodeKey>()
        val result = worker(feeds, { handed += it }, force = true).doWork()
        assertTrue(result is ListenableWorker.Result.Success)
        assertEquals(1, result.outputData.getInt(FeedRefreshWorker.KEY_REFRESHED, -1))
        assertEquals(1, result.outputData.getInt(FeedRefreshWorker.KEY_FAILED, -1))
        assertEquals(listOf("new-1", "new-2").map { com.barrandfarm.podwash.data.key(it, "a") }, handed)
        assertEquals(true, feeds.forced)
    }

    @Test
    fun `every attempted feed failing retries`() = runBlocking {
        val feeds = StubFeeds(
            FeedRefreshReport(
                mapOf(
                    "a" to failed,
                    "b" to FeedRefreshOutcome(FeedRefreshResult.Skipped)
                )
            )
        )
        assertEquals(ListenableWorker.Result.retry(), worker(feeds).doWork())
    }

    @Test
    fun `nothing due is a success`() = runBlocking {
        assertTrue(worker(StubFeeds(FeedRefreshReport(emptyMap()))).doWork() is ListenableWorker.Result.Success)
    }

    @Test
    fun `periodic refresh is unique, hourly and needs a network`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        val wm = WorkManager.getInstance(context)
        FeedRefreshWorker.schedulePeriodic(wm)
        FeedRefreshWorker.schedulePeriodic(wm)
        val infos = wm.getWorkInfosForUniqueWork(FeedRefreshWorker.PERIODIC_NAME).get()
        assertEquals(1, infos.size)
        assertEquals(60 * 60_000L, infos.single().periodicityInfo!!.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, infos.single().constraints.requiredNetworkType)
    }

    @Test
    fun `the data graph's factory builds both workers`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build()
        )
        val data =
            PodWashData(context, database = inMemoryDatabase(), workManagerProvider = {
                WorkManager.getInstance(context)
            })
        val feedWorker = TestListenableWorkerBuilder<FeedRefreshWorker>(
            context
        ).setWorkerFactory(data.workerFactory).build()
        val downloadWorker = TestListenableWorkerBuilder<EpisodeDownloadWorker>(
            context
        ).setWorkerFactory(data.workerFactory).build()
        assertTrue(feedWorker is FeedRefreshWorker)
        assertTrue(downloadWorker is EpisodeDownloadWorker)
        data.database.close()
    }
}
