/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType.Companion.KeyDown
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.github.rwpp.App
import io.github.rwpp.AppContext
import io.github.rwpp.appKoin
import io.github.rwpp.config.ConfigIO
import io.github.rwpp.CoreImplModule
import io.github.rwpp.config.ConfigModule
import io.github.rwpp.config.Settings
import io.github.rwpp.core.StartupTiming
import io.github.rwpp.theme.ArtThemeController
import io.github.rwpp.event.GlobalEventChannel
import io.github.rwpp.event.broadcastIn
import io.github.rwpp.event.events.GameLoadedEvent
import io.github.rwpp.event.events.QuitGameEvent
import io.github.rwpp.event.onDispose
import io.github.rwpp.game.Game
import io.github.rwpp.game.mod.NetworkModCache
import io.github.rwpp.game.sendChatMessageOrCommand
import io.github.rwpp.generatedLibDir
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.i18n.LanguageHelper
import io.github.rwpp.inject.GameLibraries
import io.github.rwpp.inject.runtime.Builder
import io.github.rwpp.koinInit
import io.github.rwpp.logger
import io.github.rwpp.packageName
import io.github.rwpp.scripts.Render
import io.github.rwpp.ui.InjectConsole
import io.github.rwpp.ui.UI.chatMessages
import io.github.rwpp.ui.Widget
import io.github.rwpp.ui.defaultBuildLogger
import io.github.rwpp.widget.BorderCard
import io.github.rwpp.widget.ExitButton
import io.github.rwpp.widget.RWPPTheme
import io.github.rwpp.widget.RWSingleOutlinedTextField
import io.github.rwpp.widget.RWTextButton
import io.github.rwpp.widget.RWTextFieldColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import org.koin.core.context.startKoin
import org.koin.ksp.generated.module
import org.slf4j.LoggerFactory
import java.awt.BorderLayout
import java.awt.Canvas
import java.awt.Dialog
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.system.exitProcess
import io.github.rwpp.projectVersion


typealias ColorCompose = androidx.compose.ui.graphics.Color

var native: Boolean = false
var isSendingTeamChat by mutableStateOf(false)
lateinit var mainJFrame: JFrame
lateinit var gameCanvas: Canvas
lateinit var displaySize: Dimension
lateinit var sendMessageDialog: Dialog
lateinit var displaySwitcher: DisplaySwitcher
lateinit var gameSessionManager: GameSessionManager
lateinit var focusRequester: FocusRequester
var inGameWidget: Widget? by mutableStateOf(null)
lateinit var inGameWidgetDialog: Dialog
var requireReloadingLib = false

/** 主窗口是否已创建（供 FullscreenController 等跨文件判断 lateinit 状态） */
val isMainWindowInitialized: Boolean get() = ::mainJFrame.isInitialized

private var launcherOverlayRef: DesktopLauncherOverlay? = null
private var startupOverlayRef: DesktopLauncherOverlay? = null

/** 原生全屏切换后同步当前启动层和菜单层；各层自行保留原有显示门控。 */
fun refreshLauncherOverlay() {
    if (!SwingUtilities.isEventDispatchThread()) {
        SwingUtilities.invokeLater { refreshLauncherOverlay() }
        return
    }
    startupOverlayRef?.refresh()
    launcherOverlayRef?.refresh()
}

//val cacheModSize = AtomicInteger(0)

private fun resolveLauncherExePath(): String {
    val dir = System.getProperty("user.dir")
    if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
        return File(dir, "RWJS.sh").absolutePath
    }
    val rwjs = "$dir/RWJS.exe"
    val rwpp = "$dir/RWPP.exe"
    return when {
        File(rwjs).exists() -> rwjs
        File(rwpp).exists() -> rwpp
        else -> rwjs
    }
}

