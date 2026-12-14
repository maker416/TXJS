/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 请求与正文消费共用取消句柄，离开 [block] 时关闭响应并释放句柄。
 * 调用方在 IO 上执行；取消必须在 Job 开始取消时触发，不能等阻塞请求结束。
 */
internal suspend inline fun <T> OkHttpClient.useCancellable(
    request: Request,
    block: (Response) -> T,
): T = newCall(request).useCancellable(block)

@OptIn(InternalCoroutinesApi::class)
internal suspend inline fun <T> Call.useCancellable(block: (Response) -> T): T {
    val context = currentCoroutineContext()
    val cancelHandle = context.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause != null) cancel()
    }
    try {
        context.ensureActive()
        return execute().use { response ->
            context.ensureActive()
            val result = block(response)
            context.ensureActive()
            result
        }
    } catch (error: IOException) {
        // Socket 被取消关闭时通常抛 IOException，仍应向上保留协程取消语义。
        context.ensureActive()
        throw error
    } finally {
        cancelHandle.dispose()
    }
}

/** Consume the response in the callback so the caller's deadline also bounds DNS and body reads. */
internal suspend fun <T> OkHttpClient.useCancellableAsync(
    request: Request,
    block: (Response) -> T,
): T = suspendCancellableCoroutine { continuation ->
    val call = newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            val result = runCatching {
                response.use {
                    if (!continuation.isActive) return
                    block(it)
                }
            }
            result.fold(continuation::resume, continuation::resumeWithException)
        }
    })
}
