/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.game.mod

import java.io.File
import java.util.Locale

/**
 * 按完整路径或磁盘文件名在 [enabledByFileName] 中解析期望启用状态；完整路径优先。
 * 仅做文件名精确匹配（忽略大小写），避免 `pack.rwmod` 误匹配 `SuperWeaponPack.rwmod`。
 * 传入 map 时：未匹配到的模组默认禁用。
 */
fun resolveModEnabledByFileName(
    pathCandidates: Iterable<String>,
    enabledByFileName: Map<String, Boolean>,
): Boolean = ModSelectionIndex(enabledByFileName).enabled(pathCandidates)

/** 一次扫描只规范化一次选择表，而不是为每个候选模组重新遍历全部路径。 */
internal class ModSelectionIndex(selection: Map<String, Boolean>) {
    private val entries = selection.mapKeys { normalizeModSelectionKey(it.key) }

    /** 反向检查同样使用完整路径或显式文件名；不要对每个目标重新规范化整个单位池。 */
    fun missingEnabled(paths: Iterable<String>): List<String> {
        val present = mutableSetOf<String>()
        for (raw in paths) {
            val file = File(raw.replace('\\', '/'))
            present += normalizeModSelectionKey(file.absolutePath)
            present += file.name.lowercase(Locale.ROOT)
        }
        return entries.filter { (key, enabled) -> enabled && key !in present }.keys.toList()
    }

    fun enabled(paths: Iterable<String>): Boolean {
        val candidates = paths.filter(String::isNotBlank)
        for (raw in candidates) {
            val path = runCatching { normalizeModSelectionKey(File(raw.replace('\\', '/')).absolutePath) }
                .getOrNull() ?: continue
            entries[path]?.let { return it }
        }
        for (raw in candidates) {
            val name = File(raw.replace('\\', '/')).name.lowercase(Locale.ROOT)
            if (name.isNotEmpty()) entries[name]?.let { return it }
        }
        return false
    }
}

private fun normalizeModSelectionKey(key: String): String {
    val normalized = key.replace('\\', '/')
    if ('/' !in normalized) return normalized.lowercase(Locale.ROOT)
    val canonical = File(normalized).canonicalPath.replace('\\', '/')
    // Android/Linux 的不同大小写文件可以并存；仅 Windows 完整路径忽略大小写。
    return if (File.separatorChar == '\\') canonical.lowercase(Locale.ROOT) else canonical
}

/**
 * 当前一次引擎模组扫描所使用的启用状态。
 *
 * 引擎会在 `i.a.a(boolean, boolean)` 内部先扫描目录，再加载单位定义。平台注入点在扫描
 * 返回后、单位加载前读取这里的状态，从而能处理本次扫描才创建的模组对象。
 */
object ModReloadSelection {
    private class Scan(val selection: ModSelectionIndex?, val unload: Boolean)
    private val current = ThreadLocal<Scan>()

    /** 只在实际解析线程生效。包括 selection=null 的美术刷新和兼容入口，不修改用户的持久设置。 */
    val controlled: Boolean get() = current.get() != null
    val unloading: Boolean get() = current.get()?.unload == true

    // 显式选择在解析并核验后才提交。禁止原版在第二次扫描期间把中间的全禁用状态写回。
    val suppressSelectionSave: Boolean get() = ModLoadSafety.suppressSelectionSave ||
        ContentProfiles.preserveSelection || current.get()?.selection != null || unloading

    fun activate(selection: Map<String, Boolean>) {
        current.set(Scan(ModSelectionIndex(selection), false))
    }

    fun deactivate() = current.remove()

    fun <T> during(selection: Map<String, Boolean>?, unload: Boolean = false, parse: () -> T): T {
        check(!controlled) { "Nested native mod scan" }
        current.set(Scan(selection?.let(::ModSelectionIndex), unload))
        return try { parse() } finally { deactivate() }
    }

    fun resolve(pathCandidates: Iterable<String>): Boolean? =
        current.get()?.selection?.enabled(pathCandidates) ?: ModLoadSafety.recoveryEnabled(pathCandidates)

    /** 中间原版阶段不切换全局内容档案，隔离规则和恢复选择在最终扫描时重新生效。 */
    fun resolveForScan(candidates: List<String>): Boolean? =
        if (unloading) false else ContentProfiles.resolve(candidates) ?: resolve(candidates)
}
