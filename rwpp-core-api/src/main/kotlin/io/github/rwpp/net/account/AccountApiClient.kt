/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.account

import io.github.rwpp.net.useCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder

private const val API_PREFIX = "/api/v1"
private const val APP_KEY_HEADER = "X-App-Key"
private const val MAX_AVATAR_BYTES = 1024L * 1024
private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null, 0, 0)

/**
 * 统一账号 JSON API 客户端。只实现文档写出的 `/api/v1` 路径。
 *
 * 所有请求带 [APP_KEY_HEADER]；需要登录的接口再加 `Authorization: Bearer`。
 * **不**发送 `X-App-Secret`（增减积分才需要，且不得进客户端）。
 */
class AccountApiClient(
    baseUrl: String,
    private val appKey: String,
    private val http: OkHttpClient,
) {
    private val baseUrl: String = baseUrl.trim().trimEnd('/')

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    init {
        require(baseUrl.isNotBlank()) { "AccountApiClient 需要 baseUrl" }
        require(appKey.isNotBlank()) { "AccountApiClient 需要 AppKey" }
    }

    suspend fun sendEmailCode(email: String, purpose: String): OkResponse =
        postJson("/email/send-code", SendEmailCodeRequest(email, purpose))

    suspend fun register(req: RegisterRequest): AccountUser =
        postJson<RegisterRequest, UserResponse>("/users/register", req, expectedCode = 201).user

    suspend fun login(username: String, password: String): LoginResponse =
        postJson("/users/login", LoginRequest(username, password))

    /** 邮箱 + 密码登录（文档 6.3.1）。 */
    suspend fun loginWithEmail(email: String, password: String): LoginResponse =
        postJson("/users/login/email", EmailLoginRequest(email, password))

    /** 邮箱 + 验证码登录（文档 6.3.2），须先发 `purpose=login` 的验证码。 */
    suspend fun loginWithEmailCode(email: String, code: String): LoginResponse =
        postJson("/users/login/email-code", EmailCodeLoginRequest(email, code))

    suspend fun resetPassword(email: String, code: String, newPassword: String): OkResponse =
        postJson("/users/reset-password", ResetPasswordRequest(email, code, newPassword))

    suspend fun me(token: String): AccountUser =
        getJson<UserResponse>("/users/me", token).user

    suspend fun issueForumTicket(token: String, targetAppCode: String, codeChallenge: String): ForumTicketResponse {
        // Preserve deployed HTTP UAS clients. This request runs in native OkHttp, not in the web page.
        // Continue rejecting URL credentials, query strings and fragments; redirects remain disabled.
        ForumSsoUrls.base(baseUrl)
        return postJson<ForumTicketRequest, ForumTicketResponse>("/sso/forum/tickets", ForumTicketRequest(targetAppCode, codeChallenge), token)
            .also { require(it.ticket.matches(Regex("[a-f0-9]{64}")) && it.expiresIn in 1..60) }
    }

    suspend fun logout(token: String): OkResponse =
        postEmpty("/users/logout", token)

    suspend fun changeNickname(token: String, nickname: String): AccountUser =
        postJson<ChangeNicknameRequest, UserResponse>(
            "/users/change-nickname",
            ChangeNicknameRequest(nickname),
            token,
        ).user

    suspend fun lookup(token: String, username: String): PublicUser =
        getJson<LookupUserResponse>("/users/lookup?username=${enc(username)}", token).user

    suspend fun sendFriendRequest(token: String, username: String): FriendRequestDto =
        postJson<FriendRequestBody, FriendRequestResponse>(
            "/friends/requests",
            FriendRequestBody(username),
            token,
        ).request

    suspend fun listFriendRequests(token: String, box: String): List<FriendRequestDto> =
        getJson<FriendRequestListResponse>("/friends/requests?box=${enc(box)}", token).requests

    suspend fun acceptFriendRequest(token: String, id: Long): FriendRequestDto =
        requestJson<FriendRequestResponse>(
            method = "POST",
            path = "/friends/requests/$id/accept",
            token = token,
            body = EMPTY_BODY,
        ).request

    suspend fun rejectFriendRequest(token: String, id: Long): OkResponse =
        postEmpty("/friends/requests/$id/reject", token)

    suspend fun cancelFriendRequest(token: String, id: Long): OkResponse =
        postEmpty("/friends/requests/$id/cancel", token)

    suspend fun listFriends(token: String): List<FriendItem> =
        getJson<FriendsResponse>("/friends", token).friends

    suspend fun deleteFriend(token: String, userId: Long): OkResponse =
        requestJson(method = "DELETE", path = "/friends/$userId", token = token)

    suspend fun listChats(token: String): List<ChatItem> =
        getJson<ChatsResponse>("/chats", token).chats

    suspend fun sendMessage(token: String, userId: Long, body: String): ChatMessageDto =
        postJson<SendChatRequest, ChatMessageResponse>(
            "/chats/messages",
            SendChatRequest(userId, body),
            token,
        ).message

    suspend fun listMessages(
        token: String,
        conversationId: Long,
        afterId: Long? = null,
        beforeId: Long? = null,
        pageSize: Int? = null,
    ): ChatMessagesResponse {
        val q = buildString {
            append("/chats/").append(conversationId).append("/messages")
            val parts = mutableListOf<String>()
            if (afterId != null) parts += "after_id=$afterId"
            if (beforeId != null) parts += "before_id=$beforeId"
            if (pageSize != null) parts += "page_size=$pageSize"
            if (parts.isNotEmpty()) {
                append('?')
                append(parts.joinToString("&"))
            }
        }
        return getJson(q, token)
    }

    suspend fun markRead(token: String, conversationId: Long, lastMessageId: Long): OkResponse =
        postJson("/chats/$conversationId/read", MarkChatReadRequest(lastMessageId), token)

    /** 查询当前设备尚未确认的消息变更；GET 本身不确认（文档 6.20a）。 */
    suspend fun listMessageChanges(
        token: String,
        clientId: String,
        pageSize: Int = 50,
    ): ChatMessageChangesResponse {
        requireValidChatClientId(clientId)
        require(pageSize in 1..100) { "pageSize 必须为 1～100" }
        return getJson("/chats/message-changes?client_id=${enc(clientId)}&page_size=$pageSize", token)
    }

    /** 只确认已经成功替换的变更 ID；重复确认幂等（文档 6.20b）。 */
    suspend fun ackMessageChanges(token: String, clientId: String, changeIds: List<Long>): OkResponse {
        requireValidChatClientId(clientId)
        require(changeIds.size in 1..100 && changeIds.all { it > 0 }) {
            "changeIds 必须包含 1～100 个正整数"
        }
        return postJson("/chats/message-changes/ack", AckChatMessageChangesRequest(clientId, changeIds), token)
    }

    private fun requireValidChatClientId(clientId: String) {
        require(clientId.matches(Regex("[A-Za-z0-9._:-]{1,64}"))) { "clientId 格式非法" }
    }

    suspend fun getPresence(token: String, userId: Long): PresenceDto =
        getJson<PresenceResponse>("/users/$userId/presence", token).presence

    /** 在线状态心跳（文档 6.23）：无请求体，刷新自己的最后活跃时间。 */
    suspend fun heartbeat(token: String): OkResponse =
        postEmpty("/presence/heartbeat", token)

    suspend fun getPresenceSettings(token: String): PresenceSettings =
        getJson<PresenceSettingsResponse>("/users/me/presence-settings", token).settings

    suspend fun updatePresenceSettings(
        token: String,
        hideFromStrangers: Boolean? = null,
        hideFromFriends: Boolean? = null,
    ): PresenceSettings =
        postJson<UpdatePresenceSettingsRequest, PresenceSettingsResponse>(
            "/users/me/presence-settings",
            UpdatePresenceSettingsRequest(hideFromStrangers, hideFromFriends),
            token,
        ).settings

    suspend fun sendChangeEmailCode(token: String, email: String): OkResponse =
        postJson("/users/change-email/send-code", ChangeEmailSendCodeRequest(email), token)

    suspend fun changeEmail(token: String, email: String, code: String, paymentPassword: String? = null, oldEmailCode: String? = null): AccountUser {
        if (paymentPassword != null || oldEmailCode != null) {
            if (io.github.rwpp.config.normalizeOpenPlatformUrl(baseUrl) == null) {
                throw io.github.rwpp.net.payment.PaymentApiException("payment_https_required")
            }
        }
        return postJson<ChangeEmailRequest, UserResponse>(
            "/users/change-email",
            ChangeEmailRequest(email, code, paymentPassword, oldEmailCode),
            token,
        ).user
    }

    suspend fun sendOldChangeEmailCode(token: String): OkResponse {
        if (io.github.rwpp.config.normalizeOpenPlatformUrl(baseUrl) == null) {
            throw io.github.rwpp.net.payment.PaymentApiException("payment_https_required")
        }
        return postEmpty("/users/change-email/send-old-code", token)
    }

    suspend fun listPoints(token: String): List<PointBalance> =
        getJson<PointsResponse>("/points", token).points

    suspend fun listPointLedgers(
        token: String,
        page: Int? = null,
        pageSize: Int? = null,
        pointTypeId: Long? = null,
    ): PointLedgersResponse {
        val q = buildString {
            append("/points/ledgers")
            val parts = mutableListOf<String>()
            if (page != null) parts += "page=$page"
            if (pageSize != null) parts += "page_size=$pageSize"
            if (pointTypeId != null) parts += "point_type_id=$pointTypeId"
            if (parts.isNotEmpty()) {
                append('?')
                append(parts.joinToString("&"))
            }
        }
        return getJson(q, token)
    }

    suspend fun listBlocks(token: String): List<BlockItem> =
        getJson<BlocksResponse>("/blocks", token).blocks

    suspend fun block(token: String, userId: Long): OkResponse =
        postJson("/blocks", BlockRequest(userId), token)

    suspend fun unblock(token: String, userId: Long): OkResponse =
        requestJson(method = "DELETE", path = "/blocks/$userId", token = token)

    /** 上传自己的头像（multipart 字段 `file`），返回服务端 `has_avatar`。 */
    suspend fun uploadAvatar(
        token: String,
        bytes: ByteArray,
        fileName: String,
        contentType: String,
    ): Boolean {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                fileName,
                bytes.toRequestBody(contentType.toMediaType()),
            )
            .build()
        return requestJson<AvatarResponse>(
            method = "POST",
            path = "/users/me/avatar",
            token = token,
            body = body,
        ).hasAvatar
    }

    suspend fun deleteAvatar(token: String): Boolean =
        requestJson<AvatarResponse>(method = "DELETE", path = "/users/me/avatar", token = token).hasAvatar

    /** 拉取用户头像 JPEG 字节；无头像 / 用户不存在返回 null（404）。 */
    suspend fun getAvatar(token: String, userId: Long): ByteArray? =
        requestBytes("/users/$userId/avatar", token)

    private suspend inline fun <reified Req, reified Res> postJson(
        path: String,
        body: Req,
        token: String? = null,
        expectedCode: Int? = null,
    ): Res = requestJson(
        method = "POST",
        path = path,
        token = token,
        body = json.encodeToString(body).toRequestBody(JSON_MEDIA),
        expectedCode = expectedCode,
    )

    private suspend inline fun <reified Res> postJson(
        path: String,
        token: String,
        expectedCode: Int? = null,
    ): Res = requestJson(
        method = "POST",
        path = path,
        token = token,
        body = EMPTY_BODY,
        expectedCode = expectedCode,
    )

    private suspend inline fun <reified Res> postEmpty(
        path: String,
        token: String,
    ): Res = requestJson(method = "POST", path = path, token = token, body = EMPTY_BODY)

    private suspend inline fun <reified Res> getJson(
        path: String,
        token: String? = null,
    ): Res = requestJson(method = "GET", path = path, token = token)

    private suspend inline fun <reified Res> requestJson(
        method: String,
        path: String,
        token: String? = null,
        body: RequestBody? = null,
        expectedCode: Int? = null,
    ): Res = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(baseUrl + API_PREFIX + path)
            .header(APP_KEY_HEADER, appKey)
            .header("Accept", "application/json")
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> if (body != null) builder.delete(body) else builder.delete()
            else -> builder.method(method, body ?: EMPTY_BODY)
        }
        val request = builder.build()
        try {
            val transport = if (path == "/sso/forum/tickets" || path.startsWith("/users/change-email")) http.newBuilder().followRedirects(false).followSslRedirects(false).build() else http
            transport.useCancellable(request) { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful || (expectedCode != null && response.code != expectedCode)) {
                    throw response.toAccountException(text)
                }
                if (Res::class == Unit::class) {
                    @Suppress("UNCHECKED_CAST")
                    return@useCancellable Unit as Res
                }
                if (text.isBlank() && Res::class == OkResponse::class) {
                    @Suppress("UNCHECKED_CAST")
                    return@useCancellable OkResponse(true) as Res
                }
                json.decodeFromString(text)
            }
        } catch (e: AccountApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw AccountApiException(AccountApiException.NETWORK, e.message ?: "network error", null)
        }
    }

    /** 拉取二进制响应（头像）：404 返回 null，其余失败抛 [AccountApiException]。 */
    private suspend fun requestBytes(
        path: String,
        token: String? = null,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(baseUrl + API_PREFIX + path)
            .header(APP_KEY_HEADER, appKey)
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        val request = builder.get().build()
        try {
            val avatarHttp = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
            avatarHttp.useCancellable(request) { response ->
                if (response.code == 404) return@useCancellable null
                if (!response.isSuccessful) {
                    throw response.toAccountException(response.peekBody(8192).string())
                }
                val body = response.body ?: throw IOException("Missing avatar")
                val source = body.source()
                if (body.contentLength() > MAX_AVATAR_BYTES || source.request(MAX_AVATAR_BYTES + 1)) {
                    throw IOException("Avatar too large")
                }
                source.readByteArray()
            }
        } catch (e: AccountApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw AccountApiException(AccountApiException.NETWORK, e.message ?: "network error", null)
        }
    }

    private fun Response.toAccountException(bodyText: String): AccountApiException {
        val parsed = runCatching { json.decodeFromString<AccountErrorBody>(bodyText) }.getOrNull()
        val retry = header("Retry-After")?.toIntOrNull()
        return AccountApiException(
            code = parsed?.code?.ifBlank { null } ?: AccountErrorCode.INTERNAL_ERROR,
            message = parsed?.message?.ifBlank { null } ?: "HTTP $code",
            statusCode = code,
            retryAfterSeconds = retry,
        )
    }

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}
