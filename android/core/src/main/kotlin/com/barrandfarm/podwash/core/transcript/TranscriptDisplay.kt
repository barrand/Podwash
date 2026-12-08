package com.barrandfarm.podwash.core.transcript

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import kotlin.math.floor

/** One transcript word with its display flags (ADR-022 §2). */
data class TranscriptWordDisplay(
    val index: Int,
    val word: TimedWord,
    /** Playback has passed the word's end and the word was not skipped. */
    val listened: Boolean,
    /** The word overlaps an applied unrelated-content skip. Never also [listened]. */
    val skippedAd: Boolean,
    /** The word overlaps an applied profanity mute (the seek bar's red markers). */
    val profanityMuted: Boolean
)

/** A sentence-bounded run of words with a display start time. */
data class TranscriptParagraph(
    val firstWordIndex: Int,
    val lastWordIndex: Int,
    val startSeconds: Int,
    val formattedStartTimestamp: String
)

/**
 * A bounded piece of a paragraph for lazy rendering and scroll targets. Blocks never add a
 * visible timestamp or paragraph gap.
 */
data class TranscriptRenderBlock(
    val paragraphIndex: Int,
    val firstWordIndex: Int,
    val lastWordIndex: Int,
    val showsParagraphHeader: Boolean,
    val endsParagraph: Boolean
) {
    val id: String get() = "transcript.renderBlock.$firstWordIndex"
}

