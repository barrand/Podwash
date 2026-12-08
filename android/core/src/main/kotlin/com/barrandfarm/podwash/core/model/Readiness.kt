package com.barrandfarm.podwash.core.model

import java.time.Instant

/** The one listener-facing readiness answer for Queue, Library and the mini player. */
sealed interface EpisodeReadiness {
    data object NotDownloaded : EpisodeReadiness
    data object WaitingToDownload : EpisodeReadiness
    data class Downloading(val progress: Double?) : EpisodeReadiness
    data object DownloadedNotPrepared : EpisodeReadiness
    data object WaitingToPrepare : EpisodeReadiness
    data object Preparing : EpisodeReadiness
    data object CheckingAds : EpisodeReadiness
    data object ReadyOffline : EpisodeReadiness
    data class AdCheckDelayed(val retryAt: Instant?) : EpisodeReadiness
    data class NeedsAttention(val reason: PreparationFailureReason) : EpisodeReadiness
}

/**
 * Pure readiness resolver (iOS `EpisodeAvailabilityResolver`). Stale persisted data is
 * made safe to present here; repair happens elsewhere.
 */
object EpisodeReadinessResolver {
    /**
     * @param hasActiveWorkOwner a listener request or the automatic window owns this episode
     *   even if the worker has not started it yet.
     * @param requiresFreshPreparation a replay or new audio invalidated earlier analysis.
     */
    fun resolve(
        state: EpisodeState,
        hasActiveWorkOwner: Boolean = false,
        requiresFreshPreparation: Boolean = false
    ): EpisodeReadiness {
        val prep = state.preparation
        val hasFile = state.download == DownloadState.Downloaded
        if (hasFile && prep == PreparationState.Ready && !requiresFreshPreparation) return EpisodeReadiness.ReadyOffline
        if (!hasFile) {
            return when (val d = state.download) {
                is DownloadState.Downloading -> EpisodeReadiness.Downloading(d.progress)
                is DownloadState.Failed ->
                    if (hasActiveWorkOwner && prep == PreparationState.Queued) {
                        EpisodeReadiness.WaitingToDownload
                    } else {
                        EpisodeReadiness.NeedsAttention(PreparationFailureReason.DownloadFailed)
                    }
                else -> when (prep) {
                    is PreparationState.NeedsAttention -> EpisodeReadiness.NeedsAttention(prep.reason)
                    else -> if (hasActiveWorkOwner) EpisodeReadiness.WaitingToDownload else EpisodeReadiness.NotDownloaded
                }
            }
        }
        return when (prep) {
            PreparationState.Preparing -> EpisodeReadiness.Preparing
            PreparationState.CheckingAds -> EpisodeReadiness.CheckingAds
            is PreparationState.AdCheckDelayed -> EpisodeReadiness.AdCheckDelayed(prep.retryAt)
            is PreparationState.NeedsAttention -> EpisodeReadiness.NeedsAttention(prep.reason)
            PreparationState.Queued, PreparationState.NotRequested, PreparationState.Ready ->
                if (hasActiveWorkOwner) EpisodeReadiness.WaitingToPrepare else EpisodeReadiness.DownloadedNotPrepared
        }
    }

    /** Listener-visible "Ready to Play": verified local audio and valid preparation. */
    fun isReadyOffline(state: EpisodeState): Boolean =
        state.download == DownloadState.Downloaded && state.preparation == PreparationState.Ready

    /**
     * Automatic handoff readiness (iOS `isReadyForSeamlessPlay`): a cleaning-off channel
     * plays without preparation (streaming allowed); otherwise ready offline.
     */
    fun isReadyForSeamlessPlay(state: EpisodeState, cleaningEnabled: Boolean): Boolean =
        !cleaningEnabled || isReadyOffline(state)

    /** Terminal failure that no automatic work will fix. */
    fun isTerminallyUnavailable(state: EpisodeState): Boolean = state.preparation is PreparationState.NeedsAttention
}
