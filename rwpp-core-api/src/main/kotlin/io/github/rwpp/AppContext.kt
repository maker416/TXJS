/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp

import kotlinx.coroutines.flow.StateFlow
import org.koin.core.component.KoinComponent

interface AppContext : KoinComponent {
    fun init()

    fun onExit(action: () -> Unit)

    fun isAndroid(): Boolean

    fun isDesktop(): Boolean

    /** 没有可用网络连接时跳过启动更新检查；有连接但无法访问服务器时按检查失败处理。 */
    fun hasNetworkConnection(): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { network ->
            network.isUp && !network.isLoopback && network.inetAddresses.asSequence().any {
                !it.isLoopbackAddress && !it.isLinkLocalAddress
            }
        } == true
    }.getOrDefault(true)

    /** 仅用于本机下载线路缓存。桌面网卡或地址变化后，下一份文件重新试连。 */
    fun modSyncNetworkKey(): Long = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { network -> network.inetAddresses.asSequence().map { network.index to it } }
            .toSet().hashCode().toLong()
    }.getOrDefault(0L)

    /** Android 长期锁屏联机的电池优化状态；其它平台默认无需设置。 */
    fun isBackgroundNetworkUnrestricted(): Boolean = true

    /** 用户主动点击后打开系统后台运行设置。 */
    fun openBackgroundNetworkSettings() {}

    fun externalStoragePath(path: String): String

    /**
     * 应用私有存储路径（Android 为 getExternalFilesDir 下的私密目录，非 root 设备上
     * 文件管理器无法访问，卸载 App 时随应用一起删除；桌面端默认回退到 [externalStoragePath]）。
     *
     * 用于存放需要保护的文件，例如网络同步过来的房主模组——只允许玩家在游戏内使用，
     * 不允许玩家通过文件管理器直接取出。
     */
    fun internalStoragePath(path: String): String

    /** 注入产物目录（Android 为应用私有目录，桌面端为运行目录下的 generated_lib/） */
    fun generatedLibPath(): String

    fun exit()

    /** A broken resource registry must not be traversed or saved during shutdown. */
    fun exitAfterResourceFailure() = exit()

    /**
     * 请求切换全屏/窗口模式（仅桌面端生效，其它平台为空实现）。
     * 桌面端在不销毁窗口与 OpenGL 上下文的前提下即时切换，无需重启进程。
     */
    fun setFullscreen(fullscreen: Boolean) {}

    /** 无边框全屏时拖动面板顶栏移动主窗口；非桌面端为空实现。 */
    fun moveMainWindowBy(deltaX: Float, deltaY: Float) {}

    /** Emits `true` once [exit] has been called; drives the full-screen "exiting" overlay. */
    val exitOverlayVisible: StateFlow<Boolean>
}