fun main(array: Array<String>) {
    StartupTiming.start()
    // 必须在 SLF4J 创建 ConsoleAppender 之前接管输出，否则启动器日志仍写旧 stderr。
    DesktopRuntimeLog.initialize()
    // 独立窗口浮层才能覆盖 Chromium 原生子窗口，资源页悬浮球不会被网页遮挡。
    System.setProperty("compose.layers.type", "WINDOW")
    if (array.contains("-localgl") && File("opengl32.dll").exists()) { // for only debug
        System.loadLibrary("opengl32")
    }

    logger = LoggerFactory.getLogger(packageName)
    DesktopWindowLayers.install()
    native = array.contains("-native")

    logger.info("[START] RWJS {} native={}", projectVersion, native)

    koinInit = true
    appKoin = startKoin {
        logger(org.koin.core.logger.PrintLogger(org.koin.core.logger.Level.ERROR))
            modules(ConfigModule().module, CoreImplModule().module, DesktopModule().module)
    }.koin

    StartupTiming.measure("desktop.config") {
        appKoin.get<ConfigIO>().readAllConfig()
    }
    Builder.outputDir = generatedLibDir
    Builder.logger = defaultBuildLogger
    requireReloadingLib = StartupTiming.measure("desktop.injectCheck") { Builder.prepareReloadingLib() }

    io.github.rwpp.game.mod.ModLoadSafety.configure(File("resource-load.properties"))
    if (!requireReloadingLib) chooseDesktopRecovery()

    Logger.getLogger(OkHttpClient::class.java.name).level = Level.FINE

    val settings = appKoin.get<Settings>()
    if (settings.renderingBackend != "Default") {
        System.setProperty("skiko.renderApi", settings.renderingBackend.uppercase())
    }

    displaySize =
        GraphicsEnvironment
            .getLocalGraphicsEnvironment()
            .defaultScreenDevice
            .displayMode
            .run { Dimension(width, height) }

    StartupTiming.mark("desktop.beforeWindow")
    swingApplication()
}

/** 普通启动准备放在加载首帧之后，仍先于引擎读取资源、模组和脚本。 */
private fun prepareDesktopLauncher(onMessage: (String) -> Unit) {
    val app = appKoin.get<AppContext>()
    StartupTiming.measure("desktop.app") { app.init() }
    onMessage(readI18n("startup.cache"))
    val networkModCache = appKoin.get<NetworkModCache>()
    try {
        io.github.rwpp.game.mod.ModLoadSafety.run("cache-preparation") {
            StartupTiming.measure("desktop.networkModCache") { networkModCache.prepareStartup() }
        }
    } catch (failure: io.github.rwpp.game.mod.ModLoadFailure) {
        showDesktopResourceFailure(failure.message.orEmpty())
        throw failure
    }
    app.onExit { networkModCache.cleanupWorkingCopiesOnExit() }
    StartupTiming.measure("desktop.temporaryMaps") {
        File("mods/maps/").walk().filter { it.name.startsWith("generated_") }.forEach { it.delete() }
    }
}

/** GL setup 返回时其全局锁已释放；只排 EDT 任务，游戏线程不反过来等待界面。 */
internal fun releaseDesktopStartupCanvasResize() {
    SwingUtilities.invokeLater {
        if (!::gameCanvas.isInitialized) return@invokeLater
        val host = gameCanvas.parent ?: return@invokeLater
        val layout = host.layout as? NativeCanvasCardLayout ?: return@invokeLater
        if (layout.deferCanvasResize) {
            layout.deferCanvasResize = false
            host.doLayout()
        }
    }
}

