/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 只有重试耗尽的传输层错误可进入等待；HTTP 拒绝、清单变化、校验或磁盘错误直接返回。 */
internal class DownloadDisconnected(cause: IOException) : IOException("Download interrupted", cause)

/** 只限制断网后的重试窗口，不给恢复后的正常大文件下载添加短超时。 */
internal suspend fun <T> withDownloadRecovery(
    onWaiting: () -> Unit,
    downloaded: () -> Long = { 0L },
    nanoTime: () -> Long = System::nanoTime,
    request: suspend (retry: Boolean) -> T,
): T {
    var offlineAt: Long? = null
    var backoff = 2_000L
    var furthest = downloaded()
    while (true) {
        try {
            return request(offlineAt != null)
        } catch (e: DownloadDisconnected) {
            currentCoroutineContext().ensureActive()
            val now = nanoTime()
            // 恢复后大文件可能又传了几分钟。只有断点向前推进才算新的中断，重放旧字节不能无限续期。
            val position = downloaded()
            if (position > furthest) {
                furthest = position
                offlineAt = now
                backoff = 2_000L
            }
            val start = offlineAt ?: now.also { offlineAt = it }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(now - start)
            if (elapsed + backoff > 120_000L) throw e
            onWaiting()
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(10_000L)
        }
    }
}

/** 只保存未校验的文件前缀，重新进入同一房间仍须申请新计划，不能直接交给游戏。 */
internal object ModDownloadCheckpoint {
    private val name = Regex("mod-download-[0-9a-f]{64}[.]part")
    private val active = mutableSetOf<File>()
    private val lifetime = TimeUnit.HOURS.toMillis(24)
    private const val MAX_SAVED = 512L * 1024 * 1024

    fun file(directory: File, base: String, room: String, version: String, hash: String, size: Long): File {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in listOf(base, room, version, hash, size.toString())) {
            digest.update(field.toByteArray())
            digest.update(0)
        }
        val id = digest.digest().joinToString("") { "%02x".format(it) }
        return File(directory, "mod-download-$id.part")
    }

    @Synchronized
    fun prune(directory: File) {
        val cutoff = System.currentTimeMillis() - lifetime
        var remaining = MAX_SAVED
        directory.listFiles().orEmpty().filter {
            it !in active && name.matches(it.name) && !Files.isSymbolicLink(it.toPath()) && it.isFile
        }.sortedByDescending { it.lastModified() }.forEach { file ->
            val size = file.length()
            if (file.lastModified() < cutoff || size == 0L || size > remaining) file.delete()
            else remaining -= size
        }
    }

    suspend fun use(file: File, size: Long, download: suspend (File) -> Unit) {
        // 旧任务尚在退出时，新任务不能复用它的写句柄。
        val owner = synchronized(this) { active.add(file) }
        val target = if (owner) file else File.createTempFile("mod-download-", ".tmp", file.parentFile)
        var keep = false
        try {
            check(!Files.isSymbolicLink(target.toPath()))
            download(target)
        } catch (error: Exception) {
            keep = owner && (error is DownloadDisconnected || error is CancellationException) &&
                target.length() in 1L until size
            throw error
        } finally {
            if (!keep) target.delete()
            if (owner) synchronized(this) { active.remove(file) }
            if (keep) prune(file.parentFile!!)
        }
    }
}
