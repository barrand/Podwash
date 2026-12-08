package com.barrandfarm.podwash.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.data.Show

@Composable
fun LibraryScreen(
    state: LibraryUiState,
    onOpenShow: (Show) -> Unit,
    onOpenHistory: () -> Unit,
    onDiscover: () -> Unit,
    onRefresh: () -> Unit,
    onUnsubscribe: (Show) -> Unit,
    modifier: Modifier = Modifier,
    selectedFeedUrl: String? = null
) {
    var confirm by remember { mutableStateOf<Show?>(null) }
    PullToRefreshBox(isRefreshing = state.isRefreshing, onRefresh = onRefresh, modifier = modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().testTag("libraryList")) {
            item(key = "history") {
                ListItem(
                    headlineContent = { Text("History") },
                    leadingContent = { Icon(Icons.Filled.History, contentDescription = null) },
                    trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                    modifier = Modifier.clickable(
                        onClick = onOpenHistory
                    ).heightIn(min = 56.dp).testTag("libraryHistory")
                )
                HorizontalDivider()
            }
            if (state.isEmpty) {
                item(key = "empty") {
                    EmptyState(
                        title = "No subscriptions yet",
                        message = "Discover podcasts to build your library.",
                        icon = Icons.Outlined.LibraryMusic,
                        actionLabel = "Discover podcasts",
                        onAction = onDiscover,
                        modifier = Modifier.testTag("libraryEmptyState")
                    )
                }
            }
            if (state.partialRefreshFailure) {
                item(key = "refreshBanner") {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().padding(16.dp)
                    ) {
                        Row(
                            Modifier.padding(start = 16.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Some shows couldn’t update",
                                Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            TextButton(onClick = onRefresh, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
                        }
                    }
                }
            }
            items(state.shows, key = { it.feedUrl }) { show ->
                SubscriptionRow(
                    show = show,
                    selected = show.feedUrl == selectedFeedUrl,
                    onClick = { onOpenShow(show) },
                    onUnsubscribe = { confirm = show }
                )
            }
        }
    }
    confirm?.let { show ->
        UnsubscribeDialog(show.title, onConfirm = {
            confirm = null
            onUnsubscribe(show)
        }, onDismiss = { confirm = null })
    }
}

@Composable
private fun SubscriptionRow(show: Show, selected: Boolean, onClick: () -> Unit, onUnsubscribe: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(show.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = if (show.author.isNotBlank()) {
            (
                {
                    Text(show.author, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                )
        } else {
            null
        },
        leadingContent = {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) { Icon(Icons.Filled.Mic, contentDescription = null) }
            }
        },
        trailingContent = {
            Box {
                IconButton(
                    onClick = { menu = true },
                    modifier = Modifier.size(48.dp).semantics {
                        contentDescription =
                            "Podcast actions for ${show.title}"
                    }
                ) {
                    Icon(Icons.Outlined.MoreVert, contentDescription = null)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Unsubscribe", color = MaterialTheme.colorScheme.error) },
                        onClick = {
                            menu = false
                            onUnsubscribe()
                        }
                    )
                }
            }
        },
        colors = if (selected) {
            ListItemDefaults.colors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            )
        } else {
            ListItemDefaults.colors()
        },
        modifier = Modifier
            .clickable(onClickLabel = "Open episodes", onClick = onClick)
            .testTag("libraryCell_${show.feedUrl}")
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction("Unsubscribe") {
                        onUnsubscribe()
                        true
                    }
                )
            }
    )
}

@Composable
fun UnsubscribeDialog(title: String?, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unsubscribe from ${title ?: "this podcast"}?") },
        text = {
            Text(
                "This removes its episodes from Up Next, deletes downloads and offline analysis from this device, " +
                    "and clears playback progress. History keeps episode entries."
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Unsubscribe", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
