/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl

import android.graphics.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.corrodinggames.rts.game.units.ai as Fire
import com.corrodinggames.rts.game.units.al as Tree
import com.corrodinggames.rts.game.units.am as EngineUnit
import com.corrodinggames.rts.game.units.`as` as EngineUnitType
import com.corrodinggames.rts.game.units.custom.l as CustomType
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBoolean
import com.corrodinggames.rts.game.units.y as DrawableUnit
import com.corrodinggames.rts.gameFramework.m.e as EngineImage
import com.corrodinggames.rts.java.s as SlickImage
import io.github.rwpp.game.units.unitPreviewBounds
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GLContext
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** 仅在游戏线程调用。a(type) 只查原型表，已卸载的定义不会回退到引擎的缺失单位。 */
internal fun captureDesktopUnitPreview(type: EngineUnitType): List<UnitPreviewLayer> = buildList {
    val unit = EngineUnit.a(type) ?: return@buildList
    type.z()?.frame()?.let { // 模组指定的 icon_build
        add(it)
        return@buildList
    }
    val custom = type as? CustomType
    val body = when (unit) {
        is Tree -> unit.d()
        is Fire -> unit.d()
        is DrawableUnit -> custom?.ad ?: unit.d()
        else -> null
    }
    body?.frame(unit.a_(false), scale = custom?.bH ?: 1f)?.let(::add)
    if (unit !is DrawableUnit) return@buildList

    // 不能让极端模组按挂件数无限制回读；每个预览至多留一张 1024² 图的像素。
    var remaining = MAX_PIXELS - sumOf { it.colors.size }
    if (custom != null) {
        // 模块化蜘蛛等挂件使用透明 blank.png。直接读定义，避免执行模组可见性脚本。
        for (i in minOf(custom.fQ.size, 16) - 1 downTo 0) {
            if (remaining == 0) break
            val part = custom.fQ[i]
            if (part.C != null && !LogicBoolean.isStaticFalse(part.C)) continue
            val image = part.aD ?: custom.ao ?: continue
            val parent = custom.fQ.getOrNull(part.w)
            val x = part.f + (parent?.f ?: 0f) - part.aG * custom.bI
            val y = -part.g - (parent?.g ?: 0f) - part.aH * custom.bI
            val layer = image.frame(x = x, y = y, scale = custom.bI, budget = remaining) ?: continue
            add(layer)
            remaining -= layer.colors.size
        }
        if (isEmpty()) (custom.ao?.frame() ?: custom.al?.frame())?.let(::add)
    } else {
        // 原型坐标在世界空间，转回素材正面朝上的局部坐标，再叠加独立部件。
        val angle = Math.toRadians((-unit.cg - 90f).toDouble())
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        for (i in 0 until unit.bl()) {
            val image = unit.d(i) ?: continue
            val position = unit.F(i)
            val dx = position.a - unit.eo
            val dy = position.b - unit.ep
            val x = dx * c - dy * s - unit.h(i)
            val y = dx * s + dy * c - position.c - unit.i(i)
            val layer = image.frame(x = x, y = y, budget = remaining) ?: continue
            add(layer)
            remaining -= layer.colors.size
        }
    }
}

// 只复用游戏线程的像素暂存区，不保存任何引擎对象或纹理。
private const val MAX_PIXELS = 1024 * 1024
private var pixels = ByteBuffer.allocateDirect(0)

