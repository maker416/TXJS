/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop

import io.github.rwpp.desktop.impl.UnitPreviewLayer
import io.github.rwpp.desktop.impl.unitThumbnail
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DesktopUnitPreviewTest {
    @Test fun cropsTransparentPaddingAfterCompositingTheVisibleParts() {
        val blue = 0xFF0044FF.toInt()
        val green = 0xFF00FF00.toInt()
        val base = IntArray(24)
        base[8] = blue
        base[9] = blue
        val result = assertNotNull(listOf(
            UnitPreviewLayer(base, 6, 4, 0f, 0f, 1f),
            UnitPreviewLayer(intArrayOf(green), 1, 1, 0.5f, -0.5f, 1f),
        ).unitThumbnail(6))
        assertEquals(2, result.width)
        assertEquals(1, result.height)
        val pixels = IntArray(2)
        result.readPixels(pixels)
        assertEquals(blue, pixels[0])
        assertEquals(green, pixels[1])
        assertEquals(blue, base[9])
    }

    @Test fun invisibleAndNearTransparentEffectsHaveNoThumbnail() {
        assertNull(emptyList<UnitPreviewLayer>().unitThumbnail(96))
        for (alpha in listOf(0, 8)) {
            val layer = UnitPreviewLayer(intArrayOf(alpha shl 24), 1, 1, 0f, 0f, 1f)
            assertNull(listOf(layer).unitThumbnail(96))
        }
    }

    @Test fun downscalesWithoutStretchingWideFrames() {
        val layer = UnitPreviewLayer(IntArray(512 * 128) { -1 }, 512, 128, 0f, 0f, 1f)
        val result = assertNotNull(listOf(layer).unitThumbnail(96))
        assertEquals(96, result.width)
        assertEquals(24, result.height)
    }
}
