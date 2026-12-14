/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl

import android.content.ServerContext
import android.graphics.Point
import androidx.compose.ui.graphics.ImageBitmap
import com.corrodinggames.librocket.scripts.ScriptContext
import com.corrodinggames.librocket.scripts.ScriptEngine
import com.corrodinggames.rts.game.units.`as` as EngineUnitType
import com.corrodinggames.rts.gameFramework.ac
import com.corrodinggames.rts.gameFramework.l
import com.corrodinggames.rts.gameFramework.n
import com.corrodinggames.rts.gameFramework.utility.ae
import com.corrodinggames.rts.java.Main
import com.corrodinggames.rts.java.audio.lwjgl.OpenALAudio
import com.corrodinggames.rts.java.b
import com.corrodinggames.rts.java.b.a
import com.corrodinggames.rts.java.u
import io.github.rwpp.appKoin
import io.github.rwpp.config.Settings
import io.github.rwpp.core.LoadingContext
import io.github.rwpp.core.ModSyncController
import io.github.rwpp.core.MatchStartController
import io.github.rwpp.core.StartupTiming
import io.github.rwpp.desktop.AbstractGame
import io.github.rwpp.desktop.DesktopEngineStartup
import io.github.rwpp.desktop.DesktopGameThreadDispatcher
import io.github.rwpp.desktop.desktopEngineLoaded
import io.github.rwpp.desktop.AbstractGameRoom
import io.github.rwpp.desktop.GameEngine
import io.github.rwpp.desktop.displaySize
import io.github.rwpp.desktop.gameCanvas
import io.github.rwpp.desktop.gameOver
import io.github.rwpp.desktop.isGaming
import io.github.rwpp.desktop.getDPIScale
import io.github.rwpp.desktop.GameSessionManager
import io.github.rwpp.desktop.DesktopReloadGlContext
import io.github.rwpp.desktop.GameStartMode
import io.github.rwpp.desktop.displaySwitcher
import io.github.rwpp.desktop.gameSessionManager
import io.github.rwpp.desktop.native
import io.github.rwpp.desktop.impl.inject.EffectLimitInject
import io.github.rwpp.desktop.singlePlayer
import io.github.rwpp.event.GlobalEventChannel
import io.github.rwpp.event.broadcastIn
import io.github.rwpp.event.events.StartGameEvent
import io.github.rwpp.game.Game
import io.github.rwpp.game.GameRoom
import io.github.rwpp.game.GameStartSafety
import io.github.rwpp.game.recoverableStartCause
import io.github.rwpp.game.base.Difficulty
import io.github.rwpp.game.map.GameMap
import io.github.rwpp.game.map.MapType
import io.github.rwpp.game.map.Mission
import io.github.rwpp.game.map.MissionType
import io.github.rwpp.game.map.Replay
import io.github.rwpp.game.map.scanReplayFiles
import io.github.rwpp.game.map.scanSavedGameFiles
import io.github.rwpp.game.map.browserCustomMapPaths
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.game.mod.ModLoadSafety
import io.github.rwpp.game.mod.ModManager
import io.github.rwpp.game.mod.ModPlaytimeSnapshotCache
import io.github.rwpp.game.mod.ModPlaytimeState
import io.github.rwpp.game.ui.GUI
import io.github.rwpp.game.units.UnitPreviewProvider
import io.github.rwpp.game.units.UnitType
import io.github.rwpp.game.world.World
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.logger
import io.github.rwpp.net.ConnectionFailureReason
import io.github.rwpp.net.ConnectionFailureStage
import io.github.rwpp.net.connectionFailure
import io.github.rwpp.ui.UI
import io.github.rwpp.utils.Reflect
import io.github.rwpp.widget.composeEngineLoadingMessage
import io.github.rwpp.widget.loadingMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Single
import org.lwjgl.input.Cursor
import org.lwjgl.opengl.Display
import org.newdawn.slick.Image
import org.newdawn.slick.opengl.ImageData
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

