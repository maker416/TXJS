/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.core

import io.github.rwpp.game.GameRoom
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Proxy
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ServerMapCommandsTest {
    @Test
    fun readsAllCataloguePagesAndSubmitsTheExactPath() = runBlocking {
        Socket().use { socket ->
            ServerMapCommands.onSocketConnected(socket)
            val selected = "子目录/守望莱茵 \"10p\".tmx"
            val longPath = "a".repeat(180) + "/长名称.tmx"
            val maps = listOf("1.tmx", "2.tmx", "3.tmx", "4.tmx", longPath, selected)
            val sent = mutableListOf<String>()
            val room = room { command ->
                sent += command
                when (command) {
                    ".map list custom 1" -> {
                        respond(socket, "地图目录 CUSTOM 1/2（6 项）", source = 77)
                        // Observed on a real TServer connection: row frames precede the header, in reverse order.
                        maps.take(5).flatMap { it.chunked(180) }.asReversed().forEach { respond(socket, it) }
                        respond(socket, "地图目录 CUSTOM 1/2（6 项）")
                    }
                    ".map list custom 2" -> {
                        respond(socket, "地图目录 CUSTOM 2/2（6 项）")
                        respond(socket, selected)
                    }
                    ".map set custom \"子目录/守望莱茵 \\\"10p\\\".tmx\"" ->
                        respond(socket, "已选择地图：$selected")
                    else -> error("Unexpected command $command")
                }
            }

            assertEquals(maps, ServerMapCommands.list(room))
            ServerMapCommands.select(room, selected)
            assertEquals(3, sent.size)
        }
    }

    @Test
    fun serverPermissionDenialIsReportedAsFailure() = runBlocking {
        Socket().use { socket ->
            ServerMapCommands.onSocketConnected(socket)
            val room = room {
                respond(socket, "已选择地图：1.tmx", source = 7)
                respond(socket, "没有执行此命令的权限")
            }
            assertEquals("没有执行此命令的权限", assertFailsWith<IllegalStateException> {
                ServerMapCommands.select(room, "1.tmx")
            }.message)
        }
    }

    private fun room(send: (String) -> Unit): GameRoom =
        Proxy.newProxyInstance(GameRoom::class.java.classLoader, arrayOf(GameRoom::class.java)) { _, method, args ->
            when (method.name) {
                "isHostServer" -> true
                "isHost" -> false
                "sendChatMessage" -> send(args[0] as String)
                else -> error("Unexpected room operation " + method.name)
            }
        } as GameRoom

    private fun respond(socket: Socket, text: String, source: Int = 0) {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeUTF(text)
            it.writeByte(3)
            it.writeBoolean(true)
            it.writeUTF("SERVER")
            it.writeInt(source)
            it.writeInt(5)
        }
        ServerMapCommands.receiveReply(socket, bytes.toByteArray())
    }
}
