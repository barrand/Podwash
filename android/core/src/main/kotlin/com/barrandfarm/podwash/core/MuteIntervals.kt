package com.barrandfarm.podwash.core

import com.barrandfarm.podwash.core.cleaning.IntervalBuilder

data class TimedWord(val word: String, val start: Double, val end: Double)

data class MuteInterval(val start: Double, val end: Double)

/**
 * Phase 0 entry point kept for `:app` and `:analysis`. It delegates to
 * [IntervalBuilder.buildIntervals], so there is one implementation of matching-spec §3–6.
 * New code should use [IntervalBuilder] and `CensorInterval`, which carry action and source.
 */
object MuteIntervals {
    fun build(words: List<TimedWord>, configuredWords: Set<String>): List<MuteInterval> =
        IntervalBuilder.buildIntervals(words, configuredWords).map { MuteInterval(it.start, it.end) }
}