@Single(binds = [Game::class])
class GameImpl : AbstractGame(), UnitPreviewProvider {
    private var _missions: List<Mission>? = null
    private var _maps = mutableMapOf<MapType, List<GameMap>>()
    private var lastPlaytimeFrame: Int? = null
    private var lastPlaytimeGameTime: Int? = null
    private var lastPlaytimeMap: Any? = null
    private var playtimeGeneration = 0L
    private var lastPlaytimeState = ModPlaytimeState()
    private val playtimeSnapshot = ModPlaytimeSnapshotCache()
    private var lastPlaytimeRevision = -1L

    override fun invalidateModPlaytimeSnapshot() = playtimeSnapshot.invalidate()

    override fun getModPlaytimeState(): ModPlaytimeState = runCatching {
        if (KeepConnectedReload.active || io.github.rwpp.game.mod.ModLoadSafety.loading ||
            io.github.rwpp.game.GameStartSafety.requiresRestart) {
            return@runCatching lastPlaytimeState.copy(active = false, reliable = false)
        }
        val engine = GameEngine.B()
        val player = engine.bs ?: engine.bX.z
        // 原版 bG 是关卡已加载，bH 是菜单演示，bI 是加载中。显示模式另排除返回启动器/战役室。
        val hasMatch = isGaming && engine.bG && !engine.bH && !engine.bI &&
            !engine.cb.j() && player != null && player.r != -3
        if (!hasMatch) {
            lastPlaytimeFrame = null
            lastPlaytimeGameTime = null
            lastPlaytimeMap = null
            playtimeSnapshot.clear()
            return@runCatching ModPlaytimeState()
        }
        val frame = engine.bx
        val gameTime = engine.by
        val previousFrame = lastPlaytimeFrame
        val newMatch = previousFrame == null || frame < previousFrame || engine.bL !== lastPlaytimeMap
        val revision = playtimeSnapshot.revision
        if (newMatch || revision != lastPlaytimeRevision) playtimeGeneration++
        lastPlaytimeRevision = revision
        val advancing = !newMatch && frame > previousFrame!! &&
            lastPlaytimeGameTime?.let { gameTime != it } == true
        lastPlaytimeFrame = frame
        lastPlaytimeGameTime = gameTime
        lastPlaytimeMap = engine.bL
        // 不调用 a(false)：它会进入网络暂停检查并写标志/日志。只读状态并以帧推进兜底等待或卡顿。
        val active = advancing && !engine.bS.u && !engine.bp &&
            !engine.bX.aj && !engine.bX.ak &&
            !gameOver && !player.F && !player.G && !KeepConnectedReload.active
        val snapshot = playtimeSnapshot.get(playtimeGeneration) {
            val modIds = com.corrodinggames.rts.game.units.custom.l.d.toArray()
                .filterIsInstance<com.corrodinggames.rts.game.units.custom.l>()
                .mapNotNull { it.J?.a }.toMutableSet()
            // 地图模组可以没有单位；只补入当前实际加载地图的 MOD|hash 所属模组。
            engine.dl?.takeIf { "MOD|" in it }?.let { engine.bZ.h(it)?.a }?.let(modIds::add)
            // j() 只返回已注册、启用且无加载错误的模组，q() 是引擎成功扫描后的音乐轨道表。
            // 音乐可在原版单位对局生效，不依赖房主单位表；不能把尚未读入轨道的勾选项算进来。
            engine.bZ.j().toArray().filterIsInstance<com.corrodinggames.rts.gameFramework.i.b>()
                .filter { it.q().isNotEmpty() }.forEach { modIds.add(it.a) }
            // d 是本局生效定义（加入时由远端单位表 e 替换），J.a 对应 Mod.id；不能统计菜单勾选集合。
            appKoin.get<ModManager>().getAllMods().filter { it.id in modIds }
        }
        ModPlaytimeState(hasMatch = true, active = active, mods = snapshot.mods, generation = playtimeGeneration, sources = snapshot.sources)
    }.getOrElse {
        // 重载边界的未知采样不能假定退局；保留已知局身份并停计，避免重复 hash/局数。
        lastPlaytimeState.copy(active = false, reliable = false)
    }.also { lastPlaytimeState = it }
    override val gameRoom: GameRoom = object : AbstractGameRoom() {}

