/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.platform

import kotlin.io.encoding.Base64
import kotlin.math.roundToInt

/** Decode a bounded preview and re-encode only the pixels. Never forward the original JPEG metadata. */
internal fun portalAvatarDataUrl(bytes: ByteArray): String {
    require(bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte())
    val jpeg = portalAvatarThumbnail(bytes)
    require(jpeg.size in 1..128 * 1024)
    return "data:image/jpeg;base64," + Base64.encode(jpeg)
}

internal expect fun portalAvatarThumbnail(bytes: ByteArray): ByteArray

internal class PortalAvatarSize(width: Int, height: Int) {
    init { require(width in 1..8192 && height in 1..8192) }

    private val edge = maxOf(width, height)
    private val scale = minOf(1.0, 256.0 / edge)
    val targetWidth = (width * scale).roundToInt().coerceAtLeast(1)
    val targetHeight = (height * scale).roundToInt().coerceAtLeast(1)
    // Both BitmapFactory and ImageIO can subsample while decoding.
    val sample = (edge / 256).coerceAtLeast(1).takeHighestOneBit()
}
