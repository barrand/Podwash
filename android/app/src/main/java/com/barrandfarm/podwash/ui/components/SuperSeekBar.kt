package com.barrandfarm.podwash.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.TimeSpan
import com.barrandfarm.podwash.ui.theme.BrandColors
import com.barrandfarm.podwash.ui.theme.TimelineColors
import java.util.Locale

/** A span normalized to 0..1 of the episode duration. */
data class Band(val start: Float, val end: Float)

/** Pure seek-bar math (ADR-023, ADR-030). */
object SuperSeekBarModel {
    fun bands(spans: List<TimeSpan>, duration: Double): List<Band> {
        if (!(duration > 0)) return emptyList()
        return spans.filter { it.end > it.start }.map {
            Band((it.start / duration).coerceIn(0.0, 1.0).toFloat(), (it.end / duration).coerceIn(0.0, 1.0).toFloat())
        }.filter { it.end > it.start }
    }

    fun playhead(position: Double, duration: Double): Float =
        if (!(duration > 0)) 0f else (position / duration).coerceIn(0.0, 1.0).toFloat()

    /** Complete-bar machine value: `adBands:N,s-e,…,muteMarkers:M`. */
    fun completeValue(adBands: List<Band>, muteCount: Int): String = buildString {
        append("adBands:").append(adBands.size)
        adBands.forEach { append(String.format(Locale.US, ",%.4f-%.4f", it.start, it.end)) }
        append(",muteMarkers:").append(muteCount)
    }

    /** Spoken summary for TalkBack. */
    fun spokenMarkers(adCount: Int, muteCount: Int): String {
        val ads = "$adCount skipped ad ${if (adCount == 1) "region" else "regions"}"
        val mutes = "$muteCount muted ${if (muteCount == 1) "word" else "words"}"
        return "$ads, $mutes"
    }
}

/**
 * Super seek bar: green content track with yellow ad bands and red mute
 * markers once analysis is complete; colorless while in flight or off.
 * Seeks on tap and at drag end; the whole 48dp-tall box takes the touch.
 */
@Composable
fun SuperSeekBar(
    position: Double,
    duration: Double,
    analysis: AnalysisChrome,
    muteSpans: List<TimeSpan>,
    adSpans: List<TimeSpan>,
    onSeek: (Double) -> Unit,
    modifier: Modifier = Modifier,
    barHeight: Dp = 8.dp,
    enabled: Boolean = true,
    testTag: String = "superSeekBar"
) {
    val complete = analysis == AnalysisChrome.Complete
    val ads = if (complete) SuperSeekBarModel.bands(adSpans, duration) else emptyList()
    val mutes = if (complete) SuperSeekBarModel.bands(muteSpans, duration) else emptyList()
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val currentOnSeek by rememberUpdatedState(onSeek)
    val currentDuration by rememberUpdatedState(duration)
    val shown = dragFraction ?: SuperSeekBarModel.playhead(position, duration)
    val state = buildString {
        append("${formatClock(position)} of ${formatClock(duration)}")
        if (complete) append(". ").append(SuperSeekBarModel.spokenMarkers(ads.size, mutes.size))
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag(testTag)
            .semantics {
                contentDescription = "Playback position"
                stateDescription = state
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
                if (complete) seekBarMarkers = SuperSeekBarModel.completeValue(ads, mutes.size)
                if (enabled && duration > 0) {
                    setProgress { target ->
                        onSeek(target.coerceIn(0f, 1f) * duration)
                        true
                    }
                }
            }
            .then(
                if (enabled && duration > 0) {
                    Modifier.pointerInput(Unit) {
                        // One detector for tap and scrub: the playhead follows the finger from
                        // touch-down and the seek lands on release (iOS SuperSeekBarView). Keyed on
                        // Unit with updated state so a recomposition mid-drag (the position ticks
                        // every second) never restarts the gesture.
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            fun fraction(x: Float) = (x / size.width).coerceIn(0f, 1f)
                            var last = fraction(down.position.x)
                            dragFraction = last
                            down.consume()
                            try {
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) {
                                        change.consume()
                                        currentOnSeek(last * currentDuration)
                                        break
                                    }
                                    last = fraction(change.position.x)
                                    dragFraction = last
                                    change.consume()
                                }
                            } finally {
                                dragFraction = null
                            }
                        }
                    }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxWidth().height(barHeight + 8.dp)) {
            val barPx = barHeight.toPx()
            val top = (size.height - barPx) / 2
            val radius = CornerRadius(barPx / 2, barPx / 2)
            val minWidth = 2.dp.toPx()
            drawRoundRect(
                color = if (complete) TimelineColors.Content.copy(alpha = 0.55f) else TimelineColors.Track,
                topLeft = Offset(0f, top),
                size = Size(size.width, barPx),
                cornerRadius = radius
            )
            ads.forEach { band ->
                drawRect(
                    TimelineColors.AdBand.copy(alpha = 0.85f),
                    topLeft = Offset(band.start * size.width, top),
                    size = Size(maxOf(minWidth, (band.end - band.start) * size.width), barPx)
                )
            }
            mutes.forEach { band ->
                drawRect(
                    TimelineColors.MuteMarker.copy(alpha = 0.85f),
                    topLeft = Offset(band.start * size.width, top),
                    size = Size(maxOf(minWidth, (band.end - band.start) * size.width), barPx)
                )
            }
            val x = shown * size.width
            val head = 3.dp.toPx()
            drawRoundRect(
                BrandColors.Primary,
                topLeft = Offset((x - head / 2).coerceIn(0f, size.width - head), 0f),
                size = Size(head, size.height),
                cornerRadius = CornerRadius(head / 2, head / 2)
            )
        }
    }
}
