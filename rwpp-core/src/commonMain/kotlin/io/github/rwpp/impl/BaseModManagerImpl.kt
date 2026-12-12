/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.impl

import io.github.rwpp.event.broadcastIn
import io.github.rwpp.event.events.ReloadModEvent
import io.github.rwpp.event.events.ReloadModFinishedEvent
import io.github.rwpp.game.Game
import io.github.rwpp.game.GameStartSafety
import io.github.rwpp.game.mod.*
import io.github.rwpp.i18n.readI18n
import io.github.rwpp.logger
import io.github.rwpp.widget.clearProtectedModLoadHint
import io.github.rwpp.widget.refreshProtectedModLoadHint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** 所有重载共用一次事务。平台决定引擎在哪个线程、哪个 GL 上下文运行，不决定加载策略。 */
abstract class BaseModManagerImpl : ModManager {
    protected abstract val game: Game
    private val lock = Mutex()
    protected val isReloadingMods: Boolean get() = lock.isLocked

    protected enum class Mode(val stage: String, val notify: Boolean = false) {
        LOCAL("local-reload", true), ROOM("room-reload", true), VANILLA("room-reload"),
        SAVE("save-reload"), REREGISTER("reregister"),
    }

    protected data class Request(
        val mode: Mode,
        val selection: Map<String, Boolean>? = null,
        val forceImmediate: Boolean = false,
        val refreshArt: Boolean = false,
        val profile: ContentProfile? = null,
        val commitRecovery: Boolean = false,
    )

    final override suspend fun modReload(forceImmediate: Boolean, enabledByFileName: Map<String, Boolean>?) =
        execute(Request(Mode.LOCAL, enabledByFileName?.toMap(), forceImmediate))

    final override suspend fun applyModSelection(selection: Map<String, Boolean>) =
        execute(Request(Mode.LOCAL, selection.toMap(), commitRecovery = true))

    final override suspend fun reloadGameArt() = execute(Request(Mode.LOCAL, refreshArt = true))

    final override suspend fun applyContentProfile(profile: ContentProfile, refreshGameArt: Boolean) {
        val snapshot = when (profile) {
            is ContentProfile.Normal -> profile.copy(selection = profile.selection?.toMap())
            is ContentProfile.Expansion -> profile.copy(sources = profile.sources.toList())
        }
        val selection = when (snapshot) {
            is ContentProfile.Normal -> snapshot.selection
            is ContentProfile.Expansion -> withContext(Dispatchers.IO) {
                snapshot.sources.associate { it.file.canonicalPath to true }
            }
        }
        execute(Request(Mode.LOCAL, selection, refreshArt = refreshGameArt, profile = snapshot))
    }

    final override suspend fun modReloadKeepConnected(enabledByFileName: Map<String, Boolean>?) =
        execute(Request(Mode.ROOM, enabledByFileName?.toMap()))

    final override suspend fun modReloadKeepConnectedVanillaOnly() {
        // 已进入保连接重载时由原事务消费取消请求。选源/摘要还在运行时，等待其真正退出，
        // 防止取消任务因锁忙被丢弃，或在旧工作线程仍读模组时启动第二次解析。
        if (KeepConnectedReload.active) return
        val waiting = lock.isLocked
        lock.withLock {
            GameStartSafety.requireCanReload()
            if (waiting && KeepConnectedReload.didVanillaFallback && !KeepConnectedReload.abortToVanilla) return
            executeLocked(Request(Mode.VANILLA, emptyMap()))
        }
    }

    final override suspend fun modReregister() = execute(Request(Mode.REREGISTER))
    final override suspend fun modSaveChange(enabledByFileName: Map<String, Boolean>?) =
        execute(Request(Mode.SAVE, enabledByFileName?.toMap()))

    final override fun deleteModFile(file: File): Boolean {
        if (!lock.tryLock()) return false
        return try { deleteSource(file) } finally { lock.unlock() }
    }

    protected open fun deleteSource(file: File): Boolean = super.deleteModFile(file)

    final override suspend fun modUpdate() = exclusive { onGameThread(false, ::scanOnly) }

    final override fun getModByName(name: String): Mod? = getAllMods().firstOrNull { it.name == name }

    /** 下载和网络等待不持锁。激活工作副本至最终哈希核验期间，不能插入另一轮重载或删除。 */
    final override suspend fun reloadSyncedMods(
        descriptors: List<NetworkModDescriptor>, cache: NetworkModCache, phase: ModSyncPhase,
        onHashFailure: (Mod, Exception) -> Unit,
    ): Boolean = exclusive {
        val manifest = descriptors.toList()
        val selection = withContext(Dispatchers.IO) {
            val mods = getAllMods()
            modSyncSelection(mods, selectModSyncFiles(mods, manifest, cache, onHashFailure))
        }
        val room = phase == ModSyncPhase.IN_ROOM
        executeLocked(if (room) Request(Mode.ROOM, selection) else Request(Mode.LOCAL, selection, forceImmediate = true))
        if (room && KeepConnectedReload.didVanillaFallback) false else withContext(Dispatchers.IO) {
            isEnabledModSetExact(getAllMods(), manifest, cache, onHashFailure)
        }
    }