fun swingApplication() = SwingUtilities.invokeLater {
    val window = JFrame()
    mainJFrame = window
    val useMenuOverlay = !requireReloadingLib && DesktopLauncherOverlay.isSupported(window)
    // 菜单优先使用独立原生透明窗口；此面板保留给软件渲染和兼容回退。
    // 战场始终保留原生 OpenGL Canvas，不复制游戏帧或搬动上下文。
    val panel = DesktopLauncherOverlay.createMenuPanel(useMenuOverlay)
    var launcherOverlay: DesktopLauncherOverlay? = null
    var startupOverlay: DesktopLauncherOverlay? = null
    var menuBackgroundEnabled = false
    val diagnostics = DesktopStartupDiagnostics.start()
    val firstStartupFrame = CompletableDeferred<Unit>()
    val firstFrameQueued = AtomicBoolean()
    val menuFrameQueued = AtomicBoolean()
    val startupPanel = ComposePanel().apply { isOpaque = true }
    val startupSettings = appKoin.get<Settings>()
    var menuInputReady by mutableStateOf(!startupSettings.enableAnimations)
    val initialMessage = if (LanguageHelper.resolveEffectiveLanguage(startupSettings) == "zh")
        "正在准备启动器…" else "Preparing launcher…"
    var isLoading by mutableStateOf(true)
    var launcherInitialized by mutableStateOf(false)
    var message by mutableStateOf(initialMessage)
    var startupError by mutableStateOf<Throwable?>(null)
    panel.isVisible = true
    panel.size = displaySize.size
    panel.isOpaque = false
    panel.isFocusable = true
    startupPanel.setContent {
        val startupAlpha = remember { Animatable(if (startupSettings.enableAnimations) 0f else 1f) }
        LaunchedEffect(Unit) {
            if (startupAlpha.value < 1f) {
                startupAlpha.animateTo(1f, tween(durationMillis = 200, easing = LinearOutSlowInEasing))
            }
        }
        DisposableEffect(Unit) {
            onDispose {
                diagnostics.close()
                releaseDesktopStartupCanvasResize()
            }
        }
        LaunchedEffect(Unit) {
            // 首帧完成后再排到 EDT 队尾，让初始布局/最大化产生的 resize 先处理完。
            firstStartupFrame.await()
            withContext(Dispatchers.IO) {
                if (requireReloadingLib) {
                    runCatching {
                        StartupTiming.measure("desktop.injectBuild") {
                            Builder.init(GameLibraries.`game-lib`, File(System.getProperty("user.dir"), "game-lib.jar"))
                        }

                        Builder.logger?.info("Apply config successfully. Now you can restart game to take effect. (已成功应用配置，请重启游戏以生效。)")
                        if (native) {
                            val processBuilder = ProcessBuilder(resolveLauncherExePath())
                            processBuilder.start()
                            exitProcess(0)
                        }
                    }.onFailure {
                        Builder.logger?.error(it.stackTraceToString())
                    }
                    diagnostics.close()
                } else {
                    try {
                        prepareDesktopLauncher { message = it }
                        withContext(Dispatchers.Main.immediate) { launcherInitialized = true }
                        val game = appKoin.get<Game>()
                        StartupTiming.measure("desktop.engine") { game.load { message = it } }
                        withContext(Dispatchers.Main.immediate) {
                            GameLoadedEvent().broadcastIn()
                            isLoading = false
                            StartupTiming.mark("desktop.menuReady")
                            launcherOverlay?.showMenu()
                            logger.info("[START] game initialization completed")
                        }
                    } catch (error: CancellationException) {
                        diagnostics.close()
                        releaseDesktopStartupCanvasResize()
                        throw error
                    } catch (error: Throwable) {
                        logger.error("[START] game initialization failed", error)
                        diagnostics.close()
                        releaseDesktopStartupCanvasResize()
                        withContext(Dispatchers.Main.immediate) { startupError = error }
                    }
                }
            }
        }

        Box(Modifier.fillMaxSize().background(Color.Black).drawWithContent {
            drawContent()
            if (requireReloadingLib) diagnostics.onFrameRendered(startupSettings.enableAnimations)
            if (firstFrameQueued.compareAndSet(false, true)) SwingUtilities.invokeLater {
                if (window.isShowing && startupPanel.isShowing) {
                    (gameCanvas.parent?.layout as? NativeCanvasCardLayout)?.let { layout ->
                        gameCanvas.parent.doLayout()
                        layout.deferCanvasResize = true
                    }
                    // 冻结前 setBounds 可能刚产生 resize，下一轮再发动引擎。
                    SwingUtilities.invokeLater { firstStartupFrame.complete(Unit) }
                } else {
                    firstFrameQueued.set(false)
                }
            }
        }) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = startupAlpha.value }) {
                val error = startupError
                if (error != null) {
                    DesktopStartupView(
                        if (launcherInitialized) readI18n("mod.startupFailed") else initialMessage,
                        prepared = launcherInitialized, error = error,
                        onFrameRendered = { diagnostics.onFrameRendered(false) },
                    ) {
                        if (launcherInitialized) appKoin.get<AppContext>().exit()
                        else exitProcess(1)
                    }
                } else if (requireReloadingLib) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                brush = Brush.verticalGradient(
                                    listOf(
                                        ColorCompose.Black,
                                        androidx.compose.ui.graphics.Color(52, 52, 52),
                                        androidx.compose.ui.graphics.Color(2, 48, 32),
                                        androidx.compose.ui.graphics.Color(52, 52, 52),
                                        ColorCompose.Black
                                    )
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        RWPPTheme(true) {
                            InjectConsole()
                        }
                    }
                } else {
                    DesktopStartupView(message, prepared = launcherInitialized,
                        onFrameRendered = { diagnostics.onFrameRendered(startupSettings.enableAnimations) })
                }
            }
        }
    }

    val menuContent: @Composable () -> Unit = {
        if (!isLoading && !menuInputReady) {
            DesktopMenuInputWarmup(
                message = initialMessage,
                inputComponent = { launcherOverlay?.contentComponent ?: panel },
                onFinished = { menuInputReady = true },
            )
        } else if (!isLoading) {
            val settings = koinInject<Settings>()
            val isPremium = true
            var backgroundImagePath by remember { mutableStateOf(settings.backgroundImagePath ?: "") }
            var backgroundImageEnabled by remember { mutableStateOf(settings.backgroundImageEnabled) }
            // 主题美术包的背景图优先于用户在设置中手选的背景
            val themeBackground = ArtThemeController.activeTheme?.backgroundFile?.absolutePath
            val effectiveBackgroundPath = if (backgroundImageEnabled) themeBackground ?: backgroundImagePath else ""
            val painter by produceState<androidx.compose.ui.graphics.painter.Painter?>(null, effectiveBackgroundPath) {
                value = null
                if (effectiveBackgroundPath.isNotBlank() && isPremium) {
                    value = withContext(Dispatchers.IO) {
                        runCatching { ImageIO.read(File(effectiveBackgroundPath))?.toPainter() }.getOrNull()
                    }
                }
            }
            val backgroundAvailable by DesktopMenuBackgroundEngine.available.collectAsState()
            SideEffect {
                menuBackgroundEnabled = useMenuOverlay && !isLoading && startupError == null && painter == null
                DesktopMenuBackgroundEngine.request(menuBackgroundEnabled && launcherOverlay?.isMenuVisible == true)
            }

            Box(
                modifier = Modifier.fillMaxSize().drawWithContent {
                    drawContent()
                    if (menuFrameQueued.compareAndSet(false, true)) SwingUtilities.invokeLater {
                        StartupTiming.mark("desktop.menuFirstFrame")
                        val startupHadFocus = startupOverlay?.contentComponent?.let {
                            SwingUtilities.getWindowAncestor(it)?.isFocused
                        } == true
                        startupOverlay?.dispose()
                        startupOverlayRef = null
                        (gameCanvas as? DesktopGameCanvas)?.startupInputEnabled = true
                        gameCanvas.isFocusable = true
                        if (startupHadFocus) launcherOverlay?.focusMenu()
                        diagnostics.close()
                    }
                }
                    // Windows 将 alpha=0 的原生窗口区域视为鼠标穿透；透明页边缘也应由菜单接收。
                    .background(Color.Black.copy(alpha = 1f / 255f)).composed {
                    if (painter == null && !backgroundAvailable) {
                        background(
                            brush = Brush.verticalGradient(
                                listOf(
                                    ColorCompose.Black,
                                    androidx.compose.ui.graphics.Color(52, 52, 52),
                                    androidx.compose.ui.graphics.Color(2, 48, 32),
                                    androidx.compose.ui.graphics.Color(52, 52, 52),
                                    ColorCompose.Black
                                )
                            )
                        )
                    } else {
                        this
                    }
                },
                contentAlignment = Alignment.Center
            ) {

                if (effectiveBackgroundPath.isNotBlank() && isPremium && painter != null) {
                    Image(
                        painter = requireNotNull(painter),
                        null,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }

                App(isPremium = isPremium) { path ->
                    backgroundImagePath = path
                    backgroundImageEnabled = settings.backgroundImageEnabled
                }

            }
        }
    }
    if (!useMenuOverlay) panel.setContent(menuContent)

    if (requireReloadingLib) {
        window.defaultCloseOperation = JFrame.EXIT_ON_CLOSE
    } else {
        window.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE)
    }
    window.background = java.awt.Color.BLACK
    window.rootPane.background = java.awt.Color.BLACK
    window.contentPane.background = java.awt.Color.BLACK
    // 全屏/窗口模式不再由启动时的 isUndecorated 决定（该属性在窗口可见后无法修改，只能重启进程），
    // 统一以带装饰窗口启动；需要全屏时由 FullscreenController 在窗口可见前应用无边框样式，
    // 运行时切换同样走该控制器，窗口句柄与游戏 OpenGL 上下文均不销毁。
    val initialWorkArea = DesktopWindowGeometry.workArea(window.graphicsConfiguration)
    val maximizeSupported = java.awt.Toolkit.getDefaultToolkit().isFrameStateSupported(java.awt.Frame.MAXIMIZED_BOTH)
    val initialNormalBounds = if (maximizeSupported) DesktopWindowGeometry.defaultNormalBounds(initialWorkArea) else Rectangle(initialWorkArea)
    window.minimumSize = DesktopWindowGeometry.minimumSize(initialWorkArea)
    window.isResizable = true
    // 先给出居中的还原尺寸，再请求最大化：原生窗口直接最大化显示，还原时也不会退回左上角 800x600。
    window.bounds = initialNormalBounds
    if (maximizeSupported) window.extendedState = JFrame.MAXIMIZED_BOTH
    val startFullscreen = !requireReloadingLib && appKoin.get<Settings>().isFullscreen
    FullscreenController.init(startFullscreen)
    if (startFullscreen && !FullscreenController.isWindowsPlatform) {
        // 非 Windows 平台保留原有无边框启动方式（其运行时切换走 AWT 全屏独占回退）
        window.isUndecorated = true
    }
    window.title = "RWJS"
    window.iconImage = ImageIO.read(ClassLoader.getSystemResource("composeResources/io.github.rwpp.rwpp_core.generated.resources/drawable/logo.png"))
    if (!requireReloadingLib) {
        window.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                logger.info("[WINDOW] main window close requested")
                val result = JOptionPane.showConfirmDialog(
                    window,
                    "Are you sure to exit RWJS? (确定要退出RWJS吗？)",
                    "提示",
                    JOptionPane.YES_NO_OPTION
                )
                if (result == JOptionPane.YES_OPTION) {
                    appKoin.get<AppContext>().exit()
                }
            }
            override fun windowIconified(e: WindowEvent?) {
                io.github.rwpp.app.LauncherVisibility.setVisible(false)
            }
            override fun windowDeiconified(e: WindowEvent?) {
                io.github.rwpp.app.LauncherVisibility.setVisible(displaySwitcher.currentMode.value == DisplayMode.Menu)
            }
            override fun windowClosed(e: WindowEvent?) {
                io.github.rwpp.app.LauncherVisibility.setVisible(false)
                logger.info("[WINDOW] main window disposed")
            }
        })
    }

    val canvas = DesktopGameCanvas()
    gameCanvas = canvas
    canvas.size = displaySize.size
    canvas.isVisible = useMenuOverlay
    canvas.background = java.awt.Color.BLACK
    // 加载期间由启动页接收输入；DesktopGameCanvas 也拦截 LWJGL 重置 focusable 后的请求。
    canvas.isFocusable = false

    val displayLayout = NativeCanvasCardLayout(canvas, ::getDPIScale)
    val displayHost = JPanel(displayLayout).apply {
        isOpaque = true
        background = java.awt.Color.BLACK
        if (!useMenuOverlay) add(panel, DisplayMode.Menu.cardName)
        add(canvas, DisplayMode.Game.cardName)
    }

    window.layout = BorderLayout()
    window.add(displayHost, BorderLayout.CENTER)

    if (useMenuOverlay) {
        launcherOverlay = DesktopLauncherOverlay(
            panel, displayHost, window, initiallyVisible = false,
            nativeContent = menuContent.takeUnless { startupSettings.renderingBackend.equals("Software", ignoreCase = true) },
            swingContent = menuContent,
        ) { visible ->
            DesktopMenuBackgroundEngine.request(menuBackgroundEnabled && visible)
        }
        launcherOverlayRef = launcherOverlay
    } else if (!requireReloadingLib) {
        logger.warn("[UI] Per-pixel translucent windows unavailable; using the static launcher background")
    }

    displaySwitcher = DisplaySwitcher(
        menuPanel = panel,
        gameCanvas = gameCanvas,
        displayHost = displayHost,
        displayLayout = displayLayout,
        window = window,
        launcherOverlay = launcherOverlay,
    )

    // 启动页使用普通不透明 Compose 窗口；核心就绪后才启用透明菜单及游戏背景。
    startupOverlay = DesktopLauncherOverlay(startupPanel, displayHost, window, opaque = true, initiallyVisible = false)
    startupOverlayRef = startupOverlay
    var geometryGate: InitialWindowGeometryGate? = null
    window.addWindowListener(object : WindowAdapter() {
        override fun windowClosed(e: WindowEvent?) {
            geometryGate?.cancel()
            diagnostics.close()
            startupOverlay?.dispose()
            startupOverlayRef = null
            launcherOverlayRef = null
        }
    })

    // Windows 下需要全屏启动时，先创建原生句柄再在窗口可见前应用无边框样式，避免闪现标题栏
    if (startFullscreen && FullscreenController.isWindowsPlatform) {
        window.pack()
        window.bounds = initialNormalBounds
        FullscreenController.enterFullscreenAtStartup(window)
    }
    window.isVisible = true
    StartupTiming.mark("desktop.windowVisible")
    val waitForMaximize = maximizeSupported &&
        !(startFullscreen && FullscreenController.isWindowsPlatform && FullscreenController.isFullscreen)
    geometryGate = InitialWindowGeometryGate(window, displayHost, isSettled = {
        !waitForMaximize || DesktopWindowGeometry.isMaximizedGeometry(window.size, initialWorkArea)
    }) { timedOut, elapsedMs ->
        if (!window.isDisplayable) return@InitialWindowGeometryGate
        if (timedOut) logger.warn("[UI] Initial window geometry not settled after {} ms (frame={}x{}); showing startup layer", elapsedMs, window.width, window.height)
        else logger.info("[UI] Initial window geometry settled in {} ms (frame={}x{})", elapsedMs, window.width, window.height)
        StartupTiming.mark("desktop.startupLayerShown")
        startupOverlay?.showMenu()
        SwingUtilities.invokeLater { refreshLauncherOverlay() }
    }.also { it.start() }

    focusRequester = FocusRequester()
    val panel2 = ComposePanel()
    panel2.isOpaque = false
    panel2.isFocusable = true
    panel2.size = Dimension(550, 540)
    panel2.setContent {
        val game = koinInject<Game>()
        RWPPTheme {
            BorderCard(
                modifier = Modifier
                    .fillMaxSize()
                    .onPreviewKeyEvent {
                        if (it.key == Key.Escape && it.type == KeyDown) {
                            closeSendMessageDialog()
                            true
                        } else false
                    },

                backgroundColor = Color(53, 57, 53),
                shape = RectangleShape
            ) {
                var chatMessage by remember { mutableStateOf("") }
                var allChatMessages by remember(chatMessages) {
                    mutableStateOf(TextFieldValue(chatMessages))
                }

                Box {
                    fun onExit() {
                        closeSendMessageDialog()
                    }

                    fun onSendMessage() {
                        if (chatMessage.isBlank()) return
                        if (isSendingTeamChat) {
                            game.gameRoom.sendChatMessage("-t $chatMessage")
                        } else {
                            game.gameRoom.sendChatMessageOrCommand(chatMessage)
                        }

                        chatMessage = ""
                        onExit()
                    }

                    GlobalEventChannel.filter(QuitGameEvent::class).onDispose {
                        subscribeAlways { onExit() }
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        Spacer(modifier = Modifier.height(48.dp))
                        TextField(
                            value = allChatMessages,
                            onValueChange = { allChatMessages = it },
                            readOnly = true,
                            textStyle = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.fillMaxWidth().weight(1f),
                            colors = RWTextFieldColors,
                            maxLines = 100
                        )
                        RWSingleOutlinedTextField(
                            label = if (isSendingTeamChat) readI18n("ingame.sendTeamMessage") else readI18n("ingame.sendMessage"),
                            value = chatMessage,
                            focusRequester = focusRequester,
                            modifier = Modifier.fillMaxWidth().padding(10.dp)
                                .onPreviewKeyEvent {
                                    if ((it.key == Key.Enter || it.key == Key.NumPadEnter) && it.type == KeyDown) {
                                        onSendMessage()
                                        true
                                    } else false
                                },
                            trailingIcon = {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowForward,
                                    null,
                                    modifier = Modifier.clickable {
                                        onSendMessage()
                                    }
                                )
                            },
                            onValueChange =
                            {
                                chatMessage = it
                            },
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center
                        ) {
                            RWTextButton(
                                readI18n("ingame.sendMessage"),
                                modifier = Modifier.padding(5.dp)
                            ) {
                                game.gameRoom.sendChatMessageOrCommand(chatMessage)
                                chatMessage = ""
                                onExit()
                            }

                            RWTextButton(
                                readI18n("ingame.sendTeamMessage"),
                                modifier = Modifier.padding(5.dp)
                            ) {
                                game.gameRoom.sendChatMessage("-t $chatMessage")
                                chatMessage = ""
                                onExit()
                            }
                        }
                    }

                    ExitButton { onExit() }
                }
            }
        }
    }

    sendMessageDialog = Dialog(window)
    sendMessageDialog.isUndecorated = true
    sendMessageDialog.isFocusable = true
    sendMessageDialog.isVisible = false
    sendMessageDialog.isAlwaysOnTop = true
    sendMessageDialog.size = Dimension(550, 540)
    sendMessageDialog.add(panel2)

    // F11 即时切换全屏/窗口（与设置页中的「沉浸式全屏」开关等价，并立即持久化配置）
    var fullscreenKeyDown = false
    val keyboardFocusManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    keyboardFocusManager.addPropertyChangeListener("focusedWindow") {
        SwingUtilities.invokeLater {
            var focused = keyboardFocusManager.focusedWindow
            while (focused != null && focused !== window) focused = focused.owner
            if (focused !== window) fullscreenKeyDown = false
        }
    }
    keyboardFocusManager.addKeyEventDispatcher { e ->
        if (!requireReloadingLib && e.keyCode == KeyEvent.VK_F11 && e.id == KeyEvent.KEY_RELEASED) {
            fullscreenKeyDown = false
            true
        } else if (!requireReloadingLib && e.keyCode == KeyEvent.VK_F11 && e.id == KeyEvent.KEY_PRESSED) {
            if (fullscreenKeyDown) return@addKeyEventDispatcher true
            fullscreenKeyDown = true
            val settings = appKoin.get<Settings>()
            settings.isFullscreen = !settings.isFullscreen
            FullscreenController.setFullscreen(settings.isFullscreen)
            Thread {
                runCatching { appKoin.get<ConfigIO>().saveAllConfig() }
            }.apply { isDaemon = true; name = "rwpp-config-save" }.start()
            true
        } else false
    }

    window.addComponentListener(object : ComponentAdapter() {
        override fun componentResized(e: ComponentEvent) {
            syncGameCanvasSizeToNative()
            resetSendDialogLocation()
        }

        override fun componentMoved(e: ComponentEvent) {
            // 跨显示器移动后 DPI 缩放可能变化，重新同步（尺寸未变时为空操作）
            syncGameCanvasSizeToNative()
            resetSendDialogLocation()
        }
    })
    window.addPropertyChangeListener("graphicsConfiguration") {
        SwingUtilities.invokeLater { syncGameCanvasSizeToNative() }
    }

    onInitInGameWidgetDialog()
}

