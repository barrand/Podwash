package com.barrandfarm.podwash.core.adspans

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.CleaningSettings
import com.barrandfarm.podwash.core.cleaning.CleaningSummaryModel
import com.barrandfarm.podwash.core.cleaning.IntervalBuilder
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.cleaning.SkipPreset
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Consent, typed presets, replay override and ad-span cache rules (parity `cloud.consent`, `cloud.playback`). */
class CloudPlaybackRulesTest {
    // region Consent

    @Test fun freshInstallAsksAndUploadsNothing() {
        val state = CloudConsentState()
        assertTrue(state.shouldPrompt)
        assertFalse(state.canUpload)
    }

    @Test fun acceptIsTheOnlyWayToUpload() {
        val accepted = CloudConsentMachine.reduce(CloudConsentState(), CloudConsentEvent.Accept)
        assertTrue(accepted.state.canUpload)
        assertFalse(accepted.state.shouldPrompt)
        assertFalse(accepted.cancelInFlight)
        assertEquals(1L, accepted.state.revision)

        val declined = CloudConsentMachine.reduce(CloudConsentState(), CloudConsentEvent.Decline)
        assertFalse(declined.state.canUpload)
        assertFalse(declined.state.shouldPrompt)
    }

    @Test fun withdrawalDuringProcessingCancelsAndInvalidatesTheJobRevision() {
        val granted = CloudConsentMachine.reduce(CloudConsentState(), CloudConsentEvent.Accept).state
        val jobRevision = granted.revision
        assertTrue(granted.permits(jobRevision))

        val withdrawn = CloudConsentMachine.reduce(granted, CloudConsentEvent.Withdraw)
        assertTrue(withdrawn.cancelInFlight)
        assertEquals(CloudConsentStatus.WITHDRAWN, withdrawn.state.status)
        assertFalse(withdrawn.state.permits(jobRevision))

        // Re-granting does not revive a job that started under the earlier grant.
        val regranted = CloudConsentMachine.reduce(withdrawn.state, CloudConsentEvent.Accept).state
        assertTrue(regranted.canUpload)
        assertFalse(regranted.permits(jobRevision))
    }

    @Test fun redundantEventsChangeNothing() {
        val never = CloudConsentMachine.reduce(CloudConsentState(), CloudConsentEvent.Withdraw)
        assertFalse(never.changed)
        assertEquals(CloudConsentState(), never.state)
        val granted = CloudConsentMachine.reduce(CloudConsentState(), CloudConsentEvent.Accept).state
        assertFalse(CloudConsentMachine.reduce(granted, CloudConsentEvent.Accept).changed)
    }

    @Test fun unknownPersistedValuesNeverUpload() {
        assertEquals(CloudConsentStatus.NOT_ASKED, CloudConsentStatus.fromRaw("bogus"))
        assertEquals(CloudConsentStatus.NOT_ASKED, CloudConsentStatus.fromRaw(null))
        CloudConsentStatus.entries.forEach { assertEquals(it, CloudConsentStatus.fromRaw(it.rawValue)) }
    }

    @Test fun declinedConsentLeavesLocalCleaningFullyFunctional() {
        // Local cleaning never reads consent: the same transcript gives the same mutes.
        val words = listOf(TimedWord("hello", 0.0, 0.5), TimedWord("damn", 1.0, 1.4), TimedWord("there", 1.5, 2.0))
        val settings = CleaningSettings()
        val muted = IntervalBuilder.buildIntervals(words, setOf("damn"))
        assertEquals(1, muted.size)
        assertEquals(IntervalSource.PROFANITY, muted.single().source)

        // With no cloud spans (declined), the playback union is just the profanity intervals.
        val union = AdSkipSpans.combine(muted, AdSkipSpans.intervals(emptyList(), settings.skipPreset))
        assertEquals(muted, union)
    }

    // endregion

    // region Presets

    private val paid = ContentSegment(1, 2, 10.0, 20.0, listOf(ContentReason.PAID_AD))
    private val promo = ContentSegment(4, 5, 30.0, 40.0, listOf(ContentReason.CROSS_SHOW_PROMO))
    private val mixed =
        ContentSegment(7, 8, 50.0, 55.0, listOf(ContentReason.PUBLISHER_PROMO, ContentReason.MEMBERSHIP_APPEAL))
    private val signoff = ContentSegment(9, 9, 60.0, 62.5, listOf(ContentReason.SIGNOFF))
    private val all = listOf(signoff, mixed, promo, paid)

    @Test fun presetsFilterTypedSpansLocally() {
        assertEquals(listOf(10.0), AdSkipSpans.intervals(all, SkipPreset.OBVIOUS).map { it.start })
        assertEquals(listOf(10.0, 30.0, 50.0), AdSkipSpans.intervals(all, SkipPreset.MORE).map { it.start })
        assertEquals(listOf(10.0, 30.0, 50.0, 60.0), AdSkipSpans.intervals(all, SkipPreset.MOST).map { it.start })
        AdSkipSpans.intervals(all, SkipPreset.MOST).forEach {
            assertEquals(IntervalSource.UNRELATED_CONTENT, it.source)
            assertEquals(CensorAction.SKIP, it.action)
        }
    }

    @Test fun multiReasonSpanIsRemovedWhenAnyReasonIsEnabled() {
        val membershipOnly =
            ContentSegment(0, 0, 0.0, 1.0, listOf(ContentReason.MEMBERSHIP_APPEAL, ContentReason.SIGNOFF))
        assertTrue(AdSkipSpans.intervals(listOf(membershipOnly), SkipPreset.OBVIOUS).isEmpty())
        assertEquals(1, AdSkipSpans.intervals(listOf(membershipOnly), SkipPreset.MORE).size)
    }

