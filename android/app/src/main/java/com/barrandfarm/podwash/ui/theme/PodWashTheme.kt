package com.barrandfarm.podwash.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * PodWash brand tokens (ADR-019). Values mirror iOS `BrandTheme` sRGB components.
 * Dark appearance only; there is no light palette.
 */
object BrandColors {
    const val DISPLAY_NAME = "PodWash"

    val Primary = Color(red = 0.165f, green = 0.616f, blue = 0.561f) // #2A9D8F
    val Accent = Color(red = 0.914f, green = 0.769f, blue = 0.416f) // #E9C46A
    val Surface = Color(red = 0.059f, green = 0.078f, blue = 0.098f) // #0F1419

    /** The teal is too light for white text, so labels on primary use surface ink. */
    val OnPrimary = Surface
    val OnSurface = Color(red = 0.910f, green = 0.918f, blue = 0.929f) // #E8EAED

    val SurfaceContainer = Color(0xFF182027)
    val SurfaceContainerHigh = Color(0xFF212A32)
    val SurfaceContainerHighest = Color(0xFF2B353E)
    val OnSurfaceVariant = Color(0xFFB4BCC4)
    val Outline = Color(0xFF6B757E)
    val Error = Color(0xFFF2B8B5)
    val OnError = Color(0xFF601410)
}

/** Seek-bar paint (ADR-023/030). Independent of brand tokens. */
object TimelineColors {
    val Content = Color(0xFF4CAF50)
    val AdBand = Color(0xFFFFC107)
    val MuteMarker = Color(0xFFE53935)
    val Track = Color(0xFF3A444D)
}

private val PodWashColors = darkColorScheme(
    primary = BrandColors.Primary,
    onPrimary = BrandColors.OnPrimary,
    primaryContainer = Color(0xFF0E4F47),
    onPrimaryContainer = Color(0xFFB7F0E6),
    secondary = BrandColors.Accent,
    onSecondary = BrandColors.Surface,
    secondaryContainer = Color(0xFF4F3F10),
    onSecondaryContainer = Color(0xFFFFE6A6),
    tertiary = BrandColors.Accent,
    onTertiary = BrandColors.Surface,
    background = BrandColors.Surface,
    onBackground = BrandColors.OnSurface,
    surface = BrandColors.Surface,
    onSurface = BrandColors.OnSurface,
    surfaceVariant = BrandColors.SurfaceContainerHigh,
    onSurfaceVariant = BrandColors.OnSurfaceVariant,
    surfaceContainerLowest = Color(0xFF0A0E12),
    surfaceContainerLow = Color(0xFF141B21),
    surfaceContainer = BrandColors.SurfaceContainer,
    surfaceContainerHigh = BrandColors.SurfaceContainerHigh,
    surfaceContainerHighest = BrandColors.SurfaceContainerHighest,
    outline = BrandColors.Outline,
    outlineVariant = Color(0xFF3A444D),
    error = BrandColors.Error,
    onError = BrandColors.OnError,
)

@Composable
fun PodWashTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = PodWashColors, content = content)
}
