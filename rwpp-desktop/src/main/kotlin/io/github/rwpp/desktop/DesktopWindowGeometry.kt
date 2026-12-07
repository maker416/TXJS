/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop

import java.awt.Dimension
import java.awt.GraphicsConfiguration
import java.awt.Insets
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowStateListener
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.roundToInt

/**
 * 桌面主窗口工作区尺寸与几何计算工具。
 *
 * 统一提供扣除系统任务栏/边距后的可用工作区、适应小屏与高 DPI 缩放的最小尺寸、
 * 居中还原尺寸以及最大化生效判定，避免启动或还原时退回左上角小窗口或超出屏幕。
 */
internal object DesktopWindowGeometry {
    const val MIN_WIDTH = 800
    const val MIN_HEIGHT = 600
    private const val NORMAL_RATIO = 0.8
    private const val MAXIMIZED_RATIO = 0.9

    fun workArea(screen: Rectangle, insets: Insets): Rectangle =
        Rectangle(
            screen.x + insets.left,
            screen.y + insets.top,
            (screen.width - insets.left - insets.right).coerceAtLeast(1),
            (screen.height - insets.top - insets.bottom).coerceAtLeast(1),
        )

    fun workArea(gc: GraphicsConfiguration): Rectangle =
        workArea(
            gc.bounds,
            runCatching { Toolkit.getDefaultToolkit().getScreenInsets(gc) }.getOrDefault(Insets(0, 0, 0, 0)),
        )

    /** 最小尺寸不超过工作区：小屏/高缩放下窗口不应超出屏幕。 */
    fun minimumSize(workArea: Rectangle): Dimension =
        Dimension(MIN_WIDTH.coerceAtMost(workArea.width), MIN_HEIGHT.coerceAtMost(workArea.height))

    /** 还原尺寸：工作区 80% 居中，不小于最小尺寸。 */
    fun defaultNormalBounds(workArea: Rectangle): Rectangle {
        val min = minimumSize(workArea)
        val w = (workArea.width * NORMAL_RATIO).roundToInt().coerceIn(min.width, maxOf(min.width, workArea.width))
        val h = (workArea.height * NORMAL_RATIO).roundToInt().coerceIn(min.height, maxOf(min.height, workArea.height))
        return Rectangle(workArea.x + (workArea.width - w) / 2, workArea.y + (workArea.height - h) / 2, w, h)
    }

    /** 最大化已生效：窗口至少覆盖工作区 90%（还原尺寸只有 80%，可以区分）。 */
    fun isMaximizedGeometry(frame: Dimension, workArea: Rectangle): Boolean =
        frame.width >= (workArea.width * MAXIMIZED_RATIO).toInt() &&
            frame.height >= (workArea.height * MAXIMIZED_RATIO).toInt()
}

/**
 * 启动窗口几何门控：Java 侧的 bounds 晚于原生最大化更新，启动层必须等最终几何再定位。
 *
 * 在宿主达到最终几何状态后回调 [onReady]，避免独立启动层 JDialog 按未最大化的初始尺寸
 * 先在左上角闪现再扩展；若窗口管理器未按预期更新尺寸，则在 [timeoutMs] 后兜底放行。
 */
internal class InitialWindowGeometryGate(
    private val window: Window,
    private val host: JComponent,
    private val isSettled: () -> Boolean,
    private val timeoutMs: Int = 600,
    private val onReady: (timedOut: Boolean, elapsedMs: Long) -> Unit,
) {
    private var done = false
    private var checkPending = false
    private var startedNanos = 0L

    private val componentListener = object : ComponentAdapter() {
        override fun componentResized(e: ComponentEvent) = scheduleCheck()
        override fun componentMoved(e: ComponentEvent) = scheduleCheck()
        override fun componentShown(e: ComponentEvent) = scheduleCheck()
    }
    private val windowStateListener = WindowStateListener { scheduleCheck() }
    private val timeoutTimer = Timer(timeoutMs) { finish(timedOut = true) }.apply {
        isRepeats = false
    }

    fun start() {
        check(SwingUtilities.isEventDispatchThread())
        if (done) return
        startedNanos = System.nanoTime()
        window.addComponentListener(componentListener)
        host.addComponentListener(componentListener)
        window.addWindowStateListener(windowStateListener)
        timeoutTimer.restart()
        scheduleCheck()
    }

    private fun scheduleCheck() {
        if (done || checkPending) return
        checkPending = true
        SwingUtilities.invokeLater {
            checkPending = false
            check()
        }
    }

    private fun check() {
        if (done) return
        window.validate()
        if (host.isShowing && host.width > 0 && host.height > 0 && isSettled()) {
            finish(timedOut = false)
        }
    }

    private fun finish(timedOut: Boolean) {
        if (done) return
        done = true
        cleanup()
        window.validate()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startedNanos).coerceAtLeast(0L))
        onReady(timedOut, elapsedMs)
    }

    fun cancel() {
        if (done) return
        done = true
        cleanup()
    }

    private fun cleanup() {
        timeoutTimer.stop()
        window.removeComponentListener(componentListener)
        host.removeComponentListener(componentListener)
        window.removeWindowStateListener(windowStateListener)
    }
}
