/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import io.github.rwpp.game.mod.ModPayload
import io.github.rwpp.net.useCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

@Serializable
private class ManifestWrite(
    @SerialName("operation_id") val operation: String,
    @SerialName("base_manifest_id") val base: String?,
    @SerialName("game_version") val game: String,
    @SerialName("host_units_checksum") val checksum: Long?,
    val mods: List<SyncModDescriptor>,
)

@Serializable
private class OriginState(
    val sha256: String,
    @SerialName("origin_status") val status: String,
    @SerialName("upload_id") val uploadId: String = "",
    val code: String = "",
)

@Serializable
private class SyncState(
    @SerialName("manifest_id") val id: String,
    @SerialName("can_publish") val ready: Boolean,
    @SerialName("retry_after_ms") val retryMs: Long = 1500,
    val files: List<OriginState>,
)

@Serializable
private class UploadFile(
    val sha256: String,
    @SerialName("previous_upload_id") val previous: String? = null,
    val reason: String? = null,
)

@Serializable
private class UploadPlanRequest(
    @SerialName("manifest_id") val id: String,
    @SerialName("supported_methods") val methods: List<String>,
    val files: List<UploadFile>,
)

@Serializable
private class UploadPlan(@SerialName("manifest_id") val id: String, val items: List<UploadAction>)

@Serializable
private class UploadAction(
    val sha256: String,
    val action: String,
    @SerialName("upload_id") val uploadId: String = "",
    val target: UploadTarget? = null,
    val code: String = "",
    val scope: String = "",
    @SerialName("retry_after_ms") val retryMs: Long = 0,
)

@Serializable
private class UploadTarget(
    val method: String,
    val role: String,
    val url: String,
    val headers: Map<String, String>,
    @SerialName("expires_at") val expires: String = "",
)

@Serializable
private class Receipt(
    val sha256: String,
    @SerialName("origin_status") val status: String = "",
    val code: String = "",
    @SerialName("retry_after_ms") val retryMs: Long = 0,
)

@Serializable
private class Published(@SerialName("manifest_id") val id: String, @SerialName("room_status") val status: String)

