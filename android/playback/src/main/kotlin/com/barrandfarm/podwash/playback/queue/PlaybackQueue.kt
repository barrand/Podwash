package com.barrandfarm.podwash.playback.queue

import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.library.PlaybackLibrary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * The app's queue rules as the playback service sees them.
 *
 * The service keeps exactly one planned item after the playing one in the player, so the
 * transition between episodes is gapless and Next works from the notification, Bluetooth,
 * Wear and Android Auto. It asks [next] what that item is whenever the current episode
 * changes, [changes] emits, or the sleep timer changes. When the player moves onto the
 * planned item on its own (natural end) or because a controller pressed Next, it reports
 * the move through [onAdvanced] so the app can commit the handoff (History, Up Next, the
 * session).
 *
 * When [next] returns `null` nothing is planned: the episode ends with
 * `PlaybackState.ended` and the app decides (wait for preparation, stop) as before.
 */
interface PlaybackQueue {
    /** Emits whenever the answer to [next] may have changed (Up Next, readiness, settings). */
    val changes: Flow<Unit>

    /**
     * What should follow [currentEpisodeId] if it ended now, without committing anything.
     * `null` when nothing is ready to start without waiting.
     */
    suspend fun next(currentEpisodeId: String): NextEpisode?

    /**
     * The player moved from one episode onto the planned next one. Called on the main
     * thread before the new episode is published to `PlaybackStateHub`; must not block.
     */
    fun onAdvanced(advance: QueueAdvance)
}

/** The planned next episode. [fromStart] plays it from 0 (a replay); otherwise it resumes. */
data class NextEpisode(val episode: PlaybackEpisode, val fromStart: Boolean = false)

/** A move the player made on its own onto the planned next episode. */
data class QueueAdvance(
    val fromEpisodeId: String,
    val toEpisodeId: String,
    val reason: Reason,
    /** The outgoing episode's last position and duration (0 when unknown). */
    val fromPositionMs: Long,
    val fromDurationMs: Long
) {
    enum class Reason {
        /** The outgoing episode played to its end. */
        ENDED,

        /** A controller (notification, Bluetooth, Auto, the app) pressed Next. */
        SKIPPED
    }
}

/**
 * The default before the app provides its rules: the next episode is the one after the
 * current one in Up Next ([PlaybackLibrary.queue]), or Up Next's first entry when the
 * current episode is not in it.
 */
class UpNextOrderQueue(private val library: PlaybackLibrary) : PlaybackQueue {
    override val changes: Flow<Unit> = emptyFlow()

    override suspend fun next(currentEpisodeId: String): NextEpisode? {
        val queue = library.queue()
        val at = queue.indexOfFirst { it.id == currentEpisodeId }
        val next = if (at >= 0) queue.getOrNull(at + 1) else queue.firstOrNull()
        return next?.takeIf { it.id != currentEpisodeId }?.let { NextEpisode(it) }
    }

    override fun onAdvanced(advance: QueueAdvance) = Unit
}
