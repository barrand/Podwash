package com.barrandfarm.podwash.ui.shell

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.components.MenuAction
import com.barrandfarm.podwash.ui.components.PrimaryAction
import com.barrandfarm.podwash.ui.data.ActivityItem
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.NowPlaying
import com.barrandfarm.podwash.ui.data.PreparationFailure
import com.barrandfarm.podwash.ui.data.UiSources
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class UndoMessage(val id: Long, val text: String)

data class ActivitySummary(
    val active: List<ActivityItem> = emptyList(),
    val failures: List<PreparationFailure> = emptyList()
) {
    val isVisible: Boolean get() = active.isNotEmpty() || failures.isNotEmpty()

    /** Failures first, then active work (iOS marquee priority). */
    val headline: String?
        get() = failures.firstOrNull()?.let { "${failureShortStatus(it)}: ${it.title}" }
            ?: active.firstOrNull()?.let { if (it.title.isBlank()) it.detail else "${it.detail}: ${it.title}" }

    val extraCount: Int get() = (active.size + failures.size - 1).coerceAtLeast(0)
}

/**
 * Shell-owned state: now playing, background activity, and the shared
 * five-second Undo for Up Next and played changes. Changes apply immediately;
 * Undo reverts them. Navigating between tabs keeps a pending Undo.
 */
class ShellViewModel(private val sources: UiSources, private val undoTimeoutMillis: Long = UNDO_TIMEOUT_MILLIS) :
    ViewModel() {
    val nowPlaying: StateFlow<NowPlaying?> = sources.player.nowPlaying

    val activity: StateFlow<ActivitySummary> = combine(
        sources.activity.active,
        sources.activity.failures,
        ::ActivitySummary
    )
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ActivitySummary())

    private val _undo = MutableStateFlow<UndoMessage?>(null)
    val undo: StateFlow<UndoMessage?> = _undo.asStateFlow()

    private var undoAction: (() -> Unit)? = null
    private var undoJob: Job? = null
    private var nextUndoId = 0L

    private fun offerUndo(text: String, revert: () -> Unit) {
        undoJob?.cancel()
        val message = UndoMessage(++nextUndoId, text)
        undoAction = revert
        _undo.value = message
        undoJob = viewModelScope.launch {
            delay(undoTimeoutMillis)
            if (_undo.value?.id == message.id) {
                _undo.value = null
                undoAction = null
            }
        }
    }

    fun undo() {
        val action = undoAction ?: return
        undoJob?.cancel()
        undoAction = null
        _undo.value = null
        action()
    }

    fun dismissUndo() {
        undoJob?.cancel()
        undoAction = null
        _undo.value = null
    }

    fun onPrimary(episode: Episode, action: PrimaryAction) {
        val actions = sources.actions
        when (action) {
            PrimaryAction.Download -> actions.download(episode.key)
            PrimaryAction.Prepare -> actions.prepare(episode.key)
            PrimaryAction.Play -> actions.play(episode.key)
            PrimaryAction.Pause -> if (sources.player.nowPlaying.value?.isPlaying ==
                true
            ) {
                sources.player.togglePlayPause()
            }
            PrimaryAction.Retry -> actions.retry(episode.key)
        }
    }

    /** Returns true when the action needs navigation to the transcript. */
    fun onMenu(episode: Episode, action: MenuAction): Boolean {
        val key = episode.key
        val actions = sources.actions
        when (action) {
            MenuAction.PlayNext -> if (episode.inUpNext) sources.queue.moveToTop(key) else actions.addToUpNext(key)
            MenuAction.RemoveFromUpNext -> removeFromUpNext(key)
            MenuAction.CancelDownload, MenuAction.CancelPreparation -> actions.cancel(key)
            MenuAction.RetryNow -> actions.retryNow(key)
            MenuAction.PlayWithoutAdSkipping -> actions.playWithoutAdSkipping(key)
            MenuAction.PlayOriginal -> actions.playOriginal(key)
            MenuAction.ViewTranscript -> return true
            MenuAction.MarkPlayed -> markPlayed(key)
            MenuAction.RemoveDownload -> actions.removeDownload(key)
        }
        return false
    }

    fun markPlayed(key: EpisodeKey) {
        sources.actions.setPlayed(key, true)
        offerUndo("Marked as played") { sources.actions.setPlayed(key, false) }
    }

    fun removeFromUpNext(key: EpisodeKey) {
        viewModelScope.launch {
            val index = sources.queue.upNext.first().indexOfFirst { it.key == key }
            if (index < 0) return@launch
            sources.queue.remove(key)
            offerUndo("Removed from Up Next") { sources.queue.restore(listOf(key), index) }
        }
    }

    fun clearUpNext() {
        viewModelScope.launch {
            val keys = sources.queue.upNext.first().map { it.key }
            if (keys.isEmpty()) return@launch
            sources.queue.clear()
            offerUndo("Cleared Up Next") { sources.queue.restore(keys, 0) }
        }
    }

    fun retryFailure(id: String) = sources.activity.retry(id)
    fun dismissFailure(id: String) = sources.activity.dismiss(id)
    fun playOriginal(id: String) = sources.activity.playOriginal(id)

    companion object {
        const val UNDO_TIMEOUT_MILLIS = 5_000L
    }
}

fun failureShortStatus(failure: PreparationFailure): String = when (failure.reason) {
    com.barrandfarm.podwash.ui.data.FailureReason.NoAudio -> "Audio unavailable"
    com.barrandfarm.podwash.ui.data.FailureReason.Download -> "Download failed"
    com.barrandfarm.podwash.ui.data.FailureReason.Local -> "Local preparation failed"
    com.barrandfarm.podwash.ui.data.FailureReason.Cloud -> "Ad check failed"
}

fun failureExplanation(failure: PreparationFailure): String = when (failure.reason) {
    com.barrandfarm.podwash.ui.data.FailureReason.NoAudio ->
        "The publisher did not provide downloadable audio for this episode, so PodWash can’t prepare it."
    com.barrandfarm.podwash.ui.data.FailureReason.Download ->
        "PodWash couldn’t download the episode. Check your connection and try again."
    com.barrandfarm.podwash.ui.data.FailureReason.Local ->
        "The episode downloaded, but PodWash couldn’t finish preparing clean playback."
    com.barrandfarm.podwash.ui.data.FailureReason.Cloud ->
        "The episode downloaded, but the ad check couldn’t finish. You can try again or play the original audio."
}
