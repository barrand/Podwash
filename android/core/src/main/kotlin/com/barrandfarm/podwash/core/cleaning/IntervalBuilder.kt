package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.TimedWord

/** Padding, midpoint expansion and sort-and-merge (matching-spec §5–6). */
object IntervalBuilder {
    const val START_PADDING_SECONDS = 0.080
    const val END_PADDING_SECONDS = 0.120
    const val MIN_CENSOR_SECONDS = 0.180

    /**
     * Pads one matched word (spec §5), including the t=0 quirk: inside the expansion
     * branch the start is clamped at 0 again but the end is not extended to compensate.
     */
    fun paddedInterval(
        wordStart: Double,
        wordEnd: Double,
        action: CensorAction = CensorAction.MUTE,
        source: IntervalSource = IntervalSource.PROFANITY,
    ): CensorInterval {
        var start = maxOf(0.0, wordStart - START_PADDING_SECONDS)
        var end = wordEnd + END_PADDING_SECONDS
        if (end - start < MIN_CENSOR_SECONDS) {
            val midpoint = (start + end) / 2.0
            val half = MIN_CENSOR_SECONDS / 2.0
            start = maxOf(0.0, midpoint - half)
            end = midpoint + half
        }
        return CensorInterval(start, end, action, source)
    }

    /**
     * Sorts by start and merges overlapping or touching intervals (`<=`). The merged end is
     * the maximum end; the earliest interval's action and source survive. Merging is
     * action-agnostic, so callers merge one action list at a time.
     */
    fun merge(intervals: List<CensorInterval>): List<CensorInterval> {
        val merged = ArrayList<CensorInterval>(intervals.size)
        for (interval in intervals.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && interval.start <= last.end) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, interval.end))
            } else {
                merged += interval
            }
        }
        return merged
    }

    /**
     * Transcript to merged profanity intervals (spec §3–6): drop words with non-finite
     * times, normalize and exact-match each token against the re-normalized targets, pad
     * each match, then sort and merge.
     */
    fun buildIntervals(
        transcript: List<TimedWord>,
        targetWords: Set<String>,
        action: CensorAction = CensorAction.MUTE,
    ): List<CensorInterval> {
        val targets = WordMatcher.normalizedTargetSet(targetWords)
        if (targets.isEmpty()) return emptyList()
        val padded = transcript.mapNotNull { word ->
            if (!word.start.isFinite() || !word.end.isFinite()) return@mapNotNull null
            if (!WordMatcher.matches(WordMatcher.normalize(word.word), targets)) return@mapNotNull null
            paddedInterval(word.start, word.end, action, IntervalSource.PROFANITY)
        }
        return merge(padded)
    }

    /**
     * Applies the current settings to stored intervals without re-running recognition:
     * profanity takes [profanityAction]; unrelated content takes [unrelatedAction], or is
     * dropped when [unrelatedEnabled] is false.
     */
    fun applyActions(
        intervals: List<CensorInterval>,
        profanityAction: CensorAction,
        unrelatedEnabled: Boolean,
        unrelatedAction: CensorAction,
    ): List<CensorInterval> = intervals.mapNotNull {
        when (it.source) {
            IntervalSource.PROFANITY -> it.copy(action = profanityAction)
            IntervalSource.UNRELATED_CONTENT -> if (unrelatedEnabled) it.copy(action = unrelatedAction) else null
        }
    }
}
