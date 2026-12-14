/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.game.units

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntRect

/** 游戏端在各自的引擎线程约束下生成预览，UI 不直接持有引擎纹理。 */
fun interface UnitPreviewProvider {
    /**
     * 按输入顺序返回独立的透明缩略图，最长边不超过 [maxSize] 像素。
     * 缺图的单位在对应位置返回 null，保留其他单位的结果。
     */
    suspend fun loadUnitPreviews(units: List<UnitType>, maxSize: Int): List<ImageBitmap?>
}

/** 在缩略图上找出可见内容。排除近乎透明的特效、空槽和边缘噪点。 */
fun unitPreviewBounds(argb: IntArray, width: Int): IntRect? {
    if (width <= 0 || argb.size % width != 0) return null
    var left = width
    var top = argb.size / width
    var right = -1
    var bottom = -1
    for (index in argb.indices) {
        if (argb[index] ushr 24 < 16) continue
        val x = index % width
        val y = index / width
        left = minOf(left, x)
        top = minOf(top, y)
        right = maxOf(right, x)
        bottom = maxOf(bottom, y)
    }
    return if (right < left) null else IntRect(left, top, right + 1, bottom + 1)
}
