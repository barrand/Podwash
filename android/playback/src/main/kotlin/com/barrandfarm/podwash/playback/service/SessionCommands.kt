package com.barrandfarm.podwash.playback.service

import android.os.Bundle
import androidx.media3.session.SessionCommand
import com.barrandfarm.podwash.playback.schedule.CensorAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest

/**
 * PodWash-specific media session commands, granted only to controllers from our own
 * package (the app's [com.barrandfarm.podwash.playback.PlaybackController]).
 */
internal object SessionCommands {
    const val SET_SLEEP_TIMER = "com.barrandfarm.podwash.SET_SLEEP_TIMER"
    const val EXTEND_SLEEP_TIMER = "com.barrandfarm.podwash.EXTEND_SLEEP_TIMER"
    const val REPLAY_LAST_SKIP = "com.barrandfarm.podwash.REPLAY_LAST_SKIP"
    const val REPLAY_SPAN = "com.barrandfarm.podwash.REPLAY_SPAN"

    val ALL = listOf(SET_SLEEP_TIMER, EXTEND_SLEEP_TIMER, REPLAY_LAST_SKIP, REPLAY_SPAN)
        .map { SessionCommand(it, Bundle.EMPTY) }

    private const val KEY_MODE = "mode"
    private const val KEY_DURATION_MS = "durationMs"
    private const val KEY_START_US = "startUs"
    private const val KEY_END_US = "endUs"
    private const val KEY_ACTION = "action"
    private const val KEY_SOURCE = "source"

    fun sleepTimerArgs(request: SleepTimerRequest): Bundle = Bundle().apply {
        when (request) {
            SleepTimerRequest.Off -> putString(KEY_MODE, "off")
            SleepTimerRequest.EndOfEpisode -> putString(KEY_MODE, "endOfEpisode")
            is SleepTimerRequest.After -> {
                putString(KEY_MODE, "after")
                putLong(KEY_DURATION_MS, request.durationMs)
            }
        }
    }

    fun sleepTimerRequest(args: Bundle): SleepTimerRequest = when (args.getString(KEY_MODE)) {
        "after" -> SleepTimerRequest.After(args.getLong(KEY_DURATION_MS))
        "endOfEpisode" -> SleepTimerRequest.EndOfEpisode
        else -> SleepTimerRequest.Off
    }

    fun durationArgs(ms: Long): Bundle = Bundle().apply { putLong(KEY_DURATION_MS, ms) }
    fun duration(args: Bundle): Long = args.getLong(KEY_DURATION_MS)

    fun spanArgs(span: CensorSpan): Bundle = Bundle().apply {
        putLong(KEY_START_US, span.startUs)
        putLong(KEY_END_US, span.endUs)
        putString(KEY_ACTION, span.action.name)
        putString(KEY_SOURCE, span.source)
    }

    fun span(args: Bundle): CensorSpan? {
        val action = CensorAction.entries.firstOrNull { it.name == args.getString(KEY_ACTION) } ?: return null
        return CensorSpan(
            startUs = args.getLong(KEY_START_US),
            endUs = args.getLong(KEY_END_US),
            action = action,
            source = args.getString(KEY_SOURCE) ?: CensorSpan.SOURCE_PROFANITY,
        )
    }
}
