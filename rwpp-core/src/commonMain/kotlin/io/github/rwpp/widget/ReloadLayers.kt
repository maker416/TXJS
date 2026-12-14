/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.widget

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.progressSemantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 以 100 × 100 为画布，三层模组依次浮起。路径和渐变只随尺寸、配色重建。 */
@Composable
internal fun ReloadLayers(accent: Color, phase: State<Float>?, modifier: Modifier) {
    Box(modifier.progressSemantics().graphicsLayer().drawWithCache {
        val edge = Stroke(width = 1.25f, join = StrokeJoin.Round)
        val light = lerp(accent, Color.White, 0.65f)
        val face = Path().apply {
            moveTo(50f, -19f)
            lineTo(87f, 0f)
            lineTo(50f, 19f)
            lineTo(13f, 0f)
            close()
        }
        val side = Path().apply {
            moveTo(13f, 0f)
            lineTo(50f, 19f)
            lineTo(87f, 0f)
            lineTo(87f, 5f)
            lineTo(50f, 24f)
            lineTo(13f, 5f)
            close()
        }
        val glass = Brush.linearGradient(
            listOf(light, accent, lerp(accent, Color.Black, 0.24f)),
            Offset(32f, -12f), Offset(68f, 16f),
        )
        val bevel = Brush.horizontalGradient(
            0f to accent, 0.5f to light, 0.5f to accent, 1f to accent.copy(alpha = 0.56f),
            startX = 13f, endX = 87f,
        )
        val halo = Brush.radialGradient(
            listOf(accent.copy(alpha = 0.24f), accent.copy(alpha = 0f)),
            center = Offset(50f, 49f), radius = 49f,
        )
        onDrawBehind {
            val t = (phase?.value ?: 0f) * (2 * PI).toFloat()
            scale(size.minDimension / 100f, pivot = Offset.Zero) {
                drawCircle(halo, radius = 49f, center = Offset(50f, 49f))
                // 两侧微光沿着层片上升，静态模式只保留中间的层叠图形。
                if (phase != null) {
                    for (i in 0..3) {
                        val p = (phase.value + 0.25f * i) % 1f
                        val x = if (i % 2 == 0) 10f + i * 5f else 95f - i * 5f
                        val y = 80f - p * 68f
                        val brightness = (1f - cos(p * 2f * PI.toFloat())) / 2f
                        drawCircle(light, 1.6f * brightness, Offset(x, y), alpha = brightness)
                    }
                }
                for (layer in 0..2) {
                    val lift = if (phase == null) 0f else sin(t - layer * 1.1f) * (3f + layer)
                    val y = 66f - layer * 18f - lift
                    translate(top = y) {
                        val opacity = 0.32f + layer * 0.26f
                        drawPath(side, bevel, alpha = opacity)
                        drawPath(face, glass, alpha = if (layer == 2) 1f else opacity * 0.42f)
                        drawPath(face, light, alpha = opacity, style = edge)
                        if (layer == 2) {
                            scale(0.32f, 0.32f, pivot = Offset(50f, 0f)) {
                                drawPath(face, Color.Black, alpha = 0.46f)
                            }
                        }
                    }
                }
            }
        }
    })
}

/** 细光带只表达正在工作，真实内存占用由下方两条独立刻度表示。 */
@Composable
internal fun ReloadTrace(accent: Color, phase: State<Float>?) {
    Box(Modifier.fillMaxWidth().height(2.dp).graphicsLayer().drawWithCache {
        val width = size.width * 0.52f
        val clear = accent.copy(alpha = 0f)
        val streak = Brush.horizontalGradient(
            0f to clear, 0.52f to accent.copy(alpha = 0.36f), 0.8f to accent,
            0.86f to lerp(accent, Color.White, 0.65f), 1f to clear,
            endX = width,
        )
        onDrawBehind {
            drawRect(accent, alpha = 0.14f)
            val x = (size.width + width) * (phase?.value ?: 0.38f) - width
            clipRect {
                translate(left = x) { drawRect(streak, size = Size(width, size.height)) }
            }
        }
    })
}
