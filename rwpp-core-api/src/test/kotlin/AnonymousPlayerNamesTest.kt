/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import io.github.rwpp.game.AnonymousPlayerNames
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

    private fun player(name: String, slot: Int): Player = stub { method ->
        when (method) {
            "getName" -> name
            "getSpawnPoint" -> slot
            "isAI" -> false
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
