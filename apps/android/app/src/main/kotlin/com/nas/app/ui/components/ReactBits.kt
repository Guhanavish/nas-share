package com.nas.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
            else -> Color(0xFFC4BBA6)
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
