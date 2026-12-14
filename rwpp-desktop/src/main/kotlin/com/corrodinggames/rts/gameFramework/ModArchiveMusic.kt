/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package com.corrodinggames.rts.gameFramework

import com.corrodinggames.rts.java.assignedTrack
import com.corrodinggames.rts.java.n as DesktopPlayer
import com.corrodinggames.rts.java.queuedLooping
import com.corrodinggames.rts.java.releaseArchiveTrack

/**
 * 与原版 au.run() 共用 am.b，保证最后一次音频更新、停止两槽中的旧曲目、摘除 ZIP 之间
 * 不会再次从旧句柄选曲。进入前不能持有 ZIP 表锁，文件删除及等待延迟关闭也要在锁外。
 */
internal fun <T> am.unlinkMusicArchives(matches: (String) -> Boolean, unlink: () -> T): T = synchronized(b) {
    val current = k as? DesktopPlayer
    val previous = A as? DesktopPlayer
    if (previous?.assignedTrack?.let(matches) == true) {
        previous.releaseArchiveTrack()
        B = false // 保留当前曲目的淡入
    }
    if (current?.assignedTrack?.let(matches) == true) {
        current.releaseArchiveTrack()
        // 切歌途中若旧曲目仍可用，撤销淡出并恢复它。否则由下一次正常音乐更新重新选曲。
        val resume = previous?.assignedTrack?.takeIf { B && !G }
        if (resume != null) {
            k = previous
            A = current
            n = !previous.queuedLooping
            o = true // 下一次更新按原有音量设置恢复音量
        }
        m = resume
        l = resume != null
        B = false
        C = false
        D = 0f // 原版更新音量时仍会用淡出进度计算当前音量，取消切歌时一并归零
        q = 0f
    }
    unlink()
}
