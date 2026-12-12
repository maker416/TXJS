/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.game.mod

import java.io.File
import java.io.IOException

// 归档逐出是附加优化；无法确定物理身份的旧路径不要猜测，也不能阻止重载。
private fun previousArchive(path: String): File? = try {
    archiveFile(path)?.canonicalFile
} catch (_: IOException) { null } catch (_: SecurityException) { null }

/** 只保留路径，不在新一轮解析期间持有旧的单位、Mod 代理或资源对象。 */
class ModReloadPlan(
    loadedPaths: Set<String>,
    previouslyEnabled: List<String>,
    selection: Map<String, Boolean>?,
    switchingProfile: Boolean,
) {
    private val previousArchives = (loadedPaths + previouslyEnabled)
        .mapNotNullTo(mutableSetOf(), ::previousArchive)

    /**
     * 成对替换才多跑一次原版解析。单纯增减、全部禁用、未指定选择的普通刷新不增加开销。
     * 用实际单位池而非易变的开关判断旧来源；切换内容档案还会替换美术，不依赖文件名比较。
     */
    val unloadFirst: Boolean = when {
        loadedPaths.isEmpty() -> false
        selection == null -> false
        !selection.containsValue(true) -> false
        switchingProfile -> true
        else -> {
            val target = ModSelectionIndex(selection)
            loadedPaths.any { !target.enabled(listOf(it)) } && target.missingEnabled(loadedPaths).isNotEmpty()
        }
    }

    /** 中断时本轮扫描可能已打开目标归档；回落成功后它们也属于已卸载来源。 */
    fun includeAbortedSources(paths: List<String>) {
        paths.mapNotNullTo(previousArchives, ::previousArchive)
    }

    /** 仅逐出本次离开的来源，不反复关掉为列表读取元数据打开的所有 ZIP。 */
    fun retiredArchives(enabledPaths: List<String>): Set<File> =
        previousArchives - enabledPaths.mapNotNull { archiveFile(it)?.canonicalFile }.toSet()
}

/**
 * 本轮成功后，按实际文件而非文件名移除旧来源的所有缓存别名。引擎延迟关闭旧流，
 * 不删除文件或磁盘缓存。解析路径时不占引擎锁；并发重开的同名句柄不属于本次快照。
 */
fun <H : Any> releaseRetiredModArchives(
    cache: MutableMap<String, H>,
    retired: Set<File>,
    source: (String, H) -> File?,
    unlink: (String) -> Unit,
): Int {
    if (retired.isEmpty()) return 0
    val entries = synchronized(cache) { cache.toMap() }
    var removed = 0
    for ((key, handle) in entries) {
        val archive = try { source(key, handle)?.canonicalFile } catch (_: IOException) { null } ?: continue
        if (archive !in retired) continue
        synchronized(cache) {
            if (cache[key] === handle) {
                unlink(key)
                if (key !in cache) removed++
            }
        }
    }
    return removed
}
