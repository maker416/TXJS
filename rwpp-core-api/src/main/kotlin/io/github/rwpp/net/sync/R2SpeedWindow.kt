/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.Call
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

internal class SlowR2 : IOException("R2 download below 1 MiB/s for 10 consecutive seconds")

/** 每次 R2 响应独立计时。按完整的秒分桶，一秒达标就要重新等待十个低速秒。 */
internal class R2SpeedWindow(private val start: Long = System.nanoTime()) {
    private var second = 0L
    private var bytes = 0L
    private var deadline = 10L
    private var complete = false

    @Synchronized
    fun received(count: Int, last: Boolean) {
        complete = last
        if (slow(count)) throw SlowR2()
    }

    // 定时器也会检查，避免第 10 秒正在阻塞读取、必须等下一块数据才能切桶。
    @Synchronized
    fun slow(count: Int = 0, now: Long = System.nanoTime()): Boolean {
        if (complete) return false
        val elapsed = TimeUnit.NANOSECONDS.toSeconds(now - start)
        if (elapsed >= deadline) return true
        if (elapsed > second) {
            second = elapsed
            bytes = 0L
        }
        bytes += count
        if (bytes >= 1024L * 1024) deadline = second + 1 + 10
        return false
    }
}

/** 同步读取可能正阻塞在套接字上；只中止这一次 R2 请求，不取消上层下载协程。 */
internal inline fun <T> withR2SpeedLimit(
    context: CoroutineContext, call: Call, enabled: Boolean, read: (R2SpeedWindow?) -> T,
): T {
    if (!enabled) return read(null)
    val window = R2SpeedWindow()
    val timer = CoroutineScope(context).launch(Dispatchers.Default) {
        do { delay(1000) } while (!window.slow())
        call.cancel()
    }
    try {
        return read(window)
    } catch (e: IOException) {
        context.ensureActive()
        if (call.isCanceled() && window.slow()) throw SlowR2()
        throw e
    } finally {
        timer.cancel()
    }
}
