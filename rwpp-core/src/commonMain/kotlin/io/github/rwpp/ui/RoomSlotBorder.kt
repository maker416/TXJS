/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.BitmapImage
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import coil3.size.Size
import io.github.rwpp.theme.ArtThemeController
import io.github.rwpp.theme.RoomSlotBorderSpec
import kotlin.math.roundToInt

internal expect fun ImageRequest.Builder.buildSlotBorderRequest(): ImageRequest
internal expect fun BitmapImage.asSlotBorderBitmap(): ImageBitmap

@Composable
internal fun Modifier.roomSlotBorder(
    style: RoomSlotBorderSpec,
    fallbackWidth: Int,
    fallbackColor: Color,
    fallbackShape: Shape,
    theme: ArtThemeController.LoadedTheme? = ArtThemeController.activeTheme,
): Modifier {
    val file = remember(theme, style.image) { roomThemeAsset(style.image, theme) }
        ?: return roomThemeBorder(fallbackWidth, fallbackColor, fallbackShape)
    val context = LocalPlatformContext.current
    val request = remember(context, file) {
        ImageRequest.Builder(context).data(file).size(Size.ORIGINAL).buildSlotBorderRequest()
    }
    val state = key(theme, request) { rememberAsyncImagePainter(request).state.collectAsState().value }
    val image = (state as? AsyncImagePainter.State.Success)?.result?.image as? BitmapImage
    val bitmap = remember(image) { image?.asSlotBorderBitmap() }
    val slice = style.slicePx
    if (bitmap == null || bitmap.width <= 2 * slice || bitmap.height <= 2 * slice) {
        return roomThemeBorder(fallbackWidth, fallbackColor, fallbackShape)
    }

    return drawWithCache {
        val width = size.width.roundToInt()
        val height = size.height.roundToInt()
        val edge = minOf(style.edgeDp.dp.roundToPx(), (width - 1) / 2, (height - 1) / 2)
        val sourceX = intArrayOf(0, slice, bitmap.width - slice, bitmap.width)
        val sourceY = intArrayOf(0, slice, bitmap.height - slice, bitmap.height)
        val targetX = intArrayOf(0, edge, width - edge, width)
        val targetY = intArrayOf(0, edge, height - edge, height)
        onDrawWithContent {
            drawContent()
            if (edge <= 0) return@onDrawWithContent
            for (row in 0..2) for (column in 0..2) {
                if (row == 1 && column == 1) continue
                drawImage(
                    image = bitmap,
                    srcOffset = IntOffset(sourceX[column], sourceY[row]),
                    srcSize = IntSize(sourceX[column + 1] - sourceX[column], sourceY[row + 1] - sourceY[row]),
                    dstOffset = IntOffset(targetX[column], targetY[row]),
                    dstSize = IntSize(targetX[column + 1] - targetX[column], targetY[row + 1] - targetY[row]),
                )
            }
        }
    }
}
