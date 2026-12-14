/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import io.github.rwpp.appKoin
import io.github.rwpp.config.Settings
import io.github.rwpp.game.Game
import io.github.rwpp.game.units.MovementType
import io.github.rwpp.game.units.UnitPreviewProvider
import io.github.rwpp.game.units.UnitType
import io.github.rwpp.i18n.i18nTable
import io.github.rwpp.i18n.reloadI18n
import io.github.rwpp.i18n.setI18nOverride
import io.github.rwpp.widget.RWPPTheme
import io.github.rwpp.widget.setUiAnimationsEnabled
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import net.peanuuutz.tomlkt.Toml
import org.koin.compose.KoinContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.lang.reflect.Proxy
import javax.imageio.ImageIO
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class BanUnitsUiTest {
    private class Entry(
        override val name: String,
        override val displayName: String,
        override val movementType: MovementType,
    ) : UnitType {
        override val description = ""
        override val isBuilder = false
        override val mod = null
    }

    private val units = listOf(
        Entry("extractor", "资源抽取器", MovementType.NONE),
        Entry("builder", "建造者", MovementType.LAND),
        Entry("scout", "侦察者", MovementType.HOVER),
        Entry("landFactory", "陆军工厂", MovementType.NONE),
        Entry("interceptor", "拦截机", MovementType.AIR),
        Entry("gunBoat", "炮艇", MovementType.WATER),
        Entry("tank", "坦克", MovementType.LAND),
        Entry("helicopter", "直升机", MovementType.AIR),
        Entry("hoverTank", "悬浮坦克", MovementType.HOVER),
        Entry("heavyTank", "重型坦克", MovementType.LAND),
        Entry("submarine", "潜水艇", MovementType.WATER),
        Entry("airFactory", "空军基地", MovementType.NONE),
        Entry("fabricator", "资源制造仪", MovementType.NONE),
        Entry("transport", "运输机", MovementType.AIR),
        Entry("mechEngineer", "工程机甲", MovementType.OVER_CLIFF),
        Entry("hovercraft", "气垫船", MovementType.HOVER),
        Entry("amphibiousJet", "两栖战机", MovementType.OVER_CLIFF_WATER),
        Entry("supplyDepot", "补给站", MovementType.BUILDING),
        Entry("builderShip", "建造船", MovementType.WATER),
        Entry("heavyHover", "重型悬浮坦克", MovementType.HOVER),
        Entry("mod_transport_long_identifier_v2", "远程资源补给与工程运输平台", MovementType.LAND),
    )
    private var applied: List<UnitType>? = null
    private var closed = false
    private var provider: UnitPreviewProvider? = null

    @BeforeTest
    fun setup() {
        val game = Proxy.newProxyInstance(Game::class.java.classLoader, arrayOf(Game::class.java)) { instance, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args!![0]
                "getAllUnitTypes" -> units + Entry("builder", "重复", MovementType.LAND)
                "toString" -> "BanUnitsTestGame"
                else -> error("Unexpected call to ${method.name}")
            }
        } as Game
        runCatching { stopKoin() }
        appKoin = startKoin { modules(module {
            single { Settings(enableAnimations = false) }
            single<Game> {
                val previews = provider ?: return@single game
                object : Game by game, UnitPreviewProvider by previews {}
            }
        }) }.koin
        setI18nOverride(null)
    }

    @AfterTest
    fun cleanup() {
        stopKoin()
        reloadI18n()
    }

    // 测试之间重新启动 Koin，避免 Compose 引用上一项已释放的 scope。
    @Suppress("DEPRECATION")
    private fun ComposeUiTest.open(language: String = "zh", fontScale: Float = 1f) {
        reloadI18n()
        i18nTable = Toml.parseToTomlTable(File("src/commonMain/composeResources/files/bundle_${language}.toml").readText())
        val previous = listOf(Entry("builder", "旧名称", MovementType.LAND), units[4])
        setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                KoinContext(appKoin) {
                    RWPPTheme(default = true) {
                        BanUnitViewDialog(true, { closed = true }, previous) {
                            assertNull(applied)
                            applied = it
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.capture(fileName: String) {
        val output = File("build/reports/ban-units/$fileName.png").apply { parentFile.mkdirs() }
        ImageIO.write(onNodeWithTag("banUnitPanel").captureToImage().toAwtImage(), "png", output)
    }

    @Test
    fun cardsShowIndividualImagesAndReuseResultsIncludingMissingTextures() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val requested = mutableListOf<String>()
            fun image(color: Color) = ImageBitmap(10, 10).also {
                Canvas(it).drawRect(0f, 0f, 10f, 10f, Paint().apply { this.color = color })
            }
            provider = UnitPreviewProvider { batch, size ->
                assertTrue(batch.size in 1..8)
                assertEquals(96, size)
                requested.addAll(batch.map { it.name })
                batch.map {
                    when (it.name) {
                        "builder" -> image(Color.Red)
                        "tank" -> image(Color.Blue)
                        else -> null
                    }
                }
            }
            open()
            fun center(id: String): Color {
                val pixels = onNodeWithTag("banPreview-$id", useUnmergedTree = true).captureToImage().toPixelMap()
                return pixels[pixels.width / 2, pixels.height / 2]
            }
            assertEquals(Color.Red, center("builder"))
            assertEquals(Color.Blue, center("tank"))
            onNodeWithTag("banPreview-scout", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("banUnit-scout").performClick().assertIsOn()
            onNodeWithTag("banCategory-AIR").performClick()
            onNodeWithTag("banCategory-all").performClick()
            assertEquals(Color.Red, center("builder"))
            assertEquals(1, requested.count { it == "builder" })
            assertEquals(1, requested.count { it == "scout" })
            onNodeWithTag("banPreviewLoading").assertDoesNotExist()
        }

    @Test
    fun slowPreviewsRespectMotionSettingsAndDoNotBlockSelectionOrDismissal() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            val cancelled = CompletableDeferred<Unit>()
            provider = UnitPreviewProvider { _, _ ->
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }
            open()
            mainClock.autoAdvance = false
            mainClock.advanceTimeBy(200)
            val trace = onNodeWithTag("banPreviewLoading")
            trace.assertIsDisplayed()
            onNodeWithText("正在加载单位贴图…").assertIsDisplayed()
            fun pixels() = trace.captureToImage().toAwtImage().let { it.getRGB(0, 0, it.width, it.height, null, 0, it.width) }
            val still = pixels()
            mainClock.advanceTimeBy(200)
            assertContentEquals(still, pixels())
            runOnIdle { appKoin.get<Settings>().setUiAnimationsEnabled(true) }
            mainClock.advanceTimeBy(240)
            val first = pixels()
            mainClock.advanceTimeBy(500)
            assertFalse(first.contentEquals(pixels()))
            capture("loading")
            onNodeWithTag("banUnitSearch").performTextInput("builder")
            mainClock.advanceTimeBy(64)
            onNodeWithTag("banUnit-builder").performClick()
            mainClock.advanceTimeBy(64)
            onNodeWithTag("banUnit-builder").assertIsOff()
            onNodeWithContentDescription("关闭").performClick()
            mainClock.advanceTimeBy(64)
            assertTrue(cancelled.isCompleted)
            mainClock.advanceTimeBy(320)
            waitForIdle()
            assertTrue(closed)
            assertNull(applied)
        }

    @Test
    fun stalledEngineFallsBackOnceAndLeavesControlsUsable() = runDesktopComposeUiTest(width = 1280, height = 820) {
        var calls = 0
        val cancelled = CompletableDeferred<Unit>()
        provider = UnitPreviewProvider { _, _ ->
            calls++
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        open()
        // 桌面弹窗的业务超时不依赖动画时钟，等挂起的请求实际收到取消信号。
        waitUntil(timeoutMillis = 6_000) { cancelled.isCompleted }
        waitForIdle()
        onNodeWithTag("banPreviewLoading").assertDoesNotExist()
        onNodeWithTag("banCategory-AIR").performClick()
        onNodeWithTag("banUnit-helicopter").performClick().assertIsOn()
        onNodeWithTag("room-ban-confirm").performClick()
        waitForIdle()
        assertEquals(1, calls)
        assertTrue(applied.orEmpty().contains(units[7]))
    }

    @Test
    fun aLateBatchCannotReplaceTheNewSearchResults() = runDesktopComposeUiTest(width = 360, height = 640) {
        val release = CompletableDeferred<Unit>()
        val requested = mutableListOf<String>()
        provider = UnitPreviewProvider { batch, _ ->
            requested.addAll(batch.map { it.name })
            release.await()
            batch.map { ImageBitmap(10, 10) }
        }
        open()
        assertFalse("heavyHover" in requested)
        onNodeWithTag("banUnitSearch").performTextInput("heavyHover")
        onNodeWithTag("banUnit-heavyHover").performClick().assertIsOn()
        runOnIdle { release.complete(Unit) }
        onNodeWithTag("banPreview-heavyHover", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("banPreview-builder", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag("banPreviewLoading").assertDoesNotExist()
        assertEquals(1, requested.count { it == "heavyHover" })
    }

    @Test
    fun filteredBulkChangesPreserveOtherUnitsAndSubmitCurrentInstancesOnce() =
        runDesktopComposeUiTest(width = 1280, height = 820) {
            open()
            onNodeWithTag("banUnit-builder").assertIsOn()
            onNodeWithTag("room-ban-confirm").assertIsNotEnabled()
            onNodeWithTag("banUnit-hoverTank").performClick()
            capture("desktop")
            onNodeWithTag("banCategory-LAND").performClick()
            onNodeWithTag("banUnitSearch").performTextInput(" 坦克 ")
            onNodeWithTag("banSelectResults").performClick()
            onNodeWithTag("banUnit-heavyTank").assertIsOn()
            onNodeWithTag("banSelectResults").performClick()
            onNodeWithTag("banUnit-tank").assertIsOff()
            onNodeWithContentDescription("清空搜索").performClick()
            onNodeWithTag("banSelectResults").performClick()
            onNodeWithTag("banCategory-all").performClick()
            onNodeWithText("只看已选").performClick()
            onNodeWithTag("banUnit-scout").assertDoesNotExist()
            onNodeWithTag("banUnit-interceptor").assertIsOn()
            onNodeWithText("清空").performClick()
            onNodeWithText("还没有选择单位", useUnmergedTree = true).assertIsDisplayed()
            assertFalse(closed)
            assertNull(applied)
            onNodeWithText("撤销").performClick()
            onNodeWithTag("room-ban-confirm").performClick()
            waitForIdle()
            assertTrue(closed)
            assertEquals(units.filter { it.movementType == MovementType.LAND || it.name in setOf("interceptor", "hoverTank") }, applied)
        }

    @Test
    fun narrowLayoutCanBrowseByTypeAndCancelWithoutSubmitting() =
        runDesktopComposeUiTest(width = 360, height = 740) {
            open()
            onNodeWithTag("banCategoryMenu").performClick()
            onNodeWithTag("banCategory-AIR").performClick()
            onNodeWithTag("banUnit-builder").assertDoesNotExist()
            onNodeWithTag("banUnit-helicopter").performClick()
            capture("portrait")
            onNodeWithTag("banUnitSearch").performTextInput("no-such-unit")
            onNodeWithText("重置筛选").performClick()
            onNodeWithTag("banUnit-builder").assertIsOn()
            capture("portrait-all")
            onNodeWithContentDescription("关闭").performClick()
            waitForIdle()
            assertTrue(closed)
            assertNull(applied)
        }

    @Test
    fun clickingOutsideDiscardsPendingChanges() = runDesktopComposeUiTest(width = 1280, height = 820) {
        open()
        onNodeWithTag("banUnit-builder").performClick()
        val roots = onAllNodes(isRoot())
        roots[roots.fetchSemanticsNodes().lastIndex].performTouchInput { click(Offset(8f, 8f)) }
        waitForIdle()
        assertTrue(closed)
        assertNull(applied)
    }

    @Test
    fun compactWindowRetainsSearchGridAndConfirm() = runDesktopComposeUiTest(width = 540, height = 260) {
        open()
        onNodeWithTag("banUnitSearch").performTextInput("运输")
        onNodeWithTag("banUnit-transport").assertIsDisplayed().performClick()
        capture("compact")
        onNodeWithTag("room-ban-confirm").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(listOf<UnitType>(units[1], units[4], units[13]), applied)
    }

    @Test
    fun largeTextKeepsActionsReachableOnSmallPhones() = runDesktopComposeUiTest(width = 320, height = 600) {
        open("en", fontScale = 1.3f)
        onNodeWithTag("banUnitSearch").performTextInput("builder")
        onNodeWithTag("banUnit-builder").performClick()
        capture("small-english")
        onNodeWithText("Done").assertIsDisplayed().performClick()
        waitForIdle()
        assertEquals(listOf<UnitType>(units[4]), applied)
    }

    @Test
    fun shortLandscapeAllowsClearingTheEntireListFromFilteredResults() =
        runDesktopComposeUiTest(width = 740, height = 360) {
            open("en")
            onNodeWithTag("banUnitSearch").performTextInput("bUiLdEr")
            onNodeWithTag("banUnit-builder").assertIsOn()
            onNodeWithTag("banUnit-builderShip").assertIsOff()
            capture("landscape")
            onNodeWithText("Clear all").performClick()
            onNodeWithTag("room-ban-confirm").assertIsDisplayed().performClick()
            waitForIdle()
            assertTrue(closed)
            assertEquals(emptyList<UnitType>(), applied)
        }
}
