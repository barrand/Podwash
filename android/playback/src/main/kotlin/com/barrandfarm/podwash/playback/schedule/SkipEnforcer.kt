package com.barrandfarm.podwash.playback.schedule

/**
 * Decides when playback jumps over skip spans, and remembers the user's overrides.
 * Pure state machine driven by the player engine on the main thread.
 *
 * Rules (match iOS ADR-002 §5 and ADR-013 §3.6, made explicit):
 * - Playback that reaches an enforced skip span (by playing into it, or by starting
 *   or resuming inside it) jumps to its end ([onPlaybackPosition]).
 * - A *user* seek that lands inside a skip span plays it: the span is suppressed
 *   until the playhead leaves it. iOS arms skips only at span starts, so seeking into
 *   the middle of an ad plays it there too. Seeking back before the start re-arms it.
 * - [replayLastSkip] / [replay] are the "play what was skipped" override: the span is
 *   overridden for the rest of this episode, so it is not immediately re-skipped and
 *   later passes over it also play it.
 * - [onEpisodeChanged] forgets every override.
 */
class SkipEnforcer {
    var schedule: IntervalSchedule = IntervalSchedule.EMPTY

    private val persistentOverrides = linkedSetOf<SpanKey>()
    private var suppressedUntilExit: SpanKey? = null

    /** The most recent automatic skip, for the "Skipped 45 s — Play it" affordance. */
    var lastSkip: SkipJump? = null
        private set

    /** Overrides in force right now; pass to the audio path and [IntervalSchedule]. */
    val overrides: Set<SpanKey>
        get() = suppressedUntilExit?.let { persistentOverrides + it } ?: persistentOverrides.toSet()

    fun onEpisodeChanged() {
        persistentOverrides.clear()
        suppressedUntilExit = null
        lastSkip = null
    }

    /** The user moved the playhead to [targetUs] (scrub, jump buttons, remote seek). */
    fun onUserSeek(targetUs: Long) {
        suppressedUntilExit = schedule.spans.firstOrNull {
            it.action == CensorAction.SKIP && targetUs in it && it.key !in persistentOverrides
        }?.key
    }

    /**
     * Called with the playhead position as playback progresses (boundary messages and
     * the periodic tick). Returns the jump to perform, or `null`.
     */
    fun onPlaybackPosition(positionUs: Long): SkipJump? {
        suppressedUntilExit?.let { key ->
            if (positionUs !in key.startUs until key.endUs) suppressedUntilExit = null
        }
        val jump = schedule.skipTarget(positionUs, overrides) ?: return null
        lastSkip = jump
        return jump
    }

    /**
     * Override the last automatic skip. Returns the position to seek to (the start of
     * the first skipped span), or `null` if nothing was skipped.
     */
    fun replayLastSkip(): Long? {
        val jump = lastSkip ?: return null
        jump.spans.forEach { persistentOverrides += it.key }
        lastSkip = null
        return jump.spans.first().startUs
    }

    /** Override a specific span (e.g. tapped on the seek bar). Returns its start. */
    fun replay(span: CensorSpan): Long {
        persistentOverrides += span.key
        if (lastSkip?.spans?.any { it.key == span.key } == true) lastSkip = null
        return span.startUs
    }

    /** Re-enable enforcement of a span the user overrode. */
    fun clearOverride(span: CensorSpan) {
        persistentOverrides -= span.key
    }
}