    override val gui: GUI
        get() = GameEngine.B().bS as GUI
    override val world: World = WorldImpl()

    override fun post(action: () -> Unit) {
        container.post(action)
    }

    override suspend fun loadUnitPreviews(units: List<UnitType>, maxSize: Int): List<ImageBitmap?> {
        if (maxSize <= 0 || !desktopEngineLoaded) return List(units.size) { null }
        val context = currentCoroutineContext()
        // 每批只排一次游戏线程。原型、共享帧矩形和 Slick 纹理均不离开主 GL 上下文。
        val frames = DesktopGameThreadDispatcher(::post, { Thread.currentThread() === gameThread }).run {
            units.map { unit ->
                if (!context.isActive || KeepConnectedReload.active || ModLoadSafety.loading ||
                    GameStartSafety.requiresRestart || isGaming || GameEngine.B().bI
                ) return@map null
                try {
                    captureDesktopUnitPreview(unit as? EngineUnitType ?: return@map null)
                } catch (error: Exception) {
                    logger.debug("Unable to read desktop unit preview", error)
                    null
                }
            }
        }
        return withContext(Dispatchers.Default) {
            frames.map { layers ->
                ensureActive()
                try {
                    layers?.unitThumbnail(maxSize)
                } catch (error: Exception) {
                    logger.debug("Unable to compose desktop unit preview", error)
                    null
                }
            }
        }
    }

    override suspend fun loadSavedGame(map: GameMap) {
        require(map.mapType == MapType.SavedGame)
        val attempt = checkNotNull(MatchStartController.request()) { "A game is already starting" }
        val dispatcher = DesktopGameThreadDispatcher(::post, { Thread.currentThread() === gameThread })
        var engineTouched = false
        try {
            MatchStartController.gate.describe(attempt, map.displayName())
            check(MatchStartController.gate.sending(attempt))
            check(MatchStartController.gate.beginLoading() === attempt)
            dispatcher.run {
                engineTouched = true
                GameStartSafety.requireCanReload()
                val engine = GameEngine.B()
                engine.bX.b("loading new save")
                engine.bv = false
                // 原版单人读档使用 false，并保留返回值；房间启动会忽略失败并沿用旧地图。
                check(engine.ca.c(map.mapName + map.getMapSuffix(), false)) { "Saved game loading failed" }
                check(engine.bL != null && engine.bL.W) { "Saved game map loading did not complete" }
                singlePlayer = true
                gameOver = false
                ScriptEngine.getInstance().root.resumeNonMenu()
            }
            withContext(Dispatchers.Main.immediate) {
                check(MatchStartController.gate.isCurrent(attempt)) { "Saved game loading was cancelled" }
                gameSessionManager.startGame(GameStartMode.SavedGame(map.mapName + map.getMapSuffix()))
                check(MatchStartController.gate.commit(attempt))
                StartGameEvent().broadcastIn()
            }
        } catch (error: Throwable) {
            val cause = recoverableStartCause(error)
            if (cause is OutOfMemoryError) GameStartSafety.markMemoryExhausted()
            withContext(NonCancellable) {
                if (engineTouched) {
                    runCatching {
                        dispatcher.run {
                            val engine = GameEngine.B()
                            engine.bG = false
                            engine.bH = false
                            engine.bI = false
                            engine.bX.aW = false
                            engine.bX.bd = false
                            engine.bX.bc = true
                        }
                        gameRoom.disconnectAndWait("Saved game loading failed")
                    }.exceptionOrNull()?.let(cause::addSuppressed)
                }
                withContext(Dispatchers.Main.immediate) {
                    displaySwitcher.switchTo(io.github.rwpp.desktop.DisplayMode.Menu)
                    MatchStartController.gate.reset()
                }
            }
            throw cause
        }
    }


