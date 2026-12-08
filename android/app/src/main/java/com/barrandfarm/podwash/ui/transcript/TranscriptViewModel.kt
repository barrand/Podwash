package com.barrandfarm.podwash.ui.transcript

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.PlayerSource
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.TranscriptSource
import com.barrandfarm.podwash.ui.data.TranscriptWord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** A paragraph of words that shares one timestamp header. */
data class TranscriptBlock(val index: Int, val start: Double, val firstWordIndex: Int, val words: List<TranscriptWord>)

sealed interface TranscriptUiState {
    data object Loading : TranscriptUiState
    data object Unavailable : TranscriptUiState
    data class Ready(
        val blocks: List<TranscriptBlock>,
        /** Global index of the word at the playhead, or -1 before the first word. */
        val activeWordIndex: Int,
        val activeBlockIndex: Int,
        val positionSeconds: Double,
        val isFollowing: Boolean
    ) : TranscriptUiState
}

object TranscriptModel {
    const val WORDS_PER_BLOCK = 40
    private const val GAP_BREAK_SECONDS = 2.5

    /** Splits words into blocks at long pauses or every [WORDS_PER_BLOCK] words. */
    fun blocks(words: List<TranscriptWord>): List<TranscriptBlock> {
        val result = mutableListOf<TranscriptBlock>()
        var current = mutableListOf<TranscriptWord>()
        var first = 0
        words.forEachIndexed { i, word ->
            val gap = current.lastOrNull()?.let { word.start - it.end } ?: 0.0
            if (current.isNotEmpty() && (current.size >= WORDS_PER_BLOCK || gap >= GAP_BREAK_SECONDS)) {
                result += TranscriptBlock(result.size, current.first().start, first, current)
                current = mutableListOf()
                first = i
            }
            current += word
        }
        if (current.isNotEmpty()) result += TranscriptBlock(result.size, current.first().start, first, current)
        return result
    }

    /** Last word whose start is at or before [position]; -1 if none. Binary search. */
    fun activeWordIndex(words: List<TranscriptWord>, position: Double): Int {
        var lo = 0
        var hi = words.lastIndex
        var answer = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (words[mid].start <= position) {
                answer = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return answer
    }

    fun blockFor(blocks: List<TranscriptBlock>, wordIndex: Int): Int {
        if (wordIndex < 0) return 0
        return blocks.indexOfLast { it.firstWordIndex <= wordIndex }.coerceAtLeast(0)
    }
}

class TranscriptViewModel(private val key: EpisodeKey, transcripts: TranscriptSource, player: PlayerSource) :
    ViewModel() {
    private val following = MutableStateFlow(true)

    val state: StateFlow<TranscriptUiState> = combine(transcripts.transcript(key), player.nowPlaying, following) {
            content,
            now,
            follow
        ->
        when (content) {
            TranscriptContent.Loading -> TranscriptUiState.Loading
            TranscriptContent.Unavailable -> TranscriptUiState.Unavailable
            is TranscriptContent.Ready -> {
                val position = if (now?.key == key) now.positionSeconds else 0.0
                val blocks = TranscriptModel.blocks(content.words)
                val active = if (now?.key == key) TranscriptModel.activeWordIndex(content.words, position) else -1
                TranscriptUiState.Ready(blocks, active, TranscriptModel.blockFor(blocks, active), position, follow)
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TranscriptUiState.Loading)

    /** A user drag on the list breaks follow; programmatic scrolls do not call this. */
    fun onUserScroll() {
        following.value = false
    }

    fun followAgain() {
        following.value = true
    }
}