fun onInitInGameWidgetDialog() = SwingUtilities.invokeLater {
    val panel = ComposePanel()
    panel.isOpaque = false
    panel.isFocusable = true
    panel.setContent {
        RWPPTheme {
            BorderCard(
                modifier = Modifier
                    .wrapContentSize(unbounded = true)
                    .onPreviewKeyEvent {
                        if (it.key == Key.Escape && it.type == KeyDown) {
                            inGameWidgetDialog.isVisible = false
                            true
                        } else {
                            false
                        }
                    }.onSizeChanged { size ->
                        SwingUtilities.invokeLater {
                            val scale = inGameWidgetDialog.graphicsConfiguration?.defaultTransform?.scaleX ?: getDPIScale()
                            val preferredSize = Dimension(
                                (size.width / scale).toInt().coerceAtLeast(1),
                                (size.height / scale).toInt().coerceAtLeast(1)
                            )
                            if (inGameWidgetDialog.preferredSize != preferredSize) {
                                inGameWidgetDialog.preferredSize = preferredSize
                                inGameWidgetDialog.pack()
                                resetInGameWidgetDialogLocation()
                            }
                        }
                    },
                backgroundColor = Color(53, 57, 53),
                shape = RectangleShape
            ) {
                key(inGameWidget) { inGameWidget?.Render() }
            }
        }
    }

    inGameWidgetDialog = Dialog(mainJFrame).apply {
        isUndecorated = true
        isFocusable = true
        isVisible = false
        isAlwaysOnTop = true
        add(panel)
    }

    mainJFrame.addComponentListener(object : java.awt.event.ComponentAdapter() {
        override fun componentMoved(e: java.awt.event.ComponentEvent) {
            resetInGameWidgetDialogLocation()
        }

        override fun componentResized(e: java.awt.event.ComponentEvent) {
            resetInGameWidgetDialogLocation()
        }
    })
}

