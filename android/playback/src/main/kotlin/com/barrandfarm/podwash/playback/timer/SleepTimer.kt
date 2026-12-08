package com.barrandfarm.podwash.playback.timer

/** What the user asked the sleep timer to do. */
sealed interface SleepTimerRequest {
    data object Off : SleepTimerRequest

    /** Pause after [durationMs] of wall-clock time (counts while paused too, like iOS). */
    data class After(val durationMs: Long) : SleepTimerRequest

    /** Pause when the current episode ends, instead of auto-advancing. */
    data object EndOfEpisode : SleepTimerRequest
}

/** What the sleep timer is doing now; part of the public playback state. */
sealed interface SleepTimerState {
    data object Off : SleepTimerState

    /** Counting down. [remainingMs] is as of the last state publication. */
    data class Counting(val durationMs: Long, val deadlineElapsedMs: Long, val remainingMs: Long) : SleepTimerState

    data object EndOfEpisode : SleepTimerState
}

/**
 * Sleep timer logic, independent of the player. [clock] is a monotonic millisecond
 * clock (`SystemClock.elapsedRealtime` in production). Not thread-safe: drive it from
 * the player's thread.
 *
 * The engine calls [tick] periodically and [onEpisodeEnded] when an episode finishes;
 * each returns true exactly once when playback should pause, after which the timer is
 * [SleepTimerState.Off]. Presets mirror iOS (15/30/60 minutes).
 */
class SleepTimer(private val clock: () -> Long) {
    var state: SleepTimerState = SleepTimerState.Off
        private set

    fun set(request: SleepTimerRequest) {
        state = when (request) {
            SleepTimerRequest.Off -> SleepTimerState.Off
            SleepTimerRequest.EndOfEpisode -> SleepTimerState.EndOfEpisode
            is SleepTimerRequest.After -> {
                val duration = request.durationMs.coerceAtLeast(0)
                SleepTimerState.Counting(duration, clock() + duration, duration)
            }
        }
    }

    /** Restart the countdown at `now + [byMs]` (iOS `extend(by:)`); no-op unless counting. */
    fun extend(byMs: Long) {
        val counting = state as? SleepTimerState.Counting ?: return
        state = counting.copy(deadlineElapsedMs = clock() + byMs, remainingMs = byMs)
    }

    /** True if the episode should pause at its end rather than advance (end-of-episode mode). */
    val pausesAtEndOfEpisode: Boolean get() = state == SleepTimerState.EndOfEpisode

    /** Refreshes [SleepTimerState.Counting.remainingMs]; returns true once when the deadline passes. */
    fun tick(): Boolean {
        val counting = state as? SleepTimerState.Counting ?: return false
        val remaining = counting.deadlineElapsedMs - clock()
        if (remaining <= 0) {
            state = SleepTimerState.Off
            return true
        }
        state = counting.copy(remainingMs = remaining)
        return false
    }

    /** The current episode reached its end. Returns true once in end-of-episode mode. */
    fun onEpisodeEnded(): Boolean {
        if (state != SleepTimerState.EndOfEpisode) return false
        state = SleepTimerState.Off
        return true
    }

    companion object {
        val PRESETS_MS = listOf(15 * 60_000L, 30 * 60_000L, 60 * 60_000L)
    }
}
