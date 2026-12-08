package com.barrandfarm.podwash.cloud

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.adspans.CloudCredentialProvider
import com.barrandfarm.podwash.core.adspans.CloudCredentials
import com.barrandfarm.podwash.core.adspans.EpisodeMetadata
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.cleaning.SkipPreset
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.EpisodeKey
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The facade end to end with a recording scheduler (parity `cloud.consent`, `cloud.jobs`, `cloud.playback`). */
class CloudAdDetectionTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var consentFiles: ConsentFiles
    private lateinit var directory: File
    private val api = FakeAdSpanApi()
    private val scheduler = RecordingScheduler()
    private val episode = EpisodeKey("https://feed.example/rss", "ep-1")
    private val credentials = CloudCredentialProvider { CloudCredentials("id", "check") }

    @Before fun setUp() {
        consentFiles = ConsentFiles(temp.newFolder())
        directory = temp.newFolder()
    }

    @After fun tearDown() = consentFiles.close()

    private fun facade(provider: CloudCredentialProvider = credentials) = CloudAdDetection.create(
        consentStore = consentFiles.store,
        api = api,
        credentials = provider,
        directory = directory,
        scheduler = scheduler
    )

    /** Runs what the scheduler queued, the way WorkManager would. */
    private suspend fun CloudAdDetection.runQueued(): List<EngineResult> {
        val jobs = scheduler.enqueued.map { it.first }
        scheduler.enqueued.clear()
        return jobs.map { engine.run(it, 1) }
    }

    @Test fun declinedOrUnaskedConsentNeverQueuesAnything() = runBlocking {
        val cloud = facade()
        assertEquals(CloudAdStatus.ConsentRequired, cloud.request(episode, fixtureTranscript))
        cloud.decline()
        assertEquals(CloudAdStatus.ConsentRequired, cloud.request(episode, fixtureTranscript))
        assertTrue(scheduler.enqueued.isEmpty())
        assertTrue(api.submits.isEmpty())
        assertEquals(emptyList<CensorInterval>(), cloud.skipIntervals(episode, SkipPreset.MOST).first())
    }

    @Test fun acceptedRequestQueuesRunsAndExposesPresetIntervals() = runBlocking {
        val cloud = facade()
        cloud.accept()
        val metadata = EpisodeMetadata(showTitle = "Contract Show", episodeTitle = "Synthetic episode")
        assertEquals(CloudAdStatus.Queued, cloud.request(episode, fixtureTranscript, metadata))
        assertEquals(1, scheduler.enqueued.size)
        assertEquals(listOf(EngineResult.SUCCESS), cloud.runQueued())

        val sent = api.submits.single()
        assertEquals("ep-1", sent.episodeId)
        assertEquals("Contract Show", sent.episode.show)
        assertEquals(4, sent.sentences.size)

        val obvious = cloud.skipIntervals(episode, SkipPreset.OBVIOUS).first()
        assertEquals(listOf(CensorInterval(1.0, 3.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)), obvious)
        // The adjacent promo joins the ad under Skip more interruptions.
        assertEquals(
            listOf(CensorInterval(1.0, 4.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)),
            cloud.skipIntervals(episode, SkipPreset.MORE).first()
        )
    }

    @Test fun repeatedRequestsAreIdempotent() = runBlocking {
        val cloud = facade()
        cloud.accept()
        cloud.request(episode, fixtureTranscript)
        assertEquals(CloudAdStatus.Queued, cloud.request(episode, fixtureTranscript))
        assertEquals("second identical request queues nothing", 1, scheduler.enqueued.size)
        cloud.runQueued()

        // Completed: served from the cache, no new job, nothing sent.
        val again = cloud.request(episode, fixtureTranscript)
        assertTrue(again is CloudAdStatus.Complete && again.fromCache)
        assertTrue(scheduler.enqueued.isEmpty())
        assertEquals(1, api.submits.size)
    }

    @Test fun newTranscriptReplacesTheQueuedJobAndInvalidatesTheCache() = runBlocking {
        val cloud = facade()
        cloud.accept()
        cloud.request(episode, fixtureTranscript)
        cloud.runQueued()
        val edited = fixtureTranscript + TimedWord("Bye.", 5.0, 5.5)
        assertEquals(CloudAdStatus.Queued, cloud.request(episode, edited))
        assertEquals(true, scheduler.enqueued.single().second)
        cloud.runQueued()
        assertEquals(5, api.submits.last().sentences.size)
    }

    @Test fun withdrawalDuringProcessingCancelsWorkAndDeletesPendingTranscripts() = runBlocking {
        val cloud = facade()
        cloud.accept()
        cloud.request(episode, fixtureTranscript)
        assertTrue(File(directory, "pending").listFiles().orEmpty().isNotEmpty())

        val transition = cloud.withdraw()
        assertTrue(transition.cancelInFlight)
        assertEquals(1, scheduler.cancelledAll)
        assertFalse(File(directory, "pending").exists())
        assertEquals(CloudAdStatus.ConsentRequired, cloud.status(episode).first())

        // Even if WorkManager had already started it, the job finds nothing to send.
        assertEquals(listOf(EngineResult.FAILURE), cloud.runQueued())
        assertTrue(api.submits.isEmpty())
        assertEquals(CloudAdStatus.ConsentRequired, cloud.request(episode, fixtureTranscript))
    }

    @Test fun resultsSurviveRelaunchAndWithdrawalKeepsThemLocal() = runBlocking {
        val cloud = facade()
        cloud.accept()
        cloud.request(episode, fixtureTranscript)
        cloud.runQueued()
        cloud.withdraw()

        consentFiles.relaunch()
        val relaunched = facade()
        assertFalse(relaunched.currentConsent().canUpload)
        val status = relaunched.status(episode).first()
        assertTrue(status is CloudAdStatus.Complete && status.fromCache)
        assertEquals(1, relaunched.skipIntervals(episode, SkipPreset.OBVIOUS).first().size)
    }

    @Test fun invalidateDropsTheCacheAndQueuedWork() = runBlocking {
        val cloud = facade()
        cloud.accept()
        cloud.request(episode, fixtureTranscript)
        cloud.runQueued()
        cloud.invalidate(episode)
        assertEquals(listOf(episode.toString()), scheduler.cancelled)
        assertEquals(CloudAdStatus.Idle, cloud.status(episode).first())
        assertEquals(CloudAdStatus.Queued, cloud.request(episode, fixtureTranscript))
    }

    @Test fun buildWithoutFirebaseReportsUnavailableAndKeepsWorking() = runBlocking {
        val cloud = facade(NotConfiguredCredentialProvider)
        cloud.accept()
        assertEquals(
            CloudAdStatus.Unavailable(CloudFailureCategory.CONFIGURATION),
            cloud.request(episode, fixtureTranscript)
        )
        assertTrue(scheduler.enqueued.isEmpty())
        assertEquals(emptyList<CensorInterval>(), cloud.skipIntervals(episode, SkipPreset.OBVIOUS).first())
    }

    @Test fun emptyTranscriptSendsNothing() = runBlocking {
        val cloud = facade()
        cloud.accept()
        assertEquals(CloudAdStatus.Complete(emptyList(), "", false), cloud.request(episode, emptyList()))
        assertTrue(scheduler.enqueued.isEmpty())
    }
}
