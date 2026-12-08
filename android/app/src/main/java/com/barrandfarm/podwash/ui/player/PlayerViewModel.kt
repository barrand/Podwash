package com.barrandfarm.podwash.ui.player

import androidx.lifecycle.ViewModel
import com.barrandfarm.podwash.ui.components.SupportedSpeeds
import com.barrandfarm.podwash.ui.data.NowPlaying
import com.barrandfarm.podwash.ui.data.PlayerSource
import com.barrandfarm.podwash.ui.data.SleepTimer
import kotlinx.coroutines.flow.StateFlow

/** Thin adapter over [PlayerSource]; mini and full player share one instance. */
class PlayerViewModel(private val player: PlayerSource) : ViewModel() {
    val nowPlaying: StateFlow<NowPlaying?> = player.nowPlaying

    fun togglePlayPause() = player.togglePlayPause()
    fun seekTo(seconds: Double) = player.seekTo(seconds)
    fun skipBack() = player.skipBy(-SKIP_SECONDS)
    fun skipForward() = player.skipBy(SKIP_SECONDS)
    fun next() = player.next()
    fun setSpeed(speed: Float) = player.setSpeed(speed)
    fun setSleepTimer(timer: SleepTimer) = player.setSleepTimer(timer)
    fun replaySkippedAd() = player.replaySkippedAd()

    /** Cycles 0.75 → 1.0 → 1.25 → 1.5 → 2.0 → 3.0 and wraps. */
    fun cycleSpeed() {
        val current = nowPlaying.value?.speed ?: return
        val index = SupportedSpeeds.indexOf(current).takeIf { it >= 0 } ?: SupportedSpeeds.indexOf(1.0f)
        player.setSpeed(SupportedSpeeds[(index + 1) % SupportedSpeeds.size])
    }

    companion object {
        const val SKIP_SECONDS = 15.0
        val SleepPresets = listOf(15, 30, 60)
    }
}
