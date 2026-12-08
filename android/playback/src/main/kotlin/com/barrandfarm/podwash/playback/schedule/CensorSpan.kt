package com.barrandfarm.podwash.playback.schedule

import com.barrandfarm.podwash.core.MuteInterval
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import kotlin.math.roundToLong

/** What playback does inside a [CensorSpan]. */
enum class CensorAction {
    /** Audio is zeroed (or replaced by the overlay sound); the playhead keeps moving. */
    MUTE,

    /** The playhead jumps to the span's end when playback reaches it. */
    SKIP
}

/**
 * The playback module's own interval type, in integer microseconds of media time.
 *
 * It is deliberately local: `:core` has `MuteInterval` today (seconds, mute only) and
 * is growing a richer `CensorInterval` (start, end, action, source). Everything inside
 * `:playback` speaks [CensorSpan]; the only code that knows the `:core` types is in
 * [CensorSpans], so swapping to `CensorInterval` is one new adapter function.
 *
 * [source] is free text ("profanity", "unrelatedContent", ...) carried for UI and
 * telemetry; scheduling never branches on it.
 */
data class CensorSpan(
    val startUs: Long,
    val endUs: Long,
    val action: CensorAction = CensorAction.MUTE,
    val source: String = SOURCE_PROFANITY
) {
    val durationUs: Long get() = endUs - startUs

    /** Half-open: the start instant is inside, the end instant is not. */
    operator fun contains(positionUs: Long): Boolean = positionUs in startUs until endUs

    /** Identity used for skip overrides: survives a schedule rebuild with equal spans. */
    val key: SpanKey get() = SpanKey(startUs, endUs, action)

    companion object {
        const val SOURCE_PROFANITY = "profanity"
        const val SOURCE_UNRELATED_CONTENT = "unrelatedContent"
    }
}

/** Stable identity of a span for override bookkeeping. */
data class SpanKey(val startUs: Long, val endUs: Long, val action: CensorAction)

/** Adapters from `:core` interval types. Add `CensorInterval` here when it lands. */
object CensorSpans {
    fun fromMuteIntervals(intervals: List<MuteInterval>): List<CensorSpan> = intervals.mapNotNull { it.toCensorSpan() }

    fun fromCensorIntervals(intervals: List<CensorInterval>): List<CensorSpan> = intervals.mapNotNull {
        it.toCensorSpan()
    }

    fun secondsToUs(seconds: Double): Long = (seconds * 1_000_000.0).roundToLong()
}

/** `null` for non-finite input; otherwise a [CensorAction.MUTE] span. */
fun MuteInterval.toCensorSpan(): CensorSpan? {
    if (!start.isFinite() || !end.isFinite()) return null
    return CensorSpan(
        startUs = CensorSpans.secondsToUs(start),
        endUs = CensorSpans.secondsToUs(end),
        action = CensorAction.MUTE,
        source = CensorSpan.SOURCE_PROFANITY
    )
}

/** `null` for non-finite or empty input; the action and source carry over from `:core`. */
fun CensorInterval.toCensorSpan(): CensorSpan? {
    if (!start.isFinite() || !end.isFinite() || end <= start) return null
    return CensorSpan(
        startUs = CensorSpans.secondsToUs(start),
        endUs = CensorSpans.secondsToUs(end),
        action = when (action) {
            com.barrandfarm.podwash.core.cleaning.CensorAction.MUTE -> CensorAction.MUTE
            com.barrandfarm.podwash.core.cleaning.CensorAction.SKIP -> CensorAction.SKIP
        },
        source = when (source) {
            IntervalSource.PROFANITY -> CensorSpan.SOURCE_PROFANITY
            IntervalSource.UNRELATED_CONTENT -> CensorSpan.SOURCE_UNRELATED_CONTENT
        }
    )
}