/** Pure classification of a transcript against intervals and a playback position. */
class TranscriptViewModel private constructor(
    val timedWords: List<TimedWord>,
    val words: List<TranscriptWordDisplay>,
    val paragraphs: List<TranscriptParagraph>,
    val renderBlocks: List<TranscriptRenderBlock>,
    private val renderBlockIndexByWordIndex: IntArray,
    val listenedCount: Int,
    val skippedAdCount: Int,
    /** Whole seconds of the scroll target on open. */
    val scrollAnchorSeconds: Int,
    /** Word index to scroll to on open. */
    val scrollAnchorIndex: Int
) {
    val wordCount: Int get() = words.size

    /** Index of the render block that holds [wordIndex], or null if out of range. */
    fun renderBlockIndex(containingWordAt: Int): Int? =
        renderBlockIndexByWordIndex.getOrNull(containingWordAt)?.takeIf { it in renderBlocks.indices }

    companion object {
        const val MAXIMUM_WORDS_PER_RENDER_BLOCK = 24

        /**
         * Builds display rows. [playbackPosition] is the saved resume position (0 when
         * unknown). Only skip + unrelated content marks an ad and only mute + profanity
         * marks a cleaned word; overlap is strict.
         */
        fun make(
            transcript: List<TimedWord>,
            intervals: List<CensorInterval>,
            playbackPosition: Double
        ): TranscriptViewModel {
            val skips = intervals.filter {
                it.source == IntervalSource.UNRELATED_CONTENT &&
                    it.action == CensorAction.SKIP
            }
            val mutes = intervals.filter { it.source == IntervalSource.PROFANITY && it.action == CensorAction.MUTE }
            val displays = transcript.mapIndexed { index, word ->
                val skipped = skips.any { it.overlaps(word.start, word.end) }
                TranscriptWordDisplay(
                    index = index,
                    word = word,
                    listened = isListened(word, skipped, playbackPosition),
                    skippedAd = skipped,
                    profanityMuted = mutes.any { it.overlaps(word.start, word.end) }
                )
            }
            val (anchorIndex, anchorSeconds) = scrollAnchor(transcript, playbackPosition)
            val paragraphs = paragraphs(transcript)
            val blocks = renderBlocks(paragraphs)
            val blockByWord = IntArray(transcript.size) { -1 }
            blocks.forEachIndexed { blockIndex, block ->
                for (wordIndex in block.firstWordIndex..block.lastWordIndex) {
                    if (wordIndex in blockByWord.indices) blockByWord[wordIndex] = blockIndex
                }
            }
            return TranscriptViewModel(
                timedWords = transcript,
                words = displays,
                paragraphs = paragraphs,
                renderBlocks = blocks,
                renderBlockIndexByWordIndex = blockByWord,
                listenedCount = displays.count { it.listened },
                skippedAdCount = displays.count { it.skippedAd },
                scrollAnchorSeconds = anchorSeconds,
                scrollAnchorIndex = anchorIndex
            )
        }

        /** A word is listened once the playhead reaches its end, unless it was skipped. */
        fun isListened(word: TimedWord, skippedAd: Boolean, playhead: Double): Boolean =
            !skippedAd && word.end <= playhead

        /**
         * The current word for [playhead] (ADR-028 §3): the first word with
         * `start <= playhead < end`; else the last word with `end <= playhead`; else 0.
         * Linear; use [ActiveWordLocator] on playback ticks.
         */
        fun activeWordIndex(transcript: List<TimedWord>, playhead: Double): Int {
            if (transcript.isEmpty()) return 0
            val containing = transcript.indexOfFirst { it.start <= playhead && playhead < it.end }
            if (containing >= 0) return containing
            return transcript.indexOfLast { it.end <= playhead }.coerceAtLeast(0)
        }

        /** Splits after words whose trimmed text ends in `.`, `?` or `!`. */
        fun paragraphs(transcript: List<TimedWord>): List<TranscriptParagraph> {
            val result = ArrayList<TranscriptParagraph>()
            var first = 0
            transcript.forEachIndexed { index, word ->
                if (endsSentence(word.word)) {
                    result += paragraph(transcript, first, index)
                    first = index + 1
                }
            }
            if (first < transcript.size) result += paragraph(transcript, first, transcript.lastIndex)
            return result
        }

        /** Cuts paragraphs into blocks of at most [maximumWordsPerBlock] words. */
        fun renderBlocks(
            paragraphs: List<TranscriptParagraph>,
            maximumWordsPerBlock: Int = MAXIMUM_WORDS_PER_RENDER_BLOCK
        ): List<TranscriptRenderBlock> {
            val limit = maxOf(1, maximumWordsPerBlock)
            val result = ArrayList<TranscriptRenderBlock>()
            paragraphs.forEachIndexed { paragraphIndex, paragraph ->
                var first = paragraph.firstWordIndex
                while (first <= paragraph.lastWordIndex) {
                    val last = minOf(paragraph.lastWordIndex, first + limit - 1)
                    result += TranscriptRenderBlock(
                        paragraphIndex = paragraphIndex,
                        firstWordIndex = first,
                        lastWordIndex = last,
                        showsParagraphHeader = first == paragraph.firstWordIndex,
                        endsParagraph = last == paragraph.lastWordIndex
                    )
                    first = last + 1
                }
            }
            return result
        }

        /** `m:ss` under ten minutes, `mm:ss` under an hour, `h:mm:ss` after; negatives clamp to 0. */
        fun formatStartTimestamp(seconds: Int): String {
            val total = maxOf(0, seconds)
            val hours = total / 3600
            val minutes = (total % 3600) / 60
            val rest = total % 60
            return if (hours > 0) "$hours:${twoDigits(minutes)}:${twoDigits(rest)}" else "$minutes:${twoDigits(rest)}"
        }

        private fun twoDigits(value: Int): String = if (value < 10) "0$value" else value.toString()

        private fun scrollAnchor(transcript: List<TimedWord>, playbackPosition: Double): Pair<Int, Int> {
            if (!(playbackPosition > 0)) return 0 to 0
            if (transcript.isEmpty()) return 0 to roundHalfAwayFromZero(playbackPosition)
            val index = activeWordIndex(transcript, playbackPosition)
            return index to roundHalfAwayFromZero(transcript[index].start)
        }

        private fun paragraph(transcript: List<TimedWord>, first: Int, last: Int): TranscriptParagraph {
            val startSeconds = floor(transcript[first].start).toInt()
            return TranscriptParagraph(first, last, startSeconds, formatStartTimestamp(startSeconds))
        }

        private fun endsSentence(word: String): Boolean =
            word.trim().lastOrNull()?.let { it == '.' || it == '?' || it == '!' } ?: false

        /** Swift `round`: halves go away from zero (Kotlin's `round` goes to even). */
        internal fun roundHalfAwayFromZero(value: Double): Int =
            (if (value < 0) -floor(-value + 0.5) else floor(value + 0.5)).toInt()
    }
}
