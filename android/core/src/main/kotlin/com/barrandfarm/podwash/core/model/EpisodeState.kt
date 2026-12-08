package com.barrandfarm.podwash.core.model

import java.time.Instant

/**
 * Listener state for one episode. Missing rows read as [EpisodeState.initial].
 *
 * Storage facts ([download]) are deliberately independent from clean-playback
 * [preparation]: a downloaded file is not automatically ready for cleaned playback.
 */
data class EpisodeState(
    val key: EpisodeKey,
    val positionSeconds: Double = 0.0,
    /** Measured duration when the player or analysis knows it. */
    val durationSeconds: Double? = null,
    val isPlayed: Boolean = false,
    /** Excluded from Smart Autoplay (still queueable and replayable). */
    val dismissedFromAutoplay: Boolean = false,
    val download: DownloadState = DownloadState.NotDownloaded,
    val preparation: PreparationState = PreparationState.NotRequested,
    /** Durable explicit Download / Add & Prepare intent, independent of Queue membership. */
    val explicitPreparationRequested: Boolean = false,
    /** The listener removed an automatically prepared download; automatic refill must not reacquire it. */
    val automaticPreparationSuppressed: Boolean = false
) {
    companion object {
        fun initial(key: EpisodeKey) = EpisodeState(key)

        /** iOS / ADR-009: progress at or past 95% marks the episode played. */
        const val PLAYED_THRESHOLD = 0.95
    }

    /**
     * Records progress; marks played when `duration > 0 && seconds / duration >= 0.95`.
     * Never clears [isPlayed] when progress later drops (ADR-009 AC4).
     */
    fun recordProgress(seconds: Double, duration: Double?): EpisodeState {
        val reachedEnd = duration != null && duration > 0 && seconds / duration >= PLAYED_THRESHOLD
        return copy(
            positionSeconds = seconds.coerceAtLeast(0.0),
            durationSeconds = duration?.takeIf { it > 0 && it.isFinite() } ?: durationSeconds,
            isPlayed = isPlayed || reachedEnd
        )
    }

    /** Natural completion: played, and position at the end when the duration is known. */
    fun completed(duration: Double?): EpisodeState {
        val d = duration?.takeIf { it > 0 && it.isFinite() }
        return copy(isPlayed = true, positionSeconds = d ?: positionSeconds, durationSeconds = d ?: durationSeconds)
    }

    /** Explicit replay intent starts over and clears the played flag. */
    fun resetForReplay(): EpisodeState = copy(positionSeconds = 0.0, isPlayed = false)

    /** Explicit Play / Add & Prepare clears automatic suppression. */
    fun requestExplicitPreparation(): EpisodeState =
        copy(explicitPreparationRequested = true, automaticPreparationSuppressed = false)
}

/** Local audio storage fact (iOS `LocalAudioAvailability`). */
sealed interface DownloadState {
    data object NotDownloaded : DownloadState
    data class Downloading(val progress: Double? = null) : DownloadState

    /** A verified local file exists. */
    data object Downloaded : DownloadState
    data class Failed(val detail: String? = null) : DownloadState
}

/** Clean-playback preparation stage (iOS `CleanPlaybackPreparation` / `AnalysisJobStage`). */
sealed interface PreparationState {
    data object NotRequested : PreparationState
    data object Queued : PreparationState
    data object Preparing : PreparationState
    data object CheckingAds : PreparationState
    data object Ready : PreparationState

    /** Transient cloud failure; automatic backoff retries at [retryAt]. */
    data class AdCheckDelayed(val retryAt: Instant? = null) : PreparationState

    /** Terminal failure; the listener chooses retry / dismiss / play original. */
    data class NeedsAttention(val reason: PreparationFailureReason) : PreparationState
}

/** Durable, listener-safe cause of a terminal preparation failure. */
sealed interface PreparationFailureReason {
    data object NoDownloadableAudio : PreparationFailureReason
    data object DownloadFailed : PreparationFailureReason
    data object LocalPreparationFailed : PreparationFailureReason
    data class Cloud(val category: CloudFailureCategory) : PreparationFailureReason
}

/** Stable cloud ad-check failure categories (iOS `CloudAdDetectionFailureCategory` raw values). */
enum class CloudFailureCategory(val rawValue: String) {
    DISABLED("disabled"),
    CONFIGURATION("configuration"),
    FIREBASE_AUTH("firebaseAuth"),
    APP_CHECK("appCheck"),
    CREDENTIALS("credentials"),
    UNAUTHORIZED("unauthorized"),
    NETWORK("network"),
    RATE_LIMITED("rateLimited"),
    SERVICE_UNAVAILABLE("serviceUnavailable"),
    INVALID_RESPONSE("invalidResponse"),
    TIMEOUT("timeout");

    /** Transient categories use `AdCheckDelayed` + automatic backoff instead of a terminal failure. */
    val isRetryableAutomatically: Boolean
        get() = this == NETWORK || this == RATE_LIMITED || this == SERVICE_UNAVAILABLE || this == TIMEOUT
}
