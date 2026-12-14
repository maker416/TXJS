/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.sync

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class ModSyncCredentials(val appKey: String, val token: String) {
    init { require(appKey.isNotBlank() && token.isNotBlank()) }
    override fun toString(): String = "ModSyncCredentials(redacted)"
}

@Serializable
internal data class ModSyncCapabilities(
    @SerialName("protocol_version") val protocolVersion: Int = 0,
    @SerialName("upload_auth_required") val uploadAuthRequired: Boolean = false,
    @SerialName("upload_enabled") val uploadEnabled: Boolean = false,
    @SerialName("r2_direct_upload") val r2DirectUpload: Boolean = false,
    @SerialName("rainyun_direct_upload") val rainyunDirectUpload: Boolean = false,
    @SerialName("mod_sync") val modSync: SyncCapabilities? = null,
)

@Serializable
internal class ModUploadTicket(
    @SerialName("already_present") val alreadyPresent: Boolean = false,
    val provider: String = "r2",
    @SerialName("endpoint_host") val endpointHost: String = "",
    @SerialName("upload_id") val uploadId: String = "",
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    @SerialName("expires_at") val expiresAt: String = "",
    @SerialName("r2_sync_status") val r2SyncStatus: String = "",
)

@Serializable
internal data class ModUploadCompletion(
    @SerialName("upload_id") val uploadId: String,
    val provider: String = "r2",
)

@Serializable
internal data class ModUploadCompletionResponse(
    @SerialName("r2_sync_status") val r2SyncStatus: String = "",
)

@Serializable
internal data class ModSyncFileStatus(
    val sha256: String = "",
    val size: Long = 0,
    val status: String = "",
    val error: String = "",
)

@Serializable
internal data class ModDownloadSourcesResponse(
    val primary: ModDownloadSource? = null,
    val fallback: ModDownloadSource? = null,
    @SerialName("report_token") val reportToken: String = "",
)

@Serializable
internal data class ModDownloadSource(
    val provider: String = "",
    val url: String = "",
)

@Serializable
internal data class ModTransferReport(
    @SerialName("report_token") val reportToken: String,
    val provider: String,
    @SerialName("fallback_from") val fallbackFrom: String? = null,
    val outcome: String,
    val bytes: Long,
    @SerialName("provider_bytes") val providerBytes: Map<String, Long> = emptyMap(),
    @SerialName("duration_ms") val durationMs: Long,
)

@Serializable
internal data class ModUploadFailureReport(
    @SerialName("upload_id") val uploadId: String,
    val provider: String,
    val outcome: String,
    val bytes: Long,
    @SerialName("http_status") val httpStatus: Int? = null,
    @SerialName("duration_ms") val durationMs: Long,
)

enum class ModTransferStage {
    UPLOADING_R2,
    UPLOADING_RAINYUN,
    SYNCING_R2,
    VERIFYING_ORIGIN,
    DOWNLOADING_R2,
    FALLING_BACK_TO_RAINYUN,
    DOWNLOADING_RAINYUN,
    WAITING_NETWORK,
    RESUMING_R2,
    RESUMING_RAINYUN,
    SLOW_R2_TO_RAINYUN,
}
