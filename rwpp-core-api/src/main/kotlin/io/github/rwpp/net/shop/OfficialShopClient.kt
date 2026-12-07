/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.net.shop

import io.github.rwpp.config.normalizeOpenPlatformUrl
import io.github.rwpp.net.payment.PaymentRules
import io.github.rwpp.net.useCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

@Serializable
data class ShopCatalog(
    @SerialName("purchase_enabled") val purchaseEnabled: Boolean,
    @SerialName("point_type_id") val pointTypeId: Long,
    val release: ShopRelease? = null,
    val items: List<ShopItem>,
)

@Serializable
data class ShopRelease(
    val version: Long,
    val sha256: String,
    val size: Long,
    @SerialName("catalog_hash") val catalogHash: String,
    @SerialName("download_path") val downloadPath: String,
)

@Serializable
data class ShopItem(
    @SerialName("item_id") val id: String,
    val slot: String,
    val name: String,
    val price: Long,
    @SerialName("on_sale") val onSale: Boolean,
    @SerialName("thumbnail_path") val thumbnailPath: String,
)

@Serializable
data class ShopWardrobe(
    val owned: Set<String>,
    val equipped: Map<String, String>,
    @SerialName("pending_orders") val pendingOrders: Map<String, String> = emptyMap(),
)

@Serializable
data class ShopOrder(
    @SerialName("payment_id") val paymentId: String,
    val status: String,
    val points: Long,
    @SerialName("point_type_id") val pointTypeId: Long,
)

class ShopApiException(val httpStatus: Int, val code: String) : IOException("Shop HTTP $httpStatus")

class OfficialShopClient(baseUrl: String, http: OkHttpClient = OkHttpClient()) {
    private val base = requireNotNull(normalizeOpenPlatformUrl(baseUrl)).toHttpUrl()
    private val client = http.newBuilder().followRedirects(false).followSslRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS)
        .apply { if (!base.isHttps) proxy(Proxy.NO_PROXY) }.build()
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Visibility(@SerialName("client_visible") val visible: Boolean)

    suspend fun storefrontVisible(): Boolean = try {
        json.decodeFromJsonElement<Visibility>(request("visibility")).visible
    } catch (e: ShopApiException) {
        // Servers with the original shop API always displayed the storefront.
        if (e.httpStatus != 404) throw e
        true
    }

    suspend fun catalog(): ShopCatalog = json.decodeFromJsonElement<ShopCatalog>(request("catalog")).also { catalog ->
        if (catalog.items.distinctBy { it.id }.size != catalog.items.size || catalog.items.any {
                !ITEM_ID.matches(it.id) || it.name.isBlank() || it.price < 0 ||
                    it.thumbnailPath != "/api/v1/shop/items/${it.id}/thumbnail"
            }) throw IOException("Invalid shop catalog")
        catalog.release?.let {
            if (it.version <= 0 || it.size !in 1..64L * 1024 * 1024 ||
                !DIGEST.matches(it.sha256) || !DIGEST.matches(it.catalogHash) ||
                it.downloadPath != "/api/v1/shop/releases/${it.version}/archive") throw IOException("Invalid shop release")
        }
    }

    suspend fun wardrobe(appKey: String, token: String): ShopWardrobe =
        json.decodeFromJsonElement(request("wardrobe", appKey, token))

    suspend fun equip(appKey: String, token: String, slot: String, itemId: String): ShopWardrobe {
        val body = buildJsonObject {
            put("slot", slot)
            put("item_id", itemId)
        }
        return json.decodeFromJsonElement(request("equipment", appKey, token, "PUT", body))
    }

    suspend fun order(appKey: String, token: String, itemId: String): ShopOrder =
        json.decodeFromJsonElement<ShopOrder>(
            request("orders", appKey, token, "POST", buildJsonObject { put("item_id", itemId) }),
        ).also { if (!PaymentRules.validId(it.paymentId)) throw IOException("Invalid shop order") }

    private suspend fun request(
        route: String, appKey: String? = null, token: String? = null,
        method: String = "GET", body: JsonObject? = null,
    ): JsonElement = withContext(Dispatchers.IO) {
        val url = base.newBuilder().addPathSegments("api/v1/shop").addPathSegment(route).build()
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .method(method, body?.toString()?.toRequestBody(JSON_TYPE)).apply {
                if (token != null) {
                    require(token.isNotBlank() && !appKey.isNullOrBlank())
                    header("Authorization", "Bearer $token")
                    header("X-App-Key", appKey)
                }
            }.build()
        client.useCancellable(request) { response ->
            val source = response.body?.source() ?: throw IOException("Empty shop response")
            source.request(MAX_BYTES + 1)
            if (source.buffer.size > MAX_BYTES) throw IOException("Oversized shop response")
            val data = runCatching { json.parseToJsonElement(source.readUtf8()).jsonObject }.getOrNull()
            if (!response.isSuccessful) {
                val code = (data?.get("code") as? JsonPrimitive)?.contentOrNull.orEmpty()
                throw ShopApiException(response.code, code)
            }
            data?.get("data") ?: throw IOException("Invalid shop response")
        }
    }

    companion object {
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val ITEM_ID = Regex("[a-z][a-z0-9_-]{0,63}")
        private val DIGEST = Regex("[0-9a-f]{64}")
    }
}
