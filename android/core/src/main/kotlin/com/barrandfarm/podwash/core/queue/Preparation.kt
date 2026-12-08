package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeReadinessResolver
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import java.time.Duration

/** Why an episode is being prepared, in priority order. */
enum class PreparationOrigin {
    /** A History replay the listener confirmed. */
    REPLAY,

    /** Explicit Download / Add & Prepare; may use cellular; not limited to the window. */
    EXPLICIT,

    /** Manual Up Next inside the two-choice automatic window. */
    MANUAL_WINDOW,

    /** Smart Autoplay prediction filling the two-choice window. */
    AUTOMATIC
}

/** What the scheduler should do for one planned episode now. */
enum class PreparationAction {
    /** Ready offline: nothing to do. */
    NONE,

    /** Transfer the audio now. */
    DOWNLOAD,

    /** Automatic transfer held until Wi-Fi on an unconstrained connection. */
    WAIT_FOR_WIFI,

    /** Audio is local: run analysis (local work needs no Wi-Fi). */
    ANALYZE,

    /** In flight, or delayed by automatic ad-check backoff: leave it alone. */
    IN_PROGRESS,

    /** Terminal failure: only a listener Retry restarts it. */
    NEEDS_ATTENTION
}

data class PreparationRequest(val key: EpisodeKey, val origin: PreparationOrigin, val action: PreparationAction)

/** Network facts for the Wi-Fi rule. */
data class NetworkConditions(
    val connected: Boolean,
    /** Wi-Fi (or other unmetered) transport. */
    val unmetered: Boolean,
    /** Data Saver / Low Data Mode or a constrained link. */
    val constrained: Boolean = false
) {
    val allowsAutomaticTransfers: Boolean get() = connected && unmetered && !constrained

    companion object {
        val WIFI = NetworkConditions(connected = true, unmetered = true)
        val CELLULAR = NetworkConditions(connected = true, unmetered = false)
        val OFFLINE = NetworkConditions(connected = false, unmetered = false)
    }
}

/**
 * The desired preparation work, in priority order. Re-plan whenever the queue order,
 * forecast, settings, network or a state changes, and apply [diffFrom] against the
 * previous plan.
 *
 * @param clearSuppression episodes whose automatic suppression ends because they left
 *   the automatic window (iOS `WarmPlanner.reaim`).
 */
data class PreparationPlan(val requests: List<PreparationRequest>, val clearSuppression: Set<EpisodeKey> = emptySet()) {
    val keys: List<EpisodeKey> get() = requests.map { it.key }

    /** Work to cancel (no longer wanted) and to start (newly wanted), relative to [previous]. */
    fun diffFrom(previous: PreparationPlan): PreparationDiff {
        val now = keys.toSet()
        val before = previous.keys.toSet()
        return PreparationDiff(cancel = previous.keys.filter { it !in now }, start = keys.filter { it !in before })
    }
}

/** Reconciliation is idempotent: identical inputs give an empty diff. */
data class PreparationDiff(val cancel: List<EpisodeKey>, val start: List<EpisodeKey>) {
    val isEmpty: Boolean get() = cancel.isEmpty() && start.isEmpty()
}

/**
 * Readiness-window planning (docs/plans/automatic-feed-refresh-and-preparation.md,
 * iOS `UpcomingSelectionPolicy.preparationWindow` + `WarmPlanner.reaim`).
 *
 * Order: active replay, explicit requests (all of them, regardless of the window), then
 * the automatic window = manual Up Next followed by predictions, capped at two choices.
 * With automatic preparation off, only replay and explicit work remains. Automatic
 * transfers need Wi-Fi on an unconstrained connection; explicit and replay work may use
 * cellular; analysis of local audio runs on any network.
 */
object PreparationPlanner {
    fun plan(
        currentKey: EpisodeKey?,
        manualQueue: List<EpisodeKey>,
        predictions: List<ComingUpItem>,
        automaticPreparationEnabled: Boolean,
        states: Map<EpisodeKey, EpisodeState>,
        network: NetworkConditions,
        replayKey: EpisodeKey? = null,
        /** Explicit requests in request order; defaults to every state flagged explicit. */
        explicit: List<EpisodeKey> = states.values.filter {
            it.explicitPreparationRequested
        }.map { it.key }.sortedBy { it.toString() }
    ): PreparationPlan {
        fun state(k: EpisodeKey) = states[k] ?: EpisodeState.initial(k)
        val suppressed = states.values.filter { it.automaticPreparationSuppressed }.map { it.key }.toSet()

        val window = if (automaticPreparationEnabled) {
            UpcomingSelectionPolicy.select(currentKey, manualQueue, predictions, true, suppressed)
                .take(UpcomingSelectionPolicy.READY_TARGET)
        } else {
            emptyList()
        }

        val ordered = buildList {
            replayKey?.let { add(it to PreparationOrigin.REPLAY) }
            explicit.forEach { add(it to PreparationOrigin.EXPLICIT) }
            window.forEach {
                add(
                    it.key to
                        if (it.origin ==
                            UpcomingOrigin.MANUAL
                        ) {
                            PreparationOrigin.MANUAL_WINDOW
                        } else {
                            PreparationOrigin.AUTOMATIC
                        }
                )
            }
        }
        val seen = HashSet<EpisodeKey>()
        val requests = ordered.filter { seen.add(it.first) }.map { (k, origin) ->
            PreparationRequest(
                k,
                origin,
                action(
                    state(k),
                    origin,
                    network,
                    forceFresh =
                    origin == PreparationOrigin.REPLAY && k == replayKey
                )
            )
        }
        // Suppression lasts while the episode would still be an automatic pick; once it
        // leaves the (unsuppressed) window it ends, so a later prediction may prepare it.
        val wouldPick = if (automaticPreparationEnabled) {
            UpcomingSelectionPolicy.select(currentKey, manualQueue, predictions, true)
                .filter { it.origin == UpcomingOrigin.AUTOMATIC }.map { it.key }.toSet()
        } else {
            emptySet()
        }
        return PreparationPlan(requests, clearSuppression = suppressed - wouldPick)
    }

