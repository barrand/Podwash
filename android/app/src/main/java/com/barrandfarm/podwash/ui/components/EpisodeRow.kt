package com.barrandfarm.podwash.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.theme.BrandColors
import com.barrandfarm.podwash.ui.theme.TimelineColors
import java.time.format.DateTimeFormatter
import java.util.Locale

private val dateFormat = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

/**
 * Row-level callbacks. The row body itself never starts playback or preparation.
 * [playingEpisode] is the episode playing right now (not paused); its row shows Pause. It is
 * read during composition, so a snapshot-backed lambda recomposes the rows when it changes.
 */
class EpisodeRowCallbacks(
    val onPrimary: (Episode, PrimaryAction) -> Unit,
    val onMenu: (Episode, MenuAction) -> Unit,
    val playingEpisode: () -> EpisodeKey? = { null }
)

/**
 * The one shared episode row for Library, Queue and History
 * (queue-screen-ux-redesign §2). Title, context metadata, one status line,
 * optional cleaning summary, one primary-state slot and a fixed More button.
 */
@Composable
fun EpisodeRow(
    episode: Episode,
    context: RowContext,
    callbacks: EpisodeRowCallbacks,
    modifier: Modifier = Modifier,
    isNowPlaying: Boolean = false,
    showControls: Boolean = true
) {
    val presentation = presentReadiness(episode.readiness).forPlayback(callbacks.playingEpisode() == episode.key)
    val metadata = when (context) {
        RowContext.Library -> listOfNotNull(
            episode.publishedOn?.format(dateFormat),
            if (episode.isPlayed) "Played" else null
        )
            .joinToString(" · ")
        RowContext.Queue, RowContext.History -> episode.showTitle.ifBlank { "Podcast" }
    }
    val status = if (isNowPlaying && context == RowContext.History) "Currently playing" else presentation.status
    // At large font scales, stack controls under the text so targets keep 48dp and text stays readable.
    val stacked = LocalDensity.current.fontScale >= 1.5f

    val text: @Composable (Modifier) -> Unit = { m ->
        Column(m, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                episode.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (episode.isPlayed) FontWeight.Normal else FontWeight.SemiBold,
                color = if (episode.isPlayed) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = if (stacked) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis
            )
            if (metadata.isNotEmpty()) {
                Text(
                    metadata,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            StatusLine(status, presentation.tone)
            cleaningSummaryText(episode)?.let { summary ->
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { contentDescription = "Cleaning summary: $summary" }
                )
            }
        }
    }
    val controls: @Composable () -> Unit = {
        if (showControls) {
            PrimarySlotControl(presentation, onAction = { callbacks.onPrimary(episode, it) }, title = episode.title)
            MoreMenu(episode, context, isNowPlaying, onSelect = { callbacks.onMenu(episode, it) })
        }
    }
    val rowModifier = modifier.fillMaxWidth().padding(
        horizontal = 16.dp,
        vertical = 8.dp
    ).testTag("episodeRow_${episode.key.episodeId}")
    if (stacked) {
        Column(rowModifier) {
            text(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                controls()
            }
        }
    } else {
        Row(rowModifier, verticalAlignment = Alignment.CenterVertically) {
            text(Modifier.weight(1f))
            controls()
        }
    }
}

@Composable
private fun StatusLine(status: String, tone: StatusTone) {
    val color = when (tone) {
        StatusTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
        StatusTone.Active -> MaterialTheme.colorScheme.secondary
        StatusTone.Ready -> TimelineColors.Content
        StatusTone.Warning -> BrandColors.Warning
        StatusTone.Error -> MaterialTheme.colorScheme.error
    }
    val icon = when (tone) {
        StatusTone.Neutral -> Icons.Outlined.DownloadForOffline
        StatusTone.Active -> Icons.Outlined.GraphicEq
        StatusTone.Ready -> Icons.Filled.CheckCircle
        StatusTone.Warning -> Icons.Filled.Schedule
        StatusTone.Error -> Icons.Filled.Warning
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            modifier = Modifier.testTag("episodeStatus")
        )
    }
}

@Composable
private fun PrimarySlotControl(presentation: ReadinessPresentation, onAction: (PrimaryAction) -> Unit, title: String) {
    when (val slot = presentation.slot) {
        is PrimarySlot.Action -> {
            val (icon, label) = when (slot.action) {
                PrimaryAction.Download -> Icons.Filled.Download to "Download"
                PrimaryAction.Prepare -> Icons.Outlined.GraphicEq to "Prepare"
                PrimaryAction.Play -> Icons.Filled.PlayArrow to "Play"
                PrimaryAction.Pause -> Icons.Filled.Pause to "Pause"
                PrimaryAction.Retry -> Icons.Filled.Refresh to "Retry"
            }
            val onClick = { onAction(slot.action) }
            val modifier = Modifier.size(48.dp).semantics { contentDescription = "$label $title" }
            // Only Play is filled, so it stands out from the other row actions.
            if (slot.action == PrimaryAction.Play) {
                FilledIconButton(onClick = onClick, modifier = modifier) { Icon(icon, contentDescription = null) }
            } else {
                OutlinedIconButton(
                    onClick = onClick,
                    modifier = modifier,
                    colors = IconButtonDefaults.outlinedIconButtonColors(
                        contentColor = MaterialTheme.colorScheme.primary
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) { Icon(icon, contentDescription = null) }
            }
        }
        PrimarySlot.Waiting -> Box(
            Modifier.size(48.dp).semantics { contentDescription = presentation.status },
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Filled.Schedule, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        is PrimarySlot.Progress -> Box(
            Modifier.size(48.dp).semantics { contentDescription = presentation.status },
            contentAlignment = Alignment.Center
        ) {
            if (slot.fraction != null) {
                CircularProgressIndicator(progress = {
                    slot.fraction
                }, modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
            } else {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            }
        }
    }
}

@Composable
private fun MoreMenu(episode: Episode, context: RowContext, isNowPlaying: Boolean, onSelect: (MenuAction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.size(48.dp).semantics { contentDescription = "More actions for ${episode.title}" }
        ) { Icon(Icons.Outlined.MoreVert, contentDescription = null) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            menuActions(episode, context, isNowPlaying).forEach { action ->
                val label = if (action == MenuAction.PlayNext && episode.inUpNext) "Play Next" else action.label
                DropdownMenuItem(
                    text = {
                        Text(
                            label,
                            color = if (action.destructive) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    },
                    onClick = {
                        open = false
                        onSelect(action)
                    }
                )
            }
        }
    }
}
