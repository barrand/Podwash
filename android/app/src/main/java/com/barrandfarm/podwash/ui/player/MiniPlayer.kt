package com.barrandfarm.podwash.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.Artwork
import com.barrandfarm.podwash.ui.components.SuperSeekBar
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.NowPlaying
import kotlin.math.roundToInt

@Composable
fun MiniPlayer(
    nowPlaying: NowPlaying,
    onOpen: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onSeek: (Double) -> Unit,
    onMarkPlayed: () -> Unit,
    showMarkPlayed: Boolean,
    modifier: Modifier = Modifier
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 3.dp,
        modifier = modifier.fillMaxWidth().testTag("miniPlayer")
    ) {
        Column {
            Row(
                Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    Modifier.weight(
                        1f
                    ).clickable(
                        onClickLabel = "Open full playback controls",
                        onClick = onOpen
                    ).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Artwork(
                        nowPlaying.artworkUrl,
                        Modifier.size(44.dp),
                        placeholder = Icons.Filled.MusicNote,
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(
                            nowPlaying.title.ifBlank {
                                "Now playing"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            nowPlaying.showTitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                FilledIconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier.size(48.dp).testTag("miniPlayerPlayPause").semantics {
                        contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play"
                        stateDescription = if (nowPlaying.isPlaying) "Playing" else "Paused"
                    }
                ) {
                    Icon(
                        if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = null
                    )
                }
                IconButton(
                    onClick = onNext,
                    enabled = nowPlaying.upNextCount > 0,
                    modifier = Modifier.size(48.dp).semantics {
                        contentDescription =
                            "Next"
                    }
                ) {
                    Icon(Icons.Filled.SkipNext, contentDescription = null)
                }
                if (showMarkPlayed) {
                    IconButton(
                        onClick = onMarkPlayed,
                        modifier = Modifier.size(48.dp).testTag("miniPlayerMarkPlayed")
                    ) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = "Mark as played")
                    }
                }
            }
            val analysis = nowPlaying.analysis
            if (analysis is AnalysisChrome.InFlight) {
                AnalysisProgress(
                    analysis.progress,
                    Modifier.padding(horizontal = 12.dp),
                    testTag = "miniPlayer.analysisProgress"
                )
            }
            SuperSeekBar(
                position = nowPlaying.positionSeconds,
                duration = nowPlaying.durationSeconds,
                analysis = analysis,
                muteSpans = nowPlaying.muteSpans,
                adSpans = nowPlaying.adSpans,
                onSeek = onSeek,
                barHeight = 4.dp,
                testTag = "miniPlayer.superSeekBar",
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }
    }
}

@Composable
fun AnalysisProgress(progress: Double, modifier: Modifier = Modifier, testTag: String = "playback.analysisProgress") {
    val fraction = progress.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 0f
    Column(modifier.fillMaxWidth()) {
        Text(
            "Cleaning · ${(fraction * 100).roundToInt()}% analyzed",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp).testTag(testTag).semantics {
                contentDescription =
                    "Analysis progress"
            }
        )
    }
}
