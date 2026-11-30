package io.github.lengsukq.opaldesk.widgets

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.github.lengsukq.opaldesk.compositor.SpotlightDropPolicy
import io.github.lengsukq.opaldesk.compositor.SpotlightDropTarget
import io.github.lengsukq.opaldesk.prefs.DockPosition
import org.junit.Assert.*
import org.junit.Test

class DesktopPlacementTest {
    @Test fun adaptiveWidgetMoveReflowsAndRetainsSize() {
        val a = DesktopWidgetInstance("a", DesktopWidgetType.CLOCK_TIMER,0,0,4,2)
        val b = DesktopWidgetInstance("b", DesktopWidgetType.CLOCK_TIMER,4,0,4,2)
        val placed = DesktopWidgetGridMath.computePortraitLayout(listOf(a,b),4,8,linkedMapOf("widget_b" to (0 to 0)))
        assertEquals(0,placed.first { it.id == "b" }.row)
        assertEquals(2,placed.first { it.id == "a" }.row)
        assertTrue(placed.all { DesktopWidgetGridMath.canPlace(it,placed) })
        assertEquals(2,placed.first { it.id == "b" }.rowSpan)
    }
    @Test fun shortcutsCanBePlacedBeforeOrBesideWidgetsWithoutOverlaps() {
        val w = DesktopWidgetInstance("a",DesktopWidgetType.CLOCK_TIMER,0,2,2,2)
        val keys = listOf("builtin_dex_settings","app_a","app_b")
        val placed = DesktopPlacementMath.shortcutSlots(keys,listOf(w),linkedMapOf("app_a" to (2 to 2),"app_b" to (2 to 2)),4,8,true)
        assertEquals(2 to 2,placed[1])
        assertEquals(3,placed.toSet().size)
        assertTrue(placed.none { (c,r) -> c in 0..1 && r in 2..3 })
    }
    @Test fun spotlightTargetTracksAllDockEdgesAndRejectsOutside() {
        val desktop = Rect(10f,40f,990f,690f)
        val dock = SpotlightDropPolicy.dockBounds(1000f,760f,70f,DockPosition.BOTTOM)
        assertEquals(SpotlightDropTarget.DOCK,SpotlightDropPolicy.target(Offset(500f,730f),desktop,dock))
        assertEquals(SpotlightDropTarget.DESKTOP,SpotlightDropPolicy.target(Offset(300f,300f),desktop,dock))
        assertEquals(SpotlightDropTarget.NONE,SpotlightDropPolicy.target(Offset(500f,20f),desktop,dock))
        assertEquals(SpotlightDropTarget.DOCK,SpotlightDropPolicy.target(Offset(15f,300f),desktop,SpotlightDropPolicy.dockBounds(1000f,760f,70f,DockPosition.LEFT)))
        assertEquals(SpotlightDropTarget.DOCK,SpotlightDropPolicy.target(Offset(990f,300f),desktop,SpotlightDropPolicy.dockBounds(1000f,760f,70f,DockPosition.RIGHT)))
        assertEquals(SpotlightDropTarget.DOCK,SpotlightDropPolicy.target(Offset(500f,15f),desktop,SpotlightDropPolicy.dockBounds(1000f,760f,70f,DockPosition.TOP)))
    }
    @Test fun screenDropUsesScrolledGridOrigin() {
        val grid = DesktopDropGrid(Rect(0f,100f,400f,700f),Offset(0f,-100f),100f,100f,4,0)
        assertEquals(1 to 3,grid.cellAt(Offset(125f,225f)))
        assertEquals(Offset(150f,250f),grid.cellCenter(Offset(125f,225f)))
    }
}