    override fun startNewMissionGame(difficulty: Difficulty, mission: Mission) {
        gameSessionManager.startGame(GameStartMode.Mission(difficulty, mission))
    }

    override suspend fun load(context: LoadingContext): Unit = with(context) {
        val startup = DesktopEngineStartup()
        message(readI18n("startup.graphics"))
        gameThread = Thread({
            startup.runEngine {
                Display.setParent(gameCanvas)
                container.start()
            }
        }, "rwjs-game")
        gameThread.isDaemon = true

        Main::class.java.declaredConstructors[0].apply {
            isAccessible = true
            main = newInstance() as Main
        }

        container.post {
            val loadedSnapshotToken = io.github.rwpp.desktop.DesktopLoadedModSnapshot.beginLoad()
            io.github.rwpp.game.mod.ModLoadSafety.run("startup") {
            StartupTiming.measure("desktop.engine.sharedGlContext") {
                DesktopReloadGlContext.initialize(Display.getDrawable())
            }
            val nHelper = object : n() {
                val i = com.corrodinggames.rts.java.i(main)

                override fun a(p0: String, p1: Int) {
                    if (p0.startsWith("kicked", ignoreCase = true)) {
                        // 同步进房窗口内被踢（房主 1s 轮询尚未看到自己的 Presence）：静默重试，不弹窗不回退视图
                        if (ModSyncController.onKickedDuringSyncEntry(p0)) return
                        if (ModSyncController.shouldSuppressEngineKickUi()) return
                        UI.showConnectionFailure(connectionFailure(p0, ConnectionFailureStage.SERVER), true)
                    } else if (p0.startsWith("Missing", ignoreCase = true)) {
                        if (ModSyncController.shouldSuppressEngineKickUi()) return
                        UI.showConnectionFailure(connectionFailure(p0, ConnectionFailureStage.SERVER), true)
                    } else {
                        i.a(p0, p1)
                    }
                }

                override fun a(p0: String, p1: String) {
                    if (p0.startsWith("Briefing", ignoreCase = true) || p0.startsWith("Players", ignoreCase = true)) {
                        i.a(p0, p1)
                    } else if (ModSyncController.shouldSuppressEngineKickUi()) {
                        // bW.a() 期间的 Loading units/mods 对话框不当成踢人。
                        // 引擎可能拆成 title="Loading units" + message="123 (name)"，拼回弹窗同款格式。
                        loadingMessage = composeEngineLoadingMessage(p0, p1)
                    } else if (io.github.rwpp.core.MatchStartController.gate.busy) {
                        // 开局恢复统一提示并清理，不能先把加载中的房间当作被踢硬跳转。
                        logger.warn("[GAMESTART] engine message: {}: {}", p0, p1)
                    } else if (listOf(p0, p1).any {
                        it.startsWith("Kicked", ignoreCase = true) || it.startsWith("Missing", ignoreCase = true)
                    }) {
                        val bodyFailure = connectionFailure(p1, ConnectionFailureStage.SERVER)
                        val failure = when (p0) {
                            "Missing mods" -> bodyFailure.copy(reason = ConnectionFailureReason.MISSING_MODS)
                            "Missing units" -> bodyFailure.copy(reason = ConnectionFailureReason.MISSING_UNITS)
                            else -> if (bodyFailure.reason == ConnectionFailureReason.SERVER_REJECTED) {
                                connectionFailure("$p0: $p1", ConnectionFailureStage.SERVER)
                            } else {
                                bodyFailure
                            }
                        }
                        UI.showConnectionFailure(failure.copy(details = "$p0\n$p1"), true)
                    } else {
                        UI.showWarning("$p0: $p1", true)
                    }
                }

                override fun a(p0: String, p1: Boolean) {
                    message(p0)
                    loadingMessage = p0
                }

                override fun a(p0: Throwable?) {
                    p0?.let { throw it }
                }
            }

            //return@with
            //Display.create()

            // copy from Main.h
            // ignore noresources
            if (native) {
//                l.aH = true
//                com.corrodinggames.rts.java.c.b().b()
//                println("Early steam init")
//                com.corrodinggames.rts.gameFramework.o.a.a().b()
//                println("Early steam init done.")
            }

            l.aU = true
            l.bb = true
            l.aX = true
            l.aW = true
            l.bg = EClass::class.java
            message(readI18n("startup.audio"))
            val openALAudio = StartupTiming.measure("desktop.engine.audio") {
                OpenALAudio(20, 9, 512)
            }

            com.corrodinggames.rts.gameFramework.a.e.c = com.corrodinggames.rts.java.o(openALAudio);
            AMClass.a = com.corrodinggames.rts.java.l(openALAudio)
            com.corrodinggames.rts.gameFramework.j.n.d = com.corrodinggames.rts.java.k()
            ac.b = VClass()

            StartupTiming.measure("desktop.engine.platform") { main.g() }


            message(readI18n("startup.interface"))
            main.d = object : DClass() {
                //返回是否全屏，以便能处理边缘移动
                override fun f(): Boolean {
                    val B = GameEngine.B()
                    // 设置确认是否边缘移动
                    return B != null && appKoin.get<Settings>().isFullscreen && appKoin.get<Settings>().mouseMoveView
                }
            }
            val i = com.corrodinggames.rts.java.b.a()
            com.corrodinggames.librocket.a::class.java.getDeclaredField("a").apply {
                isAccessible = true
            }.set(null, i)
            Reflect.set(main, "i", i)
            i.f = main
            val p1 = AClass()
            Reflect.set(main, "p", p1)
            i.a(p1, main.d)
            val p = Reflect.get<com.corrodinggames.rts.java.d.a>(main, "p")!!
            p.debug = false
            StartupTiming.measure("desktop.engine.libRocketSetup") { p.setup() }
            StartupTiming.measure("desktop.engine.fonts") {
                p.loadFont("font/Delicious-Roman.otf");
                p.loadFont("font/Delicious-Italic.otf");
                p.loadFont("font/Delicious-Bold.otf");
                p.loadFont("font/Delicious-BoldItalic.otf");
                p.loadFont("font/Roboto-Regular.ttf");
                p.loadFont("font/Roboto-Bold.ttf");
                println("NotoSansCJKsc start");
                StartupTiming.measure("desktop.engine.cjkFonts") {
                    p.loadFont("font/NotoSansCJKsc-Regular.otf", "notoSans");
                    p.loadFont("font/DroidSansFallback.ttf", "fallback");
                }
                println("NotoSansCJKsc end");
            }
            StartupTiming.measure("desktop.engine.libRocketScripts") { i.c() }
            println("end libRocket setup");
            main.b("GuiEngine");
            GameEngine.dz = main.e;


            println("GameEngine")


            message(readI18n("startup.engine"))
            l.ck = Point(displaySize.width, displaySize.height)
            val serverContext = ServerContext()
            val a3 = StartupTiming.measure("desktop.engine.resources") { l.a(serverContext, nHelper) }

            with(main) {
                val i = Reflect.get<a>(this, "i")!!
                GameEngine.B().a(null, i.c, true);
                com.corrodinggames.rts.a.a.b()
                h = a3.bX
                a3.bQ.slick2dFullScreen = false
                a3.bQ.showZoomButton = false
                //a3.bQ.showUnitGroups = false
                j = game
                com.corrodinggames.rts.java.u::class.java.getDeclaredField("c").apply {
                    isAccessible = true
                    set(game, container)
                }
                //container.post {
                j.a(d)
                j.a(displaySize.width, displaySize.height)
                //}
                println("----- Game init finished -----")
                a3.bX.d = this
                a3.bX.y = "unset"
            }

            u::class.java.getDeclaredField("r").apply {
                isAccessible = true
                set(game, true)
            }

            u::class.java.getDeclaredField("b").apply {
                isAccessible = true
                set(game, main)
            }


            l.B().bQ.sendReports = false // why luke should know

            //此处忽略dpi来正确设置librocket的显示大小
            val root = ScriptEngine.getInstance().root
            val libRocket = ScriptContext::class.java.getDeclaredField("libRocket").run {
                isAccessible = true
                get(root)
            } as com.corrodinggames.librocket.b
            val scale = getDPIScale()
            libRocket.setDimensionsWrap((displaySize.width / scale).toInt(), (displaySize.height / scale).toInt())

            //Display.destroy()
            }
            io.github.rwpp.desktop.DesktopLoadedModSnapshot.completeLoad(loadedSnapshotToken, appKoin.get<ModManager>().getAllMods())
            startup.completeInitialization()
        }

        // Main 与初始化任务先准备好，再启动引擎，避免游戏线程抢先初始化。
        gameThread.start()
        try { startup.awaitInitialization() }
        catch (failure: Throwable) {
            io.github.rwpp.desktop.showDesktopResourceFailure(failure.message.orEmpty().take(240))
            throw failure
        }

        gameSessionManager = GameSessionManager(
            displaySwitcher = displaySwitcher,
            onStart = { mode ->
                when (mode) {
                    is GameStartMode.Mission -> {
                        GameEngine.B().bX.b("starting singleplayer")
                        gameOver = false
                        container.post {
                            val root = ScriptEngine.getInstance().root
                            val libRocket = ScriptContext::class.java.getDeclaredField("libRocket").run {
                                isAccessible = true
                                get(root)
                            } as com.corrodinggames.librocket.b
                            val guiEngine = ScriptContext::class.java.getDeclaredField("guiEngine").run {
                                isAccessible = true
                                get(root)
                            } as a
                            val game = l.B()
                            game.bQ.aiDifficulty = mode.difficulty.ordinal - 2

                            guiEngine.b(true)
                            guiEngine.c(false)
                            val met = IClass::class.java.getDeclaredMethod("a", String::class.java, Boolean::class.java, Int::class.java, Int::class.java, Boolean::class.java, Boolean::class.java)
                            met.invoke(null, "maps/${mode.mission.type.pathName()}/${(mode.mission.mapName + mode.mission.getMapSuffix())}", false, 0, 0, true, false)

                            guiEngine.f()
                            libRocket.closeActiveDocument()
                            libRocket.clearHistory()
                        }
                    }
                    is GameStartMode.Skirmish, is GameStartMode.Multiplayer, is GameStartMode.SavedGame -> { }
                    is GameStartMode.Replay -> {
                        gameOver = false
                        container.post {
                            runCatching {
                                ScriptEngine.getInstance().root.loadReplay(mode.replay.name)
                            }.onFailure { e ->
                                logger.error("Failed to load replay {}", mode.replay.name, e)
                                UI.showWarning(readI18n("replays.loadFailed"))
                            }
                        }
                    }
                    is GameStartMode.Continue -> {
                        gameOver = false
                        container.post {
                            ScriptEngine.getInstance().root.resumeNonMenu()
                        }
                    }
                }
            },
            onReturnToMenu = {
                gameOver = false
                io.github.rwpp.core.MatchStartController.gate.reset()
            }
        )

        desktopEngineLoaded = true
    }

