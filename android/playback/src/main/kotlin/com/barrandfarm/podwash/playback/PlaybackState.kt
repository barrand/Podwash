package com.barrandfarm.podwash.playback

import com.barrandfarm.podwash.playback.audio.OverlayMode
import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.schedule.SkipJump
import com.barrandfarm.podwash.playback.timer.SleepTimerState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Everything the UI shows about playback, as one immutable snapshot.
 *
 * Position fields are published every [PlaybackStateHub.POSITION_PUBLISH_MS] while
 * playing and immediately on any discrete change (play/pause, seek, skip, new episode).
 */
data class PlaybackState(
    /** The episode loaded in the player, or `null` when idle. */
    val episode: PlaybackEpisode? = null,
    val positionMs: Long = 0,
    val bufferedPositionMs: Long = 0,
    /** 0 until the player knows the duration. */
    val durationMs: Long = 0,
    /** Audio is actually coming out (not paused, not buffering). */
    val isPlaying: Boolean = false,
    /** The user wants playback (play was pressed); may be buffering. */
    val playWhenReady: Boolean = false,
    val isBuffering: Boolean = false,
    /**
     * The loaded episode played to its natural end (player `STATE_ENDED`) with nothing
     * planned after it. When a next episode was planned the player moves onto it instead
     * and reports the move through [PlaybackDependencies.queue].
     */
    val ended: Boolean = false,
    val speed: Float = 1f,
    /** The censor span under the playhead (mute or skip), if any. */
    val activeSpan: CensorSpan? = null,
    /** The last automatic skip, for a "Skipped 45 s · Play it" affordance; cleared by replay. */
    val lastSkip: SkipJump? = null,
    val overlayMode: OverlayMode = OverlayMode.OFF,
    val sleepTimer: SleepTimerState = SleepTimerState.Off,
    /** The planned next episode id (at most one), from the app's queue rules. */
    val upNext: List<String> = emptyList(),
    /** Human-readable last playback error, cleared when playback recovers. */
    val error: String? = null
)

/**
 * Process-wide state published by [PodWashPlaybackService] and read by
 * [PlaybackController]. Playback runs in the app's process, so the controller reads it
 * directly instead of round-tripping custom state through the media session.
 */
object PlaybackStateHub {
    const val POSITION_PUBLISH_MS = 250L

    private val mutable = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = mutable.asStateFlow()

    internal fun publish(state: PlaybackState) {
        mutable.value = state
    }

    internal fun reset() {
        mutable.value = PlaybackState()
    }
}
