package com.barrandfarm.podwash.core.model

import java.time.Instant

/** Why an episode sits in manual Up Next. */
enum class QueueIntent {
    /** Ordinary entry: resumes from its saved position. */
    PLAY,
    /** Explicit replay (History "Play Next"): starts at zero once playback accepts it. */
    REPLAY,
}

/** One manual Up Next row. A queue holds each [EpisodeKey] at most once. */
data class QueueEntry(val key: EpisodeKey, val intent: QueueIntent = QueueIntent.PLAY)

/**
 * One History row: one per episode per feed, keyed by [key]. It survives download
 * cleanup, feed refresh and unsubscribe, so it keeps its own copy of display metadata.
 */
data class HistoryEntry(
    val key: EpisodeKey,
    val episodeTitle: String,
    val showTitle: String,
    val publishedAt: Instant,
    val audioUrl: String? = null,
    /** Latest completion. `null` = imported "Previously marked played" with no known date. */
    val completedAt: Instant? = null,
    /** Playback run (or Mark Played action) that produced [completedAt]; dedupes end callbacks. */
    val completedRunId: String? = null,
)

/**
 * Durable now-playing session (ADR-027). Cleared only when the current episode finishes
 * with nothing left to play; dismissing the player keeps it.
 */
data class NowPlayingSession(
    val key: EpisodeKey,
    /** Identity of the playback run, so a restored ended session is never dated twice. */
    val playbackRunId: String? = null,
    /** True when the session was started as an explicit replay (History / queued replay). */
    val isReplay: Boolean = false,
)

/** Listener preferences the queue rules read. */
data class ListeningSettings(
    /** Smart Autoplay: advance into predicted episodes when Up Next is empty or unready. */
    val smartAutoplayEnabled: Boolean = true,
    /** "Keep episodes ready automatically": prepare the next two choices (Wi-Fi only for transfers). */
    val automaticPreparationEnabled: Boolean = true,
)