    override fun getAllMissions(): List<Mission> {
        if(_missions != null) return _missions!!
        val missions = mutableListOf<Mission>()

        getAllMissionTypes().forEach { type ->
            File("assets/maps/${type.pathName()}")
                .walk()
                .filter { it.name.endsWith(".tmx") }
                .forEachIndexed { i, f ->
                    missions.add(object : Mission {
                        override val id: Int = i
                        override val name: String =
                            if(type == MissionType.Normal)
                                f.name.split("__-__")[1].removeSuffix(".tmx")
                            else f.name.removeSuffix(".tmx")
                        override val type: MissionType
                            get() = type
                        override val mapName: String
                            get() = f.nameWithoutExtension
                        private val _displayName = ScriptEngine.getInstance().root.convertMapName(name)
                        override fun displayName(): String = _displayName
                        override val mapType: MapType
                            get() = MapType.SkirmishMap

                        override fun openImageInputStream(): InputStream? {
                            return File(f.parent!! + "/" + f.name.removeSuffix(".tmx") + "_map.png").inputStream()
                        }

                        override fun openInputStream(): InputStream {
                            throw RuntimeException("not supported")
                        }
                    })
                }
        }


        return missions.toList().also { _missions = it }
    }

    @Suppress("UNCHECKED_CAST")
    override fun getAllMaps(flush: Boolean): List<GameMap> {
        if(_maps.isEmpty() || flush) {
            val B = GameEngine.B()
            val levelDirs = com.corrodinggames.rts.gameFramework.e.a.a("/SD/rusted_warfare_maps", true)
            val mapFolders = mapOf(
                MapType.SkirmishMap to File("assets/maps/skirmish"),
                MapType.CustomMap to browserCustomMapPaths(B.bZ.a(levelDirs, "/SD/rusted_warfare_maps")),
            )
            for((type, folder) in mapFolders) {
                val maps = mutableListOf<GameMap>()
                if (folder is File) {
                    folder
                        .walk()
                        .filter { it.name.endsWith(".tmx") || it.name.endsWith(".rwsave") }
                        .forEachIndexed { i, f ->
                            maps.add(object : GameMap {
                                override val id: Int = i
                                override val mapName: String
                                    get() = f.nameWithoutExtension
                                override val mapType: MapType
                                    get() = type

                                override fun openImageInputStream(): InputStream? {
                                    return if(mapType != MapType.SavedGame)
                                        File(f.parent!! + "/" + f.name.removeSuffix(".tmx") + "_map.png").inputStream()
                                    else null
                                }

                                override fun openInputStream(): InputStream {
                                    return f.inputStream()
                                }
                            })
                        }
                } else if (folder is Array<*>) {
                    folder as Array<String>
                    folder.forEachIndexed { i, name ->
                        maps.add(object : GameMap {
                            override val id: Int = i
                            override val mapName: String
                                get() = name.removeSuffix(".tmx").removeSuffix(".rwsave")
                            override val mapType: MapType
                                get() = type
                            private val _displayName = ScriptEngine.getInstance().root.convertMapName(name)

                            override fun openImageInputStream(): InputStream? {
                                return com.corrodinggames.rts.game.b.b.b("/SD/rusted_warfare_maps/${name.replace(".tmx","_map.png")}")
                            }

                            override fun openInputStream(): InputStream {
                                return com.corrodinggames.rts.game.b.b.b("/SD/rusted_warfare_maps/$name")
                            }

                            override fun displayName(): String {
                                return _displayName
                            }
                        })
                    }
                }

                _maps[type] = maps.toList()
            }
        }

        // 存档在局内由引擎直接写入；不能沿用启动时的地图缓存。
        _maps[MapType.SavedGame] = readSavedGames()
        return buildList { _maps.values.forEach(::addAll) }
    }

