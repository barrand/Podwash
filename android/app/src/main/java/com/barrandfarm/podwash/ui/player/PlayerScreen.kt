package com.barrandfarm.podwash.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Subject
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.Artwork
import com.barrandfarm.podwash.ui.components.SuperSeekBar
import com.barrandfarm.podwash.ui.components.formatClock
import com.barrandfarm.podwash.ui.components.speedLabel
import com.barrandfarm.podwash.ui.components.spokenDuration
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.NowPlaying
import com.barrandfarm.podwash.ui.data.SleepTimer
import kotlin.math.roundToInt

class PlayerCallbacks(
    val onTogglePlayPause: () -> Unit,
    val onSkipBack: () -> Unit,
    val onSkipForward: () -> Unit,
    val onSeek: (Double) -> Unit,
    val onNext: () -> Unit,
    val onCycleSpeed: () -> Unit,
    val onSleepTimer: (SleepTimer) -> Unit,
    val onOpenTranscript: () -> Unit,
    /** Plays the ad that was just skipped (iOS skip-override banner). */
    val onReplaySkippedAd: () -> Unit = {}
)

fun sleepTimerLabel(timer: SleepTimer): String = when (timer) {
    SleepTimer.Off -> "Off"
    is SleepTimer.Minutes -> "${timer.minutes}m"
    SleepTimer.EndOfEpisode -> "End"
}

@Composable
fun PlayerScreen(nowPlaying: NowPlaying?, callbacks: PlayerCallbacks, modifier: Modifier = Modifier) {
    if (nowPlaying == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Nothing is playing") }
        return
    }
    BoxWithConstraints(modifier.fillMaxSize()) {
        PlayerContent(
            nowPlaying,
            callbacks,
            artworkSize = artworkSize(maxWidth, maxHeight, LocalDensity.current.fontScale)
        )
    }
}

/**
 * Artwork shrinks so the transport and every control below it fit the screen without
 * scrolling: on a 1080×2400 phone at the default font the artwork is about 300dp, at 2.0×
 * it gives way to the larger text. Below [MIN_ARTWORK] it is hidden; the column still
 * scrolls, so nothing is ever out of reach (on-device run, December 8).
 */
internal fun artworkSize(maxWidth: Dp, maxHeight: Dp, fontScale: Float): Dp {
    // Everything except the artwork: padding, gaps, transport, the controls row and the
    // transcript button are fixed; title, show, times and labels grow with the font.
    val chrome = FIXED_CHROME + SCALED_CHROME * fontScale
    val byHeight = maxHeight - chrome
    val byWidth = maxWidth - 48.dp
    val size = minOf(MAX_ARTWORK, byWidth, byHeight)
    return if (size < MIN_ARTWORK) 0.dp else size
}

