package com.barrandfarm.podwash.ui.discover

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.DiscoverSource
import com.barrandfarm.podwash.ui.data.LoadResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface DiscoverContent {
    data object Loading : DiscoverContent
    data class Failed(val isSearch: Boolean) : DiscoverContent
    data class Results(val shows: List<CatalogShow>, val isSearch: Boolean) : DiscoverContent
}

data class DiscoverUiState(
    val query: String = "",
    val content: DiscoverContent = DiscoverContent.Loading,
    val subscribed: Set<String> = emptySet(),
    val subscribing: Set<String> = emptySet()
)

class DiscoverViewModel(private val source: DiscoverSource, private val debounceMillis: Long = 300) : ViewModel() {
    private val query = MutableStateFlow("")
    private val content = MutableStateFlow<DiscoverContent>(DiscoverContent.Loading)
    private val subscribing = MutableStateFlow<Set<String>>(emptySet())
    private var loadJob: Job? = null

    val state: StateFlow<DiscoverUiState> = combine(
        query,
        content,
        source.subscribedFeedUrls,
        subscribing,
        ::DiscoverUiState
    )
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DiscoverUiState())

    init {
        load("", debounce = false)
    }

    fun onQueryChange(value: String) {
        query.value = value
        load(value.trim(), debounce = value.isNotBlank())
    }

    fun retry() = load(query.value.trim(), debounce = false)

    private fun load(term: String, debounce: Boolean) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            if (debounce) delay(debounceMillis)
            content.value = DiscoverContent.Loading
            val isSearch = term.isNotEmpty()
            val result = if (isSearch) source.search(term) else source.topShows()
            content.value = when (result) {
                is LoadResult.Success -> DiscoverContent.Results(result.value, isSearch)
                is LoadResult.Failure -> DiscoverContent.Failed(isSearch)
            }
        }
    }

    fun subscribe(show: CatalogShow) {
        if (show.feedUrl in state.value.subscribed || show.feedUrl in subscribing.value) return
        viewModelScope.launch {
            subscribing.update { it + show.feedUrl }
            try {
                source.subscribe(show)
            } finally {
                subscribing.update { it - show.feedUrl }
            }
        }
    }
}