    private inline fun <T> exclusive(action: () -> T): T {
        check(lock.tryLock()) { "模组仍在重载，请等待完成" }
        try {
            GameStartSafety.requireCanReload()
            return action()
        } finally { lock.unlock() }
    }

    private suspend fun execute(request: Request) = exclusive { executeLocked(request) }

    private suspend fun executeLocked(request: Request) {
        check(!ContentProfiles.expansionActive || (request.mode != Mode.SAVE && !request.commitRecovery)) {
            "Leave the expansion game before changing ordinary Mods"
        }
        val token = beginSnapshot()
        game.invalidateModPlaytimeSnapshot()
        try {
            if (request.mode.notify) {
                ReloadModEvent().broadcastIn()
                showProtectedHint(request.selection)
            }
            when (request.mode) {
                Mode.ROOM, Mode.VANILLA -> runRoom(request)
                else -> runLocal(request)
            }
            GameStartSafety.requireCanReload()
            completeSnapshot(token)
        } finally {
            try {
                game.invalidateModPlaytimeSnapshot()
                if (request.mode.notify) ReloadModFinishedEvent().broadcastIn()
            } finally { if (request.mode.notify) clearProtectedModLoadHint() }
        }
    }

    protected open suspend fun showProtectedHint(selection: Map<String, Boolean>?) =
        refreshProtectedModLoadHint(getAllMods(), selection)

    protected fun requireArtSafe(request: Request) {
        if (request.refreshArt) {
            check(!game.gameRoom.isConnecting && !game.gameRoom.isStartGame && !game.gameRoom.isStartingGame) {
                readI18n("themes.gameArtSessionActive")
            }
        }
    }

    protected open suspend fun runLocal(request: Request) {
        onGameThread(request.forceImmediate) {
            loadOnEngineThread(request)
            if (request.mode == Mode.LOCAL) game.getAllMaps(true)
        }
    }

    protected fun loadOnEngineThread(request: Request) {
        requireArtSafe(request)
        ModLoadSafety.run(request.mode.stage) {
            // PC 联机中的旧 save 接口只保存开关，不解析、不清理正在用的资源。
            if (request.mode == Mode.SAVE && saveOnly()) {
                request.selection?.let { selection ->
                    ModReloadSelection.during(selection) {
                        getAllMods().forEach { it.isEnabled = ModReloadSelection.resolveForScan(listOf(it.path)) == true }
                    }
                }
                persistSelection()
                return@run
            }
            val plan = prepare(request)
            if (request.mode == Mode.LOCAL) {
                val preserve = request.profile == null && request.refreshArt && game.isGameCouldContinue()
                withLocalScene(request.refreshArt, preserve) { rebuildLocal(plan, request) }
            } else rebuildLocal(plan, request)
            sweep()
            finish(plan, request)
        }
    }

    /** 必须在改开关、清场、切换内容来源之前采样。只保留路径，不保留旧单位对象图。 */
    protected fun prepare(request: Request): ModReloadPlan {
        val switching = request.profile != null && (request.profile is ContentProfile.Expansion || ContentProfiles.expansionActive)
        val plan = ModReloadPlan(loadedModPaths(), enabledPaths(), request.selection, switching)
        request.profile?.let(ContentProfiles::stage)
        if (request.selection == null && request.mode != Mode.REREGISTER && request.profile == null) persistSelection()
        logResources(request, if (plan.unloadFirst) "begin-unload" else "begin")
        return plan
    }

    protected fun rebuildLocal(plan: ModReloadPlan, request: Request) {
        rebuild(plan, request) { unload, parse ->
            parse()
            if (unload) sweep()
        }
    }

    /** 一个 pass 内不挂起；ThreadLocal、引擎扫描、单位解析始终在同一线程。两次之间可交回主 GL 释放。 */
    private inline fun rebuild(
        plan: ModReloadPlan, request: Request,
        pass: (unload: Boolean, parse: () -> Unit) -> Unit,
    ) {
        if (plan.unloadFirst) {
            pass(true) {
                ModReloadSelection.during(emptyMap(), unload = true, parse = ::parseNativeUnits)
                check(loadedModPaths().isEmpty()) { "Custom units remained after the unload pass" }
                ModLoadSafety.checkpoint()
            }
            logResources(request, "unloaded")
        }
        if (request.mode == Mode.ROOM && KeepConnectedReload.abortToVanilla) throw ReloadAbortToVanilla()
        pass(false) { loadTarget(request) }
    }

