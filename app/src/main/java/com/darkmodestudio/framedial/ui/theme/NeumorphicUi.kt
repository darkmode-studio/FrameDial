package com.darkmodestudio.framedial.ui.theme

import android.os.Build
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object NeuColors {
    val Background = Color(0xFFEAEEF3)
    val Surface = Color(0xFFEDF1F6)
    val LightShadow = Color(0xFFFFFFFF)
    val DarkShadow = Color(0xFFC3CCD9)
    val AccentBlue = Color(0xFF6B9BF2)
    val AccentAmber = Color(0xFFF59E0B)
    val TextPrimary = Color(0xFF4B5563)
    val TextMuted = Color(0xFF8A94A6)
    val TrackInset = Color(0xFFDCE2EC)
}

fun Modifier.neumorphic(
    cornerRadius: Dp = 18.dp,
    elevation: Dp = 6.dp,
    surfaceColor: Color = NeuColors.Surface
): Modifier = this.drawBehind {
    val radiusPx = cornerRadius.toPx()
    val offsetPx = elevation.toPx()
    val blurPx = offsetPx * 1.8f

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        drawIntoCanvas { canvas ->
            val lightPaint = Paint().apply {
                asFrameworkPaint().apply {
                    isAntiAlias = true
                    color = surfaceColor.toArgb()
                    setShadowLayer(blurPx, -offsetPx, -offsetPx, NeuColors.LightShadow.toArgb())
                }
            }
            canvas.drawRoundRect(0f, 0f, size.width, size.height, radiusPx, radiusPx, lightPaint)

            val darkPaint = Paint().apply {
                asFrameworkPaint().apply {
                    isAntiAlias = true
                    color = surfaceColor.toArgb()
                    setShadowLayer(blurPx, offsetPx, offsetPx, NeuColors.DarkShadow.toArgb())
                }
            }
            canvas.drawRoundRect(0f, 0f, size.width, size.height, radiusPx, radiusPx, darkPaint)
        }
    } else {
        drawRoundRect(
            color = NeuColors.DarkShadow.copy(alpha = 0.45f),
            topLeft = Offset(offsetPx * 0.5f, offsetPx * 0.5f),
            size = size,
            cornerRadius = CornerRadius(radiusPx, radiusPx)
        )
        drawRoundRect(
            color = surfaceColor,
            size = size,
            cornerRadius = CornerRadius(radiusPx, radiusPx)
        )
        drawRoundRect(
            color = NeuColors.LightShadow.copy(alpha = 0.7f),
            size = size,
            cornerRadius = CornerRadius(radiusPx, radiusPx),
            style = Stroke(width = 1.dp.toPx())
        )
    }
}
