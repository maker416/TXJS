/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl

import com.corrodinggames.librocket.scripts.ScriptEngine
import io.github.rwpp.AppContext
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.desktop.FullscreenController
import io.github.rwpp.desktop.GameEngine
import io.github.rwpp.desktop.desktopEngineLoaded
import io.github.rwpp.desktop.isMainWindowInitialized
import io.github.rwpp.desktop.mainJFrame
import java.awt.Point
import javax.swing.SwingUtilities
import kotlin.math.roundToInt
import io.github.rwpp.graphics.GL
import io.github.rwpp.impl.BaseAppContextImpl
import io.github.rwpp.logger
import io.github.rwpp.platform.closeDesktopGamePortalForExit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.yield
import org.koin.core.annotation.Single
import org.koin.core.component.get

@Single([AppContext::class])
class AppContextImpl : BaseAppContextImpl() {
    private val exitActions = mutableListOf<() -> Unit>()
    @Volatile private var exiting = false

    private val exitScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onExit(action: () -> Unit) {
        exitActions.add(action)
    }

    override fun isAndroid(): Boolean = false

    override fun isDesktop(): Boolean = true

    override fun setFullscreen(fullscreen: Boolean) {
        FullscreenController.setFullscreen(fullscreen)
    }

    override fun moveMainWindowBy(deltaX: Float, deltaY: Float) {
        if (!isMainWindowInitialized) return
        SwingUtilities.invokeLater {
            if (!isMainWindowInitialized) return@invokeLater
            val frame = mainJFrame
            frame.location = Point(
                frame.x + deltaX.roundToInt(),
                frame.y + deltaY.roundToInt(),
            )
        }
    }

    override fun externalStoragePath(path: String): String {
        return System.getProperty("user.dir") + "/$path"
    }

    override fun internalStoragePath(path: String): String {
        // 桌面端无 Android 私有目录概念，也不需要隔离网络同步模组，回退到外部路径，
        // 模组缓存与导入目录均由调用方使用 mods/units/，保持原版 PC 目录约定。
        return externalStoragePath(path)
    }

    override fun generatedLibPath(): String = externalStoragePath("generated_lib/")

    override fun init() {
        super.init()
        GL.gameCanvas = GameCanvasImpl()
    }

    /**
     * Shut the desktop client down without blocking the calling thread (typically the
     * AWT Event Dispatch Thread when this is invoked from the main window's close dialog).
     *
     * Why this looks the way it does:
     * - `System.exit()` / `exitProcess()` acquire the single `Runtime` exit lock and run
     *   shutdown hooks/finalizers/AWT teardown. When triggered from the EDT while Swing
     *   and Slick2D rendering threads are still alive, JVM shutdown regularly deadlocks,
     *   leaving the UI frozen even though the game engine already logged a clean
     *   `gameThread already null`.
     * - `Runtime.halt(0)` is a hard abort that bypasses all of that. We only use the
     *   graceful engine shutdown path best-effort, and always arm a daemon watchdog
     *   that halts the VM within a short grace period regardless of outcome.
     * - The overlay flag is set first, then the heavy work is deferred via `yield()` so
     *   Compose gets at least one frame to render the "exiting" overlay before the main
     *   thread is occupied with config saving.
     */
    override fun exit() {
        if (io.github.rwpp.game.GameStartSafety.requiresRestart) {
            exitAfterResourceFailure()
            return
        }
        if (exiting) return
        exiting = true
        logger.info("[EXIT] requested on thread=${Thread.currentThread().name}", Throwable("PC exit request origin"))

        markExitOverlayVisible()

        exitScope.launch {
            yield()

            closeDesktopGamePortalForExit()
            runCatching {
                // 初始化失败时仍保存启动器设置，不能再访问已初始化失败的引擎类。
                if (desktopEngineLoaded) {
                    GameEngine.B().bQ.apply {
                        numLoadsSinceRunningGameOrNormalExit = 0
                        numIncompleteLoadAttempts = 0
                    }
                }
                val configIO: ConfigIO = get()
                configIO.saveAllConfig()
            }.onFailure { logger.error("[EXIT] failed to save configuration", it) }
            exitActions.forEachIndexed { index, action ->
                runCatching { action.invoke() }
                    .onFailure { logger.error("[EXIT] cleanup action $index failed", it) }
            }

            if (desktopEngineLoaded) {
                Thread {
                    logger.info("[EXIT] requesting engine shutdown")
                    runCatching { ScriptEngine.getInstance()?.root?.exit() }
                        .onFailure { logger.error("[EXIT] engine shutdown failed", it) }
                }.apply { isDaemon = true; name = "rwpp-engine-shutdown" }.start()
            }

            Thread {
                runCatching { Thread.sleep(1000) }
                // halt 不运行 shutdown hook，必须在终止前主动写入并刷新日志。
                logger.info("[EXIT] watchdog halting JVM after shutdown grace period")
                System.out.flush()
                System.err.flush()
                Runtime.getRuntime().halt(0)
            }.apply { isDaemon = true; name = "rwpp-exit-watchdog" }.start()
        }
    }

    override fun exitAfterResourceFailure() {
        System.out.flush()
        System.err.flush()
        Runtime.getRuntime().halt(0)
    }
}
