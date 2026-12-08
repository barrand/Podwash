package com.barrandfarm.podwash.ui.activity

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.components.normalizedProgress
import com.barrandfarm.podwash.ui.data.PreparationFailure
import com.barrandfarm.podwash.ui.shell.ActivitySummary
import com.barrandfarm.podwash.ui.shell.failureExplanation
import com.barrandfarm.podwash.ui.shell.failureShortStatus

class ActivityCallbacks(
    val onRetry: (String) -> Unit,
    val onDismiss: (String) -> Unit,
    val onPlayOriginal: (String) -> Unit
)

/** Compact one-line strip above the mini player while work is active or a failure needs review. */
@Composable
fun ActivityStrip(summary: ActivitySummary, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val headline = summary.headline ?: return
    val failing = summary.failures.isNotEmpty()
    val extra = if (summary.extraCount >
        0
    ) {
        ", ${summary.extraCount} more ${if (summary.extraCount == 1) "activity" else "activities"}"
    } else {
        ""
    }
    Surface(
        color = if (failing) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth().testTag("activityStrip")
    ) {
        Row(
            Modifier.clickable(
                onClickLabel = "Show background activity",
                onClick = onOpen
            ).heightIn(min = 48.dp).padding(horizontal = 16.dp)
                .semantics(mergeDescendants = true) { contentDescription = headline + extra },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                if (failing) Icons.Filled.ErrorOutline else Icons.Outlined.GraphicEq,
                contentDescription = null,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            Text(
                headline,
                Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium
            )
            if (summary.extraCount > 0) Text("+${summary.extraCount}", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
fun ActivityScreen(summary: ActivitySummary, callbacks: ActivityCallbacks, modifier: Modifier = Modifier) {
    var issue by remember { mutableStateOf<PreparationFailure?>(null) }
    if (!summary.isVisible) {
        EmptyState(
            "All caught up",
            "No downloads or preparation are running.",
            icon = Icons.Filled.CheckCircle,
            modifier = modifier.testTag("activityEmpty")
        )
        return
    }
    LazyColumn(modifier.fillMaxSize().testTag("activityList")) {
        if (summary.failures.isNotEmpty()) {
            item { SectionTitle("Needs attention") }
            items(summary.failures, key = { "f_" + it.id }) { failure ->
                ListItem(
                    headlineContent = { Text(failure.title) },
                    supportingContent = { Text(failureShortStatus(failure), color = MaterialTheme.colorScheme.error) },
                    leadingContent = {
                        Icon(
                            Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    trailingContent = {
                        IconButton(
                            onClick = {
                                callbacks.onDismiss(failure.id)
                            },
                            modifier = Modifier.size(48.dp).semantics {
                                contentDescription =
                                    "Dismiss activity issue"
                            }
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = null)
                        }
                    },
                    modifier = Modifier.clickable(onClickLabel = "Show recovery options") {
                        issue = failure
                    }.testTag("failure_${failure.id}")
                )
                HorizontalDivider()
            }
        }
        if (summary.active.isNotEmpty()) {
            item { SectionTitle("In progress") }
            items(summary.active, key = { "a_" + it.id }) { item ->
                ListItem(
                    headlineContent = { Text(item.title.ifBlank { item.detail }) },
                    supportingContent = {
                        Column {
                            Text(item.detail)
                            val p = normalizedProgress(item.progress)
                            if (p !=
                                null
                            ) {
                                LinearProgressIndicator(progress = {
                                    p
                                }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                            } else {
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                            }
                        }
                    },
                    leadingContent = { Icon(Icons.Outlined.GraphicEq, contentDescription = null) }
                )
            }
        }
    }
    issue?.let { failure ->
        PreparationIssueDialog(
            failure,
            onRetry = {
                issue = null
                callbacks.onRetry(failure.id)
            },
            onPlayOriginal = {
                issue = null
                callbacks.onPlayOriginal(failure.id)
            },
            onDone = { issue = null }
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() }
    )
}

@Composable
fun PreparationIssueDialog(
    failure: PreparationFailure,
    onRetry: () -> Unit,
    onPlayOriginal: () -> Unit,
    onDone: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDone,
        modifier = Modifier.testTag("preparationIssue"),
        title = { Text("Couldn’t prepare this episode") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(failure.title, style = MaterialTheme.typography.titleSmall)
                Text(failureExplanation(failure))
                Text("Preparation error code", style = MaterialTheme.typography.labelMedium)
                Text(failure.code, fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (failure.canRetry) Button(onClick = onRetry) { Text("Try Again") }
                if (failure.canPlayOriginal) OutlinedButton(onClick = onPlayOriginal) { Text("Play Original Audio") }
            }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Done") } }
    )
}
