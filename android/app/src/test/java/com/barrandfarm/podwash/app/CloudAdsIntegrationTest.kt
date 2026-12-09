package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.cloud.CloudAdStatus
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.adspans.CloudConsentStatus
import com.barrandfarm.podwash.core.adspans.ContentReason
import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SkipPreset
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.schedule.SkipJump
import com.barrandfarm.podwash.ui.data.CleaningSummary
import com.barrandfarm.podwash.ui.data.FailureReason
import com.barrandfarm.podwash.ui.data.TimeSpan
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.WordKind
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cloud ad detection wired through the app (docs/plans/backlog-notes/cloud.md §5): consent
 * accept, decline and withdraw, upload after local analysis, preparation states, ad intervals
 * in playback, player bands, transcript highlighting, replay and invalidation. No Firebase:
 * [FakeCloudAds] stands in for `CloudAdDetection`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudAdsIntegrationTest {
    private val a1 = episode(FEED_A, "a1", 1, "First")
    private val a2 = episode(FEED_A, "a2", 2, "Second")

    private val words =
        listOf(TimedWord("heck", 1.0, 1.3), TimedWord("sponsor", 12.0, 12.5), TimedWord("bye", 30.0, 30.4))
    private val profanity = CensorInterval(1.0, 1.3)
    private val paidAd = ContentSegment(1, 1, 10.0, 20.0, listOf(ContentReason.PAID_AD))
    private val credit = ContentSegment(2, 2, 25.0, 28.0, listOf(ContentReason.PRODUCTION_CREDIT))

    private class Env(
        val t: TestStores,
        val downloads: FakeDownloads,
        val analysis: FakeAnalysis,
        val player: FakePlayer,
        val cloud: CloudAds,
        val graph: AppGraph
    ) {
        val fake: FakeCloudAds get() = cloud as FakeCloudAds
        suspend fun preparation(key: com.barrandfarm.podwash.core.model.EpisodeKey) = t.states.state(key).preparation
    }

    private fun TestScope.env(
        cloud: CloudAds = FakeCloudAds(),
        settings: AppSettings = AppSettings(autoDownloadEnabled = false)
    ): Env {
        val t = TestStores(
            listOf(Podcast(FEED_A, "Show A", description = "A show")),
            listOf(a1, a2.copy(showNotes = "Notes")),
            FakeSettingsRepository(settings)
        )
        val downloads = FakeDownloads(t.stores)
        val analysis = FakeAnalysis()
        val player = FakePlayer()
        val graph = testGraph(t, backgroundScope, downloads, analysis, player, cloud = cloud)
        graph.playback.start()
        graph.preparation.start()
        return Env(t, downloads, analysis, player, cloud, graph)
    }

    /** Explicit download → audio → local analysis committed. */
    private suspend fun Env.prepare(key: com.barrandfarm.podwash.core.model.EpisodeKey) {
        graph.ui.actions.download(key.toUi())
        downloads.complete(key)
        analysis.commit(key, words, listOf(profanity))
    }

    @Test
    fun acceptUploadsTheTranscriptAfterAnalysisAndSkipsAds() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.setCloudAdDetection(true)
        assertEquals(CloudConsentStatus.GRANTED, e.fake.consentState.value.status)
        assertTrue(e.graph.ui.settings.settings.value.cloudAdDetection)
        assertTrue("accepting turns Skip Ads on", e.t.settings.current().unrelatedContentEnabled)

        e.prepare(a1.key)
        assertEquals(PreparationState.CheckingAds, e.preparation(a1.key))
        val request = e.fake.requests.single()
        assertEquals(words, request.words)
        assertEquals("Show A", request.metadata.showTitle)
        assertEquals("First", request.metadata.episodeTitle)

        e.fake.set(a1.key, CloudAdStatus.Submitting(1))
        assertEquals(PreparationState.CheckingAds, e.preparation(a1.key))
        e.fake.set(a1.key, CloudAdStatus.Complete(listOf(paidAd, credit), "job", fromCache = false))
        assertEquals(PreparationState.Ready, e.preparation(a1.key))

        // The Obvious preset removes the paid ad, not the production credit.
        val ad = CensorInterval(10.0, 20.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
        assertEquals(listOf(profanity, ad), e.graph.censorSpans.intervals(a1.key).first())

        e.graph.ui.actions.play(a1.key.toUi())
        val now = e.graph.ui.player.nowPlaying.value!!
        assertEquals(listOf(TimeSpan(10.0, 20.0)), now.adSpans)
        assertEquals(listOf(TimeSpan(1.0, 1.3)), now.muteSpans)

        val transcript = e.graph.ui.transcripts.transcript(a1.key.toUi())
            .first { it is TranscriptContent.Ready } as TranscriptContent.Ready
        assertEquals(listOf(WordKind.Muted, WordKind.SkippedAd, WordKind.Spoken), transcript.words.map { it.kind })

        // A wider preset is applied locally, without another request.
        e.t.settings.update { it.copy(skipPreset = SkipPreset.Most) }
        assertEquals(3, e.graph.censorSpans.intervals(a1.key).first().size)
        assertEquals(1, e.fake.requests.size)

        // "Without ad skipping" keeps the profanity intervals only.
        e.graph.ui.actions.playWithoutAdSkipping(a1.key.toUi())
        assertEquals(listOf(profanity), e.graph.censorSpans.intervals(a1.key).first())
    }

    @Test
    fun declinedConsentLeavesPreparationAndPlaybackUnchanged() = runTest(UnconfinedTestDispatcher()) {
        // Skip Ads is even on: without consent nothing is sent and nothing changes.
        val settings = AppSettings(autoDownloadEnabled = false, unrelatedContentEnabled = true)
        val baseline = env(NoCloudAds, settings)
        baseline.prepare(a1.key)

        val e = env(FakeCloudAds(), settings)
        e.graph.ui.settings.declineCloudAdDetection()
        assertEquals(CloudConsentStatus.DECLINED, e.fake.consentState.value.status)
        assertFalse(e.graph.ui.settings.settings.value.cloudAdDetection)
        assertFalse(e.graph.ui.settings.cloudConsentPrompt.value)

        e.prepare(a1.key)
        assertEquals(PreparationState.Ready, e.preparation(a1.key))
        assertEquals(baseline.preparation(a1.key), e.preparation(a1.key))
        assertTrue(e.fake.requests.isEmpty())
        assertEquals(
            baseline.graph.censorSpans.intervals(a1.key).first(),
            e.graph.censorSpans.intervals(a1.key).first()
        )
        assertEquals(listOf(profanity), e.graph.censorSpans.intervals(a1.key).first())

        e.graph.ui.actions.play(a1.key.toUi())
        val now = e.graph.ui.player.nowPlaying.value!!
        assertTrue(now.adSpans.isEmpty())
        assertEquals(listOf(TimeSpan(1.0, 1.3)), now.muteSpans)
    }

    @Test
    fun withdrawStopsAnInFlightCheckAndKeepsLocalCleaning() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.setCloudAdDetection(true)
        e.prepare(a1.key)
        assertEquals(PreparationState.CheckingAds, e.preparation(a1.key))

        e.graph.ui.settings.setCloudAdDetection(false)
        assertEquals(CloudConsentStatus.WITHDRAWN, e.fake.consentState.value.status)
        assertFalse(e.graph.ui.settings.settings.value.cloudAdDetection)
        assertEquals(PreparationState.Ready, e.preparation(a1.key))
        assertEquals(listOf(profanity), e.graph.censorSpans.intervals(a1.key).first())

        // Later episodes are not uploaded.
        e.prepare(a2.key)
        assertEquals(PreparationState.Ready, e.preparation(a2.key))
        assertEquals(1, e.fake.requests.size)
    }

    @Test
    fun delayedAndFailedChecksMapToPreparationStatesAndRetryChecksAgain() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.setCloudAdDetection(true)
        e.fake.onRequest = { CloudAdStatus.Delayed(CloudFailureCategory.NETWORK, 1) }
        e.prepare(a1.key)
        assertEquals(PreparationState.AdCheckDelayed(), e.preparation(a1.key))
        assertTrue(e.graph.catalog.value.row(a1.key)!!.canPlayWithoutAdSkipping)

        e.fake.set(a1.key, CloudAdStatus.RateLimited(2, 30.seconds))
        assertEquals(PreparationState.CheckingAds, e.preparation(a1.key))
        e.fake.set(a1.key, CloudAdStatus.Failed(CloudFailureCategory.UNAUTHORIZED))
        assertEquals(
            PreparationState.NeedsAttention(PreparationFailureReason.Cloud(CloudFailureCategory.UNAUTHORIZED)),
            e.preparation(a1.key)
        )
        val failure = e.graph.ui.activity.failures.first().single()
        assertEquals(FailureReason.Cloud, failure.reason)
        assertEquals("PW-PREP-CLOUD-UNAUTHORIZED", failure.code)

        // Retry runs only the ad check again: local analysis is not repeated.
        e.fake.onRequest = { CloudAdStatus.Queued }
        e.graph.ui.actions.retry(a1.key.toUi())
        assertEquals(2, e.fake.requests.size)
        assertEquals(1, e.analysis.requests.size)
        assertEquals(PreparationState.CheckingAds, e.preparation(a1.key))
    }

    @Test
    fun noConfigurationOrKillSwitchLeavesTheEpisodeReady() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.setCloudAdDetection(true)
        e.fake.onRequest = { CloudAdStatus.CloudDisabled }
        e.prepare(a1.key)
        assertEquals(PreparationState.Ready, e.preparation(a1.key))

        val unconfigured = env(FakeCloudAds(available = false))
        unconfigured.graph.ui.actions.download(a1.key.toUi())
        assertFalse(
            "no disclosure when this build cannot reach the cloud",
            unconfigured.graph.ui.settings.cloudConsentPrompt.value
        )
        unconfigured.downloads.complete(a1.key)
        unconfigured.analysis.commit(a1.key, words, listOf(profanity))
        assertEquals(PreparationState.Ready, unconfigured.preparation(a1.key))
        assertTrue(unconfigured.fake.requests.isEmpty())
    }

    @Test
    fun firstExplicitDownloadWaitsForTheDisclosure() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.actions.download(a1.key.toUi())
        assertTrue(e.graph.ui.settings.cloudConsentPrompt.value)
        assertTrue(e.downloads.enqueued.isEmpty())

        e.graph.ui.settings.declineCloudAdDetection()
        assertFalse(e.graph.ui.settings.cloudConsentPrompt.value)
        assertEquals(listOf(a1.key), e.downloads.enqueued.map { it.key })
        assertEquals(CloudConsentStatus.DECLINED, e.fake.consentState.value.status)

        // Answered once: later downloads go straight through.
        e.graph.ui.actions.download(a2.key.toUi())
        assertFalse(e.graph.ui.settings.cloudConsentPrompt.value)
        assertEquals(listOf(a1.key, a2.key), e.downloads.enqueued.map { it.key })
    }

    @Test
    fun acceptingTheDisclosureReleasesTheDownload() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.actions.prepare(a1.key.toUi())
        assertTrue(e.graph.ui.settings.cloudConsentPrompt.value)
        e.graph.ui.settings.setCloudAdDetection(true)
        assertFalse(e.graph.ui.settings.cloudConsentPrompt.value)
        assertEquals(listOf(a1.key), e.downloads.enqueued.map { it.key })
        assertEquals(CloudConsentStatus.GRANTED, e.fake.consentState.value.status)
    }

    @Test
    fun removingTheDownloadOrTheFeedInvalidatesAdResults() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.setCloudAdDetection(true)
        e.prepare(a1.key)
        e.fake.set(a1.key, CloudAdStatus.Complete(listOf(paidAd), "job", fromCache = false))

        e.graph.ui.actions.removeDownload(a1.key.toUi())
        assertEquals(listOf(a1.key), e.fake.invalidated)
        assertTrue(e.graph.censorSpans.intervals(a1.key).first().isEmpty())

        e.graph.ui.library.unsubscribe(FEED_A)
        assertEquals(setOf(a1.key, a2.key), e.fake.invalidated.drop(1).toSet())
    }

    @Test
    fun grantingConsentChecksThePreparedCurrentEpisode() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.declineCloudAdDetection()
        e.prepare(a1.key)
        e.graph.ui.actions.play(a1.key.toUi())
        assertTrue(e.fake.requests.isEmpty())

        e.graph.ui.settings.setCloudAdDetection(true)
        assertEquals(listOf(a1.key), e.fake.requests.map { it.key })
        // Readiness is not held back by a check started after preparation.
        assertEquals(PreparationState.Ready, e.preparation(a1.key))
    }

    @Test
    fun aBackgroundCheckThatFailsForGoodNeedsAttentionAndRetries() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.declineCloudAdDetection()
        e.prepare(a1.key)
        e.graph.ui.actions.play(a1.key.toUi())
        e.graph.ui.settings.setCloudAdDetection(true)
        assertEquals(1, e.fake.requests.size)

        // Delays keep the episode Ready; only the terminal failure reaches the row.
        e.fake.set(a1.key, CloudAdStatus.Delayed(CloudFailureCategory.UNAUTHORIZED, 1))
        assertEquals(PreparationState.Ready, e.preparation(a1.key))
        e.fake.set(a1.key, CloudAdStatus.Failed(CloudFailureCategory.UNAUTHORIZED))
        assertEquals(
            PreparationState.NeedsAttention(PreparationFailureReason.Cloud(CloudFailureCategory.UNAUTHORIZED)),
            e.preparation(a1.key)
        )
        assertTrue(e.graph.catalog.value.row(a1.key)!!.canPlayWithoutAdSkipping)

        e.graph.ui.actions.retry(a1.key.toUi())
        assertEquals(2, e.fake.requests.size)
        assertEquals(1, e.analysis.requests.size)
        assertEquals(PreparationState.CheckingAds, e.preparation(a1.key))
        e.fake.set(a1.key, CloudAdStatus.Complete(listOf(paidAd), "job", fromCache = false))
        assertEquals(PreparationState.Ready, e.preparation(a1.key))
    }

    @Test
    fun rowSummariesCountTheCloudAdsThePresetSkips() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.settings.setCloudAdDetection(true)
        e.prepare(a1.key)
        e.fake.set(a1.key, CloudAdStatus.Complete(listOf(paidAd, credit), "job", fromCache = false))
        assertEquals(PreparationState.Ready, e.preparation(a1.key))
        assertEquals(CleaningSummary(1, 1, 10.0), e.graph.catalog.value.row(a1.key)!!.cleaningSummary)

        e.t.settings.update { it.copy(skipPreset = SkipPreset.Most) }
        assertEquals(CleaningSummary(1, 2, 13.0), e.graph.catalog.value.row(a1.key)!!.cleaningSummary)
    }

    @Test
    fun aSkippedAdIsOfferedForReplay() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.graph.ui.actions.play(a1.key.toUi())
        assertNull(e.graph.ui.player.nowPlaying.value!!.skippedAdSeconds)

        val ad = CensorSpan(10_000_000, 40_000_000, source = CensorSpan.SOURCE_UNRELATED_CONTENT)
        e.player.mutableState.update {
            it.copy(positionMs = 40_200, lastSkip = SkipJump(10_000_000, 40_000_000, listOf(ad)))
        }
        assertEquals(30.0, e.graph.ui.player.nowPlaying.value!!.skippedAdSeconds!!, 0.001)

        e.graph.ui.player.replaySkippedAd()
        assertTrue("replayLastSkip" in e.player.commands)

        // Gone once playback has moved on, and never offered for a profanity skip.
        e.player.mutableState.update { it.copy(positionMs = 90_000) }
        assertNull(e.graph.ui.player.nowPlaying.value!!.skippedAdSeconds)
        val mute = CensorSpan(1_000_000, 2_000_000)
        e.player.mutableState.update {
            it.copy(positionMs = 2_100, lastSkip = SkipJump(1_000_000, 2_000_000, listOf(mute)))
        }
        assertNull(e.graph.ui.player.nowPlaying.value!!.skippedAdSeconds)
    }

    @Test
    fun cloudStatusMapsToPreparationStates() {
        assertEquals(PreparationState.CheckingAds, CloudAdStatus.Queued.toPreparation())
        assertEquals(PreparationState.CheckingAds, CloudAdStatus.Polling(1).toPreparation())
        assertEquals(
            PreparationState.AdCheckDelayed(),
            CloudAdStatus.Delayed(CloudFailureCategory.TIMEOUT, 2).toPreparation()
        )
        assertEquals(
            PreparationState.NeedsAttention(PreparationFailureReason.Cloud(CloudFailureCategory.APP_CHECK)),
            CloudAdStatus.Failed(CloudFailureCategory.APP_CHECK).toPreparation()
        )
        listOf(
            CloudAdStatus.Idle,
            CloudAdStatus.ConsentRequired,
            CloudAdStatus.CloudDisabled,
            CloudAdStatus.Unavailable(CloudFailureCategory.CONFIGURATION),
            CloudAdStatus.Complete(emptyList(), "", fromCache = true)
        ).forEach { assertEquals(PreparationState.Ready, it.toPreparation()) }
    }
}
