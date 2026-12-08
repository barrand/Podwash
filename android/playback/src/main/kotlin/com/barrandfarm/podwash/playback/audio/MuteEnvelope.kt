package com.barrandfarm.podwash.playback.audio

import com.barrandfarm.podwash.playback.schedule.CensorAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan

/**
 * One silenced stretch of media time. [overlay] is true where the overlay sound
 * (beep/quack) may play: mute spans only; enforced skips are silent, never beeped.
 */
data class MuteRegion(val startUs: Long, val endUs: Long, val overlay: Boolean)

/**
 * Episode gain as a function of media time. Pure and immutable, so the audio thread
 * can read a snapshot while the main thread builds the next one.
 *
 * gain(t) = 0 for t in any region `[start, end)`; linear 1→0 over `[start - fade, start)`,
 * 0→1 over `[end, end + fade)`; 1 elsewhere. Where two regions' ramps overlap, the
 * lower gain wins, so ramps never add up to a bump. A down-ramp that would start
 * before t = 0 is shortened to begin at 0.
 */
class MuteEnvelope private constructor(
    val regions: List<MuteRegion>,
    val fadeUs: Long,
) {
    private val starts = LongArray(regions.size) { regions[it].startUs }

    val isEmpty: Boolean get() = regions.isEmpty()

    /** True if any frame in `[fromUs, toUs)` could have gain below 1 or overlay. */
    fun touches(fromUs: Long, toUs: Long): Boolean {
        if (regions.isEmpty()) return false
        val i = lastRegionStartingBefore(toUs + fadeUs)
        if (i < 0) return false
        // Regions are disjoint and sorted; only region i (and, via its up-ramp, any
        // earlier one ending late) can reach back into the window. Ends are sorted too.
        return regions[i].endUs + fadeUs > fromUs
    }

    fun gainAt(tUs: Long): Double {
        if (regions.isEmpty()) return 1.0
        val i = lastRegionStartingBefore(tUs + fadeUs)
        if (i < 0) return 1.0
        var gain = gainFor(regions[i], tUs)
        // Earlier regions can still be ramping up; ends are sorted, so stop at the
        // first one whose up-ramp is already over.
        var j = i - 1
        while (j >= 0 && regions[j].endUs + fadeUs > tUs) {
            gain = minOf(gain, gainFor(regions[j], tUs))
            j--
        }
        return gain
    }

    /** The region containing [tUs] if it carries an overlay, else `null`. */
    fun overlayRegionAt(tUs: Long): MuteRegion? {
        val i = lastRegionStartingBefore(tUs + 1)
        if (i < 0) return null
        val r = regions[i]
        return if (r.overlay && tUs < r.endUs) r else null
    }

    private fun gainFor(r: MuteRegion, t: Long): Double {
        if (t >= r.startUs && t < r.endUs) return 0.0
        if (fadeUs == 0L) return 1.0
        if (t < r.startUs) {
            val rampStart = maxOf(0L, r.startUs - fadeUs)
            if (t < rampStart) return 1.0
            return (r.startUs - t).toDouble() / (r.startUs - rampStart)
        }
        val since = t - r.endUs
        return if (since >= fadeUs) 1.0 else since.toDouble() / fadeUs
    }

    /** Index of the last region whose start is strictly before [tUs], or -1. */
    private fun lastRegionStartingBefore(tUs: Long): Int {
        var lo = 0
        var hi = starts.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] < tUs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    companion object {
        val EMPTY = MuteEnvelope(emptyList(), 0)

        /**
         * Builds the envelope from already-filtered silenced spans (see
         * `IntervalSchedule.silencedSpans`). Overlapping/touching spans are merged;
         * a merged region carries the overlay if any mute contributed to it.
         */
        fun of(spans: List<CensorSpan>, fadeUs: Long): MuteEnvelope {
            val sorted = spans.filter { it.endUs > it.startUs }.sortedBy { it.startUs }
            val merged = ArrayList<MuteRegion>(sorted.size)
            for (s in sorted) {
                val region = MuteRegion(maxOf(0, s.startUs), s.endUs, s.action == CensorAction.MUTE)
                val last = merged.lastOrNull()
                if (last != null && region.startUs <= last.endUs) {
                    merged[merged.lastIndex] = MuteRegion(
                        last.startUs,
                        maxOf(last.endUs, region.endUs),
                        last.overlay || region.overlay,
                    )
                } else {
                    merged += region
                }
            }
            return MuteEnvelope(merged, maxOf(0, fadeUs))
        }
    }
}
