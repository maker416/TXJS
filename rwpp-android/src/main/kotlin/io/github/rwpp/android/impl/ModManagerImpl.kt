/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.android.impl

import com.corrodinggames.rts.game.units.custom.ag as UnitLoader
import com.corrodinggames.rts.game.units.custom.l as UnitDefinition
import com.corrodinggames.rts.gameFramework.e.a
import io.github.rwpp.android.MainActivity
import io.github.rwpp.android.NetworkOnlyPump
import io.github.rwpp.game.Game
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.game.mod.Mod
import io.github.rwpp.game.mod.ModLoadSafety
import io.github.rwpp.game.mod.ModManager
import io.github.rwpp.game.mod.ModSettingsSnapshot
import io.github.rwpp.game.mod.ProtectedRwmodCandidate
import io.github.rwpp.impl.BaseModManagerImpl
import io.github.rwpp.internalModDir
import io.github.rwpp.io.calculateSize
import io.github.rwpp.io.zipFolderTo
import io.github.rwpp.io.zipFolderToByte
import io.github.rwpp.widget.protectedModLoadHintNames
import io.github.rwpp.widget.setProtectedModLoadHint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Single
import org.koin.core.component.get
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Single(binds = [ModManager::class])
class ModManagerImpl : BaseModManagerImpl() {
    override val game: Game = get()

    private companion object {
        const val GAME_POST_START_TIMEOUT_MS = 5000L
    }

    override fun captureModSettings(): ModSettingsSnapshot = GameEngine.t().bN.let {
        ModSettingsSnapshot(it.modSettings, it.modSettingsVersion, it.lastModCount)
    }

    override suspend fun restoreModSettings(snapshot: ModSettingsSnapshot) {
        withContext(Dispatchers.Main.immediate) {
            GameEngine.t().bN.apply {
                modSettings = snapshot.modSettings
                modSettingsVersion = snapshot.version
                lastModCount = snapshot.lastModCount
                check(save()) { "Cannot persist ordinary Mod settings" }
            }
        }
    }

    override suspend fun showProtectedHint(selection: Map<String, Boolean>?) {
        val candidates = withContext(Dispatchers.Main.immediate) {
            getAllMods().map { mod ->
                ProtectedRwmodCandidate(mod.path, mod.name, mod.isEnabled)
            }
        }
        val names = withContext(Dispatchers.IO) {
            protectedModLoadHintNames(candidates, selection)
        }
        withContext(Dispatchers.Main.immediate) {
            setProtectedModLoadHint(names)
        }
    }

    override suspend fun runLocal(request: Request) {
        if (request.profile == null) {
            onGameThread(request.forceImmediate) { loadOnEngineThread(request) }
            if (request.mode == Mode.LOCAL) game.getAllMaps(true)
            return
        }
        // 网游切换：View 清场和重建必须在 Main；重解析只在 IO 持有引擎锁时执行。
        withContext(Dispatchers.Main.immediate + NonCancellable) {
            requireArtSafe(request)
            MainActivity.beginContentProfileReload()
            try {
                withContext(Dispatchers.IO) {
                    ModLoadSafety.runSuspending(request.mode.stage) {
                        val t = GameEngine.t()
                        val plan = prepare(request)
                        try {
                            withContext(Dispatchers.Main.immediate) {
                                t.bo = true
                                t.f()
                            }
                            synchronized(t.ai) {
                                if (request.refreshArt) refreshNativeArt()
                                rebuildLocal(plan, request)
                            }
                        } finally {
                            withContext(Dispatchers.Main.immediate) { t.bo = false }
                        }
                        withContext(Dispatchers.Main.immediate) { t.q() }
                        sweep()
                        finish(plan, request)
                    }
                }
            } finally { MainActivity.finishContentProfileReload() }
            game.getAllMaps(true)
        }
    }

    override fun withLocalScene(refreshArt: Boolean, preserve: Boolean, rebuild: () -> Unit) {
        val t = GameEngine.t()
        t.bo = true
        try {
            if (!preserve) t.f()
            if (refreshArt) synchronized(t.ai) {
                refreshNativeArt()
                rebuild()
            } else rebuild()
        } finally { t.bo = false }
        if (!preserve) t.q()
    }

    private fun refreshNativeArt() {
        // GL 上传线程可能还在读 Bitmap，不能主动 recycle。
        UnitLoader.g.clear()
        com.corrodinggames.rts.game.units.ce.bp()
    }

    override fun pumpNetwork() = NetworkOnlyPump.duringReload(KeepConnectedReload.WATCHDOG_DELTA, watchdog = true)
    override fun scanOnly() { GameEngine.t().bW.k() }
    override fun parseNativeUnits() { GameEngine.t().bW.a(false, false) }
    override fun persistSelection() {
        val t = GameEngine.t()
        t.bW.d()
        t.bN.save()
    }

