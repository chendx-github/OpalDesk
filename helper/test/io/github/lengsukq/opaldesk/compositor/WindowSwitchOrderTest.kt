package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Alt+Tab row order. MRU is a usage order, not z-order: the focused window stays first
 * (the row is what you are leaving), the rest follow the daemon's `lastActiveAt` stamp. An old
 * daemon that sends no stamp must reproduce the previous z-order cycle exactly.
 */
class WindowSwitchOrderTest {
    private fun window(
        id: Int,
        z: Int,
        focused: Boolean = false,
        lastActive: Long = 0L,
        state: String = BridgeProtocol.WinState.LIVE,
        pkg: String = "com.example.app$id",
    ): CompositorWindow = CompositorWindow(
        windowId = id,
        pkg = pkg,
        activityClass = "",
        title = "Window $id",
        profileName = "DESKTOP",
        profileCode = BridgeProtocol.Profile.DESKTOP,
        state = state,
        presentation = BridgeProtocol.Presentation.FLOATING,
        frame = WindowRect(0, 0, 100, 100),
        contentWidth = 100,
        contentHeight = 100,
        contentDpi = 160,
        displayId = 1,
        taskId = id,
        zOrder = z,
        focused = focused,
        snapshotVersion = 0L,
        hasSnapshot = false,
    ).copy(lastActiveAtMs = lastActive)

    private fun ids(windows: List<CompositorWindow>): List<Int> = windows.map { it.windowId }

    @Test
    fun `recent usage orders the row and the focused window stays first`() {
        val order = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, lastActive = 500L),
                window(2, z = 1, lastActive = 900L),
                window(3, z = 2, focused = true, lastActive = 1_000L),
                window(4, z = 3, lastActive = 100L),
            ),
        )
        assertEquals(listOf(3, 2, 1, 4), ids(order))
        assertEquals(
            "the first Tab lands on the previous window, just like Windows",
            order[AltTabPolicy.initialSelection(order.size)].windowId,
            2,
        )
    }

    @Test
    fun `a newly opened window becomes the first entry`() {
        val before = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, focused = true, lastActive = 200L),
                window(2, z = 1, lastActive = 100L),
            ),
        )
        assertEquals(listOf(1, 2), ids(before))

        val after = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, lastActive = 200L),
                window(2, z = 1, lastActive = 100L),
                window(3, z = 2, focused = true, lastActive = 300L),
            ),
        )
        assertEquals("a new focused window moves to the head", listOf(3, 1, 2), ids(after))
    }

    @Test
    fun `closing a window removes exactly that entry`() {
        val before = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, focused = true, lastActive = 300L),
                window(2, z = 1, lastActive = 200L),
                window(3, z = 2, lastActive = 100L),
            ),
        )
        assertEquals(listOf(1, 2, 3), ids(before))
        val after = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, focused = true, lastActive = 300L),
                window(3, z = 2, lastActive = 100L),
            ),
        )
        assertEquals(listOf(1, 3), ids(after))
    }

    @Test
    fun `minimized windows are not switch targets but hibernated ones are`() {
        val order = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, focused = true, lastActive = 300L),
                window(2, z = 1, lastActive = 200L, state = BridgeProtocol.WinState.MINIMIZED),
                window(3, z = 2, lastActive = 100L, state = BridgeProtocol.WinState.HIBERNATED),
            ),
        )
        assertEquals(listOf(1, 3), ids(order))
    }

    @Test
    fun `same app windows stay distinct entries and duplicate ids collapse`() {
        val order = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0, focused = true, lastActive = 300L, pkg = "com.example.multi"),
                window(2, z = 1, lastActive = 200L, pkg = "com.example.multi"),
                window(2, z = 1, lastActive = 200L, pkg = "com.example.multi"),
            ),
        )
        assertEquals("two windows of one app are two cards", listOf(1, 2), ids(order))
        assertEquals(2, order.size)
    }

    @Test
    fun `an older daemon without timestamps reproduces the legacy z-order cycle`() {
        val order = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0),
                window(2, z = 1),
                window(3, z = 2, focused = true),
            ),
        )
        // Focused (topmost) first, then bottom-to-top: index 1 is the window the old
        // SwitchNextWindow cycle picked after the topmost window.
        assertEquals(listOf(3, 1, 2), ids(order))
        assertEquals(1, order[AltTabPolicy.initialSelection(order.size)].windowId)
    }

    @Test
    fun `equal timestamps fall back to topmost first`() {
        val order = WindowSwitchOrder.of(
            listOf(
                window(1, z = 0),
                window(2, z = 2, focused = true),
                window(3, z = 1),
                window(4, z = 3, lastActive = 50L),
            ),
        )
        assertEquals(listOf(2, 4, 3, 1), ids(order))
        assertTrue(order.all { !it.isMinimized })
    }

    @Test
    fun `empty scene stays empty`() {
        assertTrue(WindowSwitchOrder.of(emptyList()).isEmpty())
    }
}
