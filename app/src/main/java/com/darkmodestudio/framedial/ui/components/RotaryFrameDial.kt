package com.darkmodestudio.framedial.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
fun RotaryFrameDial(
    currentFrame: Int,
    totalFrames: Int,
    fps: Float,
    normalizedScores: List<Float>,
    onFrameChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    dialSize: Dp = 216.dp,
    degreesPerFrame: Float = 12f
) {
    val haptic = LocalHapticFeedback.current
    var accumulatedDegrees by remember { mutableFloatStateOf(currentFrame * degreesPerFrame) }
    var lastTouchAngle by remember { mutableStateOf<Float?>(null) }

    val expectedDegrees = currentFrame * degreesPerFrame
    if (lastTouchAngle == null && kotlin.math.abs(accumulatedDegrees - expectedDegrees) > degreesPerFrame) {
        accumulatedDegrees = expectedDegrees
    }

    Box(
        modifier = modifier
            .size(dialSize)
            .pointerInput(totalFrames, degreesPerFrame) {
                val center = Offset(size.width / 2f, size.height / 2f)
                detectDragGestures(
                    onDragStart = { offset -> lastTouchAngle = atan2(offset.y - center.y, offset.x - center.x) },
                    onDragEnd = { lastTouchAngle = null },
                    onDragCancel = { lastTouchAngle = null },
                    onDrag = { change, _ ->
                        change.consume()
                        val newAngle = atan2(change.position.y - center.y, change.position.x - center.x)
                        val prevAngle = lastTouchAngle ?: newAngle
                        var deltaRad = newAngle - prevAngle
                        if (deltaRad > PI) deltaRad -= (2 * PI).toFloat()
                        if (deltaRad < -PI) deltaRad += (2 * PI).toFloat()

                        val deltaDeg = Math.toDegrees(deltaRad.toDouble()).toFloat()
                        val maxDeg = (totalFrames - 1).coerceAtLeast(0) * degreesPerFrame
                        accumulatedDegrees = (accumulatedDegrees + deltaDeg).coerceIn(0f, maxDeg)

                        val targetFrame = (accumulatedDegrees / degreesPerFrame).roundToInt().coerceIn(0, (totalFrames - 1).coerceAtLeast(0))
                        if (targetFrame != currentFrame) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onFrameChanged(targetFrame)
                        }
                        lastTouchAngle = newAngle
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val radius = size.minDimension / 2f
            val center = Offset(size.width / 2f, size.height / 2f)
            val tickCount = 60
            val dialRotationDeg = accumulatedDegrees % 360f

            for (i in 0 until tickCount) {
                val angleRad = Math.toRadians((i * (360.0 / tickCount)) - 90.0)
                val frameOffset = i - (tickCount / 2)
                val sampleIdx = (currentFrame + frameOffset).coerceIn(0, normalizedScores.lastIndex.coerceAtLeast(0))
                val score = normalizedScores.getOrElse(sampleIdx) { 0f }
                val isCenter = i == 0
                val tickLen = if (isCenter) 14.dp.toPx() else (5.dp.toPx() + score * 7.dp.toPx())
                val tickColor = when {
                    isCenter -> Color(0xFF4CC9F0)
                    score >= 0.75f -> Color(0xFFFFBE3C)
                    else -> Color(0xFF5A6270).copy(alpha = 0.45f + score * 0.45f)
                }
                val rOuter = radius - 4.dp.toPx()
                val rInner = rOuter - tickLen
                drawLine(
                    color = tickColor,
                    start = Offset(center.x + rInner * cos(angleRad).toFloat(), center.y + rInner * sin(angleRad).toFloat()),
                    end = Offset(center.x + rOuter * cos(angleRad).toFloat(), center.y + rOuter * sin(angleRad).toFloat()),
                    strokeWidth = if (isCenter) 3.dp.toPx() else 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            val bodyRadius = radius - 24.dp.toPx()
            drawCircle(color = Color(0xFF1E222A), radius = bodyRadius, center = center)
            drawCircle(color = Color(0xFF343B48), radius = bodyRadius, center = center, style = Stroke(width = 1.5.dp.toPx()))
            val knobAngle = Math.toRadians((dialRotationDeg - 90f).toDouble())
            val knobDist = bodyRadius - 16.dp.toPx()
            drawCircle(
                color = Color(0xFF4CC9F0),
                radius = 5.dp.toPx(),
                center = Offset(center.x + knobDist * cos(knobAngle).toFloat(), center.y + knobDist * sin(knobAngle).toFloat())
            )
        }

        val seconds = if (fps > 0f) currentFrame / fps else 0f
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("F$currentFrame", color = Color(0xFFF0F4F8), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
            Text(String.format("%.2fs", seconds), color = Color(0xFF9AA4B2), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}
