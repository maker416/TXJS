/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.platform

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

internal actual fun portalAvatarThumbnail(bytes: ByteArray): ByteArray {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val size = PortalAvatarSize(options.outWidth, options.outHeight)
    options.inJustDecodeBounds = false
    options.inSampleSize = size.sample
    val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    try {
        val preview = Bitmap.createScaledBitmap(image, size.targetWidth, size.targetHeight, true)
        try {
            val output = ByteArrayOutputStream()
            check(preview.compress(Bitmap.CompressFormat.JPEG, 85, output))
            return output.toByteArray()
        } finally {
            if (preview !== image) preview.recycle()
        }
    } finally {
        image.recycle()
    }
}
