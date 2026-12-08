package com.barrandfarm.podwash.playback.schedule

/**
 * An episode's censor spans, normalized for playback. Pure Kotlin; no Android types.
 *
 * Normalization: spans with `end <= start` are dropped, starts are clamped to 0, the
 * list is sorted by start, and overlapping or touching spans *of the same action* are
 * merged. A mute span and a skip span may overlap; skip wins where both apply.
 *
 * Skip overrides ("replay this segment") are passed in as a set of [SpanKey] so the
 * schedule itself stays immutable and can be rebuilt whenever analysis adds spans
 * (progressive playback, ADR-021) without losing the user's overrides.
 *
 * Edge behaviour (ADR-002 §4, kept on Android): the span itself is fully silent
 * (`[start, end)` gain 0, sample-accurate) and the [fadeUs] ramps sit *outside* it:
 * down over `[start - fade, start]`, up over `[end, end + fade]`. See
 * [com.barrandfarm.podwash.playback.audio.MuteEnvelope].
 */
class IntervalSchedule private constructor(
    /** Normalized spans, sorted by start. */
    val spans: List<CensorSpan>,
    val fadeUs: Long,
) {
    private val skips: List<CensorSpan> = spans.filter { it.action == CensorAction.SKIP }
    private val mutes: List<CensorSpan> = spans.filter { it.action == CensorAction.MUTE }

    val isEmpty: Boolean get() = spans.isEmpty()

    /**
     * The span the playhead is in at [positionUs], for UI ("muting", "skipping ad").
     * A non-overridden skip wins over a mute; an overridden skip is reported only if
     * no mute covers the position (the user chose to hear it, so it is "active" but
     * not enforced).
     */
    fun activeAt(positionUs: Long, overrides: Set<SpanKey> = emptySet()): CensorSpan? {
        val skip = skips.firstOrNull { positionUs in it }
        if (skip != null && skip.key !in overrides) return skip
        return mutes.firstOrNull { positionUs in it } ?: skip
    }

    /**
     * Where to jump if the playhead is at [positionUs] inside an enforced skip span,
     * or `null` when no skip applies. Chains: if the landing point is inside (or
     * within [CHAIN_TOLERANCE_US] before) another enforced skip, the target is that
     * span's end, so back-to-back ad breaks cost one seek.
     */
    fun skipTarget(positionUs: Long, overrides: Set<SpanKey> = emptySet()): SkipJump? {
        val first = skips.firstOrNull { positionUs in it && it.key !in overrides } ?: return null
        var target = first.endUs
        val jumped = mutableListOf(first)
        while (true) {
            val next = skips.firstOrNull {
                it.key !in overrides && it !in jumped &&
                    target >= it.startUs - CHAIN_TOLERANCE_US && target < it.endUs
            } ?: break
            jumped += next
            target = next.endUs
        }
        return SkipJump(fromUs = positionUs, toUs = target, spans = jumped)
    }

    /** The first enforced skip span starting at or after [positionUs]; arms the next boundary. */
    fun nextSkipAtOrAfter(positionUs: Long, overrides: Set<SpanKey> = emptySet()): CensorSpan? =
        skips.firstOrNull { it.startUs >= positionUs && it.key !in overrides }

    /**
     * The spans the audio path must silence: every mute plus every enforced skip
     * (belt and braces: the few milliseconds between reaching a skip start and the
     * seek landing are silent too). Overridden skips are audible.
     */
    fun silencedSpans(overrides: Set<SpanKey> = emptySet()): List<CensorSpan> =
        spans.filter { it.action == CensorAction.MUTE || it.key !in overrides }

    /** The same schedule with more spans (progressive analysis appends as it goes). */
    fun plus(more: List<CensorSpan>): IntervalSchedule = of(spans + more, fadeUs)

    override fun equals(other: Any?): Boolean =
        other is IntervalSchedule && other.spans == spans && other.fadeUs == fadeUs

    override fun hashCode(): Int = spans.hashCode() * 31 + fadeUs.hashCode()

    override fun toString(): String = "IntervalSchedule(spans=$spans, fadeUs=$fadeUs)"

    companion object {
        /** 20 ms, matching iOS ADR-002 §4 (Revision). */
        const val DEFAULT_FADE_US: Long = 20_000

        /** Skip chaining treats a gap this small between two skips as contiguous. */
        const val CHAIN_TOLERANCE_US: Long = 50_000

        val EMPTY = IntervalSchedule(emptyList(), DEFAULT_FADE_US)

        fun of(spans: List<CensorSpan>, fadeUs: Long = DEFAULT_FADE_US): IntervalSchedule {
            val cleaned = spans
                .map { it.copy(startUs = it.startUs.coerceAtLeast(0)) }
                .filter { it.endUs > it.startUs }
            val merged = CensorAction.entries.flatMap { action ->
                mergeSorted(cleaned.filter { it.action == action }.sortedBy { it.startUs })
            }.sortedWith(compareBy<CensorSpan> { it.startUs }.thenBy { it.action })
            return IntervalSchedule(merged, fadeUs.coerceAtLeast(0))
        }

        private fun mergeSorted(sorted: List<CensorSpan>): List<CensorSpan> {
            val out = ArrayList<CensorSpan>(sorted.size)
            for (span in sorted) {
                val last = out.lastOrNull()
                if (last != null && span.startUs <= last.endUs) {
                    out[out.lastIndex] = last.copy(endUs = maxOf(last.endUs, span.endUs))
                } else {
                    out += span
                }
            }
            return out
        }
    }
}

/** A skip decision: seek from [fromUs] to [toUs], passing over [spans]. */
data class SkipJump(val fromUs: Long, val toUs: Long, val spans: List<CensorSpan>)