/** 一个房间一次分享。只有明确的原件缺失才会重新 PUT；分发缓存状态不参与发布。 */
internal class OriginUpload(
    private val caps: SyncCapabilities,
    private val base: HttpUrl,
    storage: OkHttpClient,
    private val isCurrent: () -> Boolean,
    private val call: suspend (path: String, method: String, body: String?) -> String,
) {
    private val putHttp = storage.newBuilder().retryOnConnectionFailure(false).build()

    private suspend inline fun <reified T> control(path: String, method: String, body: String? = null): T {
        val result = retryControl { call(path, method, body) }
        return syncJson.decodeFromString<T>(result)
    }

    suspend fun publish(
        room: RoomRegisterRequest,
        payloads: List<ModPayload>,
        onRegistered: () -> Unit,
        onProgress: (Int, Long, ModTransferStage?) -> Unit,
    ) {
        val path = "/rooms/" + syncPath(room.key)
        suspend fun register(baseId: String?): SyncState {
            val operation = ManifestWrite(UUID.randomUUID().toString(), baseId, room.gameVersion, room.hostUnitsChecksum, room.mods)
            return control("$path/manifest", "PUT", syncJson.encodeToString(operation))
        }
        var state = try {
            register(null)
        } catch (failure: ModSyncException) {
            if (failure.statusCode != 409 || failure.message != "manifest_changed") throw failure
            // 重开分享时旧房间可能还在，只以同一账号和房间密钥读取的当前版本为基线。
            register(control<SyncState>("$path/sync", "GET").id)
        }
        val id = state.id
        val files = payloads.associateBy { it.descriptor.normalizedSha256 }
        val progress = OriginProgress(room.mods, onProgress)
        val attempts = mutableMapOf<String, Int>()
        val recovered = mutableMapOf<String, Int>()
        val checked = mutableSetOf<String>()
        var waitingSince = System.nanoTime()
        var publishRetries = 0
        require(id.isNotBlank())
        onRegistered()
        while (true) {
            currentCoroutineContext().ensureActive()
            requireVersion(state.id, id)
            require(state.files.size == files.size && state.files.map { it.sha256 }.toSet() == files.keys)
            progress.refresh(state.files)
            if (state.ready && state.files.all { it.status == "available" }) {
                try {
                    val result = control<Published>("$path/publish", "POST", syncJson.encodeToString(mapOf("manifest_id" to id)))
                    requireVersion(result.id, id)
                    if (result.status != SyncStatus.READY) throw ModSyncException("files_not_ready", 409)
                    return
                } catch (e: ModSyncException) {
                    if (e.statusCode != 409 || e.message != "files_not_ready" || ++publishRetries > 2) throw e
                }
            }
            var waitMs = state.retryMs
            val pending = mutableListOf<UploadFile>()
            for (file in state.files) {
                when {
                    file.status == "available" || file.status == "verifying" -> continue
                    file.code == "content_mismatch" -> {
                        val snapshot = files.getValue(file.sha256)
                        if (!checked.add(file.sha256) || !snapshot.descriptor.matches(snapshot.file)) {
                            throw ModSyncException(file.code, 422)
                        }
                        pending += UploadFile(file.sha256)
                    }
                    file.status == "uploading" && file.uploadId.isNotBlank() -> {
                        // 上次会话可能已上传，但尚未交回执。先查验这张票，不重复写原件。
                        val count = recovered.getOrDefault(file.uploadId, 0)
                        if (count >= 2) throw ModSyncException("origin_verification_timeout", 504)
                        recovered[file.uploadId] = count + 1
                        waitMs = maxOf(waitMs, complete(file.uploadId, file.sha256))
                    }
                    file.code == "upload_missing" && file.uploadId.isNotBlank() ->
                        pending += UploadFile(file.sha256, file.uploadId, file.code)
                    file.status == "missing" -> pending += UploadFile(file.sha256)
                    file.status != "unavailable" -> throw ModSyncException("invalid_origin_status", null)
                }
            }
            for (batch in pending.chunked(caps.uploadBatch)) {
                val body = UploadPlanRequest(id, listOf("direct_put"), batch)
                val plan = control<UploadPlan>("$path/upload-plan", "POST", syncJson.encodeToString(body))
                requireVersion(plan.id, id)
                require(plan.items.map { it.sha256 }.sorted() == batch.map { it.sha256 }.sorted())
                var blocked: ModSyncException? = null
                val jobs = mutableListOf<UploadAction>()
                for (item in plan.items) {
                    when (item.action) {
                        "reuse" -> progress.available(item.sha256)
                        "wait" -> waitMs = maxOf(waitMs, item.retryMs)
                        "blocked" -> blocked = when (item.code) {
                            "storage_capacity_exceeded" -> ModSyncException(item.code, 507, scope = item.scope)
                            "content_mismatch" -> ModSyncException(item.code, 422)
                            else -> ModSyncException(item.code, 503)
                        }
                        "upload" -> {
                            val count = attempts.getOrDefault(item.sha256, 0)
                            if (count >= 3) throw ModSyncException("upload_missing", 410)
                            attempts[item.sha256] = count + 1
                            jobs += item
                        }
                        else -> throw ModSyncException("invalid_upload_action", null)
                    }
                }
                val delays = coroutineScope {
                    jobs.map { item -> async { put(item, files.getValue(item.sha256), progress) } }.awaitAll()
                }
                if (jobs.isNotEmpty()) waitingSince = System.nanoTime()
                waitMs = maxOf(waitMs, delays.maxOrNull() ?: 0)
                blocked?.let { throw it }
            }
            if (System.nanoTime() - waitingSince > TimeUnit.MINUTES.toNanos(10)) {
                throw ModSyncException("origin_verification_timeout", 504)
            }
            progress.verifying()
            delay(waitMs.coerceIn(100, 20_000))
            state = control("$path/sync", "GET")
        }
    }

    private suspend fun complete(uploadId: String, hash: String): Long {
        val receipt = try {
            control<Receipt>("/uploads/" + syncPath(uploadId) + "/complete", "POST", "{}")
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            // 回执响应丢失、过期或校验失败时，用房间批量状态决定是否需要换票。
            if (e is ModSyncException && e.statusCode !in listOf(408, 410, 422, 429, 500, 502, 503, 504)) throw e
            return (e as? ModSyncException)?.retryAfterMs ?: 1500
        }
        if (receipt.sha256 != hash || receipt.status != "available" && receipt.code != "verifying") {
            throw ModSyncException("invalid_upload_receipt", null)
        }
        return receipt.retryMs
    }

    private suspend fun put(item: UploadAction, payload: ModPayload, progress: OriginProgress): Long {
        val target = item.target ?: throw ModSyncException("invalid_upload_target", null)
        val size = payload.descriptor.payloadSize
        val headers = target.headers.entries.associate { it.key.lowercase() to it.value }
        val url = signedUrl(base, target.url)
        if (item.uploadId.isBlank() || target.method != "PUT" || target.role != "origin" ||
            url.host.endsWith(".r2.cloudflarestorage.com") || headers.size != target.headers.size ||
            headers.keys.any { it != "content-length" && it != "content-type" } ||
            headers["content-length"] != size.toString() ||
            headers["content-type"]?.let { it != "application/octet-stream" } == true) {
            throw ModSyncException("invalid_upload_target", null)
        }
        if (target.expires.expired()) return complete(item.uploadId, item.sha256)
        val context = currentCoroutineContext()
        fun ensureSession() {
            context.ensureActive()
            if (!isCurrent()) throw ModSyncException("account_session_changed", 401)
        }
        val body = object : RequestBody() {
            override fun contentLength() = size
            override fun contentType() = headers["content-type"]?.toMediaTypeOrNull()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                var sent = 0L
                val buffer = ByteArray(64 * 1024)
                payload.file.inputStream().use { input ->
                    while (true) {
                        ensureSession()
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (n > size - sent) throw ModSyncException("upload_snapshot_changed", null)
                        sink.write(buffer, 0, n)
                        sent += n
                        progress.upload(item.sha256, sent)
                    }
                }
                if (sent != size) throw ModSyncException("upload_snapshot_changed", null)
            }
        }
        ensureSession()
        if (!payload.file.isFile || payload.file.length() != size) throw ModSyncException("upload_snapshot_changed", null)
        progress.upload(item.sha256, 0)
        try {
            putHttp.useCancellable(Request.Builder().url(url).put(body).build()) { response ->
                // 存储签名拒绝不是账号失效。即使响应丢失也只提交同一 upload_id。
                if (!response.isSuccessful && response.code !in listOf(401, 403, 408, 412, 429) && response.code < 500) {
                    throw ModSyncException("origin_upload_failed", null)
                }
            }
        } catch (e: ModSyncException) {
            throw e
        } catch (_: IOException) {
            ensureSession()
        }
        ensureSession()
        return complete(item.uploadId, item.sha256)
    }
}

