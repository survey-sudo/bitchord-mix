package com.music.bitchord.ui.screens

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [drawMoving] must keep Skia from caching the mask, and must not be visible. */
class MovingEmblemTest {
    // A 280dp card at the phone's 406dpi, and its heart.
    private val card = Size(710f, 947f)
    private val side = 587f
    private val stroke = Stroke(width = 6.34f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    private val heart = Path().apply {
        fun x(f: Float) = 61f + side * f
        fun y(f: Float) = 57f + side * f
        moveTo(x(0.5f), y(0.92f))
        lineTo(x(0.11f), y(0.47f))
        arcTo(Rect(x(0.04f), y(0.06f), x(0.52f), y(0.54f)), 135f, 195f, false)
        arcTo(Rect(x(0.48f), y(0.06f), x(0.96f), y(0.54f)), 210f, 195f, false)
        close()
    }

    private fun render(draw: DrawScope.() -> Unit): ImageBitmap =
        ImageBitmap(card.width.toInt(), card.height.toInt()).also {
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(it), card, draw)
        }

    @Test
    fun aMovingPathIsDrawnOffTheAxesSoItsMaskIsNotKept() {
        // Skia's condition for keeping one: no skew at all in the transform.
        fun DrawScope.skewed() = drawContext.canvas.nativeCanvas.localToDevice.mat.let { it[1] != 0f || it[4] != 0f }
        render {
            scale(1.07f, 1.07f, Offset(355f, 350f)) {
                assertFalse(skewed())
                drawMoving { assertTrue(skewed()) }
            }
        }
    }

    @Test
    fun theBeatLooksTheSame() {
        for (beat in listOf(1f, 1.013f, 1.035f, 1.049f, 1.07f)) {
            fun frame(moving: Boolean) = render {
                drawRect(Color(0xFFF34CA0))
                scale(beat, beat, Offset(355f, 350f)) {
                    if (moving) drawMoving { drawPath(heart, Color(0xFFFFB8DC), style = stroke) }
                    else drawPath(heart, Color(0xFFFFB8DC), style = stroke)
                }
            }.toPixelMap().buffer
            val before = frame(moving = false)
            val after = frame(moving = true)
            val worst = before.indices.maxOf { i ->
                listOf(0, 8, 16).maxOf { abs((before[i] shr it and 0xFF) - (after[i] shr it and 0xFF)) }
            }
            assertTrue(worst <= 8, "beat $beat differs by $worst/255")
        }
    }
}
