package com.nas.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.nas.app.ui.theme.SageAccent
import kotlinx.coroutines.delay

private const val GLYPHS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

/**
 * Glyphs scramble until the real text resolves. Compose equivalent of the
 * ReactBits DecryptedText effect used on the web apps.
 */
@Composable
fun DecryptedText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    durationMs: Long = 800,
) {
    val inspection = LocalInspectionMode.current
    var display by remember(text, inspection) { mutableStateOf(if (inspection) text else "") }

    LaunchedEffect(text, inspection) {
        if (inspection) return@LaunchedEffect
        val started = System.currentTimeMillis()
        while (true) {
            val progress = ((System.currentTimeMillis() - started).toFloat() / durationMs).coerceIn(0f, 1f)
            val revealed = (text.length * progress).toInt()
            display = text.mapIndexed { index, char ->
                when {
                    index < revealed || char == ' ' || char == '-' -> char
                    else -> GLYPHS.random()
                }
            }.joinToString("")
            if (progress >= 1f) break
            delay(50)
        }
        display = text
    }

    Text(text = display, style = style, modifier = modifier)
}

enum class MarkStatus { Idle, Running, Done, Error }

/**
 * Idle ring -> progress arc -> check / cross.
 * Compose equivalent of the ReactBits StatusMark used on the web apps.
 */
@Composable
fun StatusMark(
    status: MarkStatus,
    modifier: Modifier = Modifier,
    size: Int = 18,
    color: Color = SageAccent,
) {
    val arcRotation by animateFloatAsState(
        targetValue = if (status == MarkStatus.Running) 360f else 0f,
        animationSpec = if (status == MarkStatus.Running) {
            androidx.compose.animation.core.infiniteRepeatable(
                animation = tween(1100),
                repeatMode = androidx.compose.animation.core.RepeatMode.Restart,
            )
        } else {
            tween(200)
        },
        label = "status-arc",
    )

    Canvas(
        modifier = modifier
            .size(size.dp)
            .semantics { contentDescription = "Status: ${status.name}" }
    ) {
        val stroke = 2.dp.toPx()
        val radius = (this.size.minDimension - stroke) / 2
        val center = Offset(this.size.width / 2, this.size.height / 2)
        val ringColor = when (status) {
            MarkStatus.Error -> Color(0xFFEF4444)
            MarkStatus.Done -> color
            else -> Color(0xFF414741)
        }

        drawCircle(
            color = ringColor.copy(alpha = 0.5f),
            radius = radius,
            center = center,
            style = Stroke(width = stroke),
        )

        when (status) {
            MarkStatus.Running -> rotate(arcRotation, center) {
                drawArc(
                    color = color,
                    startAngle = 0f,
                    sweepAngle = 120f,
                    useCenter = false,
                    topLeft = Offset(center.x - radius, center.y - radius),
                    size = Size(radius * 2, radius * 2),
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            MarkStatus.Done -> {
                val w = this.size.width
                drawLine(color, Offset(w * 0.28f, w * 0.52f), Offset(w * 0.44f, w * 0.68f), stroke, StrokeCap.Round)
                drawLine(color, Offset(w * 0.44f, w * 0.68f), Offset(w * 0.74f, w * 0.34f), stroke, StrokeCap.Round)
            }
            MarkStatus.Error -> {
                val w = this.size.width
                drawLine(ringColor, Offset(w * 0.34f, w * 0.34f), Offset(w * 0.66f, w * 0.66f), stroke, StrokeCap.Round)
                drawLine(ringColor, Offset(w * 0.66f, w * 0.34f), Offset(w * 0.34f, w * 0.66f), stroke, StrokeCap.Round)
            }
            MarkStatus.Idle -> Unit
        }
    }
}

/** A light sheen that sweeps across the text. */
@Composable
fun ShinyText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = SageAccent,
) {
    // 20 fps is plenty for a sheen and cuts recompositions by ~3x.
    val progress by produceState(-0.5f) {
        val started = System.currentTimeMillis()
        while (true) {
            value = ((System.currentTimeMillis() - started) % 2600L) / 2600f * 2f - 0.5f
            delay(50)
        }
    }
    val base = MaterialTheme.colorScheme.onSurface
    val brush = Brush.linearGradient(
        colors = listOf(
            lerp(base, color, 0.25f),
            color,
            lerp(base, color, 0.25f),
        ),
        start = Offset(progress * 900f, 0f),
        end = Offset(progress * 900f + 320f, 0f),
    )
    Text(text = text, style = style.copy(brush = brush), modifier = modifier)
}

/** Lattice wave plus a live elapsed timer. */
@Composable
fun LatticeLoader(
    label: String = "Working",
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "lattice")
    val elapsed by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing)),
        label = "lattice-wave",
    )
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        // One Canvas instead of 15 composables: the alpha wave is a draw-phase read.
        Canvas(Modifier.size(width = 132.dp, height = 6.dp)) {
            val cell = 6.dp.toPx()
            val gap = 3.dp.toPx()
            repeat(15) { index ->
                val phase = ((index % 5 + index / 5) / 8f + elapsed) % 1f
                val alpha = 0.15f + 0.75f * kotlin.math.sin(phase * kotlin.math.PI.toFloat()).coerceIn(0f, 1f)
                drawRoundRect(
                    color = SageAccent.copy(alpha = alpha),
                    topLeft = Offset(index * (cell + gap), 0f),
                    size = Size(cell, cell),
                    cornerRadius = CornerRadius(1.dp.toPx()),
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(label, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), fontSize = 12.sp)
    }
}

/** Cycles phrases with a vertical flip. */
@Composable
fun RotatingText(
    items: List<String>,
    style: TextStyle,
    modifier: Modifier = Modifier,
    intervalMs: Long = 2600,
) {
    var index by remember { mutableStateOf(0) }
    LaunchedEffect(items) {
        while (items.size > 1) {
            delay(intervalMs)
            index = (index + 1) % items.size
        }
    }
    AnimatedContent(
        targetState = index,
        transitionSpec = {
            (slideInVertically { it } + fadeIn()) togetherWith (slideOutVertically { -it } + fadeOut())
        },
        label = "rotating-text",
        modifier = modifier,
    ) { current ->
        Text(items[current], style = style)
    }
}

/** Card lit by a soft spotlight that follows the finger or pointer. */
@Composable
fun SpotlightCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var pointer by remember { mutableStateOf(Offset.Unspecified) }
    Box(
        modifier = modifier
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.firstOrNull()?.let { pointer = it.position }
                    }
                }
            }
    ) {
        content()
        if (pointer != Offset.Unspecified) {
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(SageAccent.copy(alpha = 0.16f), Color.Transparent),
                        center = pointer,
                        radius = size.minDimension * 0.9f,
                    )
                )
            }
        }
    }
}