private fun EngineImage.frame(
    rect: Rect? = null,
    x: Float = 0f,
    y: Float = 0f,
    scale: Float = 1f,
    budget: Int = MAX_PIXELS,
): UnitPreviewLayer? {
    val texture = (c() as? SlickImage)?.C()?.texture ?: return null
    val left = rect?.a ?: 0
    val top = rect?.b ?: 0
    val width = (rect?.c ?: texture.imageWidth).coerceAtMost(texture.imageWidth) - left
    val height = (rect?.d ?: texture.imageHeight).coerceAtMost(texture.imageHeight) - top
    if (left < 0 || top < 0 || width <= 0 || height <= 0 || texture.textureID <= 0 ||
        !x.isFinite() || !y.isFinite() || !scale.isFinite() || scale <= 0f || width.toLong() * height > budget
    ) return null

    val stride = texture.textureWidth
    val rows = texture.textureHeight
    if (left + width > stride || top + height > rows) return null
    // 回读要求连续的四字节像素。遇到其他绘制流程的偏移或非标准行距时跳过，不覆写其状态。
    if (GL11.glGetInteger(GL11.GL_PACK_ROW_LENGTH) != 0 || GL11.glGetInteger(GL11.GL_PACK_SKIP_PIXELS) != 0 ||
        GL11.glGetInteger(GL11.GL_PACK_SKIP_ROWS) != 0 || GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT) > 4
    ) return null
    val region = stride.toLong() * rows > 256 * 256 && GLContext.getCapabilities().OpenGL30
    if (!region && stride.toLong() * rows > MAX_PIXELS) return null
    val size = (if (region) width * height else stride * rows) * 4
    if (pixels.capacity() < size) pixels = ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN)
    if (region) {
        // 大型精灵表只回读当前帧。只绑定 READ_FRAMEBUFFER，不触碰引擎的绘制目标。
        val previous = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING)
        val reader = GL30.glGenFramebuffers()
        try {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, reader)
            GL30.glFramebufferTexture2D(
                GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, texture.textureID, 0,
            )
            if (GL30.glCheckFramebufferStatus(GL30.GL_READ_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) return null
            GL11.glReadPixels(left, top, width, height, GL12.GL_BGRA, GL11.GL_UNSIGNED_BYTE, pixels)
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previous)
            GL30.glDeleteFramebuffers(reader)
        }
    } else {
        // 恢复原始绑定，不改 Slick 的绑定缓存或引擎用来着色、回收的像素缓存。
        val previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D)
        try {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture.textureID)
            // glGetTexImage 会写入整个 mip 等级。核对 GPU 实际尺寸，不能只按 Slick 缓存的规格分配。
            if (GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH) != stride ||
                GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT) != rows
            ) return null
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL12.GL_BGRA, GL11.GL_UNSIGNED_BYTE, pixels)
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous)
        }
    }
    val source = pixels.asIntBuffer()
    val colors = IntArray(width * height)
    if (region) source.get(colors)
    else repeat(height) { row -> source.get((top + row) * stride + left, colors, row * width, width) }
    if (colors.none { it ushr 24 > 0 }) return null
    return UnitPreviewLayer(colors, width, height, x, y, scale)
}

internal class UnitPreviewLayer(
    val colors: IntArray, val width: Int, val height: Int, x: Float, y: Float, val scale: Float,
) {
    val left = x - width * scale / 2f
    val top = y - height * scale / 2f
}

/** 仅使用独立的 ARGB 快照。在工作线程合成、缩放和裁掉透明空白。 */
internal fun List<UnitPreviewLayer>.unitThumbnail(size: Int): ImageBitmap? {
    if (isEmpty() || size <= 0) return null
    val left = minOf { it.left }
    val top = minOf { it.top }
    val width = maxOf { it.left + it.width * it.scale } - left
    val height = maxOf { it.top + it.height * it.scale } - top
    if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return null
    val scale = size / maxOf(width, height)
    val w = (width * scale).roundToInt().coerceIn(1, size)
    val h = (height * scale).roundToInt().coerceIn(1, size)
    val target = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
    val canvas = target.createGraphics()
    try {
        for (layer in this) {
            val image = BufferedImage(layer.width, layer.height, BufferedImage.TYPE_INT_ARGB)
            layer.colors.copyInto((image.raster.dataBuffer as DataBufferInt).data)
            val filter = if (layer.scale * scale < 1f) RenderingHints.VALUE_INTERPOLATION_BILINEAR
                else RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
            canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, filter)
            canvas.drawImage(
                image, ((layer.left - left) * scale).roundToInt(), ((layer.top - top) * scale).roundToInt(),
                (layer.width * layer.scale * scale).roundToInt().coerceAtLeast(1),
                (layer.height * layer.scale * scale).roundToInt().coerceAtLeast(1), null,
            )
        }
    } finally {
        canvas.dispose()
    }
    val colors = (target.raster.dataBuffer as DataBufferInt).data
    val visible = unitPreviewBounds(colors, w) ?: return null
    return target.getSubimage(visible.left, visible.top, visible.width, visible.height).toComposeImageBitmap()
}
