package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreparationTest {
    private val cur = key(FEED_A, "cur")
    private val m1 = key(FEED_A, "m1")
    private val m2 = key(FEED_A, "m2")
    private val m3 = key(FEED_A, "m3")
    private val p1 = key(FEED_B, "p1")
    private val p2 = key(FEED_B, "p2")
    private val predictions = listOf(p1, p2).map { ComingUpItem(it, it.episodeId, "Beta", false) }

    private fun plan(
        manual: List<EpisodeKey>,
        states: Map<EpisodeKey, EpisodeState> = emptyMap(),
        network: NetworkConditions = NetworkConditions.WIFI,
        enabled: Boolean = true,
        replay: EpisodeKey? = null,
        preds: List<ComingUpItem> = predictions
    ) = PreparationPlanner.plan(cur, manual, preds, enabled, states, network, replay)

    @Test fun automaticSelectionsOnlyFillTheFirstTwoChoices() {
        assertEquals(listOf(p1, p2), plan(emptyList()).keys)
        assertEquals(listOf(m1, p1), plan(listOf(m1)).keys)
        assertEquals(listOf(m1, m2), plan(listOf(m1, m2, m3)).keys)
        assertEquals(
            listOf(PreparationOrigin.MANUAL_WINDOW, PreparationOrigin.AUTOMATIC),
            plan(listOf(m1)).requests.map { it.origin }
        )
    }

    @Test fun currentAndDuplicatesNeverEnterTheWindow() {
        val dupPrediction = listOf(ComingUpItem(m1, "m1", "Alpha", false)) + predictions
        assertEquals(listOf(m1, p1), plan(listOf(cur, m1), preds = dupPrediction).keys)
    }

    @Test fun disabledKeepsOnlyExplicitAndReplayWork() {
        val states = mapOf(m3 to stateOf(m3).requestExplicitPreparation())
        val result = plan(listOf(m1), states, enabled = false, replay = m2)
        assertEquals(listOf(m2, m3), result.keys)
        assertEquals(listOf(PreparationOrigin.REPLAY, PreparationOrigin.EXPLICIT), result.requests.map { it.origin })
    }

    @Test fun explicitWorkComesBeforeTheWindowAndIsNotCapped() {
        val states = mapOf(m3 to stateOf(m3).requestExplicitPreparation())
        assertEquals(listOf(m3, m1, m2), plan(listOf(m1, m2), states).keys)
    }

    @Test fun automaticTransfersNeedUnconstrainedWifiButExplicitMayUseCellular() {
        val states = mapOf(m3 to stateOf(m3).requestExplicitPreparation())
        val cellular = plan(listOf(m1), states, NetworkConditions.CELLULAR).requests.associate { it.key to it.action }
        assertEquals(PreparationAction.DOWNLOAD, cellular[m3])
        assertEquals(PreparationAction.WAIT_FOR_WIFI, cellular[m1])
        assertEquals(PreparationAction.WAIT_FOR_WIFI, cellular[p1])
        val saver = NetworkConditions(connected = true, unmetered = true, constrained = true)
        assertEquals(PreparationAction.WAIT_FOR_WIFI, plan(listOf(m1), network = saver).requests.first().action)
        assertEquals(PreparationAction.DOWNLOAD, plan(listOf(m1)).requests.first().action)
    }

    @Test fun localAnalysisRunsOffline() {
        val states = mapOf(m1 to stateOf(m1).copy(download = DownloadState.Downloaded))
        assertEquals(
            PreparationAction.ANALYZE,
            plan(listOf(m1), states, NetworkConditions.OFFLINE).requests.first().action
        )
    }

    @Test fun readyInFlightAndFailedActions() {
        val states = mapOf(
            m1 to ready(m1),
            m2 to stateOf(m2).copy(download = DownloadState.Downloading(0.2)),
            p1 to
                stateOf(
                    p1
                ).copy(preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed))
        )
        val actions = PreparationPlanner.plan(
            null,
            listOf(m1, m2),
            predictions,
            true,
            states,
            NetworkConditions.WIFI
        ).requests
            .associate { it.key to it.action }
        assertEquals(PreparationAction.NONE, actions[m1])
        assertEquals(PreparationAction.IN_PROGRESS, actions[m2])
        val failed = PreparationPlanner.action(states.getValue(p1), PreparationOrigin.AUTOMATIC, NetworkConditions.WIFI)
        assertEquals(PreparationAction.NEEDS_ATTENTION, failed)
    }

    @Test fun replayAlwaysReanalysesEvenWhenReady() {
        val result = plan(emptyList(), mapOf(m1 to ready(m1)), replay = m1)
        assertEquals(
            PreparationRequest(m1, PreparationOrigin.REPLAY, PreparationAction.ANALYZE),
            result.requests.first()
        )
    }

    @Test fun reorderingReplansAndDiffCancelsDroppedWork() {
        val before = plan(listOf(m1, m2, m3))
        val after = plan(listOf(m3, m1, m2))
        assertEquals(listOf(m3, m1), after.keys)
        assertEquals(PreparationDiff(cancel = listOf(m2), start = listOf(m3)), after.diffFrom(before))
        assertTrue(after.diffFrom(plan(listOf(m3, m1, m2))).isEmpty)
    }

    @Test fun suppressedEpisodesAreSkippedUntilTheyLeaveTheWindow() {
        val suppressed = mapOf(p1 to stateOf(p1).copy(automaticPreparationSuppressed = true))
        val inWindow = plan(emptyList(), suppressed)
        assertEquals(listOf(p2), inWindow.keys)
        assertEquals(emptySet<EpisodeKey>(), inWindow.clearSuppression)
        val left = plan(listOf(m1, m2), suppressed)
        assertEquals(setOf(p1), left.clearSuppression)
    }

    @Test fun recoveryMappingMatchesTheSpecTable() {
        val p = PreparationRecoveryPolicy
        p.recovery(PreparationFailureReason.NoDownloadableAudio, true).run {
            assertEquals("PW-PREP-NO-AUDIO", diagnosticCode)
            assertFalse(allowsRetry)
            assertFalse(allowsOriginalPlayback)
        }
        p.recovery(PreparationFailureReason.DownloadFailed, true).run {
            assertEquals("PW-PREP-DOWNLOAD", diagnosticCode)
            assertTrue(allowsRetry)
            assertFalse(allowsOriginalPlayback)
        }
        p.recovery(PreparationFailureReason.LocalPreparationFailed, false).run {
            assertEquals("PW-PREP-LOCAL", diagnosticCode)
            assertTrue(allowsRetry)
            assertFalse(allowsOriginalPlayback)
        }
        assertTrue(p.recovery(PreparationFailureReason.LocalPreparationFailed, true).allowsOriginalPlayback)
        p.recovery(PreparationFailureReason.Cloud(CloudFailureCategory.INVALID_RESPONSE), true).run {
            assertEquals("PW-PREP-CLOUD-INVALID-RESPONSE", diagnosticCode)
            assertEquals("Ad check failed", shortStatus)
            assertTrue(allowsRetry)
            assertTrue(allowsOriginalPlayback)
            assertTrue(allowsDismiss)
        }
        assertEquals("FIREBASE-AUTH", p.diagnosticComponent(CloudFailureCategory.FIREBASE_AUTH))
    }

    @Test fun retryRequeuesKeepsAudioAndRefusesNonRetryable() {
        val local = stateOf(m1).copy(
            download = DownloadState.Downloaded,
            preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed)
        )
        val retried = PreparationRecoveryPolicy.retry(local)!!
        assertEquals(PreparationState.Queued, retried.preparation)
        assertEquals(DownloadState.Downloaded, retried.download)
        val dl = stateOf(m1).copy(
            download = DownloadState.Failed("x"),
            preparation = PreparationState.NeedsAttention(PreparationFailureReason.DownloadFailed)
        )
        assertEquals(DownloadState.NotDownloaded, PreparationRecoveryPolicy.retry(dl)!!.download)
        assertNull(
            PreparationRecoveryPolicy.retry(
                stateOf(
                    m1
                ).copy(preparation = PreparationState.NeedsAttention(PreparationFailureReason.NoDownloadableAudio))
            )
        )
        assertNull(PreparationRecoveryPolicy.retry(ready(m1)))
    }

    @Test fun transientCloudFailuresBackOffAndTerminalOnesNeedAttention() {
        assertTrue(
            PreparationRecoveryPolicy.cloudFailureState(
                CloudFailureCategory.TIMEOUT,
                null
            ) is PreparationState.AdCheckDelayed
        )
        assertEquals(
            PreparationState.NeedsAttention(PreparationFailureReason.Cloud(CloudFailureCategory.UNAUTHORIZED)),
            PreparationRecoveryPolicy.cloudFailureState(CloudFailureCategory.UNAUTHORIZED, null)
        )
        assertEquals(
            listOf(30L, 30L, 120L, 600L, 3600L, 3600L),
            (0..5).map { PreparationRecoveryPolicy.automaticRetryDelay(it).seconds }
        )
        assertEquals(Duration.ofHours(1), PreparationRecoveryPolicy.automaticRetryDelay(9))
    }
}
