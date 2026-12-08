package com.barrandfarm.podwash.ui.history

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.components.EpisodeRow
import com.barrandfarm.podwash.ui.components.EpisodeRowCallbacks
import com.barrandfarm.podwash.ui.components.LoadingState
import com.barrandfarm.podwash.ui.components.RowContext
import com.barrandfarm.podwash.ui.data.EpisodeKey

@Composable
fun HistoryScreen(
    state: HistoryUiState,
    callbacks: EpisodeRowCallbacks,
    modifier: Modifier = Modifier,
    nowPlaying: EpisodeKey? = null
) {
    when {
        state.isLoading -> LoadingState("Loading history", modifier)
        state.isEmpty -> EmptyState(
            "No listening history",
            "Episodes you finish will appear here.",
            icon = Icons.Filled.History,
            modifier = modifier.testTag("historyEmptyState")
        )
        else -> LazyColumn(modifier.fillMaxSize().testTag("historyList")) {
            state.sections.forEach { section ->
                item(key = "h_" + section.title) {
                    Text(
                        section.title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() }
                    )
                }
                items(section.episodes, key = { "e_" + it.key.feedUrl + it.key.episodeId }) { episode ->
                    EpisodeRow(episode, RowContext.History, callbacks, isNowPlaying = episode.key == nowPlaying)
                    HorizontalDivider()
                }
            }
        }
    }
}
