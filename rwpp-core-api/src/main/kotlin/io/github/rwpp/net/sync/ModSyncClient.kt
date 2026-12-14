/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import io.github.rwpp.game.mod.ModPayload
import io.github.rwpp.game.mod.NetworkModDescriptor
import io.github.rwpp.logger
import io.github.rwpp.net.useCancellable
import io.github.rwpp.net.useCancellableAsync
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

private const val API_PREFIX = "/api/v1"
private const val SECRET_HEADER = "X-Secret"
private const val PEER_SECRET_HEADER = "X-Peer-Secret"
private const val CURRENT_MOD_NAME_MAX_BYTES = 256
private const val BUFFER_SIZE = 64 * 1024
private const val JOIN_MANIFEST_TIMEOUT_MS = 2_000L
private const val R2_SYNC_POLL_MS = 2_000L
private const val R2_SYNC_TIMEOUT_MS = 10 * 60 * 1_000L

private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
private val OCTET_STREAM_MEDIA_TYPE = "application/octet-stream".toMediaType()

/**
 * 同步服务器调用失败。
 *
 * [statusCode] 为服务端返回的 HTTP 状态码（含 4xx/5xx）；
 * 网络层失败（连接失败、超时、下载数据不完整）时为 null。
 */
class ModSyncException(
    message: String,
    val statusCode: Int?,
    val retryAfterSeconds: Long? = null,
    val scope: String = "",
    val retryAfterMs: Long? = null,
) : IOException(message)

private class InvalidBlob(message: String) : IOException(message)
private class R2UploadHttpFailure(val statusCode: Int) : IOException("R2 upload HTTP $statusCode")

private class UploadByteCounter(private val maximum: Long) {
    var value: Long = 0
        private set

    fun reset() {
        value = 0
    }

    fun add(bytes: Long) {
        if (bytes <= 0) return
        value = if (maximum >= 0) value + minOf(bytes, maximum - value) else value + bytes
    }
}

/**
 * 模组同步服务器（Go 端 relaymod）的 HTTP 客户端。
 *
 * - 全部方法为 suspend，并在 [Dispatchers.IO] 上执行，支持协程取消（取消即中断底层 OkHttp 调用）；
 * - 加入者多 [baseUrls] failover：网络错误与 5xx 换地址，4xx 立即失败；
 * - 房主固定使用声明支持账号认证和所需上传协议的 HTTPS 节点（本机联调允许回环 HTTP）；
 * - 服务端错误体会按 [ErrorResponse] 解析，提取其中的 `error` 作为异常信息。
 */
