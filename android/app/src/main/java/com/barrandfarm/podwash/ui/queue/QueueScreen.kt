package com.barrandfarm.podwash.ui.queue

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.components.EpisodeRow
import com.barrandfarm.podwash.ui.components.EpisodeRowCallbacks
import com.barrandfarm.podwash.ui.components.RowContext
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.EpisodeKey

class QueueCallbacks(
    val row: EpisodeRowCallbacks,
    val onRemove: (EpisodeKey) -> Unit,
    val onClear: () -> Unit,
    val onMove: (from: Int, to: Int) -> Unit,
    val onMoveToTop: (Int) -> Unit
)

@Composable
fun QueueScreen(
    state: QueueUiState,
    callbacks: QueueCallbacks,
    modifier: Modifier = Modifier,
    nowPlaying: EpisodeKey? = null
) {
    LazyColumn(modifier.fillMaxSize().testTag("queueList")) {
        item(key = "upNextHeader") { UpNextHeader(state.upNext.size, onClear = callbacks.onClear) }
        if (state.upNext.isEmpty()) {
            item(key = "upNextEmpty") {
                when {
                    state.forecast.isNotEmpty() -> Text(
                        "Your manual queue is empty. Autoplay will continue after the current episode.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                    state.smartAutoplay -> EmptyState(
                        "Nothing Up Next",
                        "Add episodes from a podcast to play next.",
                        icon = Icons.AutoMirrored.Outlined.QueueMusic,
                        modifier = Modifier.testTag("queueEmptyState")
                    )
                    else -> EmptyState(
                        "Autoplay is off",
                        "Turn on Smart autoplay in Settings to keep listening automatically.",
                        icon = Icons.AutoMirrored.Outlined.QueueMusic,
                        modifier = Modifier.testTag("queueEmptyState")
                    )
                }
            }
        }
        itemsIndexed(state.upNext, key = { _, e -> "q_" + e.key.feedUrl + e.key.episodeId }) { index, episode ->
            if (state.isReordering) {
                ReorderRow(episode, index, state.upNext.size, callbacks)
            } else {
                SwipeToRemove(episode, onRemove = { callbacks.onRemove(episode.key) }) {
                    EpisodeRow(
                        episode,
                        RowContext.Queue,
                        callbacks.row,
                        isNowPlaying = episode.key == nowPlaying,
                        modifier = Modifier.semantics {
                            customActions =
                                listOf(
                                    CustomAccessibilityAction("Remove from Up Next") {
                                        callbacks.onRemove(episode.key)
                                        true
                                    }
                                )
                        }
                    )
                }
            }
            HorizontalDivider()
        }
        item(key = "forecastHeader") {
            Text(
                "Autoplay after Up Next",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp).semantics { heading() }
            )
            Text(
                "A live forecast. These choices may change as you listen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
        when {
            !state.smartAutoplay -> item(key = "forecastOff") {
                Text(
                    "Smart autoplay is off. Turn it on in Settings to continue automatically.",
                    Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            state.forecast.isEmpty() -> item(key = "forecastEmpty") {
                Text(
                    "No eligible episodes are available for autoplay.",
                    Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            else -> itemsIndexed(state.forecast, key = { _, e ->
                "f_" + e.key.feedUrl + e.key.episodeId
            }) { _, episode ->
                EpisodeRow(
                    episode,
                    RowContext.Queue,
                    callbacks.row,
                    modifier = Modifier.testTag("forecast_${episode.key.episodeId}"),
                    showControls = false
                )
            }
        }
    }
}

@Composable
private fun UpNextHeader(count: Int, onClear: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Up Next · $count",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).semantics {
                heading()
            }.testTag("upNextHeader")
        )
        Box {
            IconButton(
                onClick = { menu = true },
                modifier = Modifier.size(48.dp).semantics {
                    contentDescription =
                        "Up Next actions"
                }
            ) {
                Icon(Icons.Outlined.MoreVert, contentDescription = null)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = {
                        Text(
                            "Clear Up Next",
                            color = if (count >
                                0
                            ) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    },
                    enabled = count > 0,
                    onClick = {
                        menu = false
                        onClear()
                    }
                )
            }
        }
    }
}

@Composable
private fun SwipeToRemove(episode: Episode, onRemove: () -> Unit, content: @Composable () -> Unit) {
    val state = rememberSwipeToDismissBoxState(confirmValueChange = { value ->
        if (value == SwipeToDismissBoxValue.EndToStart) onRemove()
        false
    })
    SwipeToDismissBox(
        state = state,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(
                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer).padding(end = 24.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "Remove",
                    tint = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    ) {
        Box(Modifier.background(MaterialTheme.colorScheme.surface)) { content() }
    }
}

@Composable
private fun ReorderRow(episode: Episode, index: Int, count: Int, callbacks: QueueCallbacks) {
    Row(
        Modifier.fillMaxWidth().padding(
            start = 16.dp,
            end = 4.dp,
            top = 4.dp,
            bottom = 4.dp
        ).testTag("reorderRow_${episode.key.episodeId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(0.dp)
    ) {
        Text(episode.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        IconButton(onClick = { callbacks.onMoveToTop(index) }, enabled = index > 0, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.VerticalAlignTop, contentDescription = "Move ${episode.title} to top")
        }
        IconButton(onClick = {
            callbacks.onMove(index, index - 1)
        }, enabled = index > 0, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.KeyboardArrowUp, contentDescription = "Move ${episode.title} up")
        }
        IconButton(onClick = {
            callbacks.onMove(index, index + 1)
        }, enabled = index < count - 1, modifier = Modifier.size(48.dp)) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Move ${episode.title} down")
        }
    }
}
