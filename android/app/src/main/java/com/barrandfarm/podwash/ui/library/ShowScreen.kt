package com.barrandfarm.podwash.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.components.EpisodeRow
import com.barrandfarm.podwash.ui.components.EpisodeRowCallbacks
import com.barrandfarm.podwash.ui.components.ErrorState
import com.barrandfarm.podwash.ui.components.LoadingState
import com.barrandfarm.podwash.ui.components.RowContext
import com.barrandfarm.podwash.ui.data.EpisodeKey

@Composable
fun ShowScreen(
    state: ShowUiState,
    callbacks: EpisodeRowCallbacks,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    nowPlaying: EpisodeKey? = null
) {
    when {
        state.isLoading -> LoadingState("Loading episodes…", modifier)
        else -> PullToRefreshBox(
            isRefreshing = state.isRefreshing,
            onRefresh = onRefresh,
            modifier = modifier.fillMaxSize()
        ) {
            LazyColumn(Modifier.fillMaxSize().testTag("episodeList")) {
                state.show?.let { show ->
                    item(key = "header") {
                        Row(
                            Modifier.padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                modifier = Modifier.size(72.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Filled.Mic, contentDescription = null, modifier = Modifier.size(32.dp))
                                }
                            }
                            Column {
                                Text(
                                    show.title,
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.semantics {
                                        heading()
                                    }
                                )
                                if (show.author.isNotBlank()) {
                                    Text(
                                        show.author,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.refreshFailed && state.episodes.isEmpty()) {
                    item(key = "error") {
                        ErrorState("Could not load the feed. Check your connection and try again.", onRetry = onRefresh)
                    }
                } else if (state.episodes.isEmpty()) {
                    item(key = "empty") { EmptyState("No episodes yet", "Pull down to check for new episodes.") }
                }
                items(state.episodes, key = { it.key.episodeId }) { episode ->
                    EpisodeRow(episode, RowContext.Library, callbacks, isNowPlaying = episode.key == nowPlaying)
                    HorizontalDivider()
                }
            }
        }
    }
}