    @Test fun overlappingSpansMergeAndInvalidOnesDrop() {
        val a = ContentSegment(0, 1, 0.0, 5.0, listOf(ContentReason.PAID_AD))
        val b = ContentSegment(1, 2, 5.0, 8.0, listOf(ContentReason.UNDERWRITING))
        val bad = ContentSegment(3, 3, 9.0, Double.NaN, listOf(ContentReason.PAID_AD))
        val result = AdSkipSpans.intervals(listOf(b, bad, a), SkipPreset.OBVIOUS)
        assertEquals(listOf(CensorInterval(0.0, 8.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)), result)
    }

    @Test fun combineReplacesAdIntervalsAndKeepsProfanity() {
        val profanity = CensorInterval(15.0, 15.5)
        val oldAd = CensorInterval(1.0, 2.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
        val newAds = AdSkipSpans.intervals(all, SkipPreset.OBVIOUS)
        val combined = AdSkipSpans.combine(listOf(oldAd, profanity), newAds)
        assertEquals(listOf(newAds.single(), profanity), combined)
    }

    @Test fun skippedDurationFeedsTheExistingSummary() {
        assertEquals(10.0, AdSkipSpans.skippedSeconds(all, SkipPreset.OBVIOUS), 0.0)
        assertEquals(27.5, AdSkipSpans.skippedSeconds(all, SkipPreset.MOST), 0.0)
        val summary = CleaningSummaryModel.summary(AdSkipSpans.intervals(all, SkipPreset.MORE))
        assertEquals(3, summary.adSectionCount)
        assertEquals("0.4 min", summary.formattedAdMinutes)
    }

    // endregion

    // region Replay override

    private val ad = CensorInterval(2.0, 5.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
    private val laterAd = CensorInterval(8.0, 9.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
    private val curse = CensorInterval(3.0, 3.5, CensorAction.SKIP, IntervalSource.PROFANITY)
    private val schedule = listOf(ad, curse, laterAd)

    @Test fun skipFiresOncePerEntry() {
        val overrides = SkipOverrides()
        assertNull(overrides.skipAt(1.0, schedule))
        assertEquals(ad, overrides.skipAt(1.96, schedule))
        assertNull(overrides.skipAt(2.1, schedule))
        // Playback lands past the end; a later fresh entry skips again.
        overrides.advance(5.0)
        assertEquals(ad, overrides.skipAt(2.0, schedule))
    }

    @Test fun replayOverridePlaysTheSegmentOnceWithoutTouchingOtherIntervals() {
        val overrides = SkipOverrides()
        assertEquals(ad, overrides.skipAt(2.0, schedule))
        overrides.advance(5.0)

        // Listener taps replay: override, seek to the start.
        overrides.override(ad)
        assertNull(overrides.skipAt(2.0, schedule))
        assertNull(overrides.skipAt(4.9, schedule))
        assertTrue(overrides.isOverridden(ad))
        // The other ad still skips; the profanity interval is never an override target.
        assertEquals(laterAd, overrides.skipAt(8.0, schedule))
        overrides.override(curse)
        assertFalse(overrides.isOverridden(curse))

        // Once past the end, the next entry skips normally.
        overrides.advance(5.0)
        assertEquals(ad, overrides.skipAt(2.0, schedule))
    }

    @Test fun resetClearsOverrides() {
        val overrides = SkipOverrides()
        overrides.override(ad)
        overrides.reset()
        assertEquals(ad, overrides.skipAt(2.0, schedule))
    }

    // endregion

    // region Cache

    @Test fun cacheMissesOnNewTranscriptAndInvalidates() = runBlocking {
        val cache = InMemoryAdSpanCache()
        val key = AdSpanCacheKey("feed|ep", "sha256:a")
        cache.put(AdSpanCacheEntry(key, "job", listOf(paid), 1L))
        assertEquals(listOf(paid), cache.get(key)!!.segments)
        assertNull(cache.get(key.copy(transcriptFingerprint = "sha256:b")))
        assertNull(cache.get(key.copy(episodeKey = "feed|other")))

        val newer = AdSpanCacheEntry(key.copy(transcriptFingerprint = "sha256:b"), "job2", emptyList(), 2L)
        cache.put(newer)
        assertNull(cache.get(key))
        assertEquals(newer, cache.latest("feed|ep"))

        cache.invalidate("feed|ep")
        assertNull(cache.latest("feed|ep"))
    }

    @Test fun olderPipelineEntriesAreNotCurrent() = runBlocking {
        val cache = InMemoryAdSpanCache()
        val stale = AdSpanCacheKey("feed|ep", "sha256:a", pipelineVersion = "jev-1.12.0:typed-blocks-v6:1")
        cache.put(AdSpanCacheEntry(stale, "job", listOf(paid), 1L))
        assertFalse(stale.isCurrent)
        assertNull(cache.get(stale))
        assertNull(cache.latest("feed|ep"))
    }

    // endregion

    @Test fun failuresMapToStableCategories() {
        assertEquals(CloudFailureCategory.CONFIGURATION, AdDetectionFailure.NOT_CONFIGURED.category)
        assertEquals(CloudFailureCategory.APP_CHECK, AdDetectionFailure.APP_CHECK.category)
        assertTrue(AdDetectionFailure.NETWORK.isRetryable)
        assertTrue(AdDetectionFailure.RATE_LIMITED.isRetryable)
        assertTrue(AdDetectionFailure.TIMEOUT.isRetryable)
        assertFalse(AdDetectionFailure.NOT_CONFIGURED.isRetryable)
        assertFalse(AdDetectionFailure.UNAUTHORIZED.isRetryable)
        assertFalse(AdDetectionFailure.INVALID_RESPONSE.isRetryable)
    }
}
