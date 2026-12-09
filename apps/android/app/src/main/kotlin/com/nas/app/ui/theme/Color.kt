package com.nas.app.ui.theme

import androidx.compose.ui.graphics.Color
import com.nas.protocol.NasTokens

// Porcelain & Cobalt Design System — Source of Truth: apps/site
val GraphiteDeep = Color(NasTokens.BG_DEEP)
val GraphitePrimary = Color(NasTokens.BG_PRIMARY)
val GraphiteSecondary = Color(NasTokens.BG_SECONDARY)
val GraphiteElevated = Color(NasTokens.BG_ELEVATED)

val BorderSubtle = Color(NasTokens.BORDER_SUBTLE)
val BorderStrong = Color(NasTokens.BORDER_STRONG)

val TextPrimary = Color(NasTokens.TEXT_PRIMARY)
val TextSecondary = Color(NasTokens.TEXT_SECONDARY)

val SageAccent = Color(NasTokens.SAGE_ACCENT)
val SageHover = Color(NasTokens.SAGE_HOVER)
val SageActive = Color(NasTokens.SAGE_ACTIVE)
val SageSubtle = Color(NasTokens.SAGE_SUBTLE)
val SageBorder = Color(NasTokens.SAGE_BORDER)

// Semantic tokens bound to Porcelain & Cobalt
val DarkBackground = GraphitePrimary
val DarkSurface = GraphiteSecondary
val DarkSurfaceVariant = GraphiteElevated

val Primary = SageAccent
val PrimaryVariant = SageActive
val Secondary = SageAccent
val Warning = Color(0xFFEAB308)
val ErrorColor = Color(0xFFEF4444)
