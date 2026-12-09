package com.barrandfarm.podwash.ui.transcript

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VerticalAlignBottom
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.components.EmptyState
import com.barrandfarm.podwash.ui.components.LoadingState
import com.barrandfarm.podwash.ui.components.followMode
import com.barrandfarm.podwash.ui.components.formatClock
import com.barrandfarm.podwash.ui.data.WordKind
import com.barrandfarm.podwash.ui.theme.BrandColors
import com.barrandfarm.podwash.ui.theme.TimelineColors

@Composable
fun TranscriptScreen(
    state: TranscriptUiState,
    onUserScroll: () -> Unit,
    onFollow: () -> Unit,
    modifier: Modifier = Modifier
) {
    when (state) {
        TranscriptUiState.Loading -> LoadingState("Loading transcript", modifier)
        TranscriptUiState.Unavailable -> EmptyState(
            "No transcript yet",
            "A transcript appears after PodWash prepares this episode.",
            modifier = modifier.testTag("transcriptUnavailable")
        )
        is TranscriptUiState.Ready -> ReadyTranscript(state, onUserScroll, onFollow, modifier)
    }
}

@Composable
private fun ReadyTranscript(
    state: TranscriptUiState.Ready,
    onUserScroll: () -> Unit,
    onFollow: () -> Unit,
    modifier: Modifier
) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = state.activeBlockIndex)
    val userScroll = rememberUpdatedState(onUserScroll)
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) userScroll.value() }
    }
    LaunchedEffect(state.activeBlockIndex, state.isFollowing) {
        if (state.isFollowing) listState.animateScrollToItem(state.activeBlockIndex)
    }
    Box(
        modifier.fillMaxSize().testTag("transcript.view").semantics {
            followMode =
                if (state.isFollowing) "on" else "off"
        }
    ) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("transcriptList")) {
            items(state.blocks, key = { it.index }) { block ->
                TranscriptBlockView(block, state.activeWordIndex, state.positionSeconds)
            }
        }
        if (!state.isFollowing) {
            ExtendedFloatingActionButton(
                onClick = onFollow,
                icon = { Icon(Icons.Filled.VerticalAlignBottom, contentDescription = null) },
                text = { Text("Follow") },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).testTag("transcript.snapToFollow")
                    .semantics { contentDescription = "Follow transcript" }
            )
        }
    }
}

@Composable
private fun TranscriptBlockView(block: TranscriptBlock, activeWordIndex: Int, position: Double) {
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = TimelineColors.MuteMarker
    val ad = TimelineColors.AdBand
    val text = buildAnnotatedString {
        block.words.forEachIndexed { i, word ->
            val global = block.firstWordIndex + i
            val color = when {
                word.kind == WordKind.Muted -> muted
                word.kind == WordKind.SkippedAd -> ad
                word.end <= position -> onSurface.copy(alpha = 0.6f)
                else -> onSurface
            }
            val style = SpanStyle(
                color = color,
                background = if (global ==
                    activeWordIndex
                ) {
                    BrandColors.Primary.copy(alpha = 0.25f)
                } else {
                    Color.Unspecified
                },
                textDecoration = if (word.kind == WordKind.SkippedAd) TextDecoration.LineThrough else null
            )
            withStyle(style) { append(word.text) }
            if (i < block.words.lastIndex) append(' ')
        }
    }
    val counts = block.words.groupingBy { it.kind }.eachCount()
    val description = buildString {
        append(block.words.joinToString(" ") { it.text })
        val m = counts[WordKind.Muted] ?: 0
        val a = counts[WordKind.SkippedAd] ?: 0
        if (m > 0) append(". $m muted ${if (m == 1) "word" else "words"}")
        if (a > 0) append(". $a words in a skipped ad")
    }
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("transcriptBlock_${block.index}")) {
        Text(
            formatClock(block.start),
            style = MaterialTheme.typography.labelMedium,
            color = onSurface.copy(alpha = 0.6f)
        )
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.semantics {
                contentDescription =
                    description
            }
        )
    }
}
