package com.barrandfarm.podwash.core.adspans

import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.cleaning.SkipPreset

/**
 * Typed ad spans → playback intervals. The server returns every typed span; the listener's
 * [SkipPreset] is applied here, locally, so changing the preset never calls the cloud.
 */
object AdSkipSpans {
    /**
     * Spans the [preset] removes, as `source = unrelatedContent` intervals, sorted by start.
     * Overlapping or touching spans merge. Previews and recaps are never typed spans, so no
     * preset can produce one.
     */
    fun intervals(
        segments: List<ContentSegment>,
        preset: SkipPreset,
        action: CensorAction = CensorAction.SKIP
    ): List<CensorInterval> {
        val kept = segments
            .filter { preset.removes(it.reasons) && it.start.isFinite() && it.end.isFinite() && it.end > it.start }
            .sortedBy { it.start }
        val merged = ArrayList<CensorInterval>(kept.size)
        for (segment in kept) {
            val last = merged.lastOrNull()
            if (last != null && segment.start <= last.end) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, segment.end))
            } else {
                merged += CensorInterval(segment.start, segment.end, action, IntervalSource.UNRELATED_CONTENT)
            }
        }
        return merged
    }

    /**
     * Replaces any previous ad intervals in [intervals] with [ads]; profanity intervals pass
     * through unchanged. The result is sorted by start (iOS `AppShellModel` union).
     */
    fun combine(intervals: List<CensorInterval>, ads: List<CensorInterval>): List<CensorInterval> =
        (intervals.filter { it.source != IntervalSource.UNRELATED_CONTENT } + ads).sortedBy { it.start }

    /** Seconds the [preset] would skip, for skipped-duration feedback. */
    fun skippedSeconds(segments: List<ContentSegment>, preset: SkipPreset): Double =
        intervals(segments, preset).sumOf { it.duration }
}

/**
 * Replay override for ad skips (iOS `PlaybackEngine.overriddenSkipKeys`, ADR-013 §3.6).
 *
 * A skip fires once when playback enters it and is suppressed until playback reaches its
 * end, so the boundary cannot fire twice for one entry. To replay a skipped segment the
 * player calls [override] and seeks to its start: it then plays through once without being
 * skipped again, and later entries skip normally. Only `unrelatedContent` skips are
 * affected; profanity intervals are never overridden. Not thread-safe; use it from the
 * player's thread.
 */
class SkipOverrides {
    private data class Key(val start: Double, val end: Double, val source: IntervalSource)

    private val suppressed = LinkedHashSet<Key>()

    /** Tolerance before a skip's start at which it already fires (iOS boundary tolerance). */
    var startTolerance: Double = 0.05

    /**
     * The skip to perform at [position], or null. Returning a skip records it as fired, so
     * the same span will not be returned again until playback passes its end.
     */
    fun skipAt(position: Double, intervals: List<CensorInterval>): CensorInterval? {
        if (!position.isFinite()) return null
        advance(position)
        val skip = intervals.firstOrNull {
            it.action == CensorAction.SKIP && it.source == IntervalSource.UNRELATED_CONTENT &&
                position >= it.start - startTolerance && position < it.end
        } ?: return null
        return if (suppressed.add(skip.key())) skip else null
    }

    /** Listener chose to hear [interval]; it plays through once. */
    fun override(interval: CensorInterval) {
        if (interval.source == IntervalSource.UNRELATED_CONTENT) suppressed += interval.key()
    }

    fun isOverridden(interval: CensorInterval): Boolean = interval.key() in suppressed

    /** Forgets overrides that playback has passed. */
    fun advance(position: Double) {
        suppressed.removeAll { position >= it.end }
    }

    /** Clears everything, e.g. when the episode or its schedule is rebuilt. */
    fun reset() = suppressed.clear()

    private fun CensorInterval.key() = Key(start, end, source)
}
