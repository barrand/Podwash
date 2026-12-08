package com.barrandfarm.podwash.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.barrandfarm.podwash.playback.library.BrowseTree
import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.service.MediaItems
import com.barrandfarm.podwash.playback.service.PodWashPlaybackService
import com.barrandfarm.podwash.playback.service.SessionCommands
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

/**
 * The UI's single entry point to playback.
 *
 * ## State
 * [state] is a hot [StateFlow] of [PlaybackState]: the loaded episode, position,
 * duration, buffering/playing flags, speed, the censor span under the playhead
 * ([PlaybackState.activeSpan]), the last automatic skip ([PlaybackState.lastSkip]),
 * the overlay mode and the sleep timer. It is published by [PodWashPlaybackService]
 * (in this process) every 250 ms while playing and on every discrete change. Before
 * anything plays it holds `PlaybackState()` (all defaults).
 *
 * ## Commands
 * Every command is fire-and-forget and safe to call from the main thread at any time:
 * the first one connects to the service (starting it if needed) and later ones queue
 * behind the connection. Transport goes through a Media3 `MediaController`, so the
 * app, the notification, Bluetooth and Android Auto all share one player and one
 * source of truth. Positions are milliseconds of episode media time.
 *
 * ## Lifecycle
 * Create one per process (e.g. in the Application or a DI singleton) and [release] it
 * when the app's UI process goes away; releasing the controller does not stop
 * playback, the service keeps playing in the background.
 *
 * ```kotlin
 * val playback = PlaybackController(context)
 * playback.play(episode)                         // or play(episodeId) when :data knows it
 * playback.state.collect { render(it) }
 * playback.jumpBack(); playback.setSpeed(1.5f)
 * playback.setSleepTimer(SleepTimerRequest.After(30 * 60_000L))
 * playback.replayLastSkip()                      // "Play the skipped segment"
 * ```
 */
class PlaybackController(context: Context, private val scope: CoroutineScope = MainScope()) {
    private val appContext = context.applicationContext
    private var controllerFuture: ListenableFuture<MediaController>? = null

    /** Live playback state; see the class docs. */
    val state: StateFlow<PlaybackState> = PlaybackStateHub.state

    // --- Loading -------------------------------------------------------------------

    /**
     * Plays the episode with [episodeId], resolved through the app's
     * [com.barrandfarm.podwash.playback.library.PlaybackLibrary]. Without
     * [startPositionMs] it resumes from the saved position (slightly rewound; from the
     * top if finished). If the episode is in Up Next, the rest of Up Next follows it.
     */
    fun play(episodeId: String, startPositionMs: Long? = null) = withController {
        val item = MediaItem.Builder().setMediaId(BrowseTree.mediaIdFor(episodeId)).build()
        if (startPositionMs != null) it.setMediaItem(item, startPositionMs) else it.setMediaItem(item)
        it.prepare()
        it.play()
    }

    /**
     * Plays a fully-described [episode]; works even if the library does not know it
     * (e.g. before `:data` exists, or a one-off file). Same resume rules as above.
     */
    fun play(episode: PlaybackEpisode, startPositionMs: Long? = null) = withController {
        val item = MediaItems.requestItem(episode)
        if (startPositionMs != null) it.setMediaItem(item, startPositionMs) else it.setMediaItem(item)
        it.prepare()
        it.play()
    }

    /** Replaces the player's list with [episodeIds] and plays from [startIndex]. */
    fun playAll(episodeIds: List<String>, startIndex: Int = 0, startPositionMs: Long? = null) = withController {
        val items = episodeIds.map { id -> MediaItem.Builder().setMediaId(BrowseTree.mediaIdFor(id)).build() }
        if (startPositionMs !=
            null
        ) {
            it.setMediaItems(items, startIndex, startPositionMs)
        } else {
            it.setMediaItems(items, startIndex, C.TIME_UNSET)
        }
        it.prepare()
        it.play()
    }

    /** Appends [episodeId] to what the player will play next. */
    fun enqueue(episodeId: String) = withController {
        it.addMediaItem(MediaItem.Builder().setMediaId(BrowseTree.mediaIdFor(episodeId)).build())
    }

    // --- Transport -----------------------------------------------------------------

    fun play() = withController {
        if (it.playbackState == Player.STATE_IDLE) it.prepare()
        it.play()
    }

    fun pause() = withController { it.pause() }

    fun togglePlayPause() = withController {
        if (it.playWhenReady) {
            it.pause()
        } else {
            if (it.playbackState == Player.STATE_IDLE) it.prepare()
            it.play()
        }
    }

    /** Seeks within the current episode. Seeking into a skip span plays that span. */
    fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs.coerceAtLeast(0)) }

    /** Back by the configured jump (default 15 s). */
    fun jumpBack() = withController { it.seekBack() }

    /** Forward by the configured jump (default 15 s). */
    fun jumpForward() = withController { it.seekForward() }

    fun skipToNext() = withController { it.seekToNextMediaItem() }

    /** Playback speed, 0.5×–3×; pitch is preserved. Censoring follows media time at any speed. */
    fun setSpeed(speed: Float) = withController { it.setPlaybackSpeed(speed.coerceIn(0.5f, 3f)) }

    /** Stops playback and clears the player (the service then stops itself). */
    fun stop() = withController {
        it.stop()
        it.clearMediaItems()
    }

    // --- PodWash extras ------------------------------------------------------------

    /** Sleep timer: a duration, end of the current episode, or off. */
    fun setSleepTimer(request: SleepTimerRequest) =
        custom(SessionCommands.SET_SLEEP_TIMER, SessionCommands.sleepTimerArgs(request))

    /** Restarts a running countdown at now + [byMs]. */
    fun extendSleepTimer(byMs: Long) = custom(SessionCommands.EXTEND_SLEEP_TIMER, SessionCommands.durationArgs(byMs))

    /**
     * Plays the segment that was just skipped ([PlaybackState.lastSkip]) from its start;
     * it is not re-skipped for the rest of this episode.
     */
    fun replayLastSkip() = custom(SessionCommands.REPLAY_LAST_SKIP, Bundle.EMPTY)

    /** Overrides one skip span (e.g. tapped on the seek bar) and plays it from its start. */
    fun replay(span: CensorSpan) = custom(SessionCommands.REPLAY_SPAN, SessionCommands.spanArgs(span))

    /** Disconnects from the service. Playback continues in the background. */
    fun release() {
        controllerFuture?.let(MediaController::releaseFuture)
        controllerFuture = null
        scope.cancel()
    }

    // --- Plumbing ------------------------------------------------------------------

    private fun custom(action: String, args: Bundle) = withController {
        it.sendCustomCommand(SessionCommand(action, Bundle.EMPTY), args)
    }

    private fun withController(block: (MediaController) -> Unit) {
        scope.launch {
            val controller = connect() ?: return@launch
            block(controller)
        }
    }

    private suspend fun connect(): MediaController? {
        val future = controllerFuture ?: MediaController.Builder(
            appContext,
            SessionToken(appContext, ComponentName(appContext, PodWashPlaybackService::class.java))
        ).buildAsync().also { controllerFuture = it }
        return try {
            future.await()
        } catch (e: Exception) {
            if (controllerFuture === future) controllerFuture = null
            null
        }
    }
}
