package com.barrandfarm.podwash.cloud

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.barrandfarm.podwash.core.adspans.AdSpanApiResult
import com.barrandfarm.podwash.core.adspans.AdSpanPayload
import com.barrandfarm.podwash.core.adspans.CloudConsentEvent
import com.barrandfarm.podwash.core.adspans.InMemoryAdSpanCache
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AdDetectionWorkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var consentFiles: ConsentFiles
    private lateinit var pending: PendingRequestStore
    private val api = FakeAdSpanApi()
    private val board = AdDetectionStatusBoard()
    private lateinit var engine: AdDetectionEngine

    private val episode = "https://feed.example/rss|ep-1"
    private val fingerprint = AdSpanPayload.transcriptFingerprint(fixtureTranscript)
    private val body = AdSpanPayload.request(AdSpanPayload.requestId(episode, fingerprint), "ep-1", fixtureTranscript)!!

    @Before fun setUp() {
        val root = File(context.filesDir, "worker-test").apply { deleteRecursively() }
        consentFiles = ConsentFiles(File(root, "consent").apply { mkdirs() })
        pending = PendingRequestStore(File(root, "pending"))
        engine = AdDetectionEngine(api, consentFiles.store, InMemoryAdSpanCache(), pending, board, KillSwitch())
    }

    @After fun tearDown() = consentFiles.close()

    private suspend fun job(): AdDetectionJob {
        val revision = consentFiles.store.dispatch(CloudConsentEvent.Accept).state.revision
        return AdDetectionJob(episode, fingerprint, revision).also { pending.put(it, body) }
    }

    private fun worker(job: AdDetectionJob, attempt: Int = 0, engine: AdDetectionEngine? = this.engine) =
        TestListenableWorkerBuilder<AdDetectionWorker>(context)
            .setInputData(AdDetectionWorker.inputData(job))
            .setRunAttemptCount(attempt)
            .setWorkerFactory(CloudWorkerFactory { engine })
            .build()

    @Test fun inputDataRoundTrips() {
        val job = AdDetectionJob(episode, fingerprint, 7)
        assertEquals(job, AdDetectionWorker.jobFrom(AdDetectionWorker.inputData(job)))
        assertNull(AdDetectionWorker.jobFrom(androidx.work.Data.EMPTY))
    }

    @Test fun successfulDetectionSucceeds() = runBlocking {
        val job = job()
        assertEquals(ListenableWorker.Result.success(), worker(job).doWork())
        assertTrue(board.get(episode) is CloudAdStatus.Complete)
    }

    @Test fun transientFailureRetriesUntilTheBoundThenFails() = runBlocking {
        val job = job()
        api.submitResults += AdSpanApiResult.ServiceUnavailable(503)
        assertEquals(ListenableWorker.Result.retry(), worker(job, attempt = 0).doWork())
        api.submitResults += AdSpanApiResult.ServiceUnavailable(503)
        val last = AdDetectionEngine.DEFAULT_MAX_ATTEMPTS - 1
        assertEquals(ListenableWorker.Result.failure(), worker(job, attempt = last).doWork())
    }

    @Test fun missingEngineRetriesAndBadInputFails() = runBlocking {
        val job = job()
        assertEquals(ListenableWorker.Result.retry(), worker(job, engine = null).doWork())
        val bad = TestListenableWorkerBuilder<AdDetectionWorker>(context)
            .setWorkerFactory(CloudWorkerFactory { engine })
            .build()
        assertEquals(ListenableWorker.Result.failure(), bad.doWork())
    }

    @Test fun uniqueWorkKeepsTheSameTranscriptAndWithdrawalCancelsEverything() {
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(
                SynchronousExecutor()
            ).setMinimumLoggingLevel(android.util.Log.DEBUG).build()
        )
        val workManager = WorkManager.getInstance(context)
        val scheduler = WorkManagerAdDetectionScheduler(workManager)
        val job = AdDetectionJob(episode, fingerprint, 1)
        val name = AdDetectionWorker.uniqueName(episode)

        scheduler.enqueue(job, replace = false)
        val first = workManager.getWorkInfosForUniqueWork(name).get().single()
        scheduler.enqueue(job, replace = false)
        val kept = workManager.getWorkInfosForUniqueWork(name).get()
        assertEquals(listOf(first.id), kept.map { it.id })
        assertEquals(WorkInfo.State.ENQUEUED, kept.single().state) // waits for the network constraint
        assertTrue(AdDetectionWorker.TAG in kept.single().tags)

        scheduler.enqueue(job.copy(transcriptFingerprint = "sha256:new"), replace = true)
        val replaced = workManager.getWorkInfosForUniqueWork(name).get().filter { !it.state.isFinished }
        assertEquals(1, replaced.size)
        assertTrue(replaced.single().id != first.id)

        scheduler.cancelAll()
        val after = workManager.getWorkInfosByTag(AdDetectionWorker.TAG).get()
        assertTrue(after.all { it.state == WorkInfo.State.CANCELLED })
    }
}