class ModSyncClient(
    baseUrls: List<String>,
    private val client: OkHttpClient,
    private val hostCredentials: ModSyncCredentials? = null,
    private val isHostSessionCurrent: () -> Boolean = { true },
) {
    /** 规范化后的 baseUrl 列表（trim 并去掉尾部斜杠，丢弃空白项）。 */
    private val baseUrls: List<String> = baseUrls
        .map { it.trim().trimEnd('/') }
        .filter { it.isNotEmpty() }

    init {
        require(this.baseUrls.isNotEmpty()) { "ModSyncClient 至少需要一个同步服务器 baseUrl" }
    }

    private val json = Json {
        // 容忍服务端后续新增字段，避免老客户端解析失败
        ignoreUnknownKeys = true
    }

    /**
     * blob 下载专用客户端。
     * [readTimeout] 是**块与块之间**的空闲超时：15s 会把 TTFB/短暂卡顿误判失败；
     * 10 分钟又会让中途断流的进度条假死很久。60s 空闲即重试，整次调用最多 15 分钟。
     */
    private val blobClient: OkHttpClient by lazy {
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.MINUTES)
            .build()
    }

    // Signed URLs are bearer credentials. Keep account cookies, authenticators and logging interceptors
    // out of cross-origin requests, including HTTP challenges and redirects.
    private val storageHttp by lazy {
        blobClient.newBuilder().apply {
            interceptors().clear()
            networkInterceptors().clear()
        }.eventListener(EventListener.NONE)
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .build()
    }

    // 房主固定在验证过能力的节点；不把凭据发往旧节点，也不把状态散落到多个镜像。
    private val hostHttp by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false).build() }
    private val verificationHttp by lazy {
        hostHttp.newBuilder().readTimeout(3, TimeUnit.MINUTES).callTimeout(4, TimeUnit.MINUTES).build()
    }
    private val anonymousHttp by lazy {
        hostHttp.newBuilder().apply { interceptors().clear(); networkInterceptors().clear() }
            .cache(null).cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE).build()
    }
    private val hostMutex = kotlinx.coroutines.sync.Mutex()
    private var hostBaseUrl: String? = null
    private var hostV2: SyncCapabilities? = null
    private var rainyunOnly = false

    private suspend fun selectedHost(originOnly: Boolean = false) = hostMutex.withLock {
        val base = hostBaseUrl ?: selectHostServer(originOnly).also { hostBaseUrl = it }
        if (originOnly && !rainyunOnly) throw ModSyncException("authenticated_upload_unavailable", 503)
        base
    }

    /** 开房前只探测公开能力，不发送账号凭据；成功后本次分享固定使用该节点。 */
    suspend fun prepareHostUpload(originOnly: Boolean = false) = withContext(Dispatchers.IO) {
        if (hostCredentials == null) throw ModSyncException("account_login_required", 401)
        if (!isHostSessionCurrent()) throw ModSyncException("account_session_changed", 401)
        selectedHost(originOnly)
        if (!isHostSessionCurrent()) throw ModSyncException("account_session_changed", 401)
    }

    private suspend fun <T> hostRequest(
        path: String,
        customize: Request.Builder.() -> Unit,
        checkSession: Boolean = true,
        transport: OkHttpClient = hostHttp,
        onSuccess: (Response) -> T,
    ): T = withContext(Dispatchers.IO) {
        val credentials = hostCredentials ?: throw ModSyncException("account_login_required", 401)
        if (checkSession && !isHostSessionCurrent()) throw ModSyncException("account_session_changed", 401)
        val base = selectedHost()
        if (checkSession && !isHostSessionCurrent()) throw ModSyncException("account_session_changed", 401)
        val request = Request.Builder().url(base + path)
            .header("X-App-Key", credentials.appKey)
            .header("Authorization", "Bearer ${credentials.token}")
            .apply(customize).build()
        transport.useCancellable(request) { response ->
            if (!response.isSuccessful) throw response.toModSyncException()
            onSuccess(response)
        }
    }

    private suspend fun selectHostServer(originOnly: Boolean): String {
        var lastNetworkFailure: IOException? = null
        var needsHttps = false
        for (base in baseUrls) {
            currentCoroutineContext().ensureActive()
            val origin = base.toHttpUrlOrNull() ?: continue
            try {
                val caps = anonymousHttp.useCancellable(Request.Builder().url("$base$API_PREFIX/capabilities").build()) { response ->
                    if (!response.isSuccessful) null
                    else json.decodeFromString<ModSyncCapabilities>(response.body?.string().orEmpty())
                }
                if (caps == null || caps.protocolVersion < 2 || !caps.uploadAuthRequired || !caps.uploadEnabled) continue
                val v2 = caps.version2()
                val originCapable = v2 != null || caps.rainyunDirectUpload
                if (!originCapable && (originOnly || !caps.r2DirectUpload)) continue
                if (origin.isHttps || origin.isLoopback()) {
                    hostV2 = v2
                    rainyunOnly = originCapable
                    return base
                }
                needsHttps = true
            } catch (e: CancellationException) { throw e }
              catch (e: IOException) { currentCoroutineContext().ensureActive(); lastNetworkFailure = e }
              catch (e: kotlinx.serialization.SerializationException) { /* 旧节点不接收凭据。 */ }
        }
        lastNetworkFailure?.let { throw it }
        if (needsHttps) throw ModSyncException("authenticated_upload_requires_https", 503)
        throw ModSyncException("authenticated_upload_unavailable", 503)
    }

    /** 新分享只允许雨云原件；没有 v2 声明的旧雨云节点沿用其原有确认流程。 */
    suspend fun shareMods(
        room: RoomRegisterRequest,
        payloads: List<ModPayload>,
        onRegistered: () -> Unit = {},
        onProgress: (Int, Long, ModTransferStage?) -> Unit = { _, _, _ -> },
    ) = withContext(Dispatchers.IO) {
        require(room.mods == payloads.map { it.descriptor.toSync() })
        prepareHostUpload(originOnly = true)
        val caps = hostV2
        if (caps != null) {
            val origin = selectedHost().toHttpUrl()
            val uploader = OriginUpload(caps, origin, storageHttp, isHostSessionCurrent) { path, method, body ->
                hostRequest(SYNC_V2 + path, {
                    header(SECRET_HEADER, room.secret)
                    method(method, body?.jsonBody())
                }) { it.body?.string().orEmpty() }
            }
            uploader.publish(room, payloads, onRegistered, onProgress)
        } else {
            register(room)
            onRegistered()
            val missing = checkFiles(room.key, room.secret, room.mods.map { it.sha256 }).toMutableSet()
            var bytes = 0L
            payloads.forEachIndexed { index, payload ->
                val file = payload.descriptor
                if (missing.remove(file.normalizedSha256)) {
                    var stage: ModTransferStage? = null
                    var sent = 0L
                    uploadFileWithStages(room.key, file.normalizedSha256, room.secret, payload.file, { progress ->
                        sent = (file.payloadSize * progress).toLong()
                        onProgress(index, bytes + sent, stage)
                    }, { stage = it; onProgress(index, bytes + sent, it) })
                }
                bytes += file.payloadSize
                onProgress(index + 1, bytes, null)
            }
            markReady(room.key, room.secret)
        }
    }

    /**
     * 注册房间同步记录（status=preparing）。对应 `POST /rooms`。
     * secret 随请求体传输；重复 key 且 secret 不匹配时服务端返回 409（抛 [ModSyncException]）。
     */
    suspend fun register(req: RoomRegisterRequest) {
        hostRequest("$API_PREFIX/rooms", {
            post(json.encodeToString(req).toRequestBody(JSON_MEDIA_TYPE))
        }) { }
    }

    /** 标记房间全部模组已上传完毕（status=ready）。对应 `POST /rooms/{key}/ready`。 */
    suspend fun markReady(key: String, secret: String) {
        hostRequest("$API_PREFIX/rooms/${enc(key)}/ready", {
            header(SECRET_HEADER, secret)
            post(EMPTY_BODY)
        }) { }
    }

    /** 为房间追加别名（发布到列表后绑定 `sid:<server_id>`）。对应 `POST /rooms/{key}/alias`。 */
    suspend fun addAlias(key: String, secret: String, alias: String) {
        hostRequest("$API_PREFIX/rooms/${enc(key)}/alias", {
            header(SECRET_HEADER, secret)
            post(json.encodeToString(AliasRequest(alias)).toRequestBody(JSON_MEDIA_TYPE))
        }) { }
    }

    /** 心跳续期房间记录（推荐每 60s 一次）。对应 `POST /rooms/{key}/heartbeat`。 */
    suspend fun heartbeat(key: String, secret: String) {
        hostRequest("$API_PREFIX/rooms/${enc(key)}/heartbeat", {
            header(SECRET_HEADER, secret)
            post(EMPTY_BODY)
        }) { }
    }

    /** 注销房间同步记录并解除 blob 引用。对应 `DELETE /rooms/{key}`。 */
    suspend fun unregister(key: String, secret: String) {
        hostRequest("$API_PREFIX/rooms/${enc(key)}", checkSession = false, customize = {
            header(SECRET_HEADER, secret)
            delete()
        }) { }
    }

    /**
     * 批量查询服务端缺失的 blob。对应 `POST /files/check`（key 以查询参数附带，强制校验账号归属与房间清单）。
     *
     * @return 服务端尚不存在的 sha256 列表（需要上传的）。
     */
    suspend fun checkFiles(key: String, secret: String, hashes: List<String>): List<String> {
        val encodedKey = enc(key)
        return hostRequest("$API_PREFIX/files/check?key=$encodedKey", {
            header(SECRET_HEADER, secret)
            post(json.encodeToString(FilesCheckRequest(hashes.distinct())).toRequestBody(JSON_MEDIA_TYPE))
        }) { response ->
            json.decodeFromString<FilesCheckResponse>(response.body?.string().orEmpty()).missing
        }
    }

    /**
     * 领取 R2 上传票据，直传模组 blob，再向同步节点确认供服务端校验 SHA-256。
     *
     * @param onProgress 按缓冲区回调上传进度（0..1）。
     */
    suspend fun uploadFile(
        key: String,
        sha256: String,
        secret: String,
        bytes: ByteArray,
        onProgress: (Float) -> Unit = {},
    ) {
        uploadFileWithStages(key, sha256, secret, bytes, onProgress) {}
    }

    suspend fun uploadFileWithStages(
        key: String,
        sha256: String,
        secret: String,
        bytes: ByteArray,
        onProgress: (Float) -> Unit = {},
        onStage: (ModTransferStage) -> Unit = {},
    ) {
        val uploadedBytes = UploadByteCounter(bytes.size.toLong())
        uploadBody(key, sha256, secret, progressRequestBody(bytes, onProgress, uploadedBytes), uploadedBytes, onStage)
    }

    /** Upload an immutable snapshot; retries reopen the file instead of retaining it in memory. */
    suspend fun uploadFile(
        key: String,
        sha256: String,
        secret: String,
        file: File,
        onProgress: (Float) -> Unit = {},
    ) {
        uploadFileWithStages(key, sha256, secret, file, onProgress) {}
    }

    suspend fun uploadFileWithStages(
        key: String,
        sha256: String,
        secret: String,
        file: File,
        onProgress: (Float) -> Unit = {},
        onStage: (ModTransferStage) -> Unit = {},
    ) {
        val size = file.length()
        val uploadedBytes = UploadByteCounter(size)
        val context = currentCoroutineContext()
        val body = object : RequestBody() {
            override fun contentType() = OCTET_STREAM_MEDIA_TYPE
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                uploadedBytes.reset()
                val buffer = ByteArray(BUFFER_SIZE)
                var sent = 0L
                file.inputStream().use { input ->
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        sink.write(buffer, 0, count)
                        sent += count
                        uploadedBytes.add(count.toLong())
                        if (sent > size) throw IOException("Upload snapshot changed")
                        onProgress(if (size == 0L) 1f else sent.toFloat() / size)
                    }
                }
                if (sent != size) throw IOException("Upload snapshot changed")
                onProgress(1f)
            }
        }
        uploadBody(key, sha256, secret, body, uploadedBytes, onStage)
    }

    private suspend fun uploadBody(
        key: String,
        sha256: String,
        secret: String,
        body: RequestBody,
        uploadedBytes: UploadByteCounter,
        onStage: (ModTransferStage) -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(sha256.matches(Regex("[0-9a-fA-F]{64}"))) { "Invalid mod SHA-256" }
        prepareHostUpload()
        val origin = selectedHost().toHttpUrl()
        val path = "$API_PREFIX/files/$sha256"
        val query = "?key=${enc(key)}"
        val contentLength = body.contentLength()

        for (ticketAttempt in 0..1) {
            val ticket = retryTransfer {
                hostRequest("$path/upload-ticket$query", {
                    header(SECRET_HEADER, secret)
                    post(EMPTY_BODY)
                }) { json.decodeFromString<ModUploadTicket>(it.body?.string().orEmpty()) }
            }
            if (ticket.alreadyPresent) {
                if (ticket.provider.equals("rainyun", ignoreCase = true) &&
                    ticket.r2SyncStatus.lowercase() != "synced") {
                    if (ticket.r2SyncStatus.equals("failed", ignoreCase = true)) {
                        throw ModSyncException("Rainyun R2 sync failed", 502)
                    }
                    onStage(ModTransferStage.SYNCING_R2)
                    awaitR2Sync(key, sha256, secret, body.contentLength())
                }
                return@withContext
            }
            if (ticket.uploadId.isBlank()) throw ModSyncException("Invalid mod upload ticket", null)
            val provider = ticket.provider.lowercase()
            if (rainyunOnly && provider != "rainyun") throw ModSyncException("invalid_upload_target", null)
            if (provider !in setOf("r2", "rainyun")) throw ModSyncException("Unsupported mod upload provider", null)
            val uploadUrl = uploadStorageUrl(origin, ticket.url, provider, ticket.endpointHost)
            validateUploadHeaders(ticket, provider, contentLength)
            val request = Request.Builder().url(uploadUrl).put(body)
            ticket.headers.forEach { (name, value) ->
                if (!name.equals("content-length", ignoreCase = true)) request.header(name, value)
            }
            val put = request.build()
            onStage(if (provider == "rainyun") ModTransferStage.UPLOADING_RAINYUN else ModTransferStage.UPLOADING_R2)
            val uploadStartedAt = System.currentTimeMillis()
            try {
                retryTransfer {
                    if (!isHostSessionCurrent()) throw ModSyncException("account_session_changed", 401)
                    storageHttp.useCancellable(put) { response ->
                        if (!response.isSuccessful && response.code != 412)
                            throw R2UploadHttpFailure(response.code)
                    }
                }
            } catch (cancelled: CancellationException) {
                reportUploadFailure(
                    key, sha256, secret, ticket, provider, uploadedBytes.value, null,
                    System.currentTimeMillis() - uploadStartedAt, outcome = "interrupted",
                )
                throw cancelled
            } catch (uploadError: IOException) {
                val statusCode = (uploadError as? R2UploadHttpFailure)?.statusCode
                    ?: (uploadError as? ModSyncException)?.statusCode
                if (statusCode == 403 && ticketAttempt == 0) continue
                reportUploadFailure(
                    key, sha256, secret, ticket, provider, uploadedBytes.value, statusCode,
                    System.currentTimeMillis() - uploadStartedAt,
                )
                // R2 access errors are separate from relay account authentication.
                if (uploadError is R2UploadHttpFailure) {
                    throw ModSyncException("${provider.replaceFirstChar { it.uppercase() }} upload HTTP ${uploadError.statusCode}", null)
                }
                throw uploadError
            }
            // Keep retrying the receipt for the same uploaded object if the Worker or relay disconnects.
            val completion = retryTransfer {
                hostRequest("$path/complete$query", {
                    header(SECRET_HEADER, secret)
                    post(json.encodeToString(ModUploadCompletion(ticket.uploadId, provider)).toRequestBody(JSON_MEDIA_TYPE))
                }, transport = verificationHttp) { response ->
                    json.decodeFromString<ModUploadCompletionResponse>(response.body?.string().orEmpty().ifBlank { "{}" })
                }
            }
            if (provider == "rainyun") {
                val initialStatus = completion.r2SyncStatus.lowercase()
                if (initialStatus !in setOf("pending", "syncing", "synced", "failed")) {
                    throw ModSyncException("Invalid Rainyun R2 sync status", null)
                }
                if (initialStatus == "failed") throw ModSyncException("Rainyun R2 sync failed", 502)
                if (initialStatus == "pending" || initialStatus == "syncing") {
                    onStage(ModTransferStage.SYNCING_R2)
                    awaitR2Sync(key, sha256, secret, body.contentLength())
                }
            }
            return@withContext
        }
    }

    private fun validateUploadHeaders(ticket: ModUploadTicket, provider: String, contentLength: Long) {
        val headers = ticket.headers.entries.associate { it.key.lowercase() to it.value }
        if (headers.size != ticket.headers.size ||
            headers.keys.any { it.any(Char::isWhitespace) } ||
            headers.values.any { '\r' in it || '\n' in it }) {
            throw ModSyncException("Invalid mod upload headers", null)
        }
        val declaredLength = headers["content-length"]
        if (declaredLength != null && declaredLength != contentLength.toString()) {
            throw ModSyncException("Invalid mod upload content length", null)
        }
        if (provider == "r2" &&
            (headers.keys.any { it !in setOf("if-none-match", "content-length") } ||
                headers["if-none-match"] != "*" || declaredLength != contentLength.toString())) {
            throw ModSyncException("Invalid R2 upload headers", null)
        }
        if (headers.keys.any { it in setOf("connection", "transfer-encoding", "cookie", "proxy-authorization") }) {
            throw ModSyncException("Invalid mod upload headers", null)
        }
    }

    private suspend fun awaitR2Sync(key: String, sha256: String, secret: String, expectedSize: Long) {
        val deadline = System.currentTimeMillis() + R2_SYNC_TIMEOUT_MS
        while (true) {
            currentCoroutineContext().ensureActive()
            if (System.currentTimeMillis() >= deadline) throw ModSyncException("Rainyun R2 sync timed out", 504)
            delay(R2_SYNC_POLL_MS)
            val status = retryTransfer {
                hostRequest("$API_PREFIX/files/$sha256/sync-status?key=${enc(key)}", {
                    header(SECRET_HEADER, secret)
                    get()
                }) { response -> json.decodeFromString<ModSyncFileStatus>(response.body?.string().orEmpty()) }
            }
            if (status.sha256.isNotBlank() && !status.sha256.equals(sha256, ignoreCase = true)) {
                throw ModSyncException("Rainyun sync status hash does not match the uploaded mod", null)
            }
            if (status.size != expectedSize) {
                throw ModSyncException("Rainyun sync status size does not match the uploaded mod", null)
            }
            when (status.status.lowercase()) {
                "synced" -> return
                "pending", "syncing" -> Unit
                "failed" -> throw ModSyncException(status.error.ifBlank { "Rainyun R2 sync failed" }, 502)
                else -> throw ModSyncException("Invalid Rainyun R2 sync status", null)
            }
        }
    }

    private suspend fun reportUploadFailure(
        key: String,
        sha256: String,
        secret: String,
        ticket: ModUploadTicket,
        provider: String,
        bytes: Long,
        statusCode: Int?,
        durationMs: Long,
        outcome: String = "failed",
    ) {
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(3_000L) {
                    hostRequest("$API_PREFIX/files/$sha256/upload-report?key=${enc(key)}", {
                        header(SECRET_HEADER, secret)
                        post(json.encodeToString(
                            ModUploadFailureReport(
                                ticket.uploadId, provider, outcome, bytes, statusCode,
                                durationMs.coerceAtLeast(0L),
                            )
                        ).toRequestBody(JSON_MEDIA_TYPE))
                    }) { }
                }
            } catch (error: Exception) {
                logger.warn("Mod upload failure report failed: ${error.message}")
            }
        }
    }

    private suspend fun <T> retryTransfer(operation: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return operation()
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                if (attempt == 2) throw error
                val response = error as? ModSyncException
                val statusCode = response?.statusCode ?: (error as? R2UploadHttpFailure)?.statusCode
                if (statusCode != null && statusCode !in setOf(408, 429, 500, 502, 503, 504)) throw error
                val retryAfter = response?.retryAfterSeconds
                if (retryAfter != null && retryAfter > 20) throw error
                delay(retryAfter?.times(1_000) ?: (400L shl attempt))
                attempt++
            }
        }
    }

    private fun HttpUrl.isLoopback() = host in setOf("127.0.0.1", "::1", "localhost")

    private fun uploadStorageUrl(origin: HttpUrl, raw: String, provider: String, endpointHost: String): HttpUrl {
        val url = raw.toHttpUrlOrNull()
        val localTest = origin.isLoopback() && url?.isLoopback() == true
        if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            !url.isHttps && !localTest || url.port != 443 && !localTest) {
            throw ModSyncException("Invalid mod storage URL", null)
        }
        when (provider) {
            "r2" -> if (!localTest && !url.host.endsWith(".r2.cloudflarestorage.com")) {
                throw ModSyncException("Invalid R2 upload URL", null)
            }
            "rainyun" -> {
                val expectedHost = endpointHost.trim().lowercase()
                if (expectedHost.isBlank() || url.host.lowercase() != expectedHost) {
                    throw ModSyncException("Rainyun upload host does not match ticket", null)
                }
            }
            else -> throw ModSyncException("Unsupported mod storage provider", null)
        }
        return url
    }

    private fun storageUrl(origin: HttpUrl, raw: String, upload: Boolean): HttpUrl {
        val url = if (upload) raw.toHttpUrlOrNull() else origin.resolve(raw)
        val localTest = origin.isLoopback() && url?.isLoopback() == true
        val sameOriginRead = !upload && url?.scheme == origin.scheme && url.host == origin.host && url.port == origin.port
        if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            !url.isHttps && !localTest && !sameOriginRead ||
            upload && !localTest && (url.port != 443 || !url.host.endsWith(".r2.cloudflarestorage.com"))) {
            throw ModSyncException("Invalid mod storage URL", null)
        }
        return url
    }

    /**
     * 查询房间同步清单。对应 `GET /rooms/{key}`。
     *
     * @return 清单响应；404（无同步记录）时返回 null 而非抛异常。
     */
    suspend fun fetchManifest(key: String): RoomManifestResponse? = try {
        guestPlan?.let { plan ->
            retryControl { plan.manifest(key) }.also { guestVersion = it.manifestId }
        } ?: withFailover("$API_PREFIX/rooms/${enc(key)}", { get() }) { response, _ ->
            json.decodeFromString<RoomManifestResponse>(response.body?.string().orEmpty())
        }
    } catch (e: ModSyncException) {
        if (e.statusCode == 404) null else throw e
    }

    data class LocatedManifest(val manifest: RoomManifestResponse, val client: ModSyncClient)

    private var guestPlan: ModDownloadPlan? = null
    private var guestVersion: String? = null
    private val guestCaps = mutableMapOf<String, SyncCapabilities?>()
    private val discoveryMutex = kotlinx.coroutines.sync.Mutex()

    private suspend fun guestProtocol(base: String): SyncCapabilities? = discoveryMutex.withLock {
        if (base in guestCaps) return@withLock guestCaps[base]
        val request = Request.Builder().url("$base$API_PREFIX/capabilities").build()
        val caps = anonymousHttp.useCancellableAsync(request) { response ->
            when {
                response.code == 404 -> null
                !response.isSuccessful -> throw response.syncFailure()
                else -> json.decodeFromString<ModSyncCapabilities>(response.body?.string().orEmpty()).version2()
            }
        }
        guestCaps[base] = caps
        caps
    }

    /** 仅发现阶段搜索镜像；选定节点后清单、Presence 和计划均固定在这里。 */
    suspend fun locateManifest(key: String, networkKey: () -> Long = { 0L }): LocatedManifest? {
        var failure: IOException? = null
        for (base in baseUrls) {
            currentCoroutineContext().ensureActive()
            try {
                val caps = guestProtocol(base)
                val pinned = ModSyncClient(listOf(base), anonymousHttp)
                val manifest = if (caps != null) {
                    val relay = ModDownloadPlan(base, caps, anonymousHttp, storageHttp, networkKey)
                    pinned.guestPlan = relay
                    relay.manifest(key).also { pinned.guestVersion = it.manifestId }
                } else {
                    val request = Request.Builder().url("$base$API_PREFIX/rooms/" + enc(key)).build()
                    anonymousHttp.useCancellableAsync(request) { response ->
                        if (!response.isSuccessful) throw response.syncFailure()
                        json.decodeFromString<RoomManifestResponse>(response.body?.string().orEmpty()).also { room ->
                            room.mods.forEach { it.toNetwork() }
                        }
                    }
                }
                return LocatedManifest(manifest, pinned)
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (e is ModSyncException && e.statusCode == 404) continue
                if (e is ModSyncException && e.statusCode in 400..499) throw e
                failure = e
            } catch (e: IllegalArgumentException) {
                failure = IOException("Invalid mod sync manifest", e)
            }
        }
        failure?.let { throw it }
        return null
    }

    /** Ordinary entry treats relay discovery as optional, with one deadline across keys and mirrors. */
    suspend fun locateManifestForJoin(
        keys: List<String>,
        timeoutMillis: Long = JOIN_MANIFEST_TIMEOUT_MS,
        networkKey: () -> Long = { 0L },
    ): Pair<LocatedManifest, String>? {
        if (keys.isEmpty()) return null
        return withTimeoutOrNull(timeoutMillis) {
            for (key in keys) {
                try {
                    val found = locateManifest(key, networkKey)
                    if (found != null) return@withTimeoutOrNull found to key
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    logger.debug("Skipping unavailable mod sync manifest for join (HTTP {}).", (error as? ModSyncException)?.statusCode)
                }
            }
            null
        }
    }

    /**
     * 加入者 upsert 带外同步进度。对应 `PUT /rooms/{key}/peers/{peer_id}`。
     *
     * 新建时 [peerSecret] 可空，服务端返回一次性 secret；更新时必须传入已保存的 secret。
     * @return 新建时返回 `peer_secret`；更新时返回 null。
     */
    suspend fun upsertPeer(
        key: String,
        peerId: String,
        progress: SyncPeerUpsertRequest,
        peerSecret: String? = null,
    ): String? = withFailover("$API_PREFIX/rooms/${enc(key)}/peers/${enc(peerId)}", {
        if (!peerSecret.isNullOrEmpty()) header(PEER_SECRET_HEADER, peerSecret)
        val name = progress.currentModName.takeUtf8(CURRENT_MOD_NAME_MAX_BYTES)
        val body = if (name == progress.currentModName) progress else progress.copy(currentModName = name)
        put(json.encodeToString(body).toRequestBody(JSON_MEDIA_TYPE))
    }) { response, _ ->
        val body = response.body?.string().orEmpty()
        val decoded = json.decodeFromString<SyncPeerProgress>(body)
        decoded.peerSecret.takeIf { it.isNotBlank() }
    }

    /**
     * 加入者清理进度 Presence。对应 `DELETE /rooms/{key}/peers/{peer_id}`（幂等）。
     * 加入者传 [peerSecret]；房主亦可传 [roomSecret]（`X-Secret`）。
     */
    suspend fun deletePeer(
        key: String,
        peerId: String,
        peerSecret: String? = null,
        roomSecret: String? = null,
    ) {
        val customize: Request.Builder.() -> Unit = {
            if (!peerSecret.isNullOrEmpty()) header(PEER_SECRET_HEADER, peerSecret)
            if (!roomSecret.isNullOrEmpty()) header(SECRET_HEADER, roomSecret)
            delete()
        }
        val path = "$API_PREFIX/rooms/${enc(key)}/peers/${enc(peerId)}"
        if (!roomSecret.isNullOrEmpty()) hostRequest(path, customize = customize) { }
        else withFailover(path, customize) { _, _ -> }
    }

    /**
     * 房主清空该房全部 Presence。对应 `DELETE /rooms/{key}/peers`。
     */
    suspend fun clearPeers(key: String, roomSecret: String) {
        hostRequest("$API_PREFIX/rooms/${enc(key)}/peers", {
            header(SECRET_HEADER, roomSecret)
            delete()
        }) { }
    }

    /**
     * 房主拉取未过期的加入者进度列表。对应 `GET /rooms/{key}/peers`（须 [roomSecret]）。
     * 房间不存在时抛 [ModSyncException]（404）。
     */
    suspend fun listPeers(key: String, roomSecret: String): List<SyncPeerProgress> =
        hostRequest("$API_PREFIX/rooms/${enc(key)}/peers", {
            header(SECRET_HEADER, roomSecret)
            get()
        }) { response ->
            json.decodeFromString<SyncPeerListResponse>(response.body?.string().orEmpty()).peers
        }

    /**
     * 加入者以 peer 身份拉取同房间其他加入者的进度列表。对应 `GET /rooms/{key}/peers`，
     * 带 `X-Peer-Secret` 头（区别于房主版的 `X-Secret`）。
     *
     * 响应 JSON 结构与房主版相同（`{"peers": [...]}`），仅字段为子集（不含 ip），
     * 复用 [SyncPeerListResponse] 解析，缺失字段走可空/默认值。
     * 房间不存在或 secret 错误时抛 [ModSyncException]。
     */
    suspend fun listPeersAsPeer(key: String, peerSecret: String): List<SyncPeerProgress> =
        withFailover("$API_PREFIX/rooms/${enc(key)}/peers", {
            header(PEER_SECRET_HEADER, peerSecret)
            get()
        }) { response, _ ->
            json.decodeFromString<SyncPeerListResponse>(response.body?.string().orEmpty()).peers
        }

    /**
     * 使用 charset 名称重载编码路径/查询参数。
     * 勿用 `URLEncoder.encode(String, Charset)`：该重载在 Android API 33 之前不存在，
     * 运行期会抛 [NoSuchMethodError]（本项目 minSdk=26）。
     */
    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    /** 同哈希只下载一次；缓存层按各自名称发布，串行写入，避免并行修改缓存索引。 */
    suspend fun downloadMods(
        room: String,
        manifest: RoomManifestResponse,
        missing: List<NetworkModDescriptor>,
        directory: File,
        store: (NetworkModDescriptor, File) -> Unit,
        onProgress: (NetworkModDescriptor, Int, Float, ModTransferStage?) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val relay = guestPlan
        val version = manifest.manifestId.orEmpty()
        if (relay != null) requireVersion(version, guestVersion.orEmpty())
        val groups = missing.groupBy { it.normalizedSha256 }
        if (relay != null) ModDownloadCheckpoint.prune(directory)
        val writeLock = kotlinx.coroutines.sync.Mutex()
        val progressLock = Any()
        val remaining = groups.keys.toMutableSet()
        var done = 0
        for (hashes in groups.keys.chunked(relay?.caps?.downloadBatch ?: 1)) {
            val items = relay?.let { node ->
                withDownloadRecovery({
                    onProgress(groups.getValue(hashes.first()).first(), done, 0f, ModTransferStage.WAITING_NETWORK)
                }) { node.plan(room, version, hashes) }
            }
            coroutineScope {
                hashes.map { hash -> async {
                    val entries = groups.getValue(hash)
                    val descriptor = entries.first()
                    require(entries.all { it.payloadSize == descriptor.payloadSize })
                    suspend fun receive(staging: File) {
                        var stage: ModTransferStage? = null
                        var fraction = 0f
                        fun emit() = synchronized(progressLock) {
                            // 老版 Presence 每次只能表示一个文件，避免几个并行任务交替刷屏。
                            if (remaining.firstOrNull() == hash) onProgress(descriptor, done, fraction, stage)
                        }
                        val progress: (Float) -> Unit = { fraction = it; emit() }
                        val change: (ModTransferStage) -> Unit = { stage = it; emit() }
                        if (relay != null) {
                            PlannedDownload(relay, room, version, hash, descriptor.payloadSize, progress, change)
                                .download(requireNotNull(items).getValue(hash), staging, checkpoint = true)
                        } else {
                            downloadFileToWithStages(hash, descriptor.payloadSize, staging, room, progress, change)
                        }
                        writeLock.withLock {
                            for (entry in entries.distinctBy { it.cacheKey() }) {
                                currentCoroutineContext().ensureActive()
                                store(entry, staging)
                            }
                        }
                        synchronized(progressLock) {
                            remaining.remove(hash)
                            done += entries.size
                        }
                    }
                    if (relay != null) {
                        val checkpoint = ModDownloadCheckpoint.file(directory, relay.base, room, version, hash, descriptor.payloadSize)
                        ModDownloadCheckpoint.use(checkpoint, descriptor.payloadSize, ::receive)
                    } else {
                        val staging = File.createTempFile("mod-download-", ".tmp", directory)
                        try { receive(staging) } finally { staging.delete() }
                    }
                } }.awaitAll()
            }
        }
    }

    /** Legacy in-memory API. Application transfers use [downloadFileTo]. */
    @Deprecated("Use downloadFileTo to avoid retaining a whole mod in heap")
    suspend fun downloadFile(
        sha256: String,
        expectedSize: Long,
        onProgress: (Float) -> Unit = {},
    ): ByteArray {
        val file = File.createTempFile("rwpp-blob-", ".tmp")
        return try { downloadFileTo(sha256, expectedSize, file, onProgress).readBytes() }
        finally { file.delete() }
    }

    /**
     * Download into a fresh staging file with bounded memory, Range resume and SHA-256 validation.
     * The caller owns a successful file; any failure/cancellation deletes this staging file.
     */
    suspend fun downloadFileTo(
        sha256: String,
        expectedSize: Long,
        target: File,
        onProgress: (Float) -> Unit = {},
    ): File = downloadFileToWithStages(sha256, expectedSize, target, null, onProgress)

    suspend fun downloadFileToWithStages(
        sha256: String,
        expectedSize: Long,
        target: File,
        roomKey: String?,
        onProgress: (Float) -> Unit = {},
        onStage: (ModTransferStage) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        require(expectedSize >= 0 && sha256.matches(Regex("[0-9a-fA-F]{64}")))
        require(!target.exists() || target.length() == 0L) { "Download requires a fresh staging file" }
        guestPlan?.let { relay ->
            val version = checkNotNull(guestVersion)
            val room = requireNotNull(roomKey)
            try {
                val plan = relay.plan(room, version, listOf(sha256))
                PlannedDownload(relay, room, version, sha256, expectedSize, onProgress, onStage)
                    .download(plan.getValue(sha256), target)
                return@withContext target
            } catch (failure: Throwable) {
                target.delete()
                throw failure
            }
        }
        val context = currentCoroutineContext()
        var sources: DownloadSources? = null
        var preferredProvider = "r2"
        var fallbackUsed = false
        val providerBytes = mutableMapOf<String, Long>()
        var completed = false
        var reportAttempted = false
        val transferStartedAt = System.currentTimeMillis()
        try {
            sources = roomKey?.let { lookupDownloadSources(sha256, it) }
            preferredProvider = sources?.primary?.provider?.lowercase() ?: "r2"
            onStage(if (preferredProvider == "rainyun") ModTransferStage.DOWNLOADING_RAINYUN else ModTransferStage.DOWNLOADING_R2)
            RandomAccessFile(target, "rw").use { output ->
                var downloaded = 0L
                var lastError: IOException? = null
                var lastProgress = 0L
                val buffer = ByteArray(BUFFER_SIZE)
                for (attempt in 0 until BLOB_DOWNLOAD_ATTEMPTS) {
                    context.ensureActive()
                    var attemptedProvider = preferredProvider
                    val activeSources = sources
                    try {
                        val customize: Request.Builder.() -> Unit = {
                            get()
                            header("Accept-Encoding", "identity")
                            if (downloaded > 0) header("Range", "bytes=$downloaded-")
                        }
                        val consume: (Response, Call) -> Unit = { response, call ->
                            val endExclusive = when (response.code) {
                                200 -> {
                                    output.setLength(0)
                                    output.seek(0)
                                    downloaded = 0
                                    expectedSize
                                }
                                206 -> {
                                    val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
                                        .matchEntire(response.header("Content-Range").orEmpty())
                                        ?: throw InvalidBlob("Invalid Content-Range")
                                    val start = range.groupValues[1].toLongOrNull()
                                    val end = range.groupValues[2].toLongOrNull()
                                    val total = range.groupValues[3].toLongOrNull()
                                    if (start != downloaded || end == null || end < downloaded ||
                                        total != expectedSize || end >= expectedSize) {
                                        throw InvalidBlob("Content-Range does not match the requested mod")
                                    }
                                    output.seek(downloaded)
                                    end + 1
                                }
                                else -> throw InvalidBlob("Unexpected blob HTTP ${response.code}")
                            }
                            val body = response.body ?: throw InvalidBlob("Empty blob response")
                            if (body.contentLength() >= 0 && body.contentLength() != endExclusive - downloaded) {
                                throw InvalidBlob("Blob Content-Length does not match manifest/range")
                            }
                            val watch = attemptedProvider == "r2" && activeSources?.fallback != null
                            withR2SpeedLimit(context, call, watch) { speed ->
                                val input = body.byteStream()
                                while (true) {
                                    context.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (count.toLong() > endExclusive - downloaded) throw InvalidBlob("Blob exceeds declared size")
                                    // Local disk failure is terminal, not a network retry.
                                    try { output.write(buffer, 0, count) }
                                    catch (error: IOException) { throw InvalidBlob("Cannot write mod staging file: ${error.message}") }
                                    downloaded += count
                                    if (activeSources != null) {
                                        providerBytes[attemptedProvider] =
                                            (providerBytes[attemptedProvider] ?: 0L) + count
                                    }
                                    speed?.received(count, downloaded == expectedSize)
                                    val now = System.currentTimeMillis()
                                    if (expectedSize > 0 && now - lastProgress >= PROGRESS_THROTTLE_MS) {
                                        lastProgress = now
                                        onProgress((downloaded.toDouble() / expectedSize).toFloat())
                                    }
                                }
                            }
                            if (downloaded != endExclusive) throw IOException("Truncated blob response")
                        }
                        if (activeSources == null) {
                            executeBlob("$API_PREFIX/files/$sha256", customize, consume)
                        } else {
                            attemptedProvider = executeDownloadSources(
                                sources = activeSources,
                                preferredProvider = preferredProvider,
                                customize = customize,
                                onProvider = { provider, isFallback, slow ->
                                    attemptedProvider = provider
                                    if (provider == "rainyun") {
                                        if (activeSources.primary.provider.equals("r2", ignoreCase = true)) fallbackUsed = true
                                        preferredProvider = "rainyun"
                                        onStage(
                                            if (slow) ModTransferStage.SLOW_R2_TO_RAINYUN
                                            else if (isFallback) ModTransferStage.FALLING_BACK_TO_RAINYUN
                                            else ModTransferStage.DOWNLOADING_RAINYUN,
                                        )
                                    } else {
                                        onStage(ModTransferStage.DOWNLOADING_R2)
                                    }
                                },
                                onResponse = consume,
                            )
                            preferredProvider = attemptedProvider
                        }
                        if (downloaded != expectedSize) throw IOException("Incomplete blob: $downloaded/$expectedSize")
                        output.seek(0)
                        val digest = MessageDigest.getInstance("SHA-256")
                        while (true) {
                            context.ensureActive()
                            val count = output.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                        }
                        val actual = digest.digest().joinToString("") { "%02x".format(it) }
                        if (!actual.equals(sha256, ignoreCase = true)) throw InvalidBlob("Mod SHA-256 mismatch")
                        context.ensureActive()
                        onProgress(1f)
                        if (activeSources != null) {
                            reportAttempted = true
                            reportDownloadTransfer(
                                sources = activeSources,
                                sha256 = sha256,
                                provider = preferredProvider,
                                fallbackFrom = if (fallbackUsed) activeSources.primary.provider.lowercase() else null,
                                outcome = "success",
                                bytes = expectedSize,
                                providerBytes = providerBytes.toMap(),
                                durationMs = System.currentTimeMillis() - transferStartedAt,
                            )
                        }
                        completed = true
                        return@withContext target
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: InvalidBlob) {
                        throw error
                    } catch (error: ModSyncException) {
                        if (error.statusCode == 416) {
                            output.setLength(0)
                            output.seek(0)
                            downloaded = 0
                        } else if (error.statusCode != null && error.statusCode in 400..499) throw error
                        lastError = error
                    } catch (error: IOException) {
                        context.ensureActive()
                        if (sources?.fallback != null && attemptedProvider == "r2") {
                            preferredProvider = "rainyun"
                            fallbackUsed = true
                            onStage(ModTransferStage.FALLING_BACK_TO_RAINYUN)
                        }
                        lastError = error
                    }
                }
                throw lastError ?: IOException("Mod download failed")
            }
        } catch (error: CancellationException) {
            val activeSources = sources
            if (!reportAttempted && activeSources != null) {
                reportAttempted = true
                reportDownloadTransfer(
                    activeSources, sha256, preferredProvider,
                    if (fallbackUsed) activeSources.primary.provider.lowercase() else null,
                    "interrupted", target.length(), providerBytes.toMap(), System.currentTimeMillis() - transferStartedAt,
                )
            }
            throw error
        } catch (error: Exception) {
            val activeSources = sources
            if (!reportAttempted && activeSources != null) {
                reportAttempted = true
                reportDownloadTransfer(
                    activeSources, sha256, preferredProvider,
                    if (fallbackUsed) activeSources.primary.provider.lowercase() else null,
                    "failed", target.length(), providerBytes.toMap(), System.currentTimeMillis() - transferStartedAt,
                )
            }
            throw error
        } finally {
            if (!completed) target.delete()
        }
    }

    private data class DownloadSources(
        val base: HttpUrl,
        val primary: ModDownloadSource,
        val fallback: ModDownloadSource?,
        val reportToken: String,
    )

    private suspend fun lookupDownloadSources(sha256: String, roomKey: String): DownloadSources? {
        return try {
            withFailover("$API_PREFIX/files/$sha256/download-sources?key=${enc(roomKey)}", { get() }) { response, base ->
                val decoded = json.decodeFromString<ModDownloadSourcesResponse>(response.body?.string().orEmpty())
                val primary = decoded.primary ?: throw InvalidBlob("Missing primary mod download source")
                val primaryProvider = primary.provider.lowercase()
                if (primaryProvider !in setOf("r2", "rainyun")) throw InvalidBlob("Invalid primary mod download provider")
                val fallback = decoded.fallback?.also {
                    if (primaryProvider == "r2" && it.provider.lowercase() != "rainyun") {
                        throw InvalidBlob("Invalid fallback mod download provider")
                    }
                }
                val origin = base.toHttpUrl()
                val normalizedPrimary = primary.copy(url = downloadSourceUrl(origin, primary.url).toString())
                val normalizedFallback = fallback?.takeIf { primaryProvider == "r2" }?.let { source ->
                    source.copy(url = downloadSourceUrl(origin, source.url).toString())
                }
                DownloadSources(origin, normalizedPrimary, normalizedFallback, decoded.reportToken)
            }
        } catch (error: ModSyncException) {
            if (error.statusCode == 404 || error.statusCode in 500..599) null else throw error
        } catch (error: InvalidBlob) {
            logger.warn("Mod download sources were invalid: ${error.message}; trying the legacy download route")
            null
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            logger.warn("Mod download source discovery failed: ${error.message}; trying the legacy download route")
            null
        }
    }

    private fun downloadSourceUrl(origin: HttpUrl, raw: String): HttpUrl {
        val url = raw.toHttpUrlOrNull() ?: origin.resolve(raw)
        val localTest = origin.isLoopback() && url?.isLoopback() == true
        if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null ||
            !url.isHttps && !localTest || url.port != 443 && !localTest) {
            throw InvalidBlob("Invalid mod download source URL")
        }
        return url
    }

    private suspend fun executeDownloadSources(
        sources: DownloadSources,
        preferredProvider: String,
        customize: Request.Builder.() -> Unit,
        onProvider: (String, Boolean, Boolean) -> Unit,
        onResponse: (Response, Call) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val primary = sources.primary
        val fallback = sources.fallback
        val candidates = when {
            preferredProvider == primary.provider.lowercase() -> listOfNotNull(primary, fallback)
            fallback?.provider?.equals(preferredProvider, ignoreCase = true) == true -> listOf(fallback)
            else -> listOf(primary)
        }
        var lastError: IOException? = null
        candidates.forEachIndexed { index, source ->
            coroutineContext.ensureActive()
            val isFallback = source.provider.lowercase() != primary.provider.lowercase()
            onProvider(source.provider.lowercase(), isFallback, lastError is SlowR2)
            val request = Request.Builder().url(source.url).apply(customize).build()
            var succeeded = false
            try {
                val call = storageHttp.newCall(request)
                call.useCancellable { response ->
                    when {
                        response.isSuccessful -> { onResponse(response, call); succeeded = true }
                        response.isRedirect -> { downloadRedirect(response, customize, onResponse); succeeded = true }
                        response.code == 416 -> throw response.toModSyncException()
                        response.code == 401 || response.code == 403 || response.code == 404 || response.code == 408 ||
                            response.code == 429 || response.code in 500..599 -> {
                            lastError = response.toModSyncException()
                        }
                        else -> throw response.toModSyncException()
                    }
                }
                if (succeeded) return@withContext source.provider.lowercase()
            } catch (error: CancellationException) {
                throw error
            } catch (error: InvalidBlob) {
                throw error
            } catch (error: ModSyncException) {
                if (error.statusCode == 416) throw error
                if (error.statusCode == 401 || error.statusCode == 403 || error.statusCode == 404 || error.statusCode == 408 ||
                    error.statusCode == 429 || error.statusCode in 500..599) {
                    lastError = error
                } else throw error
            } catch (error: IOException) {
                coroutineContext.ensureActive()
                lastError = error
            }
        }
        throw lastError ?: IOException("No mod download source succeeded")
    }

    private suspend fun reportDownloadTransfer(
        sources: DownloadSources,
        sha256: String,
        provider: String,
        fallbackFrom: String?,
        outcome: String,
        bytes: Long,
        providerBytes: Map<String, Long>,
        durationMs: Long,
    ) {
        if (sources.reportToken.isBlank()) return
        val request = Request.Builder()
            .url(sources.base.newBuilder().encodedPath("$API_PREFIX/files/$sha256/transfer-report").build())
            .post(json.encodeToString(ModTransferReport(
                sources.reportToken, provider, fallbackFrom, outcome, bytes, providerBytes,
                durationMs.coerceAtLeast(0L),
            ))
                .toRequestBody(JSON_MEDIA_TYPE))
            .build()
        try {
            withContext(NonCancellable) {
                withTimeoutOrNull(3_000L) {
                    storageHttp.useCancellable(request) { response ->
                        if (!response.isSuccessful) logger.warn("Mod transfer report returned HTTP ${response.code}")
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            logger.warn("Mod transfer report failed: ${error.message}")
        }
    }

    private fun progressRequestBody(
        bytes: ByteArray,
        onProgress: (Float) -> Unit,
        uploadedBytes: UploadByteCounter,
    ): RequestBody =
        object : RequestBody() {
            override fun contentType(): MediaType = OCTET_STREAM_MEDIA_TYPE

            override fun contentLength(): Long = bytes.size.toLong()

            override fun writeTo(sink: BufferedSink) {
                uploadedBytes.reset()
                if (bytes.isEmpty()) {
                    onProgress(1f)
                    return
                }
                var offset = 0
                while (offset < bytes.size) {
                    val count = minOf(BUFFER_SIZE, bytes.size - offset)
                    sink.write(bytes, offset, count)
                    uploadedBytes.add(count.toLong())
                    sink.flush()
                    offset += count
                    onProgress(offset.toFloat() / bytes.size)
                }
            }
        }

    /**
     * blob 下载专用 failover：连不上 / 5xx 换下一个地址。
     * 已经开始读 body 后断流不再换镜像（已收字节留给外层 Range 续传），避免下一台 404 把整次下载判死。
     */
    private suspend fun executeBlob(
        path: String,
        customize: Request.Builder.() -> Unit,
        onResponse: (Response, Call) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            var lastError: IOException? = null
            var startedBody = false
            for (base in baseUrls) {
                coroutineContext.ensureActive()
                val request = Request.Builder()
                    .url(base + path)
                    .apply(customize)
                    .build()
                try {
                    val call = blobClient.newCall(request)
                    call.useCancellable { response ->
                        when {
                            response.isSuccessful -> {
                                startedBody = true
                                onResponse(response, call)
                                return@withContext
                            }
                            response.isRedirect -> {
                                startedBody = true
                                downloadRedirect(response, customize, onResponse)
                                return@withContext
                            }
                            response.code in 500..599 -> {
                                logger.warn("同步服务器 $base 返回 HTTP ${response.code}，尝试下一个地址")
                                lastError = response.toModSyncException()
                            }
                            else -> throw response.toModSyncException()
                        }
                    }
                } catch (e: ModSyncException) {
                    throw e
                } catch (e: IOException) {
                    coroutineContext.ensureActive()
                    lastError = e
                    if (startedBody) {
                        logger.warn("[MODSYNC] blob stream interrupted on $base: ${e.message}")
                        throw e
                    }
                    logger.warn("连接同步服务器 $base 失败：${e.message}，尝试下一个地址")
                }
            }
            throw lastError ?: ModSyncException("没有可用的同步服务器地址", null)
        }
    }

    private suspend fun downloadRedirect(
        redirect: Response,
        customize: Request.Builder.() -> Unit,
        onResponse: (Response, Call) -> Unit,
    ) {
        val origin = redirect.request.url
        var location = redirect.header("Location") ?: throw InvalidBlob("Missing download URL")
        redirect.close()
        var previous = origin
        repeat(5) {
            val url = storageUrl(previous, location, upload = false)
            val request = Request.Builder().url(url).apply(customize).build()
            val call = storageHttp.newCall(request)
            call.useCancellable { response ->
                when {
                    response.isSuccessful -> { onResponse(response, call); return }
                    response.isRedirect -> {
                        location = response.header("Location") ?: throw InvalidBlob("Missing download URL")
                        previous = url
                    }
                    // Return to the room's relay for a fresh ticket with the same Range offset.
                    response.code == 403 -> throw IOException("Mod download ticket expired or refused")
                    else -> throw ModSyncException("Mod storage HTTP ${response.code}", response.code)
                }
            }
        }
        throw InvalidBlob("Too many mod download redirects")
    }

    /**
     * 多 baseUrl 按序 failover：任一地址 2xx 即返回；5xx/网络错误记录后尝试下一个；
     * 收到 4xx 立即失败；房间发现独立处理。
     */
    private suspend fun <T> withFailover(
        path: String,
        customize: Request.Builder.() -> Unit,
        onSuccess: (Response, String) -> T,
    ): T = withContext(Dispatchers.IO) {
        var lastError: IOException? = null
        for (base in baseUrls) {
            coroutineContext.ensureActive()
            val url = (base + path).toHttpUrlOrNull()
            if (url == null) {
                lastError = ModSyncException("Invalid mod sync server URL", null)
                continue
            }
            val request = Request.Builder()
                .url(url)
                .apply(customize)
                .build()
            try {
                // A result wrapper keeps a successful nullable response distinct from trying another mirror.
                val consume: (Response) -> Result<T>? = { response ->
                    when {
                        response.isSuccessful -> Result.success(onSuccess(response, base))
                        response.code in 500..599 -> {
                            logger.warn("同步服务器 $base 返回 HTTP ${response.code}，尝试下一个地址")
                            lastError = response.toModSyncException()
                            null
                        }
                        else -> throw response.toModSyncException()
                    }
                }
                val result = client.useCancellable(request, consume)
                if (result != null) return@withContext result.getOrThrow()
            } catch (e: ModSyncException) {
                throw e
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                logger.warn("连接同步服务器 $base 失败：${e.message}，尝试下一个地址")
                lastError = e
            }
        }
        throw lastError ?: ModSyncException("没有可用的同步服务器地址", null)
    }

    private fun String.takeUtf8(maxBytes: Int): String {
        if (length <= maxBytes / 3) return this
        var bytes = 0
        var end = 0
        while (end < length) {
            val codePoint = codePointAt(end)
            bytes += when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes > maxBytes) return substring(0, end)
            end += Character.charCount(codePoint)
        }
        return this
    }

    private fun Response.toModSyncException(): ModSyncException = syncFailure()

    private companion object {
        val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null, 0, 0)
        const val BLOB_DOWNLOAD_ATTEMPTS = 3
        const val PROGRESS_THROTTLE_MS = 200L
    }
}
