/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.game.mod

import org.koin.core.component.KoinComponent
import java.io.File

interface ModManager : KoinComponent {
    /** Delete a disabled mod from a worker thread, including its network download cache. */
    fun deleteModFile(file: File): Boolean = deleteInstalledModFile(file, getKoin().get())

    /** Snapshot the user's persisted ordinary mod selection before a session-only source change. */
    fun captureModSettings(): ModSettingsSnapshot = error("Content profiles are unsupported")
    suspend fun restoreModSettings(snapshot: ModSettingsSnapshot) { error("Content profiles are unsupported") }

    /** One offline engine reload applies source isolation and refreshes art together. */
    suspend fun applyContentProfile(profile: ContentProfile, refreshGameArt: Boolean = true) {
        error("Content profiles are unsupported")
    }

    /** 连接前和房内同步共用选源、激活、加载和最终校验。返回 false 时不能上报 synced。 */
    suspend fun reloadSyncedMods(
        descriptors: List<NetworkModDescriptor>,
        cache: NetworkModCache,
        phase: ModSyncPhase,
        onHashFailure: (Mod, Exception) -> Unit = { _, _ -> },
    ): Boolean = error("Manifest-based reload is unsupported")

    /** 仅在成功加载的内容快照与清单、当前来源及启用状态均一致时返回 true。未实现的平台保守重载。 */
    suspend fun isLoadedModSetExact(
        descriptors: List<NetworkModDescriptor>,
        cache: NetworkModCache,
    ): Boolean = false

    /**
     * 重新加载 mod 列表。
     *
     * @param forceImmediate 是否强制在当前线程立即执行重载，而非投递到游戏主线程后等待。
     *        默认 false：通过 [io.github.rwpp.game.Game.post] 把重载逻辑投递到游戏主循环消费，
     *        适用于游戏已运行（主循环在跑）的场景，如 Mods 页手动重载。
     *        若投递后超过 5s 主循环仍未开始执行（主循环已死，例如模组同步的内联重载停止过
     *        引擎线程且之后未进对局），自动退化为与 forceImmediate 相同的当前线程内联执行，
     *        避免 latch 永久阻塞、loading 弹窗卡死。
     *        传 true：直接在当前协程线程同步执行引擎重载方法，绕过主循环依赖。
     *        用于 mod 同步：下载完成时加入者仍处于加载阶段、游戏主循环 [com.corrodinggames.rts.game.i.b] 尚未启动，
     *        此时投递到主线程的 action 永远不会被消费。
     *        上述内联/超时回退仅适用于 Android；PC 始终交给持有 GL 上下文的游戏线程，
     *        未开始任务超时会撤销并报错，不能在等待线程加载纹理。
     * @param enabledByFileName 按完整路径或磁盘文件名指定期望启用状态，完整路径优先。在引擎扫完目录、加载单位定义之前应用。
     *        传入时：map 中有的按指定值启用/禁用；不在 map 中的新模组默认禁用。
     *        未启用的模组只登记元数据，不解析其单位定义。
     *        为 null 时保持引擎默认（仅按 modSettings 恢复；全新模组默认启用），供联机 MOD 同步等场景使用。
     */
    suspend fun modReload(
        forceImmediate: Boolean = false,
        enabledByFileName: Map<String, Boolean>? = null,
    )

    /** 模组页显式应用：与普通重载共用解析路径，只有此入口允许将临时恢复选择转为持久配置。 */
    suspend fun applyModSelection(selection: Map<String, Boolean>) = modReload(enabledByFileName = selection)

    /**
     * 美术包切换专用：使图片路径缓存失效，重读原生单位图片（含队伍色派生图），再重载单位。
     * 仅可在离线菜单调用；沿用平台普通重载的互斥、线程/GL 所有权和失败保护。
     * 有可继续的单人对局时保留地图和单位，通过原版重载重绑图片，不调用清场/菜单重建。
     * 普通模组重载继续复用图片缓存，不承担美术资源切换。
     */
    suspend fun reloadGameArt()

    /**
     * 进房后模组同步专用的「保连接」重载：保存并按指定状态重建单位注册表，
     * 但不停止引擎线程、不清理场景——即不调用引擎的 f()/q()（桌面端 e()/x()）。
     * 解析在 IO 工作线程执行，**禁止**把 `bW.a()` 投进游戏主循环 `i.b`/`a(float,int)`：
     * 主循环被占满则网络保活停摆。置位 [KeepConnectedReload] 期间主循环只泵网络并跳过单位 tick，
     * 主循环卡住时由看门狗补泵。与 [modSaveChange] 一样在单位解析前应用 [enabledByFileName]。
     * PC 工作线程必须绑定与主窗口共享的 GL 上下文，期间跳过原版绘制；解析不占游戏线程。
     */
    suspend fun modReloadKeepConnected(enabledByFileName: Map<String, Boolean>? = null)

    /**
     * 取消同步回落：全关模组并只加载原版单位。不广播 [ReloadModEvent]，
     * 进度由「正在取消」框呈现。若保连接重载仍在进行，由该次重载内部回落，此处直接返回。
     */
    suspend fun modReloadKeepConnectedVanillaOnly()

    suspend fun modUpdate()

    /**
     * 重新扫描模组并重建单位定义注册表。
     *
     * 反编译确认 `bW.a(false, false)` 会先扫描目录，再加载 `f==false`（启用）的模组。
     * 此方法不携带 UI 选择状态，仅保留给兼容调用；模组管理页应使用 [modReload] 或
     * [modSaveChange]，确保扫描后、单位加载前应用明确的启用状态。
     */
    suspend fun modReregister()

    /**
     * 保存当前开关并重建单位注册表。
     *
     * [enabledByFileName] 与 [modReload] 含义相同。模组管理页必须传入完整 UI 状态，
     * 因为引擎重建注册表时也会再次扫描目录。
     */
    suspend fun modSaveChange(enabledByFileName: Map<String, Boolean>? = null)

    fun getModByName(name: String): Mod?

    fun getAllMods(): List<Mod>
}