/** 并行写入时合并显示进度；相同哈希只上传一次，清单中的每个名称仍计入完成数。 */
private class OriginProgress(mods: List<SyncModDescriptor>, private val notify: (Int, Long, ModTransferStage?) -> Unit) {
    private val groups = mods.groupBy { it.sha256 }
    private val done = mutableSetOf<String>()
    private val sent = mutableMapOf<String, Long>()
    private var lastUpdate = 0L

    fun refresh(files: List<OriginState>) {
        done.clear()
        files.filter { it.status == "available" }.forEach { available(it.sha256) }
        update(null)
    }

    fun available(hash: String) {
        done.add(hash)
        sent[hash] = groups.getValue(hash).first().size
    }

    @Synchronized
    fun upload(hash: String, bytes: Long) {
        sent[hash] = bytes
        val now = System.nanoTime()
        if (bytes > 0 && now - lastUpdate < 150_000_000) return
        lastUpdate = now
        update(ModTransferStage.UPLOADING_RAINYUN)
    }

    fun verifying() = update(ModTransferStage.VERIFYING_ORIGIN)

    private fun update(stage: ModTransferStage?) {
        notify(done.sumOf { groups.getValue(it).size }, sent.entries.sumOf { (hash, n) -> n * groups.getValue(hash).size }, stage)
    }
}
