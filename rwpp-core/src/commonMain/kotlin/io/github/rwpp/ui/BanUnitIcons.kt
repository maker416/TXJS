/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import io.github.rwpp.game.units.MovementType

internal object BanUnitIcons {
    val Ban = icon("Ban") {
        circle(12f, 12f, 9.5f)
        moveTo(5.3f, 5.3f).lineTo(18.7f, 18.7f)
    }

    val All = icon("All") {
        for (x in listOf(3f, 14f)) for (y in listOf(3f, 14f)) {
            moveTo(x + 1.5f, y).horizontalLineToRelative(4f)
            quadToRelative(1.5f, 0f, 1.5f, 1.5f).verticalLineToRelative(4f)
            quadToRelative(0f, 1.5f, -1.5f, 1.5f).horizontalLineToRelative(-4f)
            quadToRelative(-1.5f, 0f, -1.5f, -1.5f).verticalLineToRelative(-4f)
            quadToRelative(0f, -1.5f, 1.5f, -1.5f).close()
        }
    }

    private val fixed = icon("Fixed") {
        moveTo(12f, 21.5f).curveTo(10f, 19.5f, 4.5f, 14f, 4.5f, 10f)
        arcTo(7.5f, 7.5f, 0f, false, true, 19.5f, 10f)
        curveTo(19.5f, 14f, 14f, 19.5f, 12f, 21.5f).close()
        circle(12f, 10f, 2.5f)
    }

    private val building = icon("Building") {
        moveTo(2f, 21f).horizontalLineTo(22f)
        moveTo(4f, 21f).verticalLineTo(3f).horizontalLineTo(14f).verticalLineTo(21f)
        moveTo(14f, 9f).horizontalLineTo(20f).verticalLineTo(21f)
        for (y in listOf(8f, 12f, 16f)) moveTo(8f, y).horizontalLineTo(10f)
    }

    private val land = icon("Land") {
        moveTo(4f, 16f).horizontalLineTo(2f).verticalLineTo(10f).lineTo(6f, 5f)
        horizontalLineTo(13f).lineTo(16f, 10f).lineTo(22f, 11.5f).verticalLineTo(16f).horizontalLineTo(20f)
        moveTo(2f, 10f).horizontalLineTo(16f)
        moveTo(9f, 16f).horizontalLineTo(15f)
        circle(6.5f, 16.5f, 2.5f)
        circle(17.5f, 16.5f, 2.5f)
    }

    private val air = icon("Air") {
        moveTo(10.5f, 8.5f).verticalLineTo(4f).curveTo(10.5f, 1.5f, 13.5f, 1.5f, 13.5f, 4f)
        verticalLineTo(8.5f).lineTo(21.5f, 13f).verticalLineTo(15f).lineTo(13.5f, 13f)
        verticalLineTo(17.5f).lineTo(16f, 20f).verticalLineTo(21.5f).lineTo(12f, 20.5f)
        lineTo(8f, 21.5f).verticalLineTo(20f).lineTo(10.5f, 17.5f).verticalLineTo(13f)
        lineTo(2.5f, 15f).verticalLineTo(13f).close()
    }

    private val water = icon("Water") {
        moveTo(12f, 2f).verticalLineTo(5f)
        moveTo(6f, 11f).verticalLineTo(5f).horizontalLineTo(18f).verticalLineTo(11f)
        moveTo(5.5f, 16.5f).lineTo(3f, 12f).lineTo(12f, 9f).lineTo(21f, 12f).lineTo(18.5f, 16.5f)
        moveTo(12f, 9f).verticalLineTo(15f)
        waves()
    }

    private val hover = icon("Hover") {
        moveTo(6f, 10f).lineTo(9f, 5f).horizontalLineTo(15f).lineTo(18f, 10f)
        moveTo(2f, 10f).horizontalLineTo(22f).lineTo(18f, 15f).horizontalLineTo(6f).close()
        moveTo(8f, 19.5f).horizontalLineTo(16f)
    }

    private val cliff = icon("Cliff") {
        moveTo(2f, 19.5f).lineTo(11f, 4f).lineTo(16f, 13f).lineTo(18f, 10f).lineTo(22f, 19.5f).close()
        moveTo(7f, 11f).lineTo(10f, 13f).lineTo(12f, 11f).lineTo(15f, 13f)
    }

    private val coastalCliff = icon("CoastalCliff") {
        moveTo(2f, 15f).lineTo(9f, 4f).lineTo(15f, 15f)
        moveTo(13f, 11.5f).lineTo(16.5f, 7f).lineTo(22f, 15f)
        waves()
    }

    fun movement(type: MovementType): ImageVector = when (type) {
        MovementType.NONE -> fixed
        MovementType.BUILDING -> building
        MovementType.LAND -> land
        MovementType.AIR -> air
        MovementType.WATER -> water
        MovementType.HOVER -> hover
        MovementType.OVER_CLIFF -> cliff
        MovementType.OVER_CLIFF_WATER -> coastalCliff
    }

    private fun PathBuilder.circle(x: Float, y: Float, r: Float) {
        moveTo(x - r, y).arcTo(r, r, 0f, false, true, x + r, y)
            .arcTo(r, r, 0f, false, true, x - r, y).close()
    }

    private fun PathBuilder.waves() {
        moveTo(2f, 20f).quadTo(4.5f, 22f, 7f, 19.5f)
        quadTo(9.5f, 17f, 12f, 19.5f).quadTo(14.5f, 22f, 17f, 19.5f).quadTo(19.5f, 17f, 22f, 19.5f)
    }

    private fun icon(name: String, draw: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) { draw() }
        }.build()
}