    override fun getAllMapsByMapType(mapType: MapType): List<GameMap> {
        if (mapType == MapType.SavedGame) return readSavedGames()
        if(_maps.isEmpty()) getAllMaps()
        return _maps[mapType]!!
    }

    private fun readSavedGames(): List<GameMap> =
        scanSavedGameFiles().mapIndexed { index, save -> save.toGameMap(index) }

    override fun getMissionsByType(type: MissionType): List<Mission> =
        getAllMissions().filter { it.type == type }



    override fun getAllReplays(): List<Replay> {
        return runCatching {
            scanReplayFiles().mapIndexed { i, file -> file.toReplay(i) }
        }.onFailure { e ->
            logger.warn("Failed to list replays", e)
        }.getOrDefault(emptyList())
    }

    override fun watchReplay(replay: Replay) {
        // 回放加载在 startGame 内部的 container.post 中异步执行，
        // 失败提示由那里的 runCatching 负责；此处同步调用基本不会抛异常，无需再包一层。
        gameSessionManager.startGame(GameStartMode.Replay(replay))
    }

    override fun setEffectLimitForAllEffects(limit: Int) {
        val effectEngine = GameEngine.B().bR
        effectEngine.apply {
            b = limit
            c = limit
            d = limit
            e = limit
        }
        EffectLimitInject.configure(limit)
    }

