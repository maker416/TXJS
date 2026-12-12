/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop

import com.corrodinggames.rts.game.d as NativePlayer
import io.github.rwpp.desktop.impl.inject.ChatPlayerNameInject
import io.github.rwpp.desktop.impl.inject.ChatRowAccess
import io.github.rwpp.desktop.impl.inject.NetworkInject
import io.github.rwpp.game.AnonymousPlayerNames
import io.github.rwpp.game.ConnectingPlayer
import io.github.rwpp.game.GameRoom
import io.github.rwpp.game.Player
import io.github.rwpp.inject.GameLibraries
import io.github.rwpp.inject.RootInfo
import io.github.rwpp.inject.runtime.Builder
import javassist.expr.ExprEditor
import javassist.expr.FieldAccess
import javassist.expr.MethodCall
import net.peanuuutz.tomlkt.Toml
import java.io.File
import java.lang.reflect.Proxy
import sun.misc.Unsafe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopAnonymousNamesInjectionTest {
    @Test fun popupAndNamedHudAnnouncementUseTheSameAliasWithoutChangingEngineData() {
        val room = Proxy.newProxyInstance(GameRoom::class.java.classLoader, arrayOf(GameRoom::class.java)) {
            _, method, _ -> error(method.name)
        } as GameRoom
        val other = object : Player by ConnectingPlayer {
            override var name = "测试蓝队"
            override var spawnPoint = 2
        }
        val native = nativePlayer(other.spawnPoint).apply { v = other.name }
        val row = object : ChatRowAccess {
            override val nativeSender = "战况播报"
            override val nativeMessage = "测试蓝队 离开了对局（可能已断线）。"
        }
        AnonymousPlayerNames.begin(room)
        try {
            AnonymousPlayerNames.observe(room, listOf(other), ConnectingPlayer)
            assertEquals("匿名玩家1", NetworkInject.displayPlayerListName(native))
            assertEquals("匿名玩家1 离开了对局（可能已断线）。", ChatPlayerNameInject.displaySystemChat(row))
            assertEquals("测试蓝队", native.v)
        } finally {
            AnonymousPlayerNames.clear()
        }
        assertEquals(other.name, NetworkInject.displayPlayerListName(native))
        assertEquals(row.nativeMessage, ChatPlayerNameInject.displaySystemChat(row))
    }

    // Creating a team also creates two dummy units that read the engine frame counter.
    private fun nativePlayer(slot: Int): NativePlayer {
        val singleton = GameEngine::class.java.getDeclaredField("al").apply { isAccessible = true }
        if (singleton.get(null) != null) return NativePlayer(slot)
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run {
            isAccessible = true
            get(null) as Unsafe
        }
        val engine = unsafe.allocateInstance(com.corrodinggames.rts.game.i::class.java)
        singleton.set(null, engine)
        return try {
            NativePlayer(slot)
        } finally {
            if (singleton.get(null) === engine) singleton.set(null, null)
        }
    }

    @Test fun nativeDisplayReadsGoThroughTheGeneratedHooks() {
        val root = Toml.decodeFromString(RootInfo.serializer(), File("build/generated/config.toml").readText())
        val hooks = root.redirectFieldReadInfos.filter { it.hookMethod in setOf(
            "displayOwnerName", "displayLeaderboardName", "displayStatsName", "displayPlayerListName",
            "displayChatSender", "displaySystemChat",
        ) }.toSet()
        assertEquals(6, hooks.size)
        val playerList = hooks.single { it.hookMethod == "displayPlayerListName" }
        assertEquals("com.corrodinggames.rts.gameFramework.j.ad", playerList.className)
        assertEquals("H()V", playerList.method + playerList.methodDesc)
        val chatAccess = root.setInterfaceOnInfos.single { it.interfaceName == ChatRowAccess::class.java.name }
        val previousLibraries = GameLibraries.includes.toSet()
        val previousRoot = Builder.rootInfo
        try {
            GameLibraries.includes.clear()
            val library = GameLibraries.`game-lib`
            GameLibraries.includes.add(library)
            library.load(File("../lib/game-lib.jar"))
            Builder.rootInfo = RootInfo(setInterfaceOnInfos = setOf(chatAccess), redirectFieldReadInfos = hooks)
            Builder.applyConfig()

            val pool = library.classTree.defPool
            hooks.forEach { hook ->
                val target = pool.get(hook.className)
                val behavior = if (hook.method == "<init>") {
                    target.getConstructor(hook.methodDesc)
                } else target.getMethod(hook.method, hook.methodDesc)
                var remainingFieldReads = 0
                var hookCalls = 0
                behavior.instrument(object : ExprEditor() {
                    override fun edit(access: FieldAccess) {
                        if (access.isReader && access.className == hook.fieldClassName && access.fieldName == hook.fieldName) {
                            remainingFieldReads++
                        }
                    }

                    override fun edit(call: MethodCall) {
                        if (call.className == hook.hookClassName && call.methodName == hook.hookMethod) hookCalls++
                    }
                })
                assertEquals(0, remainingFieldReads, hook.signature())
                assertTrue(hookCalls > 0, hook.signature())
            }
            val chat = pool.get(chatAccess.targetClassName)
            assertTrue(chat.classFile.interfaces.contains(chatAccess.interfaceName))
            assertNotNull(chat.getDeclaredMethod("getNativeSender"))
            assertNotNull(chat.getDeclaredMethod("getNativeMessage"))
            hooks.map { it.className }.distinct().forEach { assertTrue(pool.get(it).toBytecode().isNotEmpty()) }
        } finally {
            Builder.rootInfo = previousRoot
            GameLibraries.includes.clear()
            GameLibraries.includes.addAll(previousLibraries)
        }
    }
}
