/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl

import com.corrodinggames.rts.game.units.custom.ag as UnitLoader
import com.corrodinggames.rts.game.units.custom.l as UnitDefinition
import com.corrodinggames.rts.gameFramework.i.b
import io.github.rwpp.desktop.DesktopGameThreadDispatcher
import io.github.rwpp.desktop.DesktopLoadedModSnapshot
import io.github.rwpp.desktop.DesktopReloadGlContext
import io.github.rwpp.desktop.GameEngine
import io.github.rwpp.desktop.IAClass
import io.github.rwpp.game.Game
import io.github.rwpp.game.mod.KeepConnectedReload
import io.github.rwpp.game.mod.Mod
import io.github.rwpp.game.mod.ModManager
import io.github.rwpp.game.mod.ModSettingsSnapshot
import io.github.rwpp.game.mod.NetworkModCache
import io.github.rwpp.game.mod.NetworkModDescriptor
import io.github.rwpp.game.mod.deleteInstalledModFile
import io.github.rwpp.impl.BaseModManagerImpl
import io.github.rwpp.io.calculateSize
import io.github.rwpp.io.zipFolderTo
import io.github.rwpp.io.zipFolderToByte
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Single
import org.koin.core.component.get
import java.io.File

@Single(binds = [ModManager::class])
class ModManagerImpl : BaseModManagerImpl() {
    override val game: Game = get()

    override fun deleteSource(file: File): Boolean =
        deleteInstalledModFile(file, get(), DesktopModSourceCache.instance::deleteWithArchiveReleased)

    private val gameThreadDispatcher by lazy {
        DesktopGameThreadDispatcher(game::post, DesktopReloadGlContext::isOwnerThread)
    }

    override suspend fun isLoadedModSetExact(
        descriptors: List<NetworkModDescriptor>, cache: NetworkModCache,
    ): Boolean = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        !isReloadingMods && DesktopLoadedModSnapshot.isExact(getAllMods(), descriptors, cache, context::ensureActive)
    }

    override fun captureModSettings(): ModSettingsSnapshot = GameEngine.B().bQ.let {
        ModSettingsSnapshot(it.modSettings, it.modSettingsVersion, it.lastModCount)
    }

    override suspend fun restoreModSettings(snapshot: ModSettingsSnapshot) {
        gameThreadDispatcher.run {
            GameEngine.B().bQ.apply {
                modSettings = snapshot.modSettings
                modSettingsVersion = snapshot.version
                lastModCount = snapshot.lastModCount
                check(save()) { "Cannot persist ordinary Mod settings" }
            }
        }
    }

    override fun beginSnapshot() = DesktopLoadedModSnapshot.beginLoad()
    override fun completeSnapshot(token: Long) = DesktopLoadedModSnapshot.completeLoad(token, getAllMods())

    override suspend fun onGameThread(forceImmediate: Boolean, action: () -> Unit) {
        // 即使 Direct 指定 forceImmediate，也绝不在无 GL 的等待线程解析。
        gameThreadDispatcher.run {
            DesktopReloadGlContext.requireOwnerContext()
            action()
        }
    }

    override fun withLocalScene(refreshArt: Boolean, preserve: Boolean, rebuild: () -> Unit) {
        val engine = GameEngine.B()
        try {
            engine.br = true
            if (!preserve) engine.e()
            if (refreshArt) {
                // 暂停地图可能仍引用旧图，不主动销毁；已清场切换则在成功后归还 GL 资源。
                if (preserve || !DesktopModResourceCache.available) UnitLoader.g.clear()
                else DesktopModResourceCache.invalidateImages()
                com.corrodinggames.rts.game.units.am.bH()
            }
            rebuild()
            if (!preserve) engine.x()
        } finally { engine.br = false }
    }

    override suspend fun beginRoomGate() = gameThreadDispatcher.run { KeepConnectedReload.begin() }

    override suspend fun roomPass(parse: () -> Unit) {
        // 两阶段时先归还主 GL 释放旧资源，之后再绑定共享上下文。整个过程网络闸门不落下。
        var detached: io.github.rwpp.game.mod.DetachedModResources<
            com.corrodinggames.rts.gameFramework.m.e, com.corrodinggames.rts.gameFramework.a.i>? = null
        try {
            DesktopReloadGlContext.withSharedContext {
                parse()
                detached = DesktopModResourceCache.detach()
            }
        } finally {
            gameThreadDispatcher.run {
                try { if (detached != null) DesktopModResourceCache.release(detached) }
                finally { DesktopReloadGlContext.resetOwnerTextureBinding() }
            }
        }
    }

    override fun pumpNetwork() {
        GameEngine.B().bX.a(KeepConnectedReload.WATCHDOG_DELTA)
        KeepConnectedReload.markGameTick()
    }

    override fun saveOnly() = GameEngine.B().bX.B
    override fun scanOnly() { GameEngine.B().bZ.k() }
    override fun parseNativeUnits() { GameEngine.B().bZ.a(false, false) }
    override fun persistSelection() {
        val engine = GameEngine.B()
        engine.bZ.e()
        engine.bQ.save()
    }

    override fun loadedModPaths(): Set<String> = synchronized(UnitDefinition.c) {
        UnitDefinition.c.mapNotNullTo(mutableSetOf()) { (it as? UnitDefinition)?.J }
    }.mapTo(mutableSetOf()) { it.h() }

    override fun sweep() = DesktopModResourceCache.sweep()
    override fun releaseArchives(retired: Set<File>) = DesktopModSourceCache.instance.releaseRetired(retired)
    override fun resourceCounts() = "units=${UnitDefinition.c.size} images=${UnitLoader.g.size} " +
        "sounds=${UnitLoader.h.size} zip=${DesktopModSourceCache.instance.archiveCount}"

    @Suppress("unchecked_cast")
    override fun getAllMods(): List<Mod> {
        val mods = IAClass::class.java.getDeclaredField("e").run {
            isAccessible = true
            get(GameEngine.B().bZ)
        } as ArrayList<b>

        return buildList {
            mods.forEach {
                add(object : Mod {
                    override val id: Int
                        get() = it.a
                    override val name: String
                        get() = it.s ?: ""
                    override val description: String
                        get() = it.u ?: ""
                    override val minVersion: String
                        get() = it.v ?: ""
                    override val errorMessage: String?
                        get() = it.R
                    override var isEnabled: Boolean
                        get() = !it.f
                        set(value) { it.f = !value }
                    override val path: String
                        get() = it.h()

                    override fun tryDelete(): Boolean = deleteModFile(File(path))

//                    override var isNetworkMod: Boolean
//                        get() = it.c.contains(".network")
//                        set(value) {
//                            if (!value) {
//                                val newName = it.c.replace(".network", "")
//                                File("mods/units/${it.c}").copyTo(File("mods/units/$newName.netbak"))
//                                it.c = newName
//                            } else {
//                                throw RuntimeException("Cannot set a mod to network mod.")
//                            }
//                        }

                    override fun getRamUsed(): String {
                        return it.s()
                    }

                    override fun getSize(): Long {
                        return runCatching {
                            File(path).calculateSize()
                        }.getOrNull() ?: 0L
                    }

                    override fun writePayloadTo(output: java.io.OutputStream) {
                        val file = File(path)
                        if (file.isDirectory) file.zipFolderTo(output)
                        else file.inputStream().use { it.copyTo(output, 64 * 1024) }
                    }

                    override fun getBytes(): ByteArray {
                        val file = File(path)
                        return if(file.isDirectory)
                            file.zipFolderToByte()
                        else file.readBytes()
                    }
                })
            }
        }
    }
}