    override fun isGameCouldContinue(): Boolean {
        return kotlin.runCatching { ScriptEngine.getInstance().root.canResume() }.getOrDefault(false)
    }

    override fun continueGame() {
        gameSessionManager.startGame(GameStartMode.Continue)
    }

    private fun loadInputStream(path: String): InputStream? {
        val fileInputStream: InputStream?
        val a2 = ae.a(path)
        if (a2 != null) {
            fileInputStream = a2.b(path, true)
            if (fileInputStream == null) {
                println("Failed to open zipped file: $path")
                return null
            }
        } else {
            try {
                fileInputStream = FileInputStream("mods/maps/$path")
            } catch (e: IOException) {
                logger.error(e.stackTraceToString())
                return null
            }
        }

        return fileInputStream
    }


    internal companion object {
        internal lateinit var main: Main
        internal lateinit var gameThread: Thread
        val game = RwInternalGameImpl(Main.c)
        internal val container by lazy { RWPPContainer() }
    }

    class RWPPContainer : b(game, displaySize.width, displaySize.height, false) {
        private val channel = Channel<() -> Unit>(Channel.UNLIMITED)
        private var frameNumber = 0L
        private var lastFrameLogTime = 0L

        protected override fun setup() {
            // 包含 Display.create、Slick 系统与输入设备初始化；不覆盖后续引擎资源加载。
            try {
                StartupTiming.measure("desktop.engine.containerSetup") { super.setup() }
            } finally {
                io.github.rwpp.desktop.releaseDesktopStartupCanvasResize()
            }
        }