fun resetInGameWidgetDialogLocation() {
    if (!::inGameWidgetDialog.isInitialized) return
    inGameWidgetDialog.setLocation(
        mainJFrame.x + mainJFrame.width / 2 - inGameWidgetDialog.width / 2,
        mainJFrame.y + mainJFrame.height / 2 - inGameWidgetDialog.height / 2
    )
}

fun showSendMessageDialog() {
    check(SwingUtilities.isEventDispatchThread())
    resetSendDialogLocation()
    sendMessageDialog.isVisible = true
    sendMessageDialog.requestFocus()
    SwingUtilities.invokeLater {
        if (sendMessageDialog.isVisible) focusRequester.requestFocus()
    }
}

private fun closeSendMessageDialog() {
    if (!SwingUtilities.isEventDispatchThread()) {
        SwingUtilities.invokeLater { closeSendMessageDialog() }
        return
    }
    sendMessageDialog.isVisible = false
    isSendingTeamChat = false
}

private fun resetSendDialogLocation() {
    val window = mainJFrame
    sendMessageDialog.setLocation(window.x + window.width / 2 - sendMessageDialog.width / 2, window.y + window.height / 2 - sendMessageDialog.height / 2)
}

fun getDPIScale(): Double {
    // 优先取主窗口实际所在显示器的配置（多显示器缩放比例可能不同），
    // 窗口未初始化时回退到默认显示设备
    val config = if (::mainJFrame.isInitialized) mainJFrame.graphicsConfiguration else null
        ?: GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration

    // 获取系统缩放倍数（Windows 的 % 缩放比例），通常 X/Y 缩放一致
    return config.defaultTransform.scaleX
}

/**
 * 将游戏 Canvas 的组件尺寸同步为物理像素尺寸（容器逻辑尺寸 × DPI 缩放）。
 *
 * LWJGL2 在 Display.setParent 模式下直接以 canvas 组件尺寸（AWT 逻辑像素）创建/缩放
 * 原生渲染子窗口。HiDPI（系统缩放 >100%）下逻辑像素小于物理像素，会导致全屏画面缩在
 * 屏幕左上角、其余区域黑屏，因此这里把 canvas 尺寸放大到物理像素进行抵消。
 *
 * NativeCanvasCardLayout 在布局时直接设置正确尺寸，此处仅在跨屏移动或全屏切换后
 * 使用当前显示器的缩放重做布局，避免先缩小、再由 resize 回调放大的反馈循环。
 */
fun syncGameCanvasSizeToNative() {
    if (!::gameCanvas.isInitialized || !::mainJFrame.isInitialized) return

    val parent = gameCanvas.parent ?: return
    (parent.layout as? NativeCanvasCardLayout)?.layoutContainer(parent)
}
