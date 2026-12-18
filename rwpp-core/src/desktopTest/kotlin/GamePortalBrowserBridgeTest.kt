/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

import io.github.rwpp.platform.GamePortalBridge
import io.github.rwpp.platform.GamePortalBrowserDispatcher
import io.github.rwpp.platform.gamePortalOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GamePortalBrowserBridgeTest {
    private class Binding(override val origin: String = "https://game.example") : GamePortalBridge {
        override val generation = "page-session-1"
        var active = true
        var calls = 0
        var changes = 0
        var received: JsonObject? = null
        var block: CompletableDeferred<Unit>? = null
        override fun isActive() = active
        override fun onDocumentChanged() { changes++ }
        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls++; block?.await()
            received = params
            return buildJsonObject { put("account_id", "101"); put("nickname", "玩家") }
        }
    }
    private val request = """{"v":1,"id":"r-1","method":"getPlayer","params":{}}"""

    @Test fun avatarOnlyAcceptsAnEmptyRequestFromTheTrustedMainFrame() = runTest {
        val binding = Binding()
        val dispatcher = GamePortalBrowserDispatcher(binding)
        val url = "https://game.example/portal"
        val epoch = dispatcher.beginDocument(url)
        val avatar = request.replace("getPlayer", "getAvatar")
        assertNull(dispatcher.dispatch(avatar, url, false, epoch))
        assertNull(dispatcher.dispatch(avatar, "https://other.example/", true, epoch))
        for (selector in listOf("user_id", "account_id", "url", "token")) {
            val forged = avatar.replace("{}", """{"$selector":"other"}""")
            assertTrue(dispatcher.dispatch(forged, url, true, epoch)!!.contains("invalid_request"))
        }
        assertEquals(0, binding.calls)
        assertTrue(dispatcher.dispatch(avatar, url, true, epoch)!!.contains("\"ok\":true"))
        assertEquals(JsonObject(emptyMap()), binding.received)
    }

    @Test fun exactOriginAndMainFrameAreRequired() = runTest {
        assertEquals("https://game.example", gamePortalOrigin("https://GAME.EXAMPLE:443/portal?x=1#game"))
        assertEquals("http://[::1]:18082", gamePortalOrigin("http://[::1]:18082/game"))
        assertEquals("http://127.1.2.3:18082", gamePortalOrigin("http://127.1.2.3:18082/game"))
        assertNull(gamePortalOrigin("https://user:password@game.example/"))
        val origin = "http://203.0.113.10:5195"
        val binding = Binding(origin); val dispatcher = GamePortalBrowserDispatcher(binding)
        val epoch = dispatcher.beginDocument("$origin/portal?x=1#view")
        assertNull(dispatcher.dispatch(request, "http://127.attacker.example/", true, epoch))
        assertNull(dispatcher.dispatch(request, "https://203.0.113.10:5195/", true, epoch))
        assertNull(dispatcher.dispatch(request, "$origin/", false, epoch))
        assertNull(dispatcher.dispatch(request, "http://203.0.113.10:5196/", true, epoch))
        assertEquals(0, binding.calls)
        assertTrue(dispatcher.dispatch(request, "$origin/portal", true, epoch)!!.contains("\"account_id\":\"101\""))
    }
    @Test fun navigationAndLogoutDiscardLateIdentityCodes() = runTest {
        val binding = Binding(); val dispatcher = GamePortalBrowserDispatcher(binding)
        val epoch = dispatcher.beginDocument("https://game.example/one")
        val gate = CompletableDeferred<Unit>(); binding.block = gate
        val pending = async { dispatcher.dispatch(request, "https://game.example/one", true, epoch) }
        testScheduler.runCurrent(); assertEquals(1, binding.calls)
        dispatcher.beginDocument("https://game.example/two"); gate.complete(Unit)
        assertNull(pending.await()); assertEquals(2, binding.changes)
        binding.active = false
        assertFalse(dispatcher.trusted("https://game.example/two", true))
        assertNull(dispatcher.dispatch(request, "https://game.example/two", true, dispatcher.epoch()))
    }
    @Test fun unknownMethodsForgedAuthorityAndMalformedPayloadsCannotReachBusiness() = runTest {
        val binding = Binding(); val dispatcher = GamePortalBrowserDispatcher(binding)
        val epoch = dispatcher.beginDocument("https://game.example/")
        for (payload in listOf("""{"v":1,"id":{},"method":"getPlayer","params":{}}""", """{"v":1,"id":"x","method":"getToken","params":{}}""", """{"v":1,"id":"y","method":"joinServer","params":{"endpoint":"evil:5123"}}""")) {
            val result = dispatcher.dispatch(payload, "https://game.example/", true, epoch)
            assertTrue(result == null || result.contains("\"ok\":false"))
        }
        assertEquals(0, binding.calls)
        dispatcher.revoke(); assertNull(dispatcher.dispatch(request, "https://game.example/", true, epoch))
    }

    @Test fun anonymousJoinOptionReachesNativeBinding() = runTest {
        val binding = Binding()
        val dispatcher = GamePortalBrowserDispatcher(binding)
        val url = "https://game.example/"
        val epoch = dispatcher.beginDocument(url)
        val payload = """{"v":1,"id":"r-1","method":"joinServer","params":{"server_id":"server","anonymous":true}}"""

        assertTrue(dispatcher.dispatch(payload, url, true, epoch)!!.contains("\"ok\":true"))
        assertEquals(JsonPrimitive(true), binding.received?.get("anonymous"))
    }

    @Test fun paymentBridgeAcceptsOnlyAnOrderIdFromTheTrustedMainFrame() = runTest {
        val binding = Binding()
        val dispatcher = GamePortalBrowserDispatcher(binding)
        val url = "https://game.example/portal"
        val epoch = dispatcher.beginDocument(url)
        val paymentId = "11111111-2222-3333-4444-555555555555"
        fun request(id: String, params: String) =
            """{"v":1,"id":"$id","method":"openPayment","params":$params}"""
        val valid = request("pay-1", """{"payment_id":"$paymentId"}""")
        assertNull(dispatcher.dispatch(valid, url, false, epoch))
        assertNull(dispatcher.dispatch(valid, "https://other.example/portal", true, epoch))
        val missing = dispatcher.dispatch(request("pay-2", "{}"), url, true, epoch)
        assertTrue(missing!!.contains("invalid_payment_id"))
        val forged = dispatcher.dispatch(request("pay-3", """{"payment_id":"$paymentId","points":1}"""), url, true, epoch)
        assertTrue(forged!!.contains("invalid_request"))
        assertEquals(0, binding.calls)
        assertTrue(dispatcher.dispatch(valid, url, true, epoch)!!.contains("\"ok\":true"))
        assertEquals(buildJsonObject { put("payment_id", paymentId) }, binding.received)
    }

    @Test fun expansionStatusUsesTheTrustedBridgeAndRejectsUnexpectedParameters() = runTest {
        val binding = Binding()
        val dispatcher = GamePortalBrowserDispatcher(binding)
        val url = "https://game.example/portal"
        val epoch = dispatcher.beginDocument(url)
        val snapshot = dispatcher.dispatch(
            """{"v":1,"id":"status-1","method":"getExpansionStatus","params":{}}""",
            url, true, epoch,
        )
        assertTrue(snapshot!!.contains("\"ok\":true"))
        assertEquals(buildJsonObject {}, binding.received)
        val forged = dispatcher.dispatch(
            """{"v":1,"id":"status-2","method":"getExpansionStatus","params":{"endpoint":"evil:5123"}}""",
            url, true, epoch,
        )
        assertTrue(forged!!.contains("invalid_request"))
        assertEquals(1, binding.calls)
    }

    @Test fun trustedPageQueryCanOptLegacyJoinIntoAnonymousMode() = runTest {
        val binding = Binding()
        val dispatcher = GamePortalBrowserDispatcher(binding)
        val url = "https://game.example/portal?mode=rooms&anonymous=1#list"
        val epoch = dispatcher.beginDocument(url)
        val legacyJoin = """{"v":1,"id":"join-1","method":"joinServer","params":{"server_id":"server"}}"""

        assertNull(dispatcher.dispatch(legacyJoin, "https://other.example/?anonymous=1", true, epoch))
        assertNull(dispatcher.dispatch(legacyJoin, url, false, epoch))
        assertEquals(0, binding.calls)

        assertTrue(dispatcher.dispatch(legacyJoin, url, true, epoch)!!.contains("\"ok\":true"))
        assertEquals(JsonPrimitive(true), binding.received?.get("anonymous"))

        assertTrue(dispatcher.dispatch(request, url, true, epoch)!!.contains("\"ok\":true"))
        assertEquals(buildJsonObject {}, binding.received)

        val explicitFalse = """{"v":1,"id":"join-2","method":"joinServer","params":{"server_id":"server","anonymous":false}}"""
        assertTrue(dispatcher.dispatch(explicitFalse, url, true, epoch)!!.contains("\"ok\":true"))
        assertEquals(JsonPrimitive(false), binding.received?.get("anonymous"))
    }

    @Test fun queryMustHaveExactlyOneAnonymousValueEqualToOne() = runTest {
        val binding = Binding()
        val dispatcher = GamePortalBrowserDispatcher(binding)
        val fragmentsAndQueries = listOf(
            "", "?anonymous=0", "?anonymous=true", "?anonymous", "?anonymous=1&anonymous=1",
            "?anonymous=1&%61nonymous=0", "?other=anonymous%3D1", "#/rooms?anonymous=1",
        )
        for (ending in fragmentsAndQueries) {
            val url = "https://game.example/portal$ending"
            val epoch = dispatcher.beginDocument(url)
            val payload = """{"v":1,"id":"join-1","method":"joinServer","params":{"server_id":"server"}}"""

            assertTrue(dispatcher.dispatch(payload, url, true, epoch)!!.contains("\"ok\":true"))
            assertEquals(buildJsonObject { put("server_id", "server") }, binding.received, url)
        }
    }
}