        /**
         * try to post an action to the game thread (running in Opengl context)
         */
        fun post(action: () -> Unit) {
            channel.trySend(action)
        }

        /**
         * post an action. It will return until the action was finished
         */
        suspend fun waitPost(action: () -> Unit) {
            val ec = Channel<Unit>(1)
            channel.send {
                action()
                ec.trySend(Unit)
            }
            ec.receive()
        }

        override fun setMouseCursor(cursor: Cursor?, hotSpotX: Int, hotSpotY: Int) {
            runCatching { super.setMouseCursor(cursor, hotSpotX, hotSpotY) }
        }

        override fun setMouseCursor(data: ImageData?, hotSpotX: Int, hotSpotY: Int) {
            runCatching { super.setMouseCursor(data, hotSpotX, hotSpotY) }
        }

        override fun setMouseCursor(image: Image?, hotSpotX: Int, hotSpotY: Int) {
            runCatching { super.setMouseCursor(image, hotSpotX, hotSpotY) }
        }

        override fun setMouseCursor(ref: String?, hotSpotX: Int, hotSpotY: Int) {
            runCatching { super.setMouseCursor(ref, hotSpotX, hotSpotY) }
        }

        override fun updateAndRender(p0: Int) {
            frameNumber++
            val now = System.currentTimeMillis()
            val logFrame = frameNumber <= 10 || now - lastFrameLogTime >= 60_000L
            if (logFrame) {
                val elapsed = now - lastFrameLogTime
                lastFrameLogTime = now
                logger.info("[GameLoop] frame #{} delta={}ms channelPending={} (thread={})",
                    frameNumber, elapsed, !channel.isEmpty, Thread.currentThread().name)
            }

            val f = channel.tryReceive()
            f.getOrNull()?.invoke()

            super.updateAndRender(p0)
        }
    }
}
