package com.barrandfarm.podwash.core.transcript

import com.barrandfarm.podwash.core.TimedWord

/**
 * [TranscriptViewModel.activeWordIndex] for playback ticks. Build it once per transcript.
 *
 * When word starts and ends both never decrease (normal ASR output, including words that
 * overlap their neighbour), lookup is a binary search: the first word whose end is after
 * the playhead is the only candidate that can contain it, and the word before it is the
 * last one that ended. Otherwise it falls back to the linear rule, so results always equal
 * the reference rule.
 */
class ActiveWordLocator(private val transcript: List<TimedWord>) {
    private val ends = DoubleArray(transcript.size) { transcript[it].end }

    /** True when the binary search applies. */
    val isMonotonic: Boolean = transcript.zipWithNext().all { (a, b) -> a.start <= b.start && a.end <= b.end } &&
        transcript.all { !it.start.isNaN() && !it.end.isNaN() }

    fun indexAt(playhead: Double): Int {
        if (transcript.isEmpty()) return 0
        if (!isMonotonic || playhead.isNaN()) return TranscriptViewModel.activeWordIndex(transcript, playhead)
        val firstAfter = firstEndAfter(playhead)
        if (firstAfter < transcript.size && transcript[firstAfter].start <= playhead) return firstAfter
        return maxOf(0, firstAfter - 1)
    }

    /** Smallest index whose end is greater than [playhead], or the size if none. */
    private fun firstEndAfter(playhead: Double): Int {
        var low = 0
        var high = ends.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ends[mid] > playhead) high = mid else low = mid + 1
        }
        return low
    }
}

/**
 * Transcript follow mode (ADR-028 §6): follow is on when the sheet opens, a manual scroll
 * turns it off, and the snap control turns it back on at once.
 */
class TranscriptFollowState {
    var isFollowing: Boolean = true
        private set

    fun userBeganScrolling() {
        isFollowing = false
    }

    fun snapToFollow() {
        isFollowing = true
    }
}

/** Contiguous word-index runs for highlighting, derived from display rows. */
object TranscriptHighlights {
    /** Runs of consecutive words marked as skipped ads, for drawing one band per ad. */
    fun skippedAdRuns(words: List<TranscriptWordDisplay>): List<IntRange> = runs(words) { it.skippedAd }

    /** Runs of consecutive words under an applied profanity mute. */
    fun profanityMutedRuns(words: List<TranscriptWordDisplay>): List<IntRange> = runs(words) { it.profanityMuted }

    private inline fun runs(
        words: List<TranscriptWordDisplay>,
        marked: (TranscriptWordDisplay) -> Boolean
    ): List<IntRange> {
        val result = ArrayList<IntRange>()
        var start = -1
        words.forEachIndexed { i, word ->
            if (marked(word)) {
                if (start < 0) start = i
            } else if (start >= 0) {
                result += start until i
                start = -1
            }
        }
        if (start >= 0) result += start until words.size
        return result
    }
}
