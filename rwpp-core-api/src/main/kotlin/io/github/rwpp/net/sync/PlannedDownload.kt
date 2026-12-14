/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

private class InvalidSource(val reason: String) : IOException(reason)
private class LocalFileFailure(cause: IOException) : IOException("Cannot write mod staging file", cause)

/** 在 OkHttp 回调里等首批数据，DNS 阻塞也不能拖住协程。回调不写文件，只有调用方拥有暂存文件。 */
private suspend fun Call.firstResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            try {
                if (response.code == 200 || response.code == 206) response.body?.source()?.request(1)
            } catch (e: IOException) {
                response.close()
                continuation.resumeWithException(e)
                return
            }
            continuation.resume(response) { _, value, _ -> value.close() }
        }
    })
}

private class Attempt(val source: PlannedSource, val from: String) {
    val start = System.nanoTime()
    var bytes = 0L
    var status = 0
    var outcome = "failed"
    var reason = ""
    fun event(item: PlannedFile) = DownloadEvent(
        item.transfer, source.id, outcome, bytes.coerceAtMost(item.size), status,
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), reason, from, UUID.randomUUID().toString(),
    )
}

internal class PlannedDownload(
    private val relay: ModDownloadPlan,
    private val room: String,
    private val version: String,
    private val hash: String,
    private val size: Long,
    private val onProgress: (Float) -> Unit,
    private val onStage: (ModTransferStage) -> Unit,
) {
    private val buffer = ByteArray(64 * 1024)
    private val reports = DownloadReports(relay::report)
    private var lastProgress = 0L
    private var slowCache = false
    private var resuming = false

    suspend fun download(initial: PlannedFile, target: File, checkpoint: Boolean = false) {
        require(checkpoint || !target.exists() || target.length() == 0L)
        var complete = false
        try {
            RandomAccessFile(target, "rw").use { output ->
                if (!checkpoint) {
                    transfer(initial, output)
                } else {
                    withDownloadRecovery({ onStage(ModTransferStage.WAITING_NETWORK) }, output::length) { retry ->
                        val item = if (retry) relay.plan(room, version, listOf(hash)).getValue(hash) else initial
                        if (item.sha256 != hash || item.size != size) throw ModSyncException("manifest_changed", 409)
                        if (output.length() >= size && size > 0L) {
                            if (output.length() == size && matches(output)) return@withDownloadRecovery
                            output.setLength(0)
                        }
                        resuming = output.length() > 0
                        if (resuming) onProgress((output.length().toDouble() / size).toFloat())
                        transfer(item, output)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            onProgress(1f)
            complete = true
        } finally {
            if (!complete && !checkpoint) target.delete()
            reports.flush()
        }
    }

    private suspend fun transfer(initial: PlannedFile, file: RandomAccessFile) {
        var item = initial
        var renewals = 0
        var originOnly = slowCache && initial.sources.any { it.role == "origin" }
        var from = ""
        var forceCache = false
        var fullRetry = false
        var rangeReset = false
        var originRetries = 0
        suspend fun renew() {
            if (++renewals > 2) throw ModSyncException("source_unavailable", 503)
            item = relay.plan(room, version, listOf(hash)).getValue(hash)
            from = "" // source_id 只能用于签发它的同一份计划。
        }
        repeat(7) {
            currentCoroutineContext().ensureActive()
            if (item.sha256 != hash || item.size != size) throw ModSyncException("manifest_changed", 409)
            val origin = item.sources.firstOrNull { it.role == "origin" }
            // 刷新计划后可能只剩 R2，此时不能因为上一份计划选择过雨云而放弃唯一来源。
            val source = if (originOnly && origin != null) origin else item.sources.firstOrNull()
            if (source == null) {
                delay(item.retryMs.coerceIn(100, 20_000))
                renew()
                return@repeat
            }
            val cache = source.role == "cache"
            if (source.expires.expired()) {
                if (cache && origin != null) originOnly = true else renew()
                return@repeat
            }
            val permit = if (cache) relay.routes.acquire(relay.networkKey(), source.route, forceCache) else null
            if (cache && permit == null) {
                if (origin != null) {
                    originOnly = true
                } else {
                    // 仅有缓存时，先刷新一次；若仍然只有缓存，允许一次有限试连。
                    renew()
                    forceCache = true
                    if (item.sources.any { it.role == "origin" }) originOnly = true
                }
                return@repeat
            }
            val attemptedItem = item
            val attempt = Attempt(source, from)
            try {
                onStage(when {
                    !cache && slowCache -> ModTransferStage.SLOW_R2_TO_RAINYUN
                    resuming && file.length() > 0 -> if (cache) ModTransferStage.RESUMING_R2 else ModTransferStage.RESUMING_RAINYUN
                    cache -> ModTransferStage.DOWNLOADING_R2
                    from.isNotBlank() -> ModTransferStage.FALLING_BACK_TO_RAINYUN
                    else -> ModTransferStage.DOWNLOADING_RAINYUN
                })
                try {
                    readSource(attempt, file, permit, cache && origin != null)
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (error is LocalFileFailure) throw error
                    if (attempt.status == 416 && file.length() == size && matches(file)) {
                        attempt.outcome = "success"
                        return
                    }
                    attempt.reason = when (error) {
                        is SlowR2 -> "slow_download"
                        is InvalidSource -> error.reason
                        is ModSyncException -> "invalid_url"
                        is SocketTimeoutException -> if (attempt.bytes == 0L) "first_byte_timeout" else "read_timeout"
                        else -> if (attempt.bytes == 0L) "connect_failed" else "stream_interrupted"
                    }
                    if (attempt.bytes > 0) attempt.outcome = "interrupted"
                    // 低速只切换本次文件，不触发线路冷却；下一个文件仍然首选 R2。
                    if (error !is SlowR2 && error !is InvalidSource && error !is ModSyncException) permit?.offline()
                    throw error
                }
                if (file.length() != size || !matches(file)) {
                    attempt.reason = "hash_mismatch"
                    throw InvalidSource(attempt.reason)
                }
                attempt.outcome = "success"
                return
            } catch (cancel: CancellationException) {
                attempt.outcome = "interrupted"
                attempt.reason = "cancelled"
                throw cancel
            } catch (error: IOException) {
                if (error is LocalFileFailure) throw error
                currentCoroutineContext().ensureActive()
                val badContent = attempt.reason == "hash_mismatch" || attempt.reason == "excess_bytes"
                if (badContent || attempt.status == 416) {
                    file.setLength(0)
                    file.seek(0)
                    onProgress(0f)
                }
                when {
                    cache && origin != null -> {
                        originOnly = true
                        slowCache = error is SlowR2
                        from = source.id
                    }
                    attempt.status == 416 && !rangeReset -> rangeReset = true
                    !cache && badContent && !fullRetry -> fullRetry = true
                    attempt.status in listOf(401, 403, 404, 410) -> renew()
                    cache && !forceCache && renewals == 0 -> {
                        forceCache = true
                        renew()
                        if (item.sources.any { it.role == "origin" }) originOnly = true
                    }
                    !cache && originRetries++ == 0 && (error !is InvalidSource || attempt.status >= 500) -> delay(300)
                    error !is InvalidSource && error !is ModSyncException -> throw DownloadDisconnected(error)
                    else -> throw ModSyncException("source_unavailable", 503)
                }
            } finally {
                permit?.release()
                if (attemptedItem.report) reports.add(attempt.event(attemptedItem))
            }
        }
        throw ModSyncException("source_unavailable", 503)
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun readSource(
        attempt: Attempt, file: RandomAccessFile, permit: ModCacheRoutes.Permit?, watchSpeed: Boolean,
    ) {
        val context = currentCoroutineContext()
        val offset = local { file.length() }
        val request = Request.Builder().url(signedUrl(relay.origin, attempt.source.url))
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        val call = (if (permit == null) relay.originHttp else relay.cacheHttp).newCall(request)
        val handle = context.job.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) call.cancel()
        }
        try {
            context.ensureActive()
            val response = if (permit == null) call.firstResponse() else {
                withTimeoutOrNull(3_000) { call.firstResponse() } ?: throw SocketTimeoutException("R2 first byte timeout")
            }
            response.use {
                context.ensureActive()
                attempt.status = response.code
                val start = when (response.code) {
                    200 -> 0L
                    206 -> {
                        val range = response.header("Content-Range")
                        if (offset >= size || range != "bytes $offset-${size - 1}/$size") throw InvalidSource("invalid_range")
                        offset
                    }
                    else -> throw InvalidSource("http_${response.code}")
                }
                val body = response.body ?: throw InvalidSource("empty_body")
                if (body.contentLength() >= 0 && body.contentLength() != size - start) throw InvalidSource("invalid_length")
                local {
                    if (start == 0L) file.setLength(0)
                    file.seek(start)
                }
                var written = start
                val input = body.byteStream()
                withR2SpeedLimit(context, call, watchSpeed) { speed ->
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > size - written) throw InvalidSource("excess_bytes")
                        if (attempt.bytes == 0L) permit?.started()
                        attempt.bytes += count
                        local { file.write(buffer, 0, count) }
                        written += count
                        speed?.received(count, written == size)
                        val now = System.nanoTime()
                        if (size > 0 && now - lastProgress >= 200_000_000L) {
                            lastProgress = now
                            onProgress((written.toDouble() / size).toFloat())
                        }
                    }
                    if (written < size) throw IOException("Truncated mod response")
                }
                if (size == 0L) permit?.started()
            }
        } finally {
            handle.dispose()
        }
    }

    private inline fun <T> local(block: () -> T): T = try { block() } catch (e: IOException) { throw LocalFileFailure(e) }

    private suspend fun matches(file: RandomAccessFile): Boolean {
        val context = currentCoroutineContext()
        val digest = MessageDigest.getInstance("SHA-256")
        file.seek(0)
        while (true) {
            context.ensureActive()
            val n = file.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == hash
    }
}
