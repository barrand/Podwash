package com.barrandfarm.podwash.ui.discover

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.components.ErrorState
import com.barrandfarm.podwash.ui.components.LoadingState
import com.barrandfarm.podwash.ui.data.CatalogShow

@Composable
fun DiscoverScreen(
    state: DiscoverUiState,
    onQueryChange: (String) -> Unit,
    onRetry: () -> Unit,
    onSubscribe: (CatalogShow) -> Unit,
    modifier: Modifier = Modifier
) {
    val focus = LocalFocusManager.current
    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = state.query,
            onValueChange = onQueryChange,
            placeholder = { Text("Search podcasts") },
            label = { Text("Search podcasts") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            trailingIcon = if (state.query.isNotEmpty()) {
                {
                    IconButton(onClick = {
                        onQueryChange("")
                    }) { Icon(Icons.Filled.Clear, contentDescription = "Clear search") }
                }
            } else {
                null
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Search
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("discoverSearch")
        )
        when (val content = state.content) {
            DiscoverContent.Loading -> LoadingState(
                if (state.query.isBlank()) "Loading popular podcasts" else "Searching"
            )
            is DiscoverContent.Failed -> ErrorState(
                if (content.isSearch) "Search failed" else "Couldn’t load podcasts",
                onRetry = onRetry
            )
            is DiscoverContent.Results -> if (content.shows.isEmpty()) {
                EmptyState(
                    if (content.isSearch) "No results" else "No podcasts found",
                    if (content.isSearch) "Try a different search." else "Try searching for a show."
                )
            } else {
                LazyColumn(Modifier.fillMaxSize().testTag("discoverList")) {
                    if (!content.isSearch) {
                        item(key = "header") {
                            Text(
                                "Popular podcasts",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp, 8.dp)
                            )
                        }
                    }
                    items(content.shows, key = { it.feedUrl }) { show ->
                        CatalogRow(
                            show,
                            subscribed = show.feedUrl in state.subscribed,
                            subscribing =
                            show.feedUrl in state.subscribing,
                            onSubscribe = { onSubscribe(show) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogRow(show: CatalogShow, subscribed: Boolean, subscribing: Boolean, onSubscribe: () -> Unit) {
    ListItem(
        headlineContent = { Text(show.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(show.author, maxLines = 1, overflow = TextOverflow.Ellipsis) },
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
            when {
                subscribing -> CircularProgressIndicator(
                    Modifier.size(24.dp).semantics {
                        contentDescription =
                            "Subscribing to ${show.title}"
                    }
                )
                subscribed -> OutlinedButton(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription =
                            "Subscribed to ${show.title}"
                        stateDescription = "Subscribed"
                    }
                ) {
                    Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("Subscribed", Modifier.padding(start = 4.dp))
                }
                else -> FilledTonalButton(
                    onClick = onSubscribe,
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription =
                            "Subscribe to ${show.title}"
                    }
                ) { Text("Subscribe") }
            }
        },
        modifier = Modifier.testTag("discoverRow_${show.feedUrl}")
    )
}
