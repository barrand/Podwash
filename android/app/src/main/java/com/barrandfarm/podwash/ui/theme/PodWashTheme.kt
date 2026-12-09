package com.barrandfarm.podwash.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * PodWash brand tokens (ADR-019), after GitHub's dark high contrast theme.
 * Primary, Surface and OnSurface mirror iOS `BrandTheme`.
 * Dark appearance only; there is no light palette.
 */
object BrandColors {
    const val DISPLAY_NAME = "PodWash"

    val Primary = Color(0xFF71B7FF)
    val Surface = Color(0xFF0A0C10)

    /** The blue is too light for white text, so labels on primary use surface ink. */
    val OnPrimary = Surface
    val OnSurface = Color(0xFFF0F3F6)

    val SurfaceContainer = Color(0xFF161B22)
    val SurfaceContainerHigh = Color(0xFF1F242C)
    val SurfaceContainerHighest = Color(0xFF272B33)
    val OnSurfaceVariant = Color(0xFFBDC4CC)
    val Outline = Color(0xFF7A828E)
    val Warning = Color(0xFFFE9A2D)
    val Error = Color(0xFFFF6A69)
    val OnError = Surface
}

/** Seek-bar and transcript paint (ADR-023/030). */
object TimelineColors {
    val Content = Color(0xFF26CD4D)
    val AdBand = Color(0xFFFE9A2D)
    val MuteMarker = BrandColors.Error
    val Track = Color(0xFF484F58)
}

private val PodWashColors = darkColorScheme(
    primary = BrandColors.Primary,
    onPrimary = BrandColors.OnPrimary,
    primaryContainer = Color(0xFF0C2D6B),
    onPrimaryContainer = Color(0xFFCAE8FF),
    // Material paints tabs, segmented buttons and progress tracks from the secondary roles.
    secondary = BrandColors.Primary,
    onSecondary = BrandColors.OnPrimary,
    secondaryContainer = Color(0xFF2C4057),
    onSecondaryContainer = Color(0xFFCAE8FF),
    tertiary = BrandColors.Primary,
    onTertiary = BrandColors.OnPrimary,
    background = BrandColors.Surface,
    onBackground = BrandColors.OnSurface,
    surface = BrandColors.Surface,
    onSurface = BrandColors.OnSurface,
    surfaceVariant = BrandColors.SurfaceContainerHigh,
    onSurfaceVariant = BrandColors.OnSurfaceVariant,
    surfaceContainerLowest = Color(0xFF010409),
    surfaceContainerLow = Color(0xFF0F1218),
    surfaceContainer = BrandColors.SurfaceContainer,
    surfaceContainerHigh = BrandColors.SurfaceContainerHigh,
    surfaceContainerHighest = BrandColors.SurfaceContainerHighest,
    // Snackbars (Undo) invert the surface.
    inverseSurface = BrandColors.OnSurface,
    inverseOnSurface = BrandColors.Surface,
    inversePrimary = Color(0xFF0349B4),
    outline = BrandColors.Outline,
    outlineVariant = BrandColors.Outline,
    error = BrandColors.Error,
    onError = BrandColors.OnError,
    errorContainer = Color(0xFF67060C),
    onErrorContainer = Color(0xFFFFDEDB)
)

@Composable
fun PodWashTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = PodWashColors, content = content)
}
