package com.barrandfarm.podwash.playback

import android.app.PendingIntent
import com.barrandfarm.podwash.playback.audio.OverlayMode
import com.barrandfarm.podwash.playback.library.CensorSpanSource
import com.barrandfarm.podwash.playback.library.EmptyPlaybackLibrary
import com.barrandfarm.podwash.playback.library.NoCensorSpans
import com.barrandfarm.podwash.playback.library.PlaybackLibrary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * What the playback service needs from the rest of the app. Every field has an inert
 * default, so the service runs (with nothing to browse and nothing censored) before
 * `:data` and settings exist.
 *
 * Provide it by making the `Application` implement [PlaybackDependencies.Provider].
 */
class PlaybackDependencies(
    val library: PlaybackLibrary = EmptyPlaybackLibrary,
    val censorSpans: CensorSpanSource = NoCensorSpans,
    val positions: PlaybackPositionStore = NoOpPlaybackPositionStore,
    /** The user's mute overlay setting (iOS `muteOverlayMode`). */
    val overlayMode: Flow<OverlayMode> = flowOf(OverlayMode.OFF),
    /** Jump sizes for the ±buttons, notification, Bluetooth and Auto (iOS: 15 s both). */
    val jumpBackMs: Long = 15_000,
    val jumpForwardMs: Long = 15_000,
    /** Opened when the notification or Auto's now-playing is tapped (the player screen). */
    val sessionActivity: PendingIntent? = null,
) {
    /** Implemented by the app's `Application` class. */
    interface Provider {
        val playbackDependencies: PlaybackDependencies
    }
}
