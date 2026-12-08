package com.barrandfarm.podwash.playback

/**
 * Where playback positions are persisted. Implemented by `:data` (Room) later; the
 * playback service only calls it. Calls come from the main thread; implementations
 * should hand writes to their own dispatcher and return quickly.
 */
interface PlaybackPositionStore {
    /** The last saved position for [episodeId] in ms, or `null` if never played. */
    suspend fun savedPositionMs(episodeId: String): Long?

    /**
     * Records progress. [completed] is true when the episode played to its end (or
     * the position is within [PositionPolicy.COMPLETED_TAIL_MS] of it).
     */
    fun savePosition(episodeId: String, positionMs: Long, durationMs: Long, completed: Boolean)
}

/** A store that remembers nothing: the default until `:data` provides one. */
object NoOpPlaybackPositionStore : PlaybackPositionStore {
    override suspend fun savedPositionMs(episodeId: String): Long? = null
    override fun savePosition(episodeId: String, positionMs: Long, durationMs: Long, completed: Boolean) = Unit
}

/** When to persist and where to resume. Pure; unit-tested. */
object PositionPolicy {
    /** Periodic save cadence while playing. */
    const val SAVE_INTERVAL_MS = 10_000L

    /** Positions this close to the end count as finished. */
    const val COMPLETED_TAIL_MS = 15_000L

    /** Resuming rewinds this much so the listener regains context (0 = exact). */
    const val RESUME_REWIND_MS = 2_000L

    fun isCompleted(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs >= durationMs - COMPLETED_TAIL_MS

    /**
     * Start position for an episode with a saved position: rewound slightly, and from
     * the top if it was finished. [durationMs] may be unknown (<= 0).
     */
    fun resumePositionMs(savedMs: Long?, durationMs: Long): Long {
        if (savedMs == null || savedMs <= 0) return 0
        if (isCompleted(savedMs, durationMs)) return 0
        return (savedMs - RESUME_REWIND_MS).coerceAtLeast(0)
    }

    /** True if a periodic save is due. */
    fun shouldSave(nowMs: Long, lastSaveMs: Long?): Boolean =
        lastSaveMs == null || nowMs - lastSaveMs >= SAVE_INTERVAL_MS
}
