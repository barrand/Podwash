package com.barrandfarm.podwash.data.download

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.Fixtures
import com.barrandfarm.podwash.data.RoomEpisodeStateRepository
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.episode
import com.barrandfarm.podwash.data.feed.FeedFetchResult
import com.barrandfarm.podwash.data.feed.FeedValidators
import com.barrandfarm.podwash.data.feed.RoomFeedRepository
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.podcast
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DownloadWorkTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val server = MockWebServer().apply { start() }
    private val db = inMemoryDatabase()
    private val clock = FakeClock()
    private val audio = Fixtures.bytes("downloads/stub_episode_audio.bin")
    private val dir = File(context.filesDir, "downloads-test").apply { deleteRecursively() }
    private val downloader = EpisodeDownloader(OkHttpClient(), dir, reserveBytes = 0)
    private lateinit var workManager: WorkManager
    private lateinit var repo: WorkManagerDownloadRepository

    private val factory = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
            EpisodeDownloadWorker(appContext, workerParameters, db, downloader, clock, maxAttempts = 2)
    }

    @Before
    fun setUp() = runBlocking {
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .setWorkerFactory(factory)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        workManager = WorkManager.getInstance(context)
        repo = WorkManagerDownloadRepository(db, workManager, downloader, dir, clock)
        db.podcasts().insert(podcast())
        db.episodes().upsert(listOf(audioEpisode("a"), audioEpisode("b")))
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private fun audioEpisode(id: String): EpisodeEntity =
        episode(id).copy(audioUrl = server.url("/audio/$id.mp3").toString())

    private fun audioResponse() = MockResponse().setHeader("Content-Type", "audio/mpeg").setBody(Buffer().write(audio))

    private fun runToEnd(episodeId: String): WorkInfo {
        val name = WorkManagerDownloadRepository.workName(episodeId)
        val driver = WorkManagerTestInitHelper.getTestDriver(context)!!
        val deadline = System.currentTimeMillis() + 10_000
        while (true) {
            val info = workManager.getWorkInfosForUniqueWork(name).get().single()
            if (info.state == WorkInfo.State.ENQUEUED) {
                driver.setAllConstraintsMet(info.id)
                driver.setInitialDelayMet(info.id)
            }
            if (info.state.isFinished) return info
            check(System.currentTimeMillis() < deadline) { "work stuck in ${info.state}" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `enqueued download completes, records the file and survives as local audio`() = runBlocking {
        server.enqueue(audioResponse())
        val queued = repo.enqueue("a")
        assertEquals(DownloadStatus.Queued.name, queued.status)
        val info = runToEnd("a")
        assertEquals(WorkInfo.State.SUCCEEDED, info.state)
        val row = db.downloads().get("a")!!
        assertEquals(DownloadStatus.Completed.name, row.status)
        assertEquals(1024L, row.bytesDownloaded)
        assertEquals(1024L, row.totalBytes)
        assertEquals(64, row.sha256!!.length)
        assertEquals(1, row.attempts)
        assertArrayEquals(audio, repo.localFile("a")!!.readBytes())
        // Enqueueing a completed download is a no-op.
        assertEquals(DownloadStatus.Completed.name, repo.enqueue("a").status)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `automatic downloads wait for an unmetered network, explicit ones do not`() = runBlocking {
        repo.enqueue("a", automatic = true)
        repo.enqueue("b", automatic = false)
        fun network(id: String) = workManager.getWorkInfosForUniqueWork(WorkManagerDownloadRepository.workName(id))
            .get().single().constraints.requiredNetworkType
        assertEquals(NetworkType.UNMETERED, network("a"))
        assertEquals(NetworkType.CONNECTED, network("b"))
        assertTrue(db.downloads().get("a")!!.requireUnmetered)
    }

    @Test
    fun `removing a download deletes the file but keeps listening state`() = runBlocking {
        val state = RoomEpisodeStateRepository(db, clock)
        state.savePosition("a", 12_000)
        state.setPlayed("a", true)
        server.enqueue(audioResponse())
        repo.enqueue("a")
        runToEnd("a")
        val file = repo.localFile("a")!!

        repo.remove("a")

        assertFalse(file.exists())
        assertNull(db.downloads().get("a"))
        assertNull(repo.localFile("a"))
        assertNotNull(db.episodes().get("a"))
        assertEquals(12_000L, state.get("a")!!.positionMs)
        assertTrue(state.get("a")!!.played)
    }

    @Test
    fun `cancel stops the work and discards the partial file`() = runBlocking {
        repo.enqueue("a")
        dir.mkdirs()
        File(dir, "a.mp3.part").writeText("partial")
        repo.cancel("a")
        assertNull(db.downloads().get("a"))
        assertTrue(dir.list()!!.isEmpty())
        val info = workManager.getWorkInfosForUniqueWork(WorkManagerDownloadRepository.workName("a")).get().single()
        assertEquals(WorkInfo.State.CANCELLED, info.state)
    }

    @Test
    fun `permanent failure is recorded and retry re-queues it`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        repo.enqueue("a")
        assertEquals(WorkInfo.State.FAILED, runToEnd("a").state)
        val failed = db.downloads().get("a")!!
        assertEquals(DownloadStatus.Failed.name, failed.status)
        assertEquals("http_404", failed.failureReason)

        server.enqueue(audioResponse())
        assertEquals(DownloadStatus.Queued.name, repo.retry("a")!!.status)
        assertEquals(WorkInfo.State.SUCCEEDED, runToEnd("a").state)
        assertEquals(DownloadStatus.Completed.name, db.downloads().get("a")!!.status)
        assertEquals(2, db.downloads().get("a")!!.attempts)
    }

    @Test
    fun `transient failure asks WorkManager to retry until attempts run out`() = runBlocking {
        repo.enqueue("a") // creates the row
        repo.cancel("a")
        repo.enqueue("a")
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setResponseCode(503))
        fun worker(attempt: Int) = TestListenableWorkerBuilder<EpisodeDownloadWorker>(context)
            .setWorkerFactory(factory)
            .setInputData(workDataOf(EpisodeDownloadWorker.KEY_EPISODE_ID to "a"))
            .setRunAttemptCount(attempt)
            .build()

        assertEquals(ListenableWorker.Result.retry(), worker(0).doWork())
        assertEquals(DownloadStatus.Queued.name, db.downloads().get("a")!!.status)
        assertEquals("http_503", db.downloads().get("a")!!.failureReason)
        assertTrue(worker(1).doWork() is ListenableWorker.Result.Failure)
        assertEquals(DownloadStatus.Failed.name, db.downloads().get("a")!!.status)
    }

    @Test
    fun `reconcile drops completed records whose file is gone`() = runBlocking {
        server.enqueue(audioResponse())
        repo.enqueue("a")
        runToEnd("a")
        repo.localFile("a")!!.delete()
        repo.reconcile()
        assertNull(db.downloads().get("a"))
    }

    @Test
    fun `unsubscribing deletes downloaded files through the repository`() = runBlocking {
        server.enqueue(audioResponse())
        repo.enqueue("a")
        runToEnd("a")
        val file = repo.localFile("a")!!
        val feeds = RoomFeedRepository(
            db,
            fetcher = { _, _ -> FeedFetchResult.NotModified(FeedValidators()) },
            clock = clock,
            removalListener = repo,
        )
        feeds.unsubscribe("https://x/feed")
        assertFalse(file.exists())
        assertNull(db.downloads().get("a"))
    }
}
