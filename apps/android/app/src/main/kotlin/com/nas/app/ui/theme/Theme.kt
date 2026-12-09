package com.nas.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val GraphiteSageColorScheme = lightColorScheme(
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
    onError = Color.White,
    errorContainer = Color(0xFFFDECEC),
    onErrorContainer = Color(0xFF7F1D1D),
)

@Composable
fun NasAppTheme(isTv: Boolean = false, content: @Composable () -> Unit) {
    // Graphite & Sage everywhere; per-screen type uses bodySp(isTv)/titleSp(isTv)
    // for 10-foot legibility + 5% overscan padding handled in posture.
    MaterialTheme(
        colorScheme = GraphiteSageColorScheme,
        content = content
    )
}