    private fun loadTarget(request: Request) {
        val selection = request.selection
        ModReloadSelection.during(selection, parse = ::parseNativeUnits)
        ModLoadSafety.checkpoint()
        if (request.mode == Mode.ROOM && KeepConnectedReload.abortToVanilla) throw ReloadAbortToVanilla()
        if (selection != null) {
            requireModSelectionApplied(getAllMods(), selection)
            if (request.commitRecovery) ModLoadSafety.commitRecoverySelection()
            // 只提交最终扫描的选择，包含本次刚下载的来源；会话档案从不覆盖普通配置。
            if (!ModReloadSelection.suppressSelectionSave) persistSelection()
        }
    }

    private fun enabledPaths() = getAllMods().filter { it.isEnabled }.map { it.path }

    protected fun finish(plan: ModReloadPlan, request: Request) {
        val removed = try {
            releaseArchives(plan.retiredArchives(enabledPaths()))
        } catch (e: Exception) {
            logger.warn("[MODRELOAD] archive cleanup skipped: {}", e.message)
            0
        }
        logResources(request, "complete", removed)
    }

    private fun logResources(request: Request, phase: String, removed: Int = 0) {
        val counts = try { resourceCounts() } catch (_: Exception) { "counts=unavailable" }
        logger.info("[MODRELOAD] mode={} profile={} phase={} {} retiredZipHandles={}",
            request.mode, request.profile != null, phase, counts, removed)
    }

    /** 保连接不置引擎重载标志、不清场；一旦进入，必须完成目标或原版回落后才能交还单位表。 */
    private suspend fun runRoom(request: Request) = withContext(NonCancellable + Dispatchers.IO) {
        beginRoomGate()
        var watchdog: Thread? = null
        try {
            watchdog = startWatchdog()
            ModLoadSafety.runSuspending(request.mode.stage) {
                val plan = prepare(request)
                if (request.mode != Mode.VANILLA && !KeepConnectedReload.abortToVanilla) {
                    try {
                        rebuild(plan, request) { _, parse -> roomPass(parse) }
                    } catch (_: ReloadAbortToVanilla) {
                        KeepConnectedReload.requestAbortToVanilla()
                    }
                }
                if (request.mode == Mode.VANILLA || KeepConnectedReload.abortToVanilla) {
                    GameStartSafety.requireCanReload()
                    KeepConnectedReload.disarmAbortInject()
                    plan.includeAbortedSources(enabledPaths())
                    roomPass { loadTarget(Request(Mode.VANILLA, emptyMap())) }
                    KeepConnectedReload.markVanillaFallbackDone()
                }
                finish(plan, request)
            }
            game.refreshHandshakeChecksumCache()
        } finally {
            try {
                if (!GameStartSafety.requiresRestart && KeepConnectedReload.shouldRefreshMenuAfterAbort) {
                    try { game.refreshMenuAfterDisconnect() }
                    catch (e: Exception) { logger.warn("[MODSYNC] refresh menu after abort failed: {}", e.message) }
                }
            } finally {
                KeepConnectedReload.end()
                watchdog?.interrupt()
                watchdog?.join(2_000L)
            }
        }
    }

    private fun startWatchdog() = Thread({
        while (KeepConnectedReload.active && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(KeepConnectedReload.WATCHDOG_SLEEP_MS)
                if (KeepConnectedReload.isWatchdogDue()) pumpNetwork()
            } catch (_: InterruptedException) { break }
            catch (e: Exception) { logger.warn("[MODSYNC] net watchdog pump failed: {}", e.message) }
        }
    }, "rwpp-modsync-net-watchdog").apply { isDaemon = true; start() }

    protected open fun beginSnapshot(): Long = 0L
    protected open fun completeSnapshot(token: Long) = Unit
    protected open fun saveOnly(): Boolean = false
    protected open suspend fun beginRoomGate() = KeepConnectedReload.begin()
    protected open suspend fun roomPass(parse: () -> Unit) { parse(); sweep() }
    protected abstract suspend fun onGameThread(forceImmediate: Boolean, action: () -> Unit)
    protected abstract fun withLocalScene(refreshArt: Boolean, preserve: Boolean, rebuild: () -> Unit)
    protected abstract fun scanOnly()
    protected abstract fun parseNativeUnits()
    protected abstract fun persistSelection()
    protected abstract fun loadedModPaths(): Set<String>
    protected abstract fun sweep()
    protected abstract fun releaseArchives(retired: Set<File>): Int
    protected abstract fun resourceCounts(): String
    protected abstract fun pumpNetwork()
}
