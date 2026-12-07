/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import coil3.BitmapImage
import coil3.request.ImageRequest
import coil3.request.allowHardware

internal actual fun ImageRequest.Builder.buildSlotBorderRequest(): ImageRequest = allowHardware(false).build()
internal actual fun BitmapImage.asSlotBorderBitmap(): ImageBitmap = bitmap.asImageBitmap()
