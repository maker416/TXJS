/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import io.github.rwpp.account.AccountSession
import io.github.rwpp.account.OfficialShopSession
import io.github.rwpp.account.OfficialShopVisibility
import io.github.rwpp.account.PaymentController
import io.github.rwpp.appKoin
import io.github.rwpp.config.AccountPreferences
import io.github.rwpp.config.Settings
import io.github.rwpp.i18n.i18nTable
import io.github.rwpp.i18n.reloadI18n
import io.github.rwpp.logger
import io.github.rwpp.net.account.AccountUser
import io.github.rwpp.config.resolveOpenPlatformUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.peanuuutz.tomlkt.Toml
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class DecorationShopUiTest {
    private val paymentId = "11111111-2222-3333-4444-555555555555"
    private val paths = CopyOnWriteArrayList<String>()
    private lateinit var server: MockWebServer
    private lateinit var fixturePlatform: String
    private var previousPlatform: String? = null
    private var previousVisibility = false
    @Volatile private var sales = true
    @Volatile private var owned = false
    @Volatile private var worn = false

    private fun item(id: String, price: Int) =
        """{"item_id":"$id","slot":"room.player.frame","name":"$id","price":$price,"on_sale":$sales,"thumbnail_path":"/api/v1/shop/items/$id/thumbnail"}"""
    private fun wardrobe(): String {
        val items = if (owned) """["blue"]""" else "[]"
        val equipped = if (worn) """{"room.player.frame":"blue"}""" else "{}"
        val pending = if (!sales && !owned) """{"blue":"$paymentId"}""" else "{}"
        return """{"owned":$items,"equipped":$equipped,"pending_orders":$pending}"""
    }

    @BeforeTest fun setup() {
        logger = LoggerFactory.getLogger("DecorationShopUiTest")
        runCatching { stopKoin() }
        reloadI18n()
        i18nTable = Toml.parseToTomlTable(File("src/commonMain/composeResources/files/bundle_zh.toml").readText())
        appKoin = startKoin { modules(module {
            single { Settings(enableAnimations = false) }
            single { AccountPreferences() }
        }) }.koin
        AccountSession.resetForTests()
        AccountSession.httpOverride = OkHttpClient()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                paths.add(path)
                val data = when (path) {
                    "/api/v1/shop/catalog" -> """{"purchase_enabled":$sales,"point_type_id":1,"items":[${item("red", 12)},${item("blue", 34)}]}"""
                    "/api/v1/shop/wardrobe" -> wardrobe()
                    "/api/v1/shop/equipment" -> {
                        worn = request.body.readUtf8().contains(""""item_id":"blue"""")
                        wardrobe()
                    }
                    "/api/v1/shop/orders" -> """{"payment_id":"$paymentId","status":"pending","points":34,"point_type_id":1}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setBody("""{"data":$data}""")
            }
        }
        server.start()
        fixturePlatform = server.url("/").newBuilder().host("127.0.0.1").build().toString().trimEnd('/')
        previousPlatform = System.setProperty("rwjs.openPlatform.url", fixturePlatform)
        SwingUtilities.invokeAndWait {
            previousVisibility = OfficialShopVisibility.visible
            OfficialShopVisibility.record(resolveOpenPlatformUrl(), true)
            UI.showAccountView = false
            resetNavigation(LauncherPage.DecorationShop)
        }
    }

    @AfterTest fun cleanup() {
        SwingUtilities.invokeAndWait {
            OfficialShopVisibility.record(fixturePlatform, previousVisibility)
            UI.showAccountView = false
            resetNavigation(LauncherPage.MainMenu)
            AccountSession.resetForTests()
        }
        previousPlatform?.let { System.setProperty("rwjs.openPlatform.url", it) } ?: System.clearProperty("rwjs.openPlatform.url")
        server.shutdown()
        stopKoin()
        reloadI18n()
    }

    private fun login() {
        AccountSession.applyPreview(AccountUser(42, "alice", nickname = "Alice", accountId = "42"), "test-account-token")
        AccountSession.networkEnabled = true
    }

    private fun ComposeUiTest.awaitAction(label: String) {
        try {
            waitUntil(timeoutMillis = 8_000) {
                onAllNodes(hasTestTag("shop-item-action") and hasText(label) and isEnabled()).fetchSemanticsNodes().size == 1
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("Missing shop action '$label'. Requests: $paths\n${onRoot().printToString()}", timeout)
        }
    }

    @Test fun guestPreviewsSelectedItemAndOpensNativeConfirmationOnlyAfterBuying() =
        runDesktopComposeUiTest(width = 760, height = 400) {
            setContent { MaterialTheme { ShopBrowser(false) } }
            awaitAction("登录购买")
            val selectedBlue = onNode(
                hasText("blue") and !hasAnyAncestor(hasTestTag("shop-item-blue")),
                useUnmergedTree = true,
            )
            selectedBlue.assertDoesNotExist()
            onNodeWithTag("shop-item-blue").performClick()
            selectedBlue.assertIsDisplayed()
            onNodeWithText("试穿预览").assertIsDisplayed()
            runOnIdle {
                assertFalse(UI.showAccountView)
                assertFalse(paths.contains("/api/v1/shop/equipment"))
                assertFalse(paths.contains("/api/v1/shop/orders"))
            }
            onNodeWithTag("shop-item-action").performClick()
            runOnIdle {
                assertTrue(UI.showAccountView)
                assertFalse(paths.contains("/api/v1/shop/orders"))
                login()
            }
            awaitAction("购买 · 34 积分")
            runOnIdle {
                assertFalse(UI.showAccountView)
                assertFalse(paths.contains("/api/v1/shop/orders"))
            }
            onNodeWithTag("shop-item-action").performClick()
            waitUntil(timeoutMillis = 8_000) { PaymentController.state.value.paymentId == paymentId }
            runOnIdle {
                assertTrue(UI.showAccountView)
                assertTrue(PaymentController.state.value.openedFromShop)
                assertEquals(1, paths.count { it == "/api/v1/shop/orders" })
            }
        }

    @Test fun delistedItemResumesItsOriginalPaymentWithSalesClosed() = runDesktopComposeUiTest(width = 640, height = 360) {
        sales = false
        runOnIdle { login() }
        setContent { MaterialTheme { ShopBrowser(false) } }
        awaitAction("继续支付")
        onNodeWithTag("shop-item-red").assertDoesNotExist()
        onNodeWithTag("shop-item-action").performClick()
        waitUntil(timeoutMillis = 8_000) { PaymentController.state.value.paymentId == paymentId }
        assertFalse(paths.contains("/api/v1/shop/orders"))
    }

    @Test fun hidingTheOpenStoreImmediatelyRemovesItsShoppingActions() = runDesktopComposeUiTest(width = 760, height = 480) {
        setContent { MaterialTheme { DecorationShopView { closePage(LauncherPage.DecorationShop) } } }
        awaitAction("登录购买")
        runOnIdle { OfficialShopVisibility.record(resolveOpenPlatformUrl(), false) }
        onNodeWithTag("shop-item-action").assertDoesNotExist()
        onNodeWithTag("shop-item-blue").assertDoesNotExist()
        assertFalse(paths.contains("/api/v1/shop/orders"))
    }

    @Test fun wardrobeEquipsAndRemovesOwnedDelistedItem() = runDesktopComposeUiTest(width = 600, height = 360) {
        owned = true
        sales = false
        runOnIdle {
            OfficialShopVisibility.record(resolveOpenPlatformUrl(), false)
            login()
        }
        setContent { MaterialTheme { ShopBrowser(true) } }
        awaitAction("装备")
        onNodeWithText("试穿预览").assertDoesNotExist()
        onNodeWithTag("shop-item-red").assertDoesNotExist()
        onNodeWithTag("shop-item-action").performClick()
        awaitAction("卸下")
        runOnIdle { assertEquals("blue", OfficialShopSession.wardrobe?.equipped?.get("room.player.frame")) }
        onNodeWithTag("shop-item-action").performClick()
        awaitAction("装备")
        runOnIdle { assertTrue(OfficialShopSession.wardrobe?.equipped?.isEmpty() == true) }
    }

    @Test fun ownedShopItemCanBeEquippedAndRemovedWithoutAnotherOrder() = runDesktopComposeUiTest(width = 680, height = 460) {
        owned = true
        runOnIdle { login() }
        setContent { MaterialTheme { ShopBrowser(false) } }
        awaitAction("购买 · 12 积分")
        onNodeWithTag("shop-item-blue").performClick()
        awaitAction("立即穿戴")
        onNodeWithTag("shop-item-action").performClick()
        awaitAction("卸下")
        assertTrue(worn)
        onNodeWithTag("shop-item-action").performClick()
        awaitAction("立即穿戴")
        assertFalse(worn)
        assertEquals(2, paths.count { it.endsWith("/equipment") })
        assertFalse(paths.contains("/api/v1/shop/orders"))
    }

    @Test fun changingPlatformRejectsActionsFromTheOldCatalog() = runBlocking {
        val original = resolveOpenPlatformUrl()
        SwingUtilities.invokeAndWait { login() }
        MockWebServer().use { replacement ->
            replacement.start()
            System.setProperty("rwjs.openPlatform.url", replacement.url("/").newBuilder().host("127.0.0.1").build().toString())
            assertFailsWith<CancellationException> { OfficialShopSession.catalog(original) }
            assertFailsWith<CancellationException> { OfficialShopSession.order(original, "blue") }
            assertFailsWith<CancellationException> { OfficialShopSession.equip(original, "room.player.frame", "blue") }
            assertEquals(0, replacement.requestCount)
            assertEquals(0, server.requestCount)
        }
    }
}
