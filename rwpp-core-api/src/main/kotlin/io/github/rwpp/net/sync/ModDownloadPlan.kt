/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import io.github.rwpp.net.useCancellableAsync
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

@Serializable
private class PlanRequest(@SerialName("manifest_id") val id: String, val hashes: List<String>)

@Serializable
private class DownloadPlan(@SerialName("manifest_id") val id: String, val items: List<PlannedFile>)

@Serializable
internal class PlannedFile(
    val sha256: String,
    val size: Long,
    @SerialName("transfer_id") val transfer: String = "",
    @SerialName("report_enabled") val report: Boolean = false,
    val sources: List<PlannedSource> = emptyList(),
    val code: String = "",
    @SerialName("retry_after_ms") val retryMs: Long = 0,
)

@Serializable
internal class PlannedSource(
    @SerialName("source_id") val id: String,
    val role: String,
    @SerialName("route_id") val route: String,
    val method: String,
    val url: String,
    @SerialName("expires_at") val expires: String = "",
)

@Serializable
internal class DownloadEvent(
    @SerialName("transfer_id") val transfer: String,
    @SerialName("source_id") val source: String,
    val outcome: String,
    val bytes: Long,
    @SerialName("http_status") val status: Int,
    @SerialName("duration_ms") val duration: Long,
    val reason: String,
    @SerialName("fallback_from") val from: String,
    @SerialName("event_id") val event: String,
)

/** 同一文件多次断网恢复时，按 v2 接口的单次上限分批发送，避免整批被拒收。 */
internal class DownloadReports(private val send: (List<DownloadEvent>) -> Unit) {
    private var pending = mutableListOf<DownloadEvent>()

    fun add(event: DownloadEvent) {
        pending.add(event)
        if (pending.size == 64) flush()
    }

    fun flush() {
        if (pending.isEmpty()) return
        send(pending)
        pending = mutableListOf()
    }
}

/** 固定发现清单的节点。只发送匿名控制请求，报告队列满时放弃统计，不等待回执。 */
internal class ModDownloadPlan(
    val base: String,
    val caps: SyncCapabilities,
    private val http: OkHttpClient,
    storage: OkHttpClient,
    val networkKey: () -> Long,
    val routes: ModCacheRoutes = ModCacheRoutes.shared,
) {
    val origin = base.toHttpUrl()
    val originHttp = storage.newBuilder().retryOnConnectionFailure(false).build()
    val cacheHttp = originHttp.newBuilder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()
    private val reports = http.newBuilder().dispatcher(reportDispatcher).callTimeout(3, TimeUnit.SECONDS).build()
    private fun roomUrl(room: String) = base + SYNC_V2 + "/rooms/" + syncPath(room)

    suspend fun manifest(room: String): RoomManifestResponse {
        val request = Request.Builder().url(roomUrl(room)).get().build()
        return http.useCancellableAsync(request) { response ->
            if (!response.isSuccessful) throw response.syncFailure()
            syncJson.decodeFromString<PublishedRoom>(response.body?.string().orEmpty()).manifest()
        }
    }

    suspend fun plan(room: String, version: String, hashes: List<String>): Map<String, PlannedFile> {
        require(version.isNotBlank() && hashes.isNotEmpty() && hashes.size <= caps.maxFiles)
        val request = Request.Builder().url(roomUrl(room) + "/download-plan")
            .post(syncJson.encodeToString(PlanRequest(version, hashes)).jsonBody()).build()
        val plan = try {
            retryControl {
                http.useCancellableAsync(request) { response ->
                    if (!response.isSuccessful) throw response.syncFailure()
                    syncJson.decodeFromString<DownloadPlan>(response.body?.string().orEmpty())
                }
            }
        } catch (e: IOException) {
            if (e is ModSyncException) throw e
            throw DownloadDisconnected(e)
        }
        requireVersion(plan.id, version)
        require(plan.items.map { it.sha256 }.sorted() == hashes.sorted())
        for (item in plan.items) {
            if (item.sources.isEmpty() && item.code == "source_unavailable") continue
            require(item.sources.map { it.role } in listOf(listOf("cache", "origin"), listOf("cache"), listOf("origin")))
            require(item.transfer.isNotBlank() && item.sources.map { it.id }.distinct().size == item.sources.size)
            require(item.sources.all { it.id.isNotBlank() && it.route.isNotBlank() && it.method == "GET" })
        }
        return plan.items.associateBy { it.sha256 }
    }

    fun report(events: List<DownloadEvent>) {
        if (events.isEmpty() || !slots.tryAcquire()) return
        try {
            val request = Request.Builder().url(base + SYNC_V2 + "/reports")
                .post(syncJson.encodeToString(mapOf("events" to events)).jsonBody()).build()
            reports.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { slots.release() }
                override fun onResponse(call: Call, response: Response) {
                    try { response.close() } finally { slots.release() }
                }
            })
        } catch (_: Exception) {
            slots.release()
        }
    }

    private companion object {
        // 慢报告不能占用清单与下载计划的 OkHttp 并发名额。
        val reportDispatcher = Dispatcher().apply { maxRequests = 2 }
        val slots = Semaphore(16)
    }
}
