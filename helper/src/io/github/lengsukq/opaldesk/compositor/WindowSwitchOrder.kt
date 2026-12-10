package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.CompositorWindow

/**
 * "Recently used first" order for the Alt+Tab row.
 *
 * z-order is a stacking order, not a usage order: lane P decoupled Dock order from stacking, and
 * clicking the Dock can raise a window without making it the one the user just came from. The daemon
 * therefore serializes its existing `lastActiveAt` timestamp per window, and this policy turns it
 * into the Windows-style row:
 *
 * 1. the focused window is always first (it is the window you are leaving),
 * 2. the rest are most-recently-used first,
 * 3. equal timestamps fall back to the topmost window,
 * 4. minimized windows are not switch targets, and one window id appears once.
 *
 * When an older daemon sends no timestamps (all zero), the legacy z-order cycle is reproduced
 * exactly: focused (topmost) first, then bottom-to-top. The first Tab therefore lands on the same
 * window the pre-switcher `SwitchNextWindow` cycle used to pick.
 */
internal object WindowSwitchOrder {
    fun of(windows: List<CompositorWindow>): List<CompositorWindow> {
        val visible = windows.filterNot { it.isMinimized }.distinctBy { it.windowId }
        if (visible.isEmpty()) return emptyList()
        val current = visible.lastOrNull { it.focused }
            ?: visible.maxByOrNull { it.zOrder }
            ?: visible.first()
        val others = visible.filterNot { it.windowId == current.windowId }
        val hasUsageStamp = visible.any { it.lastActiveAtMs > 0L }
        val orderedOthers = if (hasUsageStamp) {
            others.sortedWith(
                compareByDescending<CompositorWindow> { it.lastActiveAtMs }
                    .thenByDescending { it.zOrder }
                    .thenByDescending { it.windowId },
            )
        } else {
            // Legacy fallback: bottom-to-top, so index 1 is the old cycle's next window.
            others.sortedBy { it.zOrder }
        }
        return listOf(current) + orderedOthers
    }
}