    override fun loadedModPaths(): Set<String> = synchronized(UnitDefinition.c) {
        UnitDefinition.c.mapNotNullTo(mutableSetOf()) { (it as? UnitDefinition)?.J }
    }.mapTo(mutableSetOf()) { it.e() }

    override fun sweep() = AndroidModResourceCache.sweep()
    override fun releaseArchives(retired: Set<File>) = AndroidModSourceCache.instance.releaseRetired(retired)
    override fun resourceCounts() = "units=${UnitDefinition.c.size} images=${UnitLoader.g.size} " +
        "sounds=${UnitLoader.h.size} zip=${AndroidModSourceCache.instance.archiveCount}"

    override suspend fun onGameThread(forceImmediate: Boolean, action: () -> Unit) {
        if (forceImmediate) action() else runOnGameThread(action)
    }

    private suspend fun runOnGameThread(action: () -> Unit) {
        val claimed = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        game.post {
            if (claimed.compareAndSet(false, true)) {
                started.countDown()
                try { action() } catch (error: Throwable) { failure.set(error) }
                finally { done.countDown() }
            }
        }
        try {
            val consumed = withContext(Dispatchers.IO) { started.await(GAME_POST_START_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            if (!consumed && claimed.compareAndSet(false, true)) {
                // Android's existing offline fallback; never used by the room reload path.
                try { action() } catch (error: Throwable) { failure.set(error) }
                finally { done.countDown() }
            }
            withContext(Dispatchers.IO) { done.await() }
            failure.get()?.let { throw it }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            // Cancel an unstarted task; once started, do not unlock the reload until parsing actually stops.
            if (!claimed.compareAndSet(false, true)) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { done.await() }
            }
            throw cancel
        }
    }

    @Suppress("unchecked_cast")
    override fun getAllMods(): List<Mod> {
        val mods = GameEngine.t().bW.e as ArrayList<com.corrodinggames.rts.gameFramework.i.b>

        return buildList {
            mods.forEach {
                add(object : Mod {
                    override val id: Int
                        get() = it.a
                    override val name: String
                        get() = it.q ?: ""
                    override val description: String
                        get() = it.s ?: ""
                    override val minVersion: String
                        get() = it.t ?: ""
                    override val errorMessage: String?
                        get() = it.P
                    override var isEnabled: Boolean
                        get() = !it.f
                        set(value) { it.f = !value }
                    override val path: String
                        // APK assets 没有 File 实体，选择身份须保留引擎路径以匹配扫描注入。
                        get() = if (it.x) it.e() else modFile().path
                    // 删除仅认引擎选中的存储来源，避免回退到另一个目录里的同名文件。
                    override val deletionPath: String get() = it.e()

                    override fun tryDelete(): Boolean {
                        return !it.x && deleteModFile(File(deletionPath))
                    }

                    override fun getRamUsed(): String {
                        return it.k()
                    }

                    override fun getSize(): Long {
                        return kotlin.runCatching {
                            modFile().calculateSize()
                        }.getOrNull() ?: 0L
                    }

                    override fun writePayloadTo(output: java.io.OutputStream) {
                        val file = modFile()
                        if (file.isDirectory) file.zipFolderTo(output)
                        else file.inputStream().use { it.copyTo(output, 64 * 1024) }
                    }

                    override fun getBytes(): ByteArray {
                        val file = modFile()
                        return if(file.isDirectory)
                            file.zipFolderToByte()
                        else file.readBytes()
                    }

                    private fun modFile(): File {
                        // it.e() 经 FileLoader 解析后的路径：combined 后端模式下，
                        // 内部目录模组会解析成 /Android/data/<pkg>/files/units/xxx.rwmod，
                        // 外部目录模组会解析成 /sdcard/rustedWarfare/units/xxx.rwmod。
                        // 直接 File(it.e()) 在两种情况下都能拿到真实绝对路径。
                        val sourceFile = File(it.e())
                        if (sourceFile.exists()) return sourceFile

                        // 回退 1：按外部公共目录解析（兼容旧逻辑）。
                        // a.q() 剥离 [INTERNAL-PATH]/[EXTERNAL-PATH] tag，removePrefix("/SD/") 转成相对路径。
                        val externalRel = a.q(it.g()).removePrefix("/SD/")
                        val externalFile = File("/storage/emulated/0/", externalRel)
                        if (externalFile.exists()) return externalFile

                        // 回退 2：按应用私有目录解析（网络同步模组）。
                        // externalRel 形如 "rustedWarfare/units/xxx.network.rwmod" 或 "units/xxx.rwmod"，
                        // 取末尾 units/ 之后的部分拼到 internalModDir。
                        val fileName = externalRel.substringAfter("units/", externalRel)
                        val internalFile = File(internalModDir, fileName)
                        if (internalFile.exists()) return internalFile

                        // 都找不到时返回外部路径，保持与原行为一致（让上层 getSize/getBytes 自然失败）
                        return externalFile
                    }
                })
            }
        }
    }
}
