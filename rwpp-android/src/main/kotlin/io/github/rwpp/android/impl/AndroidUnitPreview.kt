/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.android.impl

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.corrodinggames.rts.game.units.bp as OrderableUnit
import com.corrodinggames.rts.game.units.ca as Fire
import com.corrodinggames.rts.game.units.cd as Tree
import com.corrodinggames.rts.game.units.ce as EngineUnit
import com.corrodinggames.rts.game.units.custom.l as CustomType
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBoolean
import com.corrodinggames.rts.game.units.el as EngineType
import com.corrodinggames.rts.gameFramework.m.e as EngineImage
import com.corrodinggames.rts.gameFramework.m.f as LazyTeamImage
import io.github.rwpp.android.isGaming
import io.github.rwpp.game.GameStartSafety
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.game.mod.ModLoadSafety
import io.github.rwpp.game.units.UnitType
import io.github.rwpp.game.units.unitPreviewBounds
import io.github.rwpp.utils.Reflect
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private fun unavailable() = isGaming || KeepConnectedReload.active || ModLoadSafety.loading ||
    GameStartSafety.requiresRestart

internal fun readAndroidUnitPreview(unit: UnitType, maxSize: Int): ImageBitmap? {
    if (maxSize <= 0 || unavailable()) return null
    val engine = GameEngine.t() ?: return null
    // 锁内只读取原型和图片引用。AndroidModResourceCache 保留 Bitmap 交由 GC 回收，
    // 因此可以在锁外用独立软件画布缩放，不修改引擎画布、GL 纹理或原图像素。
    val candidates = synchronized(engine.ai) {
        if (unavailable() || engine.bF) return null
        previewLayers(unit as? EngineType ?: return null)
    }
    return candidates.firstNotNullOfOrNull { it.thumbnail(maxSize) }
}

// 限制异常模组的绘制坐标和部件数，避免极端位移或缩放破坏整张预览。
private const val MAX_LAYER_EXTENT = 32768f
private const val MAX_PARTS = 16

private class Layer(
    val image: Bitmap,
    val frame: Rect = Rect(0, 0, image.width, image.height),
    x: Float = 0f,
    y: Float = 0f,
    scale: Float = 1f,
) {
    val bounds = RectF(0f, 0f, frame.width() * scale, frame.height() * scale).apply {
        offset(x - centerX(), y - centerY())
    }
    val valid = bounds.width() >= 0.01f && bounds.height() >= 0.01f &&
        bounds.left >= -MAX_LAYER_EXTENT && bounds.right <= MAX_LAYER_EXTENT &&
        bounds.top >= -MAX_LAYER_EXTENT && bounds.bottom <= MAX_LAYER_EXTENT
}

// LazyTeamImage.b() 会触发着色器初始化。模组直接读取定义中的未着色原图。
private fun EngineImage?.bitmap(): Bitmap? =
    if (this == null || this is LazyTeamImage) null else b()?.takeUnless { it.isRecycled }

private fun previewLayers(type: EngineType): List<List<Layer>> = buildList {
    // ce.b 仅查已有原型表，过期的定义查不到时不实例化单位。
    val prototype = EngineUnit.b(type) ?: return@buildList
    type.z().bitmap()?.let { add(listOf(Layer(it))) } // icon_build
    val custom = type as? CustomType
    val layers = mutableListOf<Layer>()
    // 树、火不是 bp 子类，各自持有包内可见的图集字段。
    val body = when {
        custom != null -> custom.ad
        prototype is OrderableUnit -> prototype.c()
        prototype is Tree -> Reflect.get<EngineImage>(prototype, "c")
        prototype is Fire -> Reflect.get<EngineImage>(prototype, "b")
        else -> null
    }.bitmap()
    if (body != null) {
        // b(false) 和 A(i) 返回引擎复用的临时对象。与原版绘制在同一 ai 锁内取值并立即复制。
        val frame = Rect(prototype.b(false))
        if (frame.intersect(0, 0, body.width, body.height)) {
            layers.add(Layer(body, frame, scale = custom?.bH ?: 1f))
        }
    }
    if (custom != null) {
        // 模块化蜘蛛等单位用透明占位主体。逆序叠加可见部件，不求值模组的动态可见性脚本。
        val parts = custom.fQ.orEmpty()
        for (part in parts.take(MAX_PARTS).asReversed()) {
            if (part.C != null && !LogicBoolean.isStaticFalse(part.C)) continue
            val image = (part.aD ?: custom.ao).bitmap() ?: continue
            val parent = parts.getOrNull(part.w)
            val x = part.f + (parent?.f ?: 0f) - part.aG * custom.bI
            val y = -part.g - (parent?.g ?: 0f) - part.aH * custom.bI
            layers.add(Layer(image, x = x, y = y, scale = custom.bI))
        }
    } else if (prototype is OrderableUnit) {
        // 原版坐标沿原型朝向排列，转回素材正面朝上的局部坐标。
        val angle = Math.toRadians((-prototype.ci - 90f).toDouble())
        val c = cos(angle).toFloat()
        val s = sin(angle).toFloat()
        for (i in 0 until minOf(prototype.aU(), MAX_PARTS)) {
            val image = prototype.d(i).bitmap() ?: continue
            val position = prototype.A(i)
            val dx = position.a - prototype.eq
            val dy = position.b - prototype.er
            val x = dx * c - dy * s - prototype.i(i)
            val y = dx * s + dy * c - position.c - prototype.j(i)
            layers.add(Layer(image, x = x, y = y, scale = prototype.aB()))
        }
    }
    if (layers.isNotEmpty()) add(layers)
    custom?.ao.bitmap()?.let { add(listOf(Layer(it))) }
    custom?.al.bitmap()?.let { add(listOf(Layer(it))) }
}

private fun List<Layer>.thumbnail(maxSize: Int): ImageBitmap? {
    val area = RectF()
    for (layer in this) if (layer.valid) area.union(layer.bounds)
    if (area.isEmpty) return null
    val scale = maxSize / maxOf(area.width(), area.height())
    val width = (area.width() * scale).roundToInt().coerceIn(1, maxSize)
    val height = (area.height() * scale).roundToInt().coerceIn(1, maxSize)
    val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    canvas.scale(width / area.width(), height / area.height())
    canvas.translate(-area.left, -area.top)
    val paint = Paint(if (scale < 1f) Paint.FILTER_BITMAP_FLAG else 0)
    for (layer in this) if (layer.valid) canvas.drawBitmap(layer.image, layer.frame, layer.bounds, paint)

    // 只检查缩略图，避免为整张大型精灵表分配像素数组。裁掉透明边缘，让小图标更清晰。
    val pixels = IntArray(width * height)
    result.getPixels(pixels, 0, width, 0, 0, width, height)
    val visible = unitPreviewBounds(pixels, width) ?: return null
    if (visible.width == width && visible.height == height) return result.asImageBitmap()
    return Bitmap.createBitmap(result, visible.left, visible.top, visible.width, visible.height).asImageBitmap()
}
