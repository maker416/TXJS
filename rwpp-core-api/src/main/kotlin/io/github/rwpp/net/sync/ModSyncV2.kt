/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant

internal const val SYNC_V2 = "/api/v2/mod-sync"
internal val syncJson = Json { ignoreUnknownKeys = true }
internal fun syncPath(value: String): String = URLEncoder.encode(value, "UTF-8")
internal fun String.jsonBody() = toRequestBody("application/json; charset=utf-8".toMediaType())

@Serializable
internal data class SyncCapabilities(
    @SerialName("api_versions") val versions: List<Int> = emptyList(),
    @SerialName("base_path") val path: String = SYNC_V2,
    @SerialName("max_plan_files") val maxFiles: Int = 8,
    @SerialName("max_parallel_uploads") val uploads: Int = 3,
    @SerialName("max_parallel_downloads") val downloads: Int = 4,
) {
    val uploadBatch get() = minOf(maxFiles, uploads, 3).coerceAtLeast(1)
    val downloadBatch get() = minOf(maxFiles, downloads, 4).coerceAtLeast(1)
}

internal fun ModSyncCapabilities.version2(): SyncCapabilities? {
    val caps = modSync?.takeIf { 2 in it.versions } ?: return null
    // 只允许同一节点提供的已知接口，能力响应不得改变认证请求的目的地。
    if (caps.path != SYNC_V2) throw ModSyncException("invalid_mod_sync_path", null)
    return caps
}

@Serializable
internal data class PublishedRoom(
    @SerialName("manifest_id") val id: String,
    @SerialName("room_status") val status: String,
    @SerialName("game_version") val game: String = "",
    @SerialName("host_units_checksum") val checksum: Long? = null,
    val mods: List<SyncModDescriptor>? = null,
) {
    fun manifest(): RoomManifestResponse {
        require(id.isNotBlank() && (status == SyncStatus.PREPARING || status == SyncStatus.READY && mods != null))
        val sizes = mutableMapOf<String, Long>()
        for (mod in mods.orEmpty()) {
            val file = mod.toNetwork()
            val previous = sizes.put(file.normalizedSha256, file.payloadSize)
            require(previous == null || previous == file.payloadSize)
        }
        return RoomManifestResponse(status, game, mods.orEmpty(), checksum, id)
    }
}

internal fun requireVersion(actual: String, expected: String) {
    if (actual.isBlank() || actual != expected) throw ModSyncException("manifest_changed", 409)
}

internal fun Response.syncFailure(): ModSyncException {
    val error = runCatching { syncJson.decodeFromString<ErrorResponse>(body?.string().orEmpty()) }.getOrNull()
    val reason = error?.code?.ifBlank { error.error }.orEmpty().ifBlank { "HTTP $code" }
    val retry = header("Retry-After")?.toLongOrNull()?.takeIf { it > 0 }
    return ModSyncException(reason, code, retry, error?.scope.orEmpty(), error?.retryAfterMs)
}

internal suspend fun <T> retryControl(call: suspend () -> T): T {
    var retries = 0
    while (true) {
        try {
            return call()
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (retries >= 2) throw e
            val failure = e as? ModSyncException
            if (failure != null && (failure.statusCode !in listOf(408, 429, 500, 502, 503, 504) ||
                    failure.message == "origin_write_paused")) throw e
            val seconds = failure?.retryAfterSeconds
            if (seconds != null && seconds > 20) throw e
            val wait = seconds?.times(1000) ?: failure?.retryAfterMs ?: (400L shl retries)
            if (wait > 20_000) throw e
            delay(wait.coerceAtLeast(100))
            retries++
        }
    }
}

// 签名地址与控制接口分离。只有双方均为回环地址时才允许本机 HTTP 联调。
internal fun signedUrl(base: HttpUrl, raw: String): HttpUrl {
    val url = raw.toHttpUrlOrNull() ?: throw ModSyncException("invalid_storage_url", null)
    fun HttpUrl.local() = host == "127.0.0.1" || host == "::1" || host == "localhost"
    if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
        (!url.isHttps || url.port != 443) && !(base.local() && url.local())) {
        throw ModSyncException("invalid_storage_url", null)
    }
    return url
}

internal fun String.expired(): Boolean = isNotBlank() && runCatching {
    !Instant.parse(this).isAfter(Instant.now())
}.getOrDefault(true)