    /** What to do now for one episode. */
    fun action(
        state: EpisodeState,
        origin: PreparationOrigin,
        network: NetworkConditions,
        forceFresh: Boolean = false
    ): PreparationAction {
        if (!forceFresh && EpisodeReadinessResolver.isReadyOffline(state)) return PreparationAction.NONE
        return when (val prep = state.preparation) {
            is PreparationState.NeedsAttention -> PreparationAction.NEEDS_ATTENTION
            PreparationState.Preparing, PreparationState.CheckingAds, is PreparationState.AdCheckDelayed -> PreparationAction.IN_PROGRESS
            else -> when (state.download) {
                DownloadState.Downloaded -> if (prep == PreparationState.Ready &&
                    !forceFresh
                ) {
                    PreparationAction.NONE
                } else {
                    PreparationAction.ANALYZE
                }
                is DownloadState.Downloading -> PreparationAction.IN_PROGRESS
                DownloadState.NotDownloaded, is DownloadState.Failed -> when {
                    origin == PreparationOrigin.REPLAY || origin == PreparationOrigin.EXPLICIT ->
                        if (network.connected) PreparationAction.DOWNLOAD else PreparationAction.WAIT_FOR_WIFI
                    network.allowsAutomaticTransfers -> PreparationAction.DOWNLOAD
                    else -> PreparationAction.WAIT_FOR_WIFI
                }
            }
        }
    }
}

/** Listener-safe copy and actions for a terminal preparation failure. */
data class PreparationRecovery(
    val shortStatus: String,
    val explanation: String,
    val diagnosticCode: String,
    /** Try Again: reset the job and resubmit it to the single preparation worker. */
    val allowsRetry: Boolean,
    /** Play Original Audio: the verified local file, without cleaning or ad skipping. */
    val allowsOriginalPlayback: Boolean,
    /** Done / dismiss never changes the job. Always available. */
    val allowsDismiss: Boolean = true
)

/** Failure recovery mapping (docs/plans/preparation-failure-recovery.md). */
object PreparationRecoveryPolicy {
    fun recovery(reason: PreparationFailureReason, hasVerifiedLocalAudio: Boolean): PreparationRecovery =
        when (reason) {
            PreparationFailureReason.NoDownloadableAudio -> PreparationRecovery(
                "Audio unavailable",
                "The publisher did not provide downloadable audio for this episode, so PodWash can’t prepare it.",
                "PW-PREP-NO-AUDIO",
                allowsRetry = false,
                allowsOriginalPlayback = false
            )
            PreparationFailureReason.DownloadFailed -> PreparationRecovery(
                "Download failed",
                "PodWash couldn’t download the episode. Check your connection and try again.",
                "PW-PREP-DOWNLOAD",
                allowsRetry = true,
                allowsOriginalPlayback = false
            )
            PreparationFailureReason.LocalPreparationFailed -> PreparationRecovery(
                "Local preparation failed",
                "The episode downloaded, but PodWash couldn’t finish preparing clean playback.",
                "PW-PREP-LOCAL",
                allowsRetry = true,
                allowsOriginalPlayback = hasVerifiedLocalAudio
            )
            is PreparationFailureReason.Cloud -> PreparationRecovery(
                "Ad check failed",
                "The episode downloaded, but the ad check couldn’t finish. You can try again or play the original audio.",
                "PW-PREP-CLOUD-${diagnosticComponent(reason.category)}",
                allowsRetry = true,
                allowsOriginalPlayback = hasVerifiedLocalAudio
            )
        }

    fun recovery(state: EpisodeState): PreparationRecovery? =
        (state.preparation as? PreparationState.NeedsAttention)?.let {
            recovery(
                it.reason,
                state.download == DownloadState.Downloaded
            )
        }

    /** `invalidResponse` → `INVALID-RESPONSE`. */
    fun diagnosticComponent(category: CloudFailureCategory): String = buildString {
        for (c in category.rawValue) {
            if (c.isUpperCase() && isNotEmpty()) append('-')
            append(c.uppercaseChar())
        }
    }

    /**
     * Listener Retry: clears terminal metadata and re-queues the episode. Completed audio is
     * kept. Returns null when the state is not a retryable terminal failure.
     */
    fun retry(state: EpisodeState): EpisodeState? {
        val prep = state.preparation as? PreparationState.NeedsAttention ?: return null
        if (!recovery(prep.reason, state.download == DownloadState.Downloaded).allowsRetry) return null
        val download = if (state.download is DownloadState.Failed) DownloadState.NotDownloaded else state.download
        return state.copy(preparation = PreparationState.Queued, download = download)
    }

    /** Automatic ad-check backoff for transient cloud failures (iOS `WarmPlanner.retryDelay`). */
    fun automaticRetryDelay(retryCount: Int): Duration = when (retryCount) {
        0, 1 -> Duration.ofSeconds(30)
        2 -> Duration.ofMinutes(2)
        3 -> Duration.ofMinutes(10)
        else -> Duration.ofHours(1)
    }

    /** A cloud failure becomes `AdCheckDelayed` (transient) or `NeedsAttention` (terminal). */
    fun cloudFailureState(category: CloudFailureCategory, retryAt: java.time.Instant?): PreparationState =
        if (category.isRetryableAutomatically) {
            PreparationState.AdCheckDelayed(retryAt)
        } else {
            PreparationState.NeedsAttention(PreparationFailureReason.Cloud(category))
        }
}
