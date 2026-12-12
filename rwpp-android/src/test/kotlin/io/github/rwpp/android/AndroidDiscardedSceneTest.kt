/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.android

import android.app.Application
import com.corrodinggames.rts.game.a.a as AiPlayer
import com.corrodinggames.rts.game.i as Engine
import com.corrodinggames.rts.game.units.custom.a.a.b as WaypointAction
import com.corrodinggames.rts.game.units.custom.j as CustomUnit
import com.corrodinggames.rts.gameFramework.f.ay as WarLog
import com.corrodinggames.rts.gameFramework.f.i as Hud
import com.corrodinggames.rts.gameFramework.k as GameEngine
import com.corrodinggames.rts.gameFramework.utility.v as ScreenObjects
import io.github.rwpp.android.impl.inject.BaseEngineInject
import io.github.rwpp.utils.Reflect
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
class AndroidDiscardedSceneTest {
    @Test fun sceneTeardownDropsDisplayBuffersHudAndUnitQueries() {
        // 只构造对象壳，不注册全局引擎或启动游戏线程。
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = type.getMethod("allocateInstance", Class::class.java)
        val engine = allocate.invoke(unsafe, Engine::class.java) as Engine
        val unit = allocate.invoke(unsafe, CustomUnit::class.java) as CustomUnit
        val entries = arrayListOf(unit)
        val warLog = allocate.invoke(unsafe, WarLog::class.java) as WarLog
        Reflect.reifiedSet(warLog, "c", entries)
        engine.bP = (allocate.invoke(unsafe, Hud::class.java) as Hud).apply { i = warLog }
        val front = ScreenObjects("front").apply { a(unit); a() }
        val back = ScreenObjects("back").apply { a(unit) }
        assertTrue(front.isEmpty())
        assertSame(unit, front.c.first(), "快速清空只重置 size")
        Reflect.reifiedSet(engine, "V", front)
        Reflect.reifiedSet(engine, "W", back)
        // AI 的静态初始化会创建中立玩家，构造占位单位时要读取引擎帧号。
        val previous = GameEngine.t()
        Reflect.reifiedSet<GameEngine>(null, "ak", engine)
        try {
            Hud.ca = unit
            val actions = AiPlayer.X().apply { add(unit) }
            AiPlayer.bL.add(unit)
            WaypointAction.w.h = unit
            WaypointAction.w.g.add(unit)

            with(BaseEngineInject) { engine.releaseDiscardedSceneReferences() }

            assertNull(Hud.ca)
            assertTrue(entries.isEmpty())
            assertNull(WaypointAction.w.h)
            assertTrue(WaypointAction.w.g.isEmpty())
            assertTrue(actions.isEmpty() && AiPlayer.bL.isEmpty())
            for (buffer in listOf(front, back)) {
                assertTrue(buffer.isEmpty())
                assertTrue(buffer.c.all { it == null })
            }
        } finally {
            Hud.ca = null
            WaypointAction.w.h = null
            WaypointAction.w.g.clear()
            Reflect.reifiedSet<GameEngine>(null, "ak", previous)
        }
    }
}
