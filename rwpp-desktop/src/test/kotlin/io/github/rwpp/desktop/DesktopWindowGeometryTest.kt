/*
 * Copyright 2023-2025 RWPP contributors
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/Minxyzgo/RWPP/blob/main/LICENSE
 */

package io.github.rwpp.desktop

import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.Rectangle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class DesktopWindowGeometryTest {
    @Test
    fun workAreaSubtractsScreenInsets() {
        val area = DesktopWindowGeometry.workArea(Rectangle(0, 0, 1920, 1080), Insets(0, 0, 40, 0))
        assertEquals(Rectangle(0, 0, 1920, 1040), area)
    }

    @Test
    fun defaultNormalBoundsCentersEightyPercentOfWorkArea() {
        val area = Rectangle(0, 0, 1920, 1040)
        assertEquals(Rectangle(192, 104, 1536, 832), DesktopWindowGeometry.defaultNormalBounds(area))
    }

    @Test
    fun defaultNormalBoundsPreservesSecondaryMonitorOffset() {
        val secondaryArea = Rectangle(-1920, 0, 1920, 1040)
        val bounds = DesktopWindowGeometry.defaultNormalBounds(secondaryArea)
        assertEquals(-1728, bounds.x)
        assertEquals(Rectangle(-1728, 104, 1536, 832), bounds)
    }

    @Test
    fun smallWorkAreaClampsMinimumAndNormalBoundsToScreen() {
        val smallArea = Rectangle(0, 0, 910, 472)
        assertEquals(Dimension(800, 472), DesktopWindowGeometry.minimumSize(smallArea))
        assertEquals(Rectangle(55, 0, 800, 472), DesktopWindowGeometry.defaultNormalBounds(smallArea))
    }

    @Test
    fun maximizedGeometryDistinguishesNormalFromMaximizedSize() {
        val area = Rectangle(0, 0, 1920, 1040)
        assertFalse(DesktopWindowGeometry.isMaximizedGeometry(Dimension(1536, 832), area))
        assertTrue(DesktopWindowGeometry.isMaximizedGeometry(Dimension(1936, 1056), area))
    }

    @Test
    fun gateWaitsForMaximizedWindowAndRestoresCenteredNormalBounds() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        assumeFalse(GraphicsEnvironment.isHeadless())

        var frame: JFrame? = null
        try {
            lateinit var workArea: Rectangle
            val readyLatch = CountDownLatch(1)
            val callbackCount = AtomicInteger()
            val timedOutRef = AtomicBoolean(true)
            val settledSizeOk = AtomicBoolean(false)

            onEdt {
                val window = JFrame("RWJS geometry gate test")
                frame = window
                workArea = DesktopWindowGeometry.workArea(window.graphicsConfiguration)
                val host = JPanel()
                window.layout = BorderLayout()
                window.add(host, BorderLayout.CENTER)
                window.minimumSize = DesktopWindowGeometry.minimumSize(workArea)
                window.bounds = DesktopWindowGeometry.defaultNormalBounds(workArea)
                window.extendedState = Frame.MAXIMIZED_BOTH
                window.isVisible = true

                InitialWindowGeometryGate(
                    window = window,
                    host = host,
                    isSettled = { DesktopWindowGeometry.isMaximizedGeometry(window.size, workArea) },
                ) { timedOut, _ ->
                    callbackCount.incrementAndGet()
                    timedOutRef.set(timedOut)
                    settledSizeOk.set(DesktopWindowGeometry.isMaximizedGeometry(window.size, workArea))
                    readyLatch.countDown()
                }.start()
            }

            assertTrue(readyLatch.await(2, TimeUnit.SECONDS), "InitialWindowGeometryGate did not settle within 2s")
            assertEquals(1, callbackCount.get(), "onReady must be invoked exactly once")
            assertFalse(timedOutRef.get(), "Expected maximized geometry to settle before timeout")
            assertTrue(settledSizeOk.get(), "Window did not have maximized geometry when gate fired")

            // 场景二：还原后应回到合理尺寸，并落在当前工作区内。
            onEdt { frame!!.extendedState = Frame.NORMAL }
            val restoredBounds = awaitValue("restored normal bounds within workArea") {
                onEdtValue {
                    val f = frame!!
                    val b = f.bounds
                    if ((f.extendedState and Frame.MAXIMIZED_BOTH) == 0 && b.width < (workArea.width * 0.9).toInt()) b
                    else null
                }
            }
            assertTrue(restoredBounds.width < (workArea.width * 0.9).toInt())
            assertTrue(restoredBounds.x >= workArea.x, "Restored x=${restoredBounds.x} < workArea.x=${workArea.x}")
            assertTrue(restoredBounds.y >= workArea.y, "Restored y=${restoredBounds.y} < workArea.y=${workArea.y}")
            assertTrue(
                restoredBounds.x + restoredBounds.width <= workArea.x + workArea.width,
                "Restored right=${restoredBounds.x + restoredBounds.width} exceeds workArea right=${workArea.x + workArea.width}",
            )
            assertTrue(
                restoredBounds.y + restoredBounds.height <= workArea.y + workArea.height,
                "Restored bottom=${restoredBounds.y + restoredBounds.height} exceeds workArea bottom=${workArea.y + workArea.height}",
            )
        } finally {
            onEdt { frame?.dispose() }
        }
    }

    @Test
    fun gateFallsBackAfterTimeoutWhenNeverSettled() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        assumeFalse(GraphicsEnvironment.isHeadless())

        var frame: JFrame? = null
        try {
            val readyLatch = CountDownLatch(1)
            val callbackCount = AtomicInteger()
            val timedOutRef = AtomicBoolean(false)

            onEdt {
                val window = JFrame("RWJS geometry timeout test")
                frame = window
                val workArea = DesktopWindowGeometry.workArea(window.graphicsConfiguration)
                val host = JPanel()
                window.layout = BorderLayout()
                window.add(host, BorderLayout.CENTER)
                window.bounds = DesktopWindowGeometry.defaultNormalBounds(workArea)
                window.isVisible = true

                InitialWindowGeometryGate(
                    window = window,
                    host = host,
                    isSettled = { false },
                    timeoutMs = 150,
                ) { timedOut, _ ->
                    callbackCount.incrementAndGet()
                    timedOutRef.set(timedOut)
                    readyLatch.countDown()
                }.start()
            }

            assertTrue(readyLatch.await(1, TimeUnit.SECONDS), "InitialWindowGeometryGate did not fire timeout fallback within 1s")
            assertEquals(1, callbackCount.get(), "onReady timeout callback must be invoked exactly once")
            assertTrue(timedOutRef.get(), "Expected timedOut == true when isSettled stays false")
        } finally {
            onEdt { frame?.dispose() }
        }
    }

    private fun onEdt(action: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) action() else SwingUtilities.invokeAndWait(action)
    }

    private fun <T> onEdtValue(action: () -> T): T {
        val result = AtomicReference<T>()
        onEdt { result.set(action()) }
        return result.get()
    }

    private fun <T> awaitValue(stage: String, condition: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            condition()?.let { return it }
            Thread.sleep(20)
        }
        fail("Window did not reach expected state: $stage")
    }
}
