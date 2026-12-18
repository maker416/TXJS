/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import io.github.rwpp.expansion.ExpansionArtBinding
import io.github.rwpp.expansion.ExpansionBinding
import io.github.rwpp.net.games.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class GamePortalControllerTest {
    private val original = OnlineGame("11111111-1111-1111-1111-111111111111", "Reviewed", available = true,
        servers = listOf(OnlineGameServer("main", "Main", "127.0.0.1:5123", available = true, online = true)),
        portalUrl = "https://game.example/portal", portalRevision = 3)
    private var game = original
    private var current = true
    private var consent = false
    private var art: Boolean? = null
    private var prepares = 0
    private var cancelNative = 0
    private val cancelledTokens = mutableListOf<Long>()
    private val events = mutableListOf<JsonObject>()

    @BeforeTest fun setup() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @AfterTest fun teardown() { Dispatchers.resetMain() }

    private fun controller(scope: CoroutineScope, readPlayer: suspend () -> JsonObject = { buildJsonObject { put("account_id", "200") } },
                           avatarVersion: () -> Int? = { null },
                           loadAvatar: suspend () -> ByteArray? = { fail("Unexpected avatar download") },
                           prepare: suspend (OnlineGame, Boolean) -> Long = { _, useArt -> art = useArt; prepares++; 7 },
                           expansionJoinBlock: () -> String? = { null },
                           onExpansionChanged: () -> Unit = {},
                           foreground: () -> Boolean = { true },
                           approved: OnlineGame = original,
                           openPayment: suspend (String, String, suspend () -> Unit) -> Unit = { _, _, _ -> }) =
        GamePortalController(approved, { current }, { game }, readPlayer, avatarVersion, loadAvatar,
            { buildJsonObject { put("code", "a".repeat(64)) } }, { consent }, prepare,
            { cancelledTokens += it }, { cancelNative++ }, scope,
            expansionJoinBlock = expansionJoinBlock, onExpansionChanged = onExpansionChanged,
            foreground = foreground, openPayment = openPayment)
            .also { it.bindEvents { _, data -> events += data } }

    private fun jpeg(width: Int = 16, height: Int = 16) = ByteArrayOutputStream().also {
        check(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "jpeg", it))
    }.toByteArray()

    @Test fun avatarIsLazyBoundedAndCachedOnlyForTheCurrentVersion() = runTest {
        var version: Int? = null
        var downloads = 0
        val bytes = jpeg(1024, 512)
        val subject = controller(this, avatarVersion = { version }, loadAvatar = { downloads++; bytes })
        val empty = JsonObject(emptyMap())
        assertEquals(JsonPrimitive(false), subject.request("getPlayer", empty)["has_avatar"])
        assertEquals(empty, subject.request("getAvatar", empty))
        version = 0
        assertEquals(JsonPrimitive(true), subject.request("getPlayer", empty)["has_avatar"])
        assertEquals(0, downloads)
        val first = subject.request("getAvatar", empty)
        assertEquals(setOf("data_url"), first.keys)
        val url = first.getValue("data_url").jsonPrimitive.content
        val prefix = "data:image/jpeg;base64,"
        assertTrue(url.startsWith(prefix))
        val image = ImageIO.read(Base64.decode(url.removePrefix(prefix)).inputStream())
        assertEquals(256, image.width)
        assertEquals(128, image.height)
        assertEquals(first, subject.request("getAvatar", empty))
        assertEquals(1, downloads)
        version = 1
        subject.request("getAvatar", empty)
        assertEquals(2, downloads)
        game = original.copy(portalRevision = 4)
        assertEquals("portal_changed", assertFailsWith<GamePortalException> { subject.request("getAvatar", empty) }.code)
        game = original
        version = null
        assertEquals(empty, subject.request("getAvatar", empty))
        assertEquals(2, downloads)
    }

    @Test fun concurrentAvatarRequestsShareOneDownloadAndDiscardLateResults() = runTest {
        val gate = CompletableDeferred<Unit>()
        var downloads = 0
        var version = 0
        var onDownload: () -> Unit = {}
        val subject = controller(this, avatarVersion = { version }, loadAvatar = {
            downloads++
            gate.await()
            onDownload()
            jpeg()
        })
        suspend fun avatar() = subject.request("getAvatar", JsonObject(emptyMap()))
        val first = async { avatar() }
        val second = async { avatar() }
        runCurrent()
        assertEquals(1, downloads)
        gate.complete(Unit)
        assertEquals(first.await(), second.await())
        assertEquals(1, downloads)
        version++
        onDownload = { version++ }
        assertEquals("avatar_changed", assertFailsWith<GamePortalException> { avatar() }.code)
        onDownload = { current = false }
        assertEquals("session_expired", assertFailsWith<GamePortalException> { avatar() }.code)
    }

    @Test fun missingAndInvalidAvatarResponsesAreNotCached() = runTest {
        var response: ByteArray? = null
        var foreground = true
        val subject = controller(this, avatarVersion = { 0 }, loadAvatar = { response }, foreground = { foreground })
        val empty = JsonObject(emptyMap())
        assertEquals(empty, subject.request("getAvatar", empty))
        response = "<html>not an avatar</html>".encodeToByteArray()
        assertEquals("avatar_unavailable", assertFailsWith<GamePortalException> { subject.request("getAvatar", empty) }.code)
        response = jpeg()
        assertTrue("data_url" in subject.request("getAvatar", empty))
        foreground = false
        assertEquals("portal_in_background", assertFailsWith<GamePortalException> { subject.request("getAvatar", empty) }.code)
    }

    @Test fun paymentRechecksThePortalAfterPreviewAndRequiresTheSameDocument() = runTest {
        val id = "22222222-2222-3333-4444-555555555555"
        val params = buildJsonObject { put("payment_id", id) }
        var opened = 0
        var afterPreview: () -> Unit = {}
        val subject = controller(this, openPayment = { paymentId, appId, verifyPortal ->
            assertEquals(id, paymentId)
            assertEquals(original.appId, appId)
            afterPreview()
            verifyPortal()
            opened++
        })
        assertEquals(JsonPrimitive(true), subject.request("openPayment", params)["opened"])
        afterPreview = { game = original.copy(portalRevision = original.portalRevision + 1) }
        assertEquals("portal_changed", assertFailsWith<GamePortalException> { subject.request("openPayment", params) }.code)
        game = original
        afterPreview = subject::onDocumentChanged
        assertEquals("payment_portal_unavailable", assertFailsWith<GamePortalException> {
            subject.request("openPayment", params)
        }.code)
        afterPreview = { current = false }
        assertEquals("payment_portal_unavailable", assertFailsWith<GamePortalException> {
            subject.request("openPayment", params)
        }.code)
        assertEquals(1, opened)
    }

    @Test fun insecurePortalCannotOpenPayments() = runTest {
        val subject = controller(this, approved = original.copy(portalUrl = "http://game.example/portal"),
            openPayment = { _, _, _ -> fail("HTTP portal reached payment controller") })
        val params = buildJsonObject { put("payment_id", "22222222-2222-3333-4444-555555555555") }
        assertEquals("payment_https_required", assertFailsWith<GamePortalException> {
            subject.request("openPayment", params)
        }.code)
    }

    private fun join(id: String = "request-one", server: String = "main", anonymous: JsonElement? = null) = buildJsonObject {
        put("server_id", server)
        put("request_id", id)
        anonymous?.let { put("anonymous", it) }
    }

    @Test fun keptDocumentCanJoinAgainOnlyAfterReturningFromTheRoom() = runTest {
        var foreground = true
        val subject = controller(this, foreground = { foreground })
        subject.request("joinServer", join())
        advanceUntilIdle()
        subject.finished(assertNotNull(subject.state.value.attempt), true)

        foreground = false
        assertTrue(subject.isActive())
        assertEquals("portal_in_background", assertFailsWith<GamePortalException> {
            subject.request("joinServer", join("during-room"))
        }.code)
        assertEquals(1, prepares)

        foreground = true
        assertEquals("joined", subject.request("joinServer", join())["state"]?.jsonPrimitive?.content)
        subject.request("joinServer", join("next-match"))
        advanceUntilIdle()
        assertEquals(2, prepares)
    }

    @Test fun websiteSeesApprovedServerMetadataWithoutSocketAddress() = runTest {
        val subject = controller(this)
        val data = subject.request("getServers", buildJsonObject {})
        val server = data["servers"]!!.jsonArray.single().jsonObject
        assertEquals("main", server["server_id"]!!.jsonPrimitive.content)
        assertFalse(data.toString().contains("127.0.0.1"))
        assertFalse(server.containsKey("endpoint"))
        game = game.copy(available = false)
        assertFalse(subject.request("getServers", buildJsonObject {})["servers"]!!.jsonArray.single().jsonObject["available"]!!.jsonPrimitive.boolean)
        subject.request("joinServer", join())
        advanceUntilIdle()
        assertEquals("server_unavailable", subject.state.value.error)
        assertEquals(0, prepares)
    }

    @Test fun expansionStatusCanBeReadAndPublishesChangesToTheCurrentPage() = runTest {
        val subject = controller(this)
        val published = mutableListOf<Pair<String, JsonObject>>()
        subject.bindEvents { name, data -> published += name to data }
        val status = buildJsonObject {
            put("state", "syncing")
            put("stage", "downloading")
            put("bytes", 128L)
            put("total", 1024L)
        }
        subject.updateExpansionStatus(status)
        assertEquals(status, subject.request("getExpansionStatus", buildJsonObject {}))
        assertTrue(published.isEmpty())

        subject.onDocumentChanged()
        advanceUntilIdle()
        subject.updateExpansionStatus(buildJsonObject { put("state", "ready") })
        assertEquals("expansionStatusChanged", published.single().first)
        assertEquals("ready", published.single().second["state"]!!.jsonPrimitive.content)
    }

    @Test fun optionalAppearanceDeclineContinuesWithDefaultAndCancelMatchesRequest() = runTest {
        consent = true
        val subject = controller(this)
        subject.request("joinServer", join())
        runCurrent()
        assertNotNull(subject.state.value.consent).decision.complete(false)
        advanceUntilIdle()
        assertEquals(false, art)
        assertEquals("127.0.0.1:5123", subject.state.value.ready?.endpoint)
        assertFailsWith<GamePortalException> { subject.request("joinServer", join("another")) }
        assertFailsWith<GamePortalException> { subject.request("cancelJoin", buildJsonObject { put("request_id", "wrong") }) }
        subject.request("cancelJoin", buildJsonObject { put("request_id", "request-one") })
        advanceUntilIdle()
        assertNull(subject.state.value.attempt)
        assertEquals(listOf(7L), cancelledTokens)
        assertEquals(1, cancelNative)
        assertEquals("cancelled", events.last()["state"]!!.jsonPrimitive.content)
        assertEquals("cancelled", subject.request("joinServer", join())["state"]!!.jsonPrimitive.content)
        advanceUntilIdle()
        assertEquals(1, prepares)
        assertFailsWith<GamePortalException> { subject.request("joinServer", join(server = "another-server")) }
    }

    @Test fun requiredExpansionCannotBypassPermissionWithDefaultAppearance() = runTest {
        game = original.copy(expansionBinding = ExpansionBinding("1.0", "a".repeat(64), 4096,
            ExpansionArtBinding("22222222-2222-2222-2222-222222222222", "1.0", "b".repeat(64))))
        consent = true
        val subject = controller(this)
        subject.request("joinServer", join())
        runCurrent()
        assertTrue(assertNotNull(subject.state.value.consent).required)
        subject.state.value.consent!!.decision.complete(false)
        advanceUntilIdle()
        assertEquals("content_declined", subject.state.value.error)
        assertNull(subject.state.value.ready)
        assertEquals(0, prepares)
        assertEquals("cancelled", events.last()["state"]!!.jsonPrimitive.content)
    }

    @Test fun approvalChangesAndForeignServerIdsCannotGrantAdmission() = runTest {
        val subject = controller(this)
        game = original.copy(portalRevision = 4)
        assertEquals("portal_changed", assertFailsWith<GamePortalException> { subject.request("getPlayer", buildJsonObject {}) }.code)
        game = original
        subject.request("joinServer", join(server = "foreign"))
        advanceUntilIdle()
        assertEquals("server_unavailable", subject.state.value.error)
        assertEquals(0, prepares)
    }

    @Test fun logoutDuringIdentityRequestDropsTheLateResult() = runTest {
        val gate = CompletableDeferred<Unit>()
        val subject = controller(this, readPlayer = { gate.await(); buildJsonObject { put("account_id", "200") } })
        val result = async { runCatching { subject.request("getPlayer", buildJsonObject {}) } }
        runCurrent()
        current = false
        gate.complete(Unit)
        val error = assertIs<GamePortalException>(result.await().exceptionOrNull())
        assertEquals("session_expired", error.code)
        assertFalse(subject.isActive())
    }

    @Test fun reloadCancelsOldAttemptAndLateNativeSuccessCannotOpenRoom() = runTest {
        val subject = controller(this)
        subject.request("joinServer", join())
        advanceUntilIdle()
        val attempt = assertNotNull(subject.state.value.attempt)
        assertTrue(subject.isCurrent(attempt))
        subject.onDocumentChanged()
        advanceUntilIdle()
        assertFalse(subject.isCurrent(attempt))
        subject.finished(attempt, true)
        assertNull(subject.state.value.ready)
        assertEquals("joining", events.last()["state"]!!.jsonPrimitive.content) // Old-document cancellation is not sent to the new page.
        subject.close()
        assertFailsWith<GamePortalException> { subject.request("getServers", buildJsonObject {}) }
    }

    @Test fun contentFailureStaysOnOriginalPortalAndNeverSilentlyUsesDefault() = runTest {
        val subject = controller(this, prepare = { _, useArt -> assertTrue(useArt); throw java.io.IOException("private detail") })
        subject.request("joinServer", join())
        advanceUntilIdle()
        assertEquals("join_failed", subject.state.value.error)
        assertTrue(subject.isActive())
        assertNull(subject.state.value.ready)
        assertFalse(events.toString().contains("private detail"))
    }

    @Test fun businessRequestIdReplaysShareCurrentAndTerminalReceipt() = runTest {
        val subject = controller(this)
        subject.request("joinServer", join())
        advanceUntilIdle()
        assertFalse(assertNotNull(subject.state.value.attempt).anonymous)
        assertEquals("joining", subject.request("joinServer", join(anonymous = JsonPrimitive(false)))["state"]!!.jsonPrimitive.content)
        assertEquals(1, prepares)
        val attempt = assertNotNull(subject.state.value.attempt)
        subject.finished(attempt, true)
        assertEquals("joined", subject.request("joinServer", join())["state"]!!.jsonPrimitive.content)
        assertEquals(1, prepares)
        assertFailsWith<GamePortalException> { subject.request("joinServer", join(server = "foreign")) }
    }

    @Test fun anonymousJoinRequiresBooleanAndBindsModeToRequestId() = runTest {
        val subject = controller(this)
        for (invalid in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonNull)) {
            assertEquals("invalid_anonymous", assertFailsWith<GamePortalException> {
                subject.request("joinServer", join(anonymous = invalid))
            }.code)
        }
        assertNull(subject.state.value.attempt)

        val anonymousJoin = join(anonymous = JsonPrimitive(true))
        subject.request("joinServer", anonymousJoin)
        advanceUntilIdle()
        val attempt = assertNotNull(subject.state.value.attempt)
        assertTrue(attempt.anonymous)
        assertEquals("joining", subject.request("joinServer", anonymousJoin)["state"]?.jsonPrimitive?.content)
        assertEquals("join_request_mismatch", assertFailsWith<GamePortalException> {
            subject.request("joinServer", join())
        }.code)

        subject.finished(attempt, success = true)
        assertEquals("joined", subject.request("joinServer", anonymousJoin)["state"]?.jsonPrimitive?.content)
        assertEquals("join_request_mismatch", assertFailsWith<GamePortalException> {
            subject.request("joinServer", join(anonymous = JsonPrimitive(false)))
        }.code)

        subject.request("joinServer", join(id = "next-request"))
        advanceUntilIdle()
        assertFalse(assertNotNull(subject.state.value.attempt).anonymous)
        assertEquals(2, prepares)
    }

    @Test fun joiningDuringExpansionSyncReturnsTerminalReceiptAndNeverQueuesAdmission() = runTest {
        var rejection: String? = "expansion_sync_in_progress"
        val subject = controller(this, expansionJoinBlock = { rejection })
        val earlyResult = subject.request("joinServer", join())
        assertEquals("failed", earlyResult["state"]!!.jsonPrimitive.content)
        assertEquals("expansion_sync_in_progress", earlyResult["message"]!!.jsonPrimitive.content)
        assertEquals(earlyResult, events.single())
        assertNull(subject.state.value.attempt)

        rejection = null
        advanceUntilIdle()
        assertEquals(0, prepares)
        assertEquals(earlyResult, subject.request("joinServer", join()))
        subject.request("joinServer", join("new-id"))
        advanceUntilIdle()
        assertEquals(1, prepares)
        assertEquals("new-id", subject.state.value.attempt?.requestId)
    }

    @Test fun newlyPublishedExpansionSyncRequiresRefreshingBeforeAdmission() = runTest {
        var changed = false
        val subject = controller(this, onExpansionChanged = { changed = true })
        game = original.copy(expansionBinding = ExpansionBinding("1.0", "a".repeat(64), 4096,
            ExpansionArtBinding("22222222-2222-2222-2222-222222222222", "1.0", "b".repeat(64))),
            expansionSyncEndpoint = "sync.example:5123")
        subject.request("joinServer", join())
        advanceUntilIdle()
        assertTrue(changed)
        assertEquals("failed", events.last()["state"]!!.jsonPrimitive.content)
        assertEquals("expansion_sync_required", events.last()["message"]!!.jsonPrimitive.content)
        assertNull(subject.state.value.attempt)
        assertEquals(0, prepares)
    }

    @Test fun cancellationIsFinalOnlyAfterNativeCleanupCompletes() = runTest {
        val subject = controller(this)
        subject.request("joinServer", join())
        advanceUntilIdle()
        val attempt = assertNotNull(subject.state.value.attempt)
        val released = CompletableDeferred<Unit>()
        val native = launch { try { awaitCancellation() } finally { withContext(NonCancellable) { released.await() } } }
        runCurrent()
        subject.attachNative(attempt, native)
        subject.cancelJoin()
        runCurrent()
        assertTrue(subject.state.value.cancelling)
        assertNotNull(subject.state.value.attempt)
        assertFailsWith<GamePortalException> { subject.request("joinServer", join("new-id")) }
        assertNotEquals("cancelled", events.last()["state"]!!.jsonPrimitive.content)
        released.complete(Unit)
        advanceUntilIdle()
        assertNull(subject.state.value.attempt)
        assertEquals("cancelled", events.last()["state"]!!.jsonPrimitive.content)
    }
}