private val MAX_ARTWORK = 320.dp
private val MIN_ARTWORK = 96.dp
private val FIXED_CHROME = 330.dp
private val SCALED_CHROME = 150.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlayerContent(nowPlaying: NowPlaying, callbacks: PlayerCallbacks, artworkSize: Dp) {
    Column(
        Modifier.fillMaxSize().verticalScroll(
            rememberScrollState()
        ).padding(horizontal = 24.dp, vertical = 16.dp).testTag("playerScreen"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (artworkSize > 0.dp) {
            Artwork(
                nowPlaying.artworkUrl,
                Modifier.size(artworkSize).testTag("playerArtwork"),
                cornerRadius = 24.dp,
                iconSize = 96.dp.coerceAtMost(artworkSize / 2),
                placeholder = Icons.Filled.MusicNote,
                containerColor = MaterialTheme.colorScheme.primaryContainer
            )
        }
        Text(
            nowPlaying.title,
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics {
                heading()
            }
        )
        Text(
            nowPlaying.showTitle,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        val analysis = nowPlaying.analysis
        if (analysis is AnalysisChrome.InFlight) AnalysisProgress(analysis.progress)
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
            SuperSeekBar(
                position = nowPlaying.positionSeconds,
                duration = nowPlaying.durationSeconds,
                analysis = analysis,
                muteSpans = nowPlaying.muteSpans,
                adSpans = nowPlaying.adSpans,
                onSeek = callbacks.onSeek,
                barHeight = 12.dp,
                testTag = "playback.superSeekBar"
            )
            nowPlaying.skippedAdSeconds?.let { seconds ->
                SkippedAdBanner(seconds, callbacks.onReplaySkippedAd)
            }
            Row(Modifier.fillMaxWidth()) {
                Text(
                    formatClock(nowPlaying.positionSeconds),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.semantics {
                        contentDescription =
                            "Elapsed time ${spokenDuration(nowPlaying.positionSeconds)}"
                    }
                )
                Spacer(Modifier.weight(1f))
                val remaining = (nowPlaying.durationSeconds - nowPlaying.positionSeconds).coerceAtLeast(0.0)
                Text(
                    "-" + formatClock(remaining),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.semantics {
                        contentDescription = "Remaining time ${spokenDuration(remaining)}"
                    }
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            IconButton(onClick = callbacks.onSkipBack, modifier = Modifier.size(56.dp)) {
                Icon(
                    Icons.Filled.FastRewind,
                    contentDescription = "Seek back 15 seconds",
                    modifier = Modifier.size(32.dp)
                )
            }
            FilledIconButton(
                onClick = callbacks.onTogglePlayPause,
                modifier = Modifier.size(72.dp).testTag("playback.playPause").semantics {
                    stateDescription = if (nowPlaying.isPlaying) "Playing" else "Paused"
                },
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = MaterialTheme.colorScheme.primary)
            ) {
                Icon(
                    if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play",
                    modifier = Modifier.size(40.dp)
                )
            }
            IconButton(onClick = callbacks.onSkipForward, modifier = Modifier.size(56.dp)) {
                Icon(
                    Icons.Filled.FastForward,
                    contentDescription = "Seek forward 15 seconds",
                    modifier = Modifier.size(32.dp)
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = callbacks.onCycleSpeed,
                modifier = Modifier.heightIn(min = 48.dp).testTag("speedButton").semantics {
                    contentDescription = "Playback speed"
                    stateDescription = speedLabel(nowPlaying.speed)
                }
            ) { Text(speedLabel(nowPlaying.speed)) }
            SleepTimerButton(nowPlaying.sleepTimer, callbacks.onSleepTimer)
            IconButton(
                onClick = callbacks.onNext,
                enabled = nowPlaying.upNextCount > 0,
                modifier = Modifier.size(48.dp).semantics {
                    contentDescription =
                        "Next"
                }
            ) {
                Icon(Icons.Filled.SkipNext, contentDescription = null)
            }
        }
        if (nowPlaying.hasTranscript) {
            TextButton(
                onClick = callbacks.onOpenTranscript,
                modifier = Modifier.heightIn(min = 48.dp).testTag("viewTranscript")
            ) {
                Icon(Icons.AutoMirrored.Filled.Subject, contentDescription = null)
                Text("View transcript", Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun SleepTimerButton(timer: SleepTimer, onSelect: (SleepTimer) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(
            onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp).testTag("sleepTimerButton").semantics {
                contentDescription = "Sleep timer"
                stateDescription = when (timer) {
                    SleepTimer.Off -> "Off"
                    is SleepTimer.Minutes -> "${timer.minutes} minutes, ${spokenDuration(
                        timer.remainingSeconds.toDouble()
                    )} left"
                    SleepTimer.EndOfEpisode -> "End of episode"
                }
            }
        ) {
            Icon(Icons.Filled.Bedtime, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(sleepTimerLabel(timer), Modifier.padding(start = 6.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Off") }, onClick = {
                open = false
                onSelect(SleepTimer.Off)
            })
            PlayerViewModel.SleepPresets.forEach { minutes ->
                DropdownMenuItem(text = { Text("$minutes minutes") }, onClick = {
                    open = false
                    onSelect(
                        SleepTimer.Minutes(
                            minutes,
                            minutes * 60
                        )
                    )
                })
            }
            DropdownMenuItem(text = { Text("End of episode") }, onClick = {
                open = false
                onSelect(SleepTimer.EndOfEpisode)
            })
        }
    }
}

/** iOS `SkipOverrideBanner`: offered right after an ad skip; tapping plays the skipped ad once more. */
@Composable
private fun SkippedAdBanner(seconds: Double, onReplay: () -> Unit) {
    TextButton(
        onClick = onReplay,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("playback.skippedAdBanner").semantics {
            contentDescription = "Skipped segment, ${spokenDuration(seconds)}. Double tap to play it."
        }
    ) {
        Text("Skipped ~${seconds.roundToInt()}s — tap to play")
    }
}
