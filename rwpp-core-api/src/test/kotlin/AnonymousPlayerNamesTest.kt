/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import io.github.rwpp.game.AnonymousPlayerNames
import io.github.rwpp.game.ConnectingPlayer
import io.github.rwpp.game.GameRoom
import io.github.rwpp.game.Player
import java.lang.reflect.Proxy
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AnonymousPlayerNamesTest {
    @AfterTest
    fun reset() {
        AnonymousPlayerNames.clear()
    }

    @Test
    fun selfKeepsOriginalNameAndOthersNumberInSlotOrder() {
        val room = stub<GameRoom>()
        val self = player("Self", 1)
        val first = player("Ada", 0)
        val second = player("张三", 5)
        val hidden = player("列表探测器", 2)

        AnonymousPlayerNames.begin(room) { it != "列表探测器" }
        AnonymousPlayerNames.observe(room, listOf(second, self, first, hidden), self)

        assertEquals("Ada", first.name)
        assertEquals("Self", AnonymousPlayerNames.displayName(self))
        assertEquals("匿名玩家1", AnonymousPlayerNames.displayName(first))
        assertEquals("匿名玩家2", AnonymousPlayerNames.displayName(second))
        assertEquals("Player '匿名玩家1' moved to Self's team",
            AnonymousPlayerNames.displayText("Player 'Ada' moved to Self's team"))
        assertEquals("匿名玩家2加入了房间", AnonymousPlayerNames.displayText("张三加入了房间"))
        assertEquals("Player Adam", AnonymousPlayerNames.displayText("Player Adam"))

        val moved = player("Ada", 7)
        val newcomer = player("Carol", 0)
        AnonymousPlayerNames.observe(room, listOf(newcomer, self, second, moved), self)
        assertEquals("匿名玩家1", AnonymousPlayerNames.displayName("Ada", 7))
        assertEquals("匿名玩家3", AnonymousPlayerNames.displayName(newcomer))
    }

    @Test
    fun namedAnnouncementsMaskVictimsAndKillersButHumanChatStaysVerbatim() {
        val room = stub<GameRoom>()
        val self = player("Self", 0)
        val first = player("测试蓝队", 1)
        val second = player("测试红队", 2)
        val bot = player("AI - Hard", 3, ai = true)
        AnonymousPlayerNames.begin(room)
        AnonymousPlayerNames.observe(room, listOf(self, first, second, bot), self)

        val message = "测试红队 离开了对局（可能已断线）。"
        val masked = "匿名玩家2 离开了对局（可能已断线）。"
        assertEquals(masked, AnonymousPlayerNames.displayChatBody("系统", message))
        assertEquals(masked, AnonymousPlayerNames.displayChatBody(null, message))
        assertEquals("匿名玩家1击杀了匿名玩家2，Self 获胜", AnonymousPlayerNames.displayChatBody(
            "AI - Hard", "测试蓝队击杀了测试红队，Self 获胜"))
        assertEquals(message, AnonymousPlayerNames.displayChatBody(first.name, message))
        assertEquals(message, AnonymousPlayerNames.displayChatBody(self.name, message))
        assertEquals("匿名玩家: $masked", AnonymousPlayerNames.displayChatLine("系统: $message"))
        assertEquals("匿名玩家1: $message", AnonymousPlayerNames.displayChatLine("测试蓝队: $message"))
        assertEquals("测试红队", second.name)
    }

    @Test
    fun lateAnnouncementsKeepTheDepartedAliasUntilTheSessionEnds() {
        val room = stub<GameRoom>()
        val self = player("Self", 0)
        val former = player("Ada", 1)
        val replacement = player("Ada2", 1)
        AnonymousPlayerNames.begin(room)
        AnonymousPlayerNames.observe(room, listOf(self, former), self)
        AnonymousPlayerNames.observe(room, listOf(self, replacement), self)

        assertEquals("匿名玩家1", AnonymousPlayerNames.displayName("Ada", 1))
        assertEquals("匿名玩家2", AnonymousPlayerNames.displayName("Ada2", 1))
        assertEquals("player '匿名玩家1' disconnected (Team B)",
            AnonymousPlayerNames.displayChatBody("", "player 'Ada' disconnected (Team B)"))
        val defeat = "Ada was defeated by Ada2"
        assertEquals("匿名玩家1 was defeated by 匿名玩家2", AnonymousPlayerNames.displayChatBody("Server", defeat))
        AnonymousPlayerNames.clear()
        assertEquals(defeat, AnonymousPlayerNames.displayChatBody("Server", defeat))
        assertEquals("Ada: $defeat", AnonymousPlayerNames.displayChatLine("Ada: $defeat"))
        AnonymousPlayerNames.begin(room)
        AnonymousPlayerNames.observe(room, listOf(self), self)
        assertEquals(defeat, AnonymousPlayerNames.displayText(defeat))
    }

    @Test
    fun lateLocalSlotConfirmationRestoresSelfWithoutChangingOtherAliases() {
        val room = stub<GameRoom>()
        val other = player("蓝队", 0)
        val self = player("蓝队: 队长", 1)
        val roster = listOf(other, self)
        AnonymousPlayerNames.begin(room)
        AnonymousPlayerNames.observe(room, roster, ConnectingPlayer)
        assertEquals("匿名玩家2", AnonymousPlayerNames.displayName(self.name))
        AnonymousPlayerNames.observe(room, roster, self)

        assertEquals(self.name, AnonymousPlayerNames.displayName(self.name))
        assertEquals("蓝队: 队长 击败了 匿名玩家1", AnonymousPlayerNames.displayText("蓝队: 队长 击败了 蓝队"))
        assertEquals("蓝队: 队长: 蓝队", AnonymousPlayerNames.displayChatLine("蓝队: 队长: 蓝队"))
    }

    @Test
    fun duplicateNamesAreResolvedBySlotAndARegularSessionUsesOriginalNames() {
        val room = stub<GameRoom>()
        val self = player("Same", 2)
        val other = player("Same", 6)
        AnonymousPlayerNames.begin(room)
        AnonymousPlayerNames.observe(room, listOf(self, other), self)

        assertEquals("Same", AnonymousPlayerNames.displayName("Same", 2))
        assertEquals("匿名玩家1", AnonymousPlayerNames.displayName("Same", 6))
        assertEquals("匿名玩家", AnonymousPlayerNames.displayName("Same"))
        assertEquals("匿名玩家", AnonymousPlayerNames.displayName("Unknown"))

        AnonymousPlayerNames.clear()
        assertFalse(AnonymousPlayerNames.enabled)
        assertEquals("Same", AnonymousPlayerNames.displayName(other))
    }

    private fun player(name: String, slot: Int, ai: Boolean = false): Player = stub { method ->
        when (method) {
            "getName" -> name
            "getSpawnPoint" -> slot
            "isAI" -> ai
            else -> error(method)
        }
    }

    private inline fun <reified T> stub(crossinline handle: (String) -> Any? = { error(it) }): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.first()
                "hashCode" -> System.identityHashCode(proxy)
                else -> handle(method.name)
            }
        } as T
}
