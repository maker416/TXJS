/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import io.github.rwpp.net.shop.OfficialShopClient
import io.github.rwpp.net.shop.ShopApiException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.*

class OfficialShopClientTest {
    private val slot = "room.player.frame"
    private val payment = "11111111-2222-3333-4444-555555555555"
    private val item = """{"item_id":"amber","slot":"room.player.frame","name":"Amber","price":12,"on_sale":false,"thumbnail_path":"/api/v1/shop/items/amber/thumbnail"}"""
    private val wardrobe = """{"owned":["amber"],"equipped":{"$slot":"amber"},"pending_orders":{"blue":"$payment"}}"""
    private fun catalog(itemJson: String) = """{"purchase_enabled":false,"point_type_id":3,"release":null,"items":[$itemJson]}"""
    private fun data(value: String) = MockResponse().setBody("""{"code":"ok","data":$value}""")

    @Test fun guestVisibilityUsesTheDedicatedEndpointAndOnlyFallsBackForOlderServers() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val client = OfficialShopClient(server.url("/platform").newBuilder().host("127.0.0.1").build().toString())
            server.enqueue(data("""{"client_visible":false}"""))
            assertFalse(client.storefrontVisible())
            val request = server.takeRequest()
            assertEquals("/platform/api/v1/shop/visibility", request.path)
            assertNull(request.getHeader("Authorization"))
            assertNull(request.getHeader("X-App-Key"))

            server.enqueue(MockResponse().setResponseCode(404))
            assertTrue(client.storefrontVisible())
            server.enqueue(MockResponse().setResponseCode(503))
            assertEquals(503, assertFailsWith<ShopApiException> { client.storefrontVisible() }.httpStatus)
            server.enqueue(data("{}"))
            assertFailsWith<kotlinx.serialization.SerializationException> { client.storefrontVisible() }
        }
    }

    @Test fun guestCatalogIncludesRetiredArtAndCarriesNoCredentials() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(data(catalog(item)))
            val client = OfficialShopClient(server.url("/platform").newBuilder().host("127.0.0.1").build().toString())
            val catalog = client.catalog()
            assertFalse(catalog.purchaseEnabled)
            assertFalse(catalog.items.single().onSale)
            val request = server.takeRequest()
            assertEquals("/platform/api/v1/shop/catalog", request.path)
            assertNull(request.getHeader("X-App-Key"))
            assertNull(request.getHeader("Authorization"))
        }
    }

    @Test fun purchaseAndEquipmentUseAccountCredentialsAndServerPricedOrders() = runBlocking {
        MockWebServer().use { server ->
            val client = OfficialShopClient(server.url("/").newBuilder().host("127.0.0.1").build().toString())
            server.enqueue(data(wardrobe))
            server.enqueue(data(wardrobe))
            server.enqueue(data("""{"payment_id":"$payment","status":"pending","points":12,"point_type_id":3}"""))
            assertEquals(payment, client.wardrobe("app", "user").pendingOrders["blue"])
            assertEquals(setOf("amber"), client.equip("app", "user", slot, "").owned)
            assertEquals(payment, client.order("app", "user", "blue").paymentId)
            val requests = List(3) { server.takeRequest() }
            requests.forEach {
                assertEquals("Bearer user", it.getHeader("Authorization"))
                assertEquals("app", it.getHeader("X-App-Key"))
            }
            assertEquals("/api/v1/shop/wardrobe", requests[0].path)
            assertEquals("/api/v1/shop/equipment", requests[1].path)
            assertEquals("PUT", requests[1].method)
            assertEquals("""{"slot":"$slot","item_id":""}""", requests[1].body.readUtf8())
            assertEquals("/api/v1/shop/orders", requests[2].path)
            assertEquals("POST", requests[2].method)
            assertEquals("""{"item_id":"blue"}""", requests[2].body.readUtf8())
        }
    }

    @Test fun rejectsForeignArtPathsAndAuthenticatedRedirects() = runBlocking {
        MockWebServer().use { server -> MockWebServer().use { other ->
            val client = OfficialShopClient(server.url("/").newBuilder().host("127.0.0.1").build().toString())
            server.enqueue(data(catalog(item.replace("/api/v1/shop/items/amber/thumbnail", "https://example.com/image"))))
            assertFailsWith<IOException> { client.catalog() }
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/forward").newBuilder().host("127.0.0.1").build()))
            assertEquals(307, assertFailsWith<ShopApiException> { client.wardrobe("app", "user") }.httpStatus)
            assertNull(other.takeRequest(100, TimeUnit.MILLISECONDS))
        } }
    }
}
