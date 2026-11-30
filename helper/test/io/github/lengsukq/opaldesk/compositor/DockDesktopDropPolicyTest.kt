package io.github.lengsukq.opaldesk.compositor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.*
import org.junit.Test

class DockDesktopDropPolicyTest {
    private val desktop = Rect(10f,30f,990f,700f)
    private val dock = Rect(250f,680f,750f,750f)
    private val start = Offset(400f,720f)
    private fun plan(position: Offset = Offset(350f,400f), installed: Boolean = true,
                     existing: Boolean = false, pinned: Boolean = true) =
        DockDesktopDropPolicy.plan(position,start,desktop,dock,12f,installed,existing,pinned)

    @Test fun pinnedAppMovesToDesktopAndUnpins() {
        assertEquals(DockDesktopDropPlan(true,true), plan())
    }
    @Test fun duplicateKeepsDesktopAndOnlyRemovesDockPin() {
        assertEquals(DockDesktopDropPlan(false,true), plan(existing = true))
    }
    @Test fun runningOnlyAppCreatesShortcutWithoutUnpinning() {
        assertEquals(DockDesktopDropPlan(true,false), plan(pinned = false))
        assertEquals(DockDesktopDropPlan(false,false), plan(pinned = false, existing = true))
    }
    @Test fun invalidDropDoesNotChangeEitherLocation() {
        assertNull(plan(Offset(400f,719f)))
        assertNull(plan(Offset(400f,690f)))
        assertNull(plan(Offset(0f,400f)))
        assertNull(plan(installed = false))
    }
    @Test fun desktopToDockPinsBeforeRemovingShortcut() {
        assertEquals(DesktopDockDropAction.PIN_AND_REMOVE, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.REMOVE_DUPLICATE, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,true,true,8,8))
        assertEquals(DesktopDockDropAction.FULL, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,true,false,8,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.NONE,100f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.DESKTOP,100f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,5f,12f,true,false,3,8))
        assertEquals(DesktopDockDropAction.CANCEL, DesktopDockDropPolicy.action(SpotlightDropTarget.DOCK,100f,12f,false,false,3,8))
    }
}
