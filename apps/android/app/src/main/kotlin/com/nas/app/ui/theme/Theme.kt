package com.nas.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val DarkColorScheme = darkColorScheme(
    primary = Primary,
    onPrimary = GraphitePrimary,
    primaryContainer = GraphiteElevated,
    onPrimaryContainer = SageAccent,
    secondary = Secondary,
    onSecondary = GraphitePrimary,
    secondaryContainer = GraphiteElevated,
    onSecondaryContainer = SageHover,
    tertiary = SageHover,
    onTertiary = GraphitePrimary,
    tertiaryContainer = GraphiteElevated,
    onTertiaryContainer = SageAccent,
    background = DarkBackground,
    onBackground = TextPrimary,
    surface = DarkSurface,
    onSurface = TextPrimary,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = TextSecondary,
    outline = BorderSubtle,
    outlineVariant = BorderStrong,
    error = ErrorColor,
    onError = TextPrimary
)

@Composable
fun NasAppTheme(isTv: Boolean = false, content: @Composable () -> Unit) {
    // Same dark palette everywhere; per-screen type uses bodySp(isTv)/titleSp(isTv)
    // for 10-foot legibility + 5% overscan padding handled in posture.
    MaterialTheme(
        colorScheme = DarkColorScheme,
        content = content
    )
}
