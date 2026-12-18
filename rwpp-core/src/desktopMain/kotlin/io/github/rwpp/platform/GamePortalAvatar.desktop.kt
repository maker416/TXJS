/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.platform

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream

internal actual fun portalAvatarThumbnail(bytes: ByteArray): ByteArray {
    val preview = MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
        val reader = ImageIO.getImageReadersByFormatName("jpeg").next()
        try {
            reader.setInput(input, true, true)
            val size = PortalAvatarSize(reader.getWidth(0), reader.getHeight(0))
            val image = reader.read(0, reader.defaultReadParam.apply {
                setSourceSubsampling(size.sample, size.sample, 0, 0)
            })
            val target = BufferedImage(size.targetWidth, size.targetHeight, BufferedImage.TYPE_INT_RGB)
            val graphics = target.createGraphics()
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                graphics.drawImage(image, 0, 0, target.width, target.height, null)
            } finally {
                graphics.dispose()
            }
            target
        } finally {
            reader.dispose()
        }
    }
    val output = ByteArrayOutputStream()
    MemoryCacheImageOutputStream(output).use { check(ImageIO.write(preview, "jpeg", it)) }
    return output.toByteArray()
}
