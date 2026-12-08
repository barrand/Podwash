package com.barrandfarm.podwash.cloud

import com.barrandfarm.podwash.core.adspans.AdDetectionPolicy
import com.barrandfarm.podwash.core.adspans.AdSpanApiResult
import com.barrandfarm.podwash.core.adspans.AdSpanCacheKey
import com.barrandfarm.podwash.core.adspans.AdSpanPayload
import com.barrandfarm.podwash.core.adspans.CloudConsentEvent
import com.barrandfarm.podwash.core.adspans.CredentialFailure
import com.barrandfarm.podwash.core.adspans.InMemoryAdSpanCache
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdDetectionEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var consentFiles: ConsentFiles
    private val api = FakeAdSpanApi()
    private val cache = InMemoryAdSpanCache()
    private lateinit var pending: PendingRequestStore
    private val board = AdDetectionStatusBoard()
    private var now = 1_000_000L
    private val killSwitch = KillSwitch(clock = { now })
    private val sleeps = mutableListOf<Duration>()

    private val episode = "https://feed.example/rss|ep-1"
    private val sentences = AdSpanPayload.sentences(fixtureTranscript)
    private val fingerprint = AdSpanPayload.fingerprint(sentences)
    private val request = AdSpanPayload.request(
        AdSpanPayload.requestId(episode, fingerprint),
        "ep-1",
        fixtureTranscript
    )!!

    @Before fun setUp() {
        consentFiles = ConsentFiles(temp.newFolder())
        pending = PendingRequestStore(temp.newFolder())
    }

    @After fun tearDown() = consentFiles.close()

    private fun engine(maxAttempts: Int = 3) = AdDetectionEngine(
        api, consentFiles.store, cache, pending, board, killSwitch,
        policy = AdDetectionPolicy(pollDelays = List(3) { 1.seconds }, rateLimitRetryDelays = listOf(30.seconds)),
        maxAttempts = maxAttempts,
        sleep = { sleeps += it },
        clock = { now }
    )

    private suspend fun grantedJob(): AdDetectionJob {
        val revision = consentFiles.store.dispatch(CloudConsentEvent.Accept).state.revision
        return AdDetectionJob(episode, fingerprint, revision).also { pending.put(it, request) }
    }

    @Test fun completeResultIsCachedPerEpisodeAndFingerprint() = runBlocking {
        val job = grantedJob()
        assertEquals(EngineResult.SUCCESS, engine().run(job, 1))
        assertEquals(listOf(request), api.submits)
        assertEquals(CloudAdStatus.Complete(listOf(adSegment, promoSegment), "job:1", false), board.get(episode))
        assertNotNull(cache.get(AdSpanCacheKey(episode, fingerprint)))
        assertNull(pending.get(job))

        // A rerun (e.g. duplicate work) is served from the cache and sends nothing.
        pending.put(job, request)
        assertEquals(EngineResult.SUCCESS, engine().run(job, 1))
        assertEquals(1, api.submits.size)
        assertEquals(true, (board.get(episode) as CloudAdStatus.Complete).fromCache)
    }

    @Test fun noConsentSendsNothing() = runBlocking {
        val job = AdDetectionJob(episode, fingerprint, consentRevision = 0)
        pending.put(job, request)
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertTrue(api.submits.isEmpty())
        assertEquals(CloudAdStatus.ConsentRequired, board.get(episode))
        assertNull(pending.get(job))
    }

    @Test fun jobFromAnEarlierGrantNeverUploads() = runBlocking {
        val job = grantedJob()
        consentFiles.store.dispatch(CloudConsentEvent.Withdraw)
        consentFiles.store.dispatch(CloudConsentEvent.Accept)
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertTrue(api.submits.isEmpty())
    }

    @Test fun withdrawalWhileProcessingCancelsThePollAndStopsSubmitting() = runBlocking {
        val job = grantedJob()
        api.submitResults += processing
        val gate = CompletableDeferred<Unit>()
        val polling = CompletableDeferred<Unit>()
        api.pollGate = gate
        api.onPoll = { polling.complete(Unit) }

        val run = async { engine().run(job, 1) }
        withTimeout(10_000) { polling.await() }
        consentFiles.store.dispatch(CloudConsentEvent.Withdraw)

        assertEquals(EngineResult.FAILURE, withTimeout(10_000) { run.await() })
        assertEquals(CloudAdStatus.ConsentRequired, board.get(episode))
        assertEquals(1, api.submits.size)
        assertNull(cache.get(job.cacheKey))
        assertNull(pending.get(job))
    }

    @Test fun pollsTheServerJobUntilComplete() = runBlocking {
        val job = grantedJob()
        api.submitResults += processing
        api.pollResults += processing
        assertEquals(EngineResult.SUCCESS, engine().run(job, 1))
        assertEquals(listOf("job:1", "job:1"), api.polls)
    }

    @Test fun rateLimitUsesTheDetectorBackoffThenRetriesInWorkManager() = runBlocking {
        val job = grantedJob()
        api.submitResults += AdSpanApiResult.RateLimited(null)
        api.submitResults += AdSpanApiResult.RateLimited(null)
        assertEquals(EngineResult.RETRY, engine().run(job, 1))
        assertEquals(listOf(30.seconds), sleeps)
        assertEquals(CloudAdStatus.Delayed(CloudFailureCategory.RATE_LIMITED, 1), board.get(episode))
        assertNotNull("pending body kept for the retry", pending.get(job))
    }

    @Test fun transientFailuresAreBoundedByMaxAttempts() = runBlocking {
        val job = grantedJob()
        repeat(3) { api.submitResults += AdSpanApiResult.ServiceUnavailable(503) }
        assertEquals(EngineResult.RETRY, engine().run(job, 1))
        assertEquals(EngineResult.RETRY, engine().run(job, 2))
        assertEquals(EngineResult.FAILURE, engine().run(job, 3))
        assertEquals(CloudAdStatus.Failed(CloudFailureCategory.SERVICE_UNAVAILABLE), board.get(episode))
        assertNull(pending.get(job))
    }

    @Test fun permanentFailuresDoNotRetry() = runBlocking {
        val job = grantedJob()
        api.submitResults += AdSpanApiResult.Unauthorized(401)
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertEquals(CloudAdStatus.Failed(CloudFailureCategory.UNAUTHORIZED), board.get(episode))
    }

    @Test fun notConfiguredIsTypedUnavailable() = runBlocking {
        val job = grantedJob()
        api.submitResults += AdSpanApiResult.CredentialsUnavailable(CredentialFailure.NOT_CONFIGURED)
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertEquals(CloudAdStatus.Unavailable(CloudFailureCategory.CONFIGURATION), board.get(episode))
    }

    @Test fun killSwitchStopsThisAndLaterJobsUntilCooldown() = runBlocking {
        val job = grantedJob()
        api.submitResults += AdSpanApiResult.CloudDisabled
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertEquals(CloudAdStatus.CloudDisabled, board.get(episode))
        assertTrue(killSwitch.isActive)

        pending.put(job, request)
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertEquals(1, api.submits.size)

        now += 61 * 60 * 1000L
        pending.put(job, request)
        assertEquals(EngineResult.SUCCESS, engine().run(job, 1))
        assertEquals(2, api.submits.size)
    }

    @Test fun supersededJobDoesNothing() = runBlocking {
        val job = grantedJob()
        pending.put(job.copy(transcriptFingerprint = "sha256:newer"), request)
        assertEquals(EngineResult.FAILURE, engine().run(job, 1))
        assertTrue(api.submits.isEmpty())
        assertNotNull(pending.job(episode))
    }
}
