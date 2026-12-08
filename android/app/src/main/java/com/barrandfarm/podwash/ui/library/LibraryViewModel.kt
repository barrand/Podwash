package com.barrandfarm.podwash.ui.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.LibrarySource
import com.barrandfarm.podwash.ui.data.Show
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LibraryUiState(
    val isLoading: Boolean = true,
    val shows: List<Show> = emptyList(),
    val isRefreshing: Boolean = false,
    /** Some shows couldn't update during the last refresh. */
    val partialRefreshFailure: Boolean = false
) {
    val isEmpty: Boolean get() = !isLoading && shows.isEmpty()
}

class LibraryViewModel(private val library: LibrarySource) : ViewModel() {
    private val refreshing = MutableStateFlow(false)
    private val refreshFailed = MutableStateFlow(false)

    val state: StateFlow<LibraryUiState> = combine(library.subscriptions, refreshing, refreshFailed) {
            shows,
            busy,
            failed
        ->
        LibraryUiState(false, shows, busy, failed || shows.any { it.refreshFailed })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryUiState())

    fun refresh() {
        if (refreshing.value) return
        viewModelScope.launch {
            refreshing.value = true
            refreshFailed.value = !library.refresh(null)
            refreshing.value = false
        }
    }

    fun unsubscribe(feedUrl: String) {
        viewModelScope.launch { library.unsubscribe(feedUrl) }
    }
}

data class ShowUiState(
    val isLoading: Boolean = true,
    val show: Show? = null,
    val episodes: List<Episode> = emptyList(),
    val isRefreshing: Boolean = false,
    val refreshFailed: Boolean = false
)

class ShowViewModel(private val library: LibrarySource, private val feedUrl: String) : ViewModel() {
    private val refreshing = MutableStateFlow(false)
    private val refreshFailed = MutableStateFlow(false)

    val state: StateFlow<ShowUiState> = combine(
        library.show(feedUrl),
        library.episodes(feedUrl),
        refreshing,
        refreshFailed
    ) { show, episodes, busy, failed ->
        ShowUiState(
            isLoading = false,
            show = show,
            episodes = episodes.sortedByDescending { it.publishedOn },
            isRefreshing = busy,
            refreshFailed = failed
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ShowUiState())

    fun refresh() {
        if (refreshing.value) return
        viewModelScope.launch {
            refreshing.value = true
            refreshFailed.value = !library.refresh(feedUrl)
            refreshing.value = false
        }
    }

    fun unsubscribe() {
        viewModelScope.launch { library.unsubscribe(feedUrl) }
    }
}
