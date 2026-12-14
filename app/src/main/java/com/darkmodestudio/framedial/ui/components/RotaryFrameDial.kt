package com.darkmodestudio.framedial.ui.components

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.darkmodestudio.framedial.ui.theme.NeuColors
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun NeumorphicDial(
    title: String,
    valueText: String,
    degreesPerStep: Float,
    accentColor: Color,
    onStepDelta: (Int) -> Unit,
    onDragFinished: () -> Unit = {},
    modifier: Modifier = Modifier,
    dialSize: Dp = 148.dp
) {
    val haptic = LocalHapticFeedback.current
    val currentOnStepDelta by rememberUpdatedState(onStepDelta)
    val currentOnDragFinished by rememberUpdatedState(onDragFinished)
    var visualAngleDeg by remember { mutableFloatStateOf(0f) }
    var pendingDeg by remember { mutableFloatStateOf(0f) }
    var lastTouchAngle by remember { mutableStateOf<Float?>(null) }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(dialSize)
                .pointerInput(degreesPerStep) {
                    val center = Offset(size.width / 2f, size.height / 2f)
                    detectDragGestures(
                        onDragStart = { offset ->
                            lastTouchAngle = atan2(offset.y - center.y, offset.x - center.x)
                        },
                        onDragEnd = {
                            lastTouchAngle = null
                            pendingDeg = 0f
                            currentOnDragFinished()
                        },
                        onDragCancel = {
                            lastTouchAngle = null
                            pendingDeg = 0f
                            currentOnDragFinished()
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            val newAngle = atan2(change.position.y - center.y, change.position.x - center.x)
                            val prevAngle = lastTouchAngle ?: newAngle
                            var deltaRad = newAngle - prevAngle
                            if (deltaRad > PI) deltaRad -= (2 * PI).toFloat()
                            if (deltaRad < -PI) deltaRad += (2 * PI).toFloat()

                            val deltaDeg = Math.toDegrees(deltaRad.toDouble()).toFloat()
                            visualAngleDeg += deltaDeg
                            pendingDeg += deltaDeg

                            val steps = (pendingDeg / degreesPerStep).toInt()
                            if (steps != 0) {
                                pendingDeg -= steps * degreesPerStep
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                currentOnStepDelta(steps)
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

                // Outer neumorphic dot ring (matching reference knob)
                val dotCount = 16
                val dotRingRadius = radius - 5.dp.toPx()
                for (i in 0 until dotCount) {
                    val a = Math.toRadians((i * (360.0 / dotCount)) - 90.0)
                    val dotPos = Offset(
                        center.x + dotRingRadius * cos(a).toFloat(),
                        center.y + dotRingRadius * sin(a).toFloat()
                    )
                    val isTop = i == 0
                    drawCircle(
                        color = if (isTop) accentColor else NeuColors.TextMuted.copy(alpha = 0.45f),
                        radius = if (isTop) 3.dp.toPx() else 2.dp.toPx(),
                        center = dotPos
                    )
                }

                // Raised neumorphic knob disk with dual light/dark shadows
                val knobRadius = radius - 16.dp.toPx()
                val shadowOffset = 6.dp.toPx()
                val shadowBlur = 11.dp.toPx()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    drawIntoCanvas { canvas ->
                        val lightPaint = Paint().apply {
                            asFrameworkPaint().apply {
                                isAntiAlias = true
                                color = NeuColors.Surface.toArgb()
                                setShadowLayer(shadowBlur, -shadowOffset, -shadowOffset, NeuColors.LightShadow.toArgb())
                            }
                        }
                        canvas.drawCircle(center, knobRadius, lightPaint)

                        val darkPaint = Paint().apply {
                            asFrameworkPaint().apply {
                                isAntiAlias = true
                                color = NeuColors.Surface.toArgb()
                                setShadowLayer(shadowBlur, shadowOffset, shadowOffset, NeuColors.DarkShadow.toArgb())
                            }
                        }
                        canvas.drawCircle(center, knobRadius, darkPaint)
                    }
                } else {
                    drawCircle(
                        color = NeuColors.DarkShadow.copy(alpha = 0.45f),
                        radius = knobRadius,
                        center = center + Offset(shadowOffset * 0.5f, shadowOffset * 0.5f)
                    )
                    drawCircle(color = NeuColors.Surface, radius = knobRadius, center = center)
                    drawCircle(
                        color = NeuColors.LightShadow.copy(alpha = 0.7f),
                        radius = knobRadius,
                        center = center,
                        style = Stroke(width = 1.dp.toPx())
                    )
                }

                // Rotating pill indicator notch
                val angleRad = Math.toRadians((visualAngleDeg - 90f).toDouble())
                val rOuter = knobRadius - 8.dp.toPx()
                val rInner = knobRadius - 17.dp.toPx()
                drawLine(
                    color = accentColor,
                    start = Offset(center.x + rInner * cos(angleRad).toFloat(), center.y + rInner * sin(angleRad).toFloat()),
                    end = Offset(center.x + rOuter * cos(angleRad).toFloat(), center.y + rOuter * sin(angleRad).toFloat()),
                    strokeWidth = 3.5.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = valueText,
                    color = NeuColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = title,
            color = NeuColors.TextMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp
        )
    }
}
