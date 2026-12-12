/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl.inject

import com.corrodinggames.rts.game.a.a as AiPlayer
import com.corrodinggames.rts.game.i
import com.corrodinggames.rts.game.units.custom.a.a.b as WaypointAction
import com.corrodinggames.rts.gameFramework.f.g as Hud
import com.corrodinggames.rts.gameFramework.utility.s as ScreenObjects
import io.github.rwpp.appKoin
import io.github.rwpp.desktop.GameEngine
import io.github.rwpp.desktop._gameSpeed
import io.github.rwpp.game.Game
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.inject.Inject
import io.github.rwpp.inject.InjectClass
import io.github.rwpp.inject.InjectMode
import io.github.rwpp.inject.InterruptResult
import io.github.rwpp.logger
import io.github.rwpp.utils.Reflect

@InjectClass(i::class)
object GameInject {
    val room by lazy {
        appKoin.get<Game>().gameRoom
    }

    // 仅在原版销毁场景后清理；保留对局的贴图刷新和房内保连接解析不能清活动场景。
    @Inject("g", InjectMode.InsertAfter, "()V")
    fun i.releaseDiscardedSceneReferences() {
        Hud.ca = null // 上次选中单位也被音乐线程用于查找模组曲目
        bS?.i?.b() // 原版战报条目持有单位定义，菜单不一定绘制战报并清退旧记录
        Reflect.reifiedGet<AiPlayer, ArrayList<*>>(null, "bK")?.clear()
        AiPlayer.bI.clear()
        // 添加路径点的查询器跨场景复用，上次命中和随机候选都可能引用旧单位。
        WaypointAction.w.h = null
        WaypointAction.w.g.clear()
        // 上屏双缓冲会快速归零 size；clear() 无法释放两张表中 size 以外的旧单位。
        for (field in arrayOf("W", "X")) {
            val objects = Reflect.reifiedGet<i, ScreenObjects>(this, field) ?: continue
            objects.clear()
            objects.a().fill(null)
        }
    }

    @Inject("b", InjectMode.InsertBefore)
    fun updateAndRender(deltaSpeed: Float) {
        if (room.isHost && _gameSpeed != 1f) {
            GameEngine.B().bX.K = 1f / _gameSpeed
            GameEngine.B().bX.a(1f / _gameSpeed, "speed")
            (GameEngine.B() as i).H = _gameSpeed
        } else {
            (GameEngine.B() as i).H = 1f
            GameEngine.B().bX.K = null
        }
    }

    /**
     * 主循环 `b(float,int)`：保连接重载期间只泵网络并跳过原方法体（单位 tick）。
     */
    @Inject("b", InjectMode.InsertBefore, "(FI)V")
    fun onMainLoop(deltaTime: Float, unused: Int): Any {
        if (io.github.rwpp.game.GameStartSafety.requiresRestart) return InterruptResult.Unit
        if (!KeepConnectedReload.active) return Unit
        KeepConnectedReload.markGameTick()
        try {
            GameEngine.B().bX.a(deltaTime)
        } catch (e: Throwable) {
            logger.warn("[MODSYNC] net-only pump failed: ${e.message}")
        }
        return InterruptResult.Unit
    }
}
