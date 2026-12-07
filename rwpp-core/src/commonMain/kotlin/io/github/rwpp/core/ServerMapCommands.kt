/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.core

import io.github.rwpp.game.GameRoom
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.net.appearance.IdentityChatCodec
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** TServer's existing player commands send private SERVER-labelled chat frames on the game socket. */
object ServerMapCommands {
    private val socket = AtomicReference<Socket?>()
    private val exchange = AtomicReference<Exchange?>()
    private val mutex = Mutex()

    private val pageHeader = Regex("""^地图目录 CUSTOM (\d{1,3})/(\d{1,3})（(\d{1,4}) 项）(?:；.*)?$""")
    private const val pageSize = 5
    private const val frameLength = 180
    private const val maxMaps = 4096
    private const val selectedPrefix = "已选择地图："

    private class Exchange(val socket: Socket) {
        val replies = Channel<String>(capacity = 32)
    }

    fun onSocketConnected(connected: Socket) {
        socket.set(connected)
        exchange.get()?.takeIf { it.socket !== connected }?.replies?.close(disconnected())
    }

    fun receiveReply(source: Socket?, payload: ByteArray) {
        val current = exchange.get() ?: return
        if (source !== current.socket || source !== socket.get() || current.socket.isClosed) return
        val text = IdentityChatCodec.serverChatText(payload, label = "SERVER", color = 5) ?: return
        current.replies.trySend(text)
    }

    internal suspend fun list(room: GameRoom): List<String> = withExchange { current ->
        val maps = LinkedHashSet<String>()
        var total: Int? = null
        var page = 1
        do {
            val count = current.request(room, ".map list custom $page") {
                val leading = mutableListOf<String>()
                val header = awaitFrame {
                    if (pageHeader.matches(it)) true
                    else {
                        if (leading.size >= 32) throw incomplete()
                        leading.add(it)
                        false
                    }
                }
                val (_, replyPage, replyPages, replyTotal) = pageHeader.matchEntire(header)!!.groupValues
                val expected = replyTotal.toInt()
                if (expected > maxMaps || replyPage.toInt() != page ||
                    replyPages.toInt() != maxOf(1, (expected + pageSize - 1) / pageSize) ||
                    (total != null && total != expected)
                ) throw incomplete()

                // The native transport can send a reply's chat packets in reverse order.
                val buffered = leading.asReversed().iterator()
                suspend fun nextPathFrame(): String = when {
                    buffered.hasNext() -> buffered.next()
                    leading.isEmpty() -> awaitFrame()
                    else -> throw incomplete()
                }
                repeat((expected - maps.size).coerceIn(0, pageSize)) {
                    var path = nextPathFrame()
                    while (!path.endsWith(".tmx", ignoreCase = true) && path.length in (frameLength - 1)..1000) {
                        path += nextPathFrame()
                    }
                    if (!path.endsWith(".tmx", ignoreCase = true) || !maps.add(path)) throw incomplete()
                }
                if (buffered.hasNext()) throw incomplete()
                expected
            }
            total = count
            page++
            if (maps.size < count) delay(150)
        } while (maps.size < count)
        maps.toList()
    }

    internal suspend fun select(room: GameRoom, path: String) = withExchange { current ->
        val argument = path.replace("\\", "\\\\").replace("\"", "\\\"")
        current.request(room, ".map set custom \"$argument\"") {
            val confirmation = selectedPrefix + path
            val leading = mutableListOf<String>()
            var frame = awaitFrame {
                if (it.startsWith(selectedPrefix) && confirmation.startsWith(it)) true
                else {
                    if (confirmation.length > frameLength && leading.size < 8) leading.add(it)
                    false
                }
            }
            if (frame != confirmation) {
                if (leading.isNotEmpty()) frame += leading.asReversed().joinToString("")
                while (frame != confirmation && confirmation.startsWith(frame)) frame += awaitFrame()
            }
            if (frame != confirmation) throw incomplete()
        }
    }

    private suspend fun <T> withExchange(block: suspend (Exchange) -> T): T = mutex.withLock {
        val connected = socket.get()?.takeUnless { it.isClosed } ?: throw disconnected()
        val current = Exchange(connected)
        exchange.set(current)
        try {
            block(current)
        } finally {
            exchange.compareAndSet(current, null)
            current.replies.cancel()
        }
    }

    private suspend fun <T : Any> Exchange.request(
        room: GameRoom,
        command: String,
        reply: suspend Exchange.() -> T,
    ): T {
        if (socket !== ServerMapCommands.socket.get() || socket.isClosed) throw disconnected()
        check(room.isHostServer && !room.isHost)
        room.sendChatMessage(command)
        return withTimeoutOrNull(4_000) { reply() }
            ?: throw IllegalStateException(readI18n("maps.serverTimeout"))
    }

    private suspend fun Exchange.awaitFrame(matches: (String) -> Boolean = { true }): String {
        while (true) {
            val line = replies.receive()
            if (line in commandFailures || line.startsWith("选图失败：") ||
                line.startsWith("目录中没有这张地图") || line.startsWith("页码超出范围")
            ) throw IllegalStateException(line)
            if (matches(line)) return line
        }
    }

    private fun incomplete() = IllegalStateException(readI18n("maps.serverIncomplete"))

    private fun disconnected() = IllegalStateException(readI18n("maps.serverDisconnected"))

    private val commandFailures = setOf(
        "没有执行此命令的权限", "执行权限已失效", "请求过于频繁", "命令队列已满", "地图目录暂不可用",
        "会话或对局代次已过期，请重新输入", "地图目录代次已过期", "命令过长或包含控制字符",
    )
}
