/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.TimeUnit

/** 仅在本机内存中记录网络与线路；跨房间复用，但不持久化网络标识。 */
internal class ModCacheRoutes(private val clock: () -> Long = System::nanoTime) {
    private data class Key(val network: Long, val route: String)
    private class State {
        var probe: CompletableDeferred<Unit>? = null
        var available = false
        var updated = 0L
    }
    private val routes = mutableMapOf<Key, State>()
    private val cooldown = TimeUnit.MINUTES.toNanos(5)

    /** 试连只持有到首批有效数据。单文件错误、取消会释放等待者，不封锁整条线路。 */
    class Permit(private val finish: (Boolean?) -> Unit) {
        fun started() = finish(true)
        fun offline() = finish(false)
        fun release() = finish(null)
    }

    suspend fun acquire(network: Long, route: String, force: Boolean = false): Permit? {
        val key = Key(network, route)
        while (true) {
            currentCoroutineContext().ensureActive()
            val waiting = synchronized(routes) {
                val now = clock()
                routes.entries.removeAll { it.value.probe == null && now - it.value.updated >= cooldown }
                val state = routes[key]
                if (state?.probe != null) return@synchronized state.probe!!
                if (state != null && !state.available && !force) return null
                val entry = state ?: State().also { routes[key] = it }
                val probe = if (entry.available) null else CompletableDeferred<Unit>()
                entry.probe = probe
                entry.updated = now
                return Permit { result ->
                    synchronized(routes) {
                        if (routes[key] === entry) {
                            if (result == false) {
                                // 已经放行的其它文件仍可继续，但不能清掉此次冷却。
                                routes[key] = State().also { it.updated = clock() }
                            } else if (probe != null && entry.probe === probe) {
                                entry.probe = null
                                if (result == true) entry.available = true else routes.remove(key)
                            }
                        }
                    }
                    probe?.complete(Unit)
                }
            }
            waiting.await()
        }
    }

    companion object { val shared = ModCacheRoutes() }
}
