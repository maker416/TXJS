/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package com.corrodinggames.rts.java

import com.corrodinggames.rts.java.audio.lwjgl.OpenALMusic

// 原版桌面播放器的包级字段。已排队的曲目即使还没有 OpenAL 声源，也已经打开了 ZIP 流。
internal val n.assignedTrack: String? get() = if (c != null) a?.b else null
internal val n.queuedLooping: Boolean get() = e

internal fun n.releaseArchiveTrack() {
    synchronized(b.f()) {
        val music = c as? OpenALMusic
        d() // 原版停止播放，退出 OpenAL 更新队列并撤销排队标记
        a = null
        // stop() 在 sourceID == -1 时直接返回，排队曲目必须单独关闭解码流。
        music?.reset()
        music?.dispose()
    }
}
