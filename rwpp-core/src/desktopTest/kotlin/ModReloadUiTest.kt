/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.widget

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import io.github.rwpp.appKoin
import io.github.rwpp.config.Settings
import io.github.rwpp.core.MemoryUsage
import io.github.rwpp.i18n.i18nTable
import io.github.rwpp.i18n.reloadI18n
import io.github.rwpp.i18n.setI18nOverride
import java.io.File
import kotlin.test.*
import net.peanuuutz.tomlkt.Toml
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class ModReloadUiTest {
    private val settings = Settings(enableAnimations = false)
    private val sample = MemoryUsage(
        heapUsedBytes = 165L shl 20, heapMaxBytes = 4L shl 30,
        processResidentBytes = 811L shl 20, totalPhysicalBytes = 16L shl 30,
        availablePhysicalBytes = 4L shl 30,
    )
    private val name = "莱顿科技 1.15-DLC  ·  【废土萌芽篇·智械篇】内测 9.3.1.0"

    @BeforeTest
    fun setup() {
        runCatching { stopKoin() }
        appKoin = startKoin { modules(module { single { settings } }) }.koin
        setI18nOverride(null)
        reloadI18n()
        i18nTable = Toml.parseToTomlTable(File("src/commonMain/composeResources/files/bundle_zh.toml").readText())
    }

    @AfterTest
    fun tearDown() {
        clearProtectedModLoadHint()
        loadingMessage = ""
        reloadI18n()
        stopKoin()
    }

    @Test
    fun progressIsIndeterminateAndCountChangesWithoutMotion() = runDesktopComposeUiTest(width = 1440, height = 600) {
        var message by mutableStateOf("")
        setContent {
            RWPPTheme(default = true) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ModReloadCard(message, null)
                }
            }
        }
        onNodeWithTag("mod-reload").assertWidthIsEqualTo(568.dp)
        onNodeWithText("正在重载模组").assertIsDisplayed()
        onNodeWithText("正在读取内存占用…").assertIsDisplayed()
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        runOnIdle { message = "Loading units - 148 ($name)" }
        onNodeWithText("正在加载单位").assertIsDisplayed()
        onNodeWithText(name).assertIsDisplayed()
        onNodeWithText("148").assertIsDisplayed()
        runOnIdle { message = "Loading mods - 17" }
        onNodeWithText("正在加载模组").assertIsDisplayed()
        onNodeWithText("17").assertIsDisplayed()
        onNodeWithText(name).assertDoesNotExist()
        runOnIdle { message = "Loading textures" }
        onNodeWithText(message).assertIsDisplayed()
        onNodeWithText("17").assertDoesNotExist()
    }

    @Test
    fun externalCompletionFadesOutAndCanBeInterruptedByAnotherReload() = runDesktopComposeUiTest(width = 800, height = 420) {
        mainClock.autoAdvance = false
        settings.setUiAnimationsEnabled(true)
        var visible by mutableStateOf(false)
        setContent {
            RWPPTheme(default = true) { ModReloadDialog(visible, inlineDesktop = true) }
        }
        runOnIdle {
            setProtectedModLoadHint(listOf("Protected mod"))
            visible = true
        }
        mainClock.advanceTimeBy(480)
        onNodeWithTag("mod-reload").assertIsDisplayed()
        onNodeWithText("Protected mod", substring = true).assertIsDisplayed()
        onAllNodes(hasClickAction()).assertCountEquals(0)
        runOnIdle {
            visible = false
            clearProtectedModLoadHint()
        }
        mainClock.advanceTimeBy(80)
        onNodeWithTag("mod-reload").assertIsDisplayed()
        onNodeWithText("Protected mod", substring = true).assertIsDisplayed()
        runOnIdle { visible = true }
        mainClock.advanceTimeBy(480)
        onNodeWithTag("mod-reload").assertIsDisplayed()
        onNodeWithText("Protected mod", substring = true).assertDoesNotExist()
        runOnIdle { visible = false }
        mainClock.advanceTimeBy(320)
        onNodeWithTag("mod-reload").assertDoesNotExist()
        // 重载在入场中途已经结束，也要完全解除遮罩。
        runOnIdle { visible = true }
        mainClock.advanceTimeBy(48)
        runOnIdle { visible = false }
        mainClock.advanceTimeBy(400)
        onNodeWithTag("mod-reload").assertDoesNotExist()
        runOnIdle {
            settings.setUiAnimationsEnabled(false)
            visible = true
        }
        mainClock.advanceTimeBy(32)
        onNodeWithTag("mod-reload").assertIsDisplayed()
        runOnIdle { visible = false }
        mainClock.advanceTimeBy(32)
        onNodeWithTag("mod-reload").assertDoesNotExist()
    }

    @Test
    fun artworkMovesOnlyWhileAnimationsAreEnabled() {
        ImageComposeScene(width = 720, height = 360) {
            RWPPTheme(default = true) {
                Box(Modifier.fillMaxSize().background(Color(0xFF0B0F0E)), contentAlignment = Alignment.Center) {
                    ModReloadCard("Loading units - 148 ($name)", sample)
                }
            }
        }.use { scene ->
            repeat(5) { scene.png(it * 16L) }
            val still = scene.png(100)
            assertFalse(scene.hasInvalidations())
            assertTrue(still.contentEquals(scene.png(900)))
            settings.setUiAnimationsEnabled(true)
            repeat(5) { scene.png(1000L + it * 16) }
            assertTrue(scene.hasInvalidations())
            val first = scene.png(1150)
            assertFalse(first.contentEquals(scene.png(1650)))
            settings.setUiAnimationsEnabled(false)
            repeat(5) { scene.png(1800L + it * 16) }
            val stopped = scene.png(1900)
            assertFalse(scene.hasInvalidations())
            assertTrue(stopped.contentEquals(scene.png(2200)))
        }
    }

    @Test
    fun shortEnglishViewportKeepsMemoryValuesAndProtectedNoticeReachable() =
        runDesktopComposeUiTest(width = 320, height = 260) {
            reloadI18n()
            i18nTable = Toml.parseToTomlTable(File("src/commonMain/composeResources/files/bundle_en.toml").readText())
            setContent {
                RWPPTheme(default = true) {
                    ModReloadCard(
                        message = "Loading units - 12345 (${"Long mod name ".repeat(8)})",
                        usage = sample.copy(nativeHeapBytes = 292L shl 20),
                        protectedNames = listOf("Protected mod"),
                    )
                }
            }
            onNodeWithText("Loading units").assertIsDisplayed()
            onNodeWithText("12345").assertIsDisplayed()
            val native = onNodeWithText("Native heap: 292.0 MiB").performScrollTo().assertIsDisplayed()
            assertTrue(native.fetchSemanticsNode().size.height <= 20, "Heap value should fit on one line")
            onNodeWithText("Protected mod", substring = true).performScrollTo().assertIsDisplayed()
        }

    private fun ImageComposeScene.png(ms: Long): ByteArray {
        Snapshot.sendApplyNotifications()
        render(ms * 1_000_000L).close()
        Snapshot.sendApplyNotifications()
        return render(ms * 1_000_000L).use { it.encodeToData()!!.use { data -> data.bytes } }
    }
}
