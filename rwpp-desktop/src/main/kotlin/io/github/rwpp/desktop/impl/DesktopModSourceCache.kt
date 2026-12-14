/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop.impl

import com.corrodinggames.rts.gameFramework.am as MusicManager
import com.corrodinggames.rts.gameFramework.e.a as EngineFiles
import com.corrodinggames.rts.gameFramework.e.g as EngineFileCache
import com.corrodinggames.rts.gameFramework.i.a as EngineModManager
import com.corrodinggames.rts.gameFramework.i.b as EngineMod
import com.corrodinggames.rts.gameFramework.l as GameEngine
import com.corrodinggames.rts.gameFramework.unlinkMusicArchives
import com.corrodinggames.rts.gameFramework.utility.ag as EngineZipCache
import com.corrodinggames.rts.gameFramework.utility.ah as EngineZip
import io.github.rwpp.game.mod.ModSourceTracker
import io.github.rwpp.game.mod.archiveFile
import io.github.rwpp.game.mod.archivePath
import io.github.rwpp.game.mod.pathBelongsToSource
import io.github.rwpp.game.mod.releaseRetiredModArchives
import java.io.File
import java.io.IOException
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** 在原扫描线程上使变动的模组来源失效；扫描阶段只摘除资源 key，不销毁 GL 资源。 */
internal class DesktopModSourceCache(
    private val tracker: ModSourceTracker = ModSourceTracker(),
    private val resolvePath: (String) -> String = EngineFiles::e,
    private val cacheFile: (String, String) -> File = { group, path -> File(EngineFileCache.a(group, path, false)) },
    private val listMetadataFiles: (File) -> Array<File>? = File::listFiles,
    private val invalidateResources: ((String) -> Boolean) -> Unit = { DesktopModResourceCache.invalidateSources(it) },
    private val musicManager: () -> MusicManager? = { GameEngine.B()?.bN },
) {
    private data class Selection(val disabled: Boolean, val saved: Boolean)
    private val selections = WeakHashMap<EngineModManager, Map<String, Selection>>()
    private val pendingChanges = linkedMapOf<String, MutableSet<String>>()

    /** Run on IO after validating the target. The file operation may be retried while Windows releases the archive. */
    fun deleteWithArchiveReleased(target: File, delete: () -> Boolean): Boolean {
        if (!target.extension.equals("rwmod", ignoreCase = true)) return delete()
        val archive = target.canonicalFile
        // ag.e unlinks the cache entry now, then closes the ZipFile 1500 ms later.
        // A preceding scan may have already unlinked another handle on this archive.
        val windows = File.separatorChar == '\\'
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (true) {
            val closing = unlinkArchives(setOf(archive)) { releaseArchiveHandles(archive) }
            if (windows) {
                while (closing.any(::isZipOpen)) {
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0L) break
                    TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)))
                }
            }
            if (delete()) return true
            val remaining = deadline - System.nanoTime()
            if (!windows || remaining <= 0L || !archive.exists()) return false
            // Handles already detached by a different engine scan aren't in the table.
            // Give their closer a full grace period before retrying the file operation.
            TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(1550)))
        }
    }

    private fun isZipOpen(zip: ZipFile): Boolean = try {
        zip.size()
        true
    } catch (_: IllegalStateException) {
        false
    }

    private fun releaseArchiveHandles(archive: File): List<ZipFile> {
        val cache = zipMap()
        val snapshot = synchronized(cache) { cache.toMap() }
        val closing = mutableListOf<ZipFile>()
        for ((key, handle) in snapshot) {
            val zip = openZipField.get(handle) as? ZipFile ?: continue
            val physicalFile = try {
                File(zip.name).canonicalFile
            } catch (_: IOException) {
                continue
            }
            if (physicalFile == archive) {
                synchronized(cache) {
                    if (cache[key] === handle) EngineZipCache.e(key, false)
                }
                closing.add(zip)
            }
        }
        return closing
    }

    val archiveCount: Int get() = zipMap().let { synchronized(it) { it.size } }

    fun releaseRetired(retired: Set<File>): Int = unlinkArchives(retired) {
        releaseRetiredModArchives(
            zipMap(), retired,
            source = { _, handle -> (openZipField.get(handle) as? ZipFile)?.let { File(it.name) } },
            unlink = { EngineZipCache.e(it, false) },
        )
    }

    private fun <T> unlinkArchives(archives: Set<File>, unlink: () -> T): T {
        if (archives.isEmpty()) return unlink()
        val music = musicManager() ?: return unlink()
        return music.unlinkMusicArchives({ track ->
            // java.m 持有逻辑路径，ZIP 表允许同一物理文件有多个挂载别名。
            val key = archivePath(resolvePath(track)) ?: return@unlinkMusicArchives false
            val cache = zipMap()
            val handle = synchronized(cache) { cache[key] ?: cache[archivePath(track)] }
            val zip = handle?.let { openZipField.get(it) as? ZipFile }
            val file = zip?.let { File(it.name) } ?: archiveFile(key)
            file?.canonicalFile in archives
        }, unlink)
    }

    fun beforeScan(manager: EngineModManager) {
        val mods = mods(manager).toList()
        val sources = sources(mods)
        val changed = tracker.changed(sources.keys.map(::File)) + pendingChanges.keys
        if (changed.isEmpty()) return
        changed.forEach { source ->
            pendingChanges.getOrPut(source) { linkedSetOf() }.addAll(sources[source].orEmpty())
        }

        // ZIP 表使用逻辑路径作 key；同一物理文件可能经多种抽象路径打开。
        val aliases = changed.flatMapTo(linkedSetOf()) { pendingChanges[it].orEmpty() }
        unlinkArchives(changed.mapTo(mutableSetOf(), ::File)) {
            aliases.forEach { EngineZipCache.e(it, false) }
        }
        clearMetadata(aliases)
        invalidateResources { key ->
            aliases.any { pathBelongsToSource(key, it) } ||
                changed.any { pathBelongsToSource(resolvePath(key), it) }
        }
        val restore = linkedMapOf<String, Selection>().apply { putAll(selections[manager].orEmpty()) }
        mods.forEach { mod ->
            if (paths(mod).any { source(it) in changed }) {
                mod.e?.let { restore[it] = Selection(mod.f, mod.g) }
                // 引擎入口按原有锁复制并替换列表，避免并发读者观察到原地修改。
                manager.a(mod)
            }
        }
        selections[manager] = restore
    }

    /** 必须先于本次重载的显式 ModReloadSelection，以免覆盖调用方的新选择。 */
    fun afterScan(manager: EngineModManager) {
        val mods = mods(manager)
        selections.remove(manager)?.let { restore ->
            mods.forEach { mod ->
                restore[mod.e]?.let { selection ->
                    mod.f = selection.disabled
                    mod.g = selection.saved
                }
            }
        }
        tracker.remember(sources(mods).keys.map(::File))
        pendingChanges.clear()
    }

    private fun paths(mod: EngineMod): List<String> =
        listOfNotNull(mod.p, mod.q, runCatching { mod.h() }.getOrNull())

    private fun source(path: String): String? =
        archiveFile(resolvePath(path))?.canonicalPath

    private fun sources(mods: List<EngineMod>): Map<String, Set<String>> {
        val result = linkedMapOf<String, MutableSet<String>>()
        fun add(path: String) {
            val physical = resolvePath(path)
            val file = archiveFile(physical) ?: return
            val canonical = file.canonicalPath
            val aliases = result.getOrPut(canonical) { linkedSetOf() }
            listOf(path, physical, canonical).forEach { candidate ->
                archivePath(candidate)?.let(aliases::add)
            }
        }
        mods.forEach { mod -> paths(mod).forEach(::add) }
        val zipMap = zipMap()
        val zipPaths = synchronized(zipMap) { zipMap.keys.toList() }
        zipPaths.forEach(::add)
        return result
    }

    private class MetadataNames {
        val exact = mutableSetOf<String>()
        val prefixes = mutableSetOf<String>()
        fun matches(name: String): Boolean = name in exact || prefixes.any(name::startsWith)
    }

    private fun clearMetadata(archives: Set<String>) {
        // 只在本轮按实际缓存目录合并枚举；不同目录不能共用匹配条件，下轮也不能复用目录快照。
        val byDirectory = mutableMapOf<File, MetadataNames>()
        for (archive in archives) {
            for (group in CACHE_GROUPS) {
                val base = cacheFile(group, archive)
                val directory = base.parentFile ?: continue
                val names = byDirectory.getOrPut(directory) { MetadataNames() }
                names.exact += "${base.name}.meta"
                names.exact += "${base.name}.data"
                names.prefixes += cacheFile(group, "$archive/").name
                names.prefixes += cacheFile(group, "$archive\\").name
            }
        }
        byDirectory.forEach { (directory, names) ->
            listMetadataFiles(directory)?.forEach { file ->
                if (names.matches(file.name)) {
                    check(!file.isFile || file.delete() || !file.exists()) { "Cannot invalidate mod cache: $file" }
                }
            }
        }
    }

    companion object {
        val instance = DesktopModSourceCache()
        private val modsField = EngineModManager::class.java.getDeclaredField("e").apply { isAccessible = true }
        private val zipField = EngineZipCache::class.java.getDeclaredField("a").apply { isAccessible = true }
        private val openZipField = EngineZip::class.java.getDeclaredField("c").apply { isAccessible = true }
        private val CACHE_GROUPS = listOf("mods-info", "mods-dir-search", "mods-dir-music")

        @Suppress("UNCHECKED_CAST")
        private fun mods(manager: EngineModManager): List<EngineMod> = modsField.get(manager) as List<EngineMod>

        @Suppress("UNCHECKED_CAST")
        private fun zipMap(): MutableMap<String, EngineZip> = zipField.get(null) as MutableMap<String, EngineZip>
    }
}
