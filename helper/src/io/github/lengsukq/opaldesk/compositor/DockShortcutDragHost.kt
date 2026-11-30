package io.github.lengsukq.opaldesk.compositor

import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.ui.*
import io.github.lengsukq.opaldesk.widgets.DesktopPlacementStore
import kotlinx.coroutines.delay

internal data class DockDesktopDropPlan(val addShortcut: Boolean, val removePin: Boolean)

internal object DockDesktopDropPolicy {
    fun plan(position: Offset, start: Offset, desktop: Rect?, dock: Rect?, minimumDistance: Float,
             installed: Boolean, alreadyOnDesktop: Boolean, pinned: Boolean): DockDesktopDropPlan? {
        if (!installed || (position - start).getDistance() < minimumDistance ||
            SpotlightDropPolicy.target(position, desktop, dock) != SpotlightDropTarget.DESKTOP) return null
        return DockDesktopDropPlan(!alreadyOnDesktop, pinned)
    }
}

internal enum class DesktopDockDropAction { PIN_AND_REMOVE, REMOVE_DUPLICATE, FULL, CANCEL }

internal object DesktopDockDropPolicy {
    fun action(target: SpotlightDropTarget, distance: Float, minimumDistance: Float, onDesktop: Boolean, pinned: Boolean, pinCount: Int, limit: Int): DesktopDockDropAction = when {
        !onDesktop || distance < minimumDistance || target != SpotlightDropTarget.DOCK -> DesktopDockDropAction.CANCEL
        pinned -> DesktopDockDropAction.REMOVE_DUPLICATE
        pinCount >= limit -> DesktopDockDropAction.FULL
        else -> DesktopDockDropAction.PIN_AND_REMOVE
    }
}

/** Dock and desktop gestures share lift/landing feedback; transfers move shortcuts, never apps. */
@Composable
internal fun DockShortcutDragHost(
    ui: WorkspaceUiState,
    density: Float,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val drag = remember { SpotlightDragController() }
    val desktopDrag = remember { SpotlightDragController() }
    var desktopLanding by remember { mutableStateOf<SpotlightDragItem?>(null) }
    var desktopLandingCenter by remember { mutableStateOf<Offset?>(null) }
    var desktopLandingTarget by remember { mutableStateOf(SpotlightDropTarget.NONE) }
    var landing by remember { mutableStateOf<SpotlightDragItem?>(null) }
    var landingCenter by remember { mutableStateOf<Offset?>(null) }
    var accepted by remember { mutableStateOf(false) }
    val isZh = ctx.resources.configuration.locales[0].language == "zh"
    val grid = ui.desktopDropGrid

    SideEffect {
        drag.onDrop = { item ->
            val latestGrid = ui.desktopDropGrid
            val plan = if (enabled) DockDesktopDropPolicy.plan(
                item.position, item.start, latestGrid?.bounds, drag.sourceBounds, 12f * density,
                ui.allApps.any { it.appKey == item.appKey },
                item.appKey in AppPrefs.getDesktopShortcuts(ctx),
                item.appKey in AppPrefs.getDockPinnedPackages(ctx),
            ) else null
            accepted = plan != null
            landingCenter = if (plan == null) item.start else if (plan.addShortcut) latestGrid?.cellCenter(item.position) else item.position
            drag.settling = true
            landing = item
            // Commit only after a valid release. Existing desktop shortcuts keep their positions.
            if (plan != null && latestGrid != null) {
                if (plan.addShortcut) {
                    val (col, row) = latestGrid.cellAt(item.position)
                    DesktopPlacementStore.place(ctx, latestGrid.slot, latestGrid.cols, "app_${item.appKey}", col, row)
                    AppPrefs.toggleDesktopShortcut(ctx, item.appKey)
                }
                if (plan.removePin) AppPrefs.toggleDockPin(ctx, item.appKey)
            }
        }
    }
    SideEffect {
        desktopDrag.onDrop = { item ->
            val latestGrid = ui.desktopDropGrid
            val dock = drag.sourceBounds
            val target = SpotlightDropPolicy.target(item.position, latestGrid?.bounds, dock)
            val distance = (item.position - item.start).getDistance()
            val pins = AppPrefs.getDockPinnedPackages(ctx)
            val exists = item.appKey in AppPrefs.getDesktopShortcuts(ctx)
            val action = DesktopDockDropPolicy.action(target, distance, 12f * density, enabled && exists, item.appKey in pins, pins.size, AppPrefs.MAX_DOCK_PINNED)
            val moved = when (action) {
                DesktopDockDropAction.PIN_AND_REMOVE -> AppPrefs.toggleDockPin(ctx, item.appKey) == AppPrefs.DockPinResult.ADDED
                DesktopDockDropAction.REMOVE_DUPLICATE -> true
                DesktopDockDropAction.FULL -> { Toast.makeText(ctx, ctx.getString(R.string.workspace_dock_limit, AppPrefs.MAX_DOCK_PINNED), Toast.LENGTH_SHORT).show(); false }
                DesktopDockDropAction.CANCEL -> false
            }
            desktopLandingTarget = SpotlightDropTarget.NONE
            desktopLandingCenter = item.start
            if (moved) {
                // Never delete the desktop shortcut before confirming the Dock pin exists.
                if (item.appKey in AppPrefs.getDesktopShortcuts(ctx)) AppPrefs.toggleDesktopShortcut(ctx, item.appKey)
                desktopLandingTarget = SpotlightDropTarget.DOCK
                desktopLandingCenter = item.position
            } else if (enabled && exists && distance >= 12f * density && target == SpotlightDropTarget.DESKTOP && latestGrid != null) {
                val (c,r) = latestGrid.cellAt(item.position)
                DesktopPlacementStore.place(ctx,latestGrid.slot,latestGrid.cols,"app_\${item.appKey}",c,r)
                desktopLandingTarget = SpotlightDropTarget.DESKTOP
                desktopLandingCenter = latestGrid.cellCenter(item.position)
            }
            desktopDrag.settling = true
            desktopLanding = item
        }
    }
    LaunchedEffect(desktopLanding) {
        if (desktopLanding != null) { delay(190L); desktopLanding = null; desktopDrag.settling = false }
    }
    LaunchedEffect(landing) {
        if (landing != null) {
            delay(190L)
            landing = null
            drag.settling = false
        }
    }
    LaunchedEffect(enabled) {
        if (!enabled) { drag.cancel(); landing = null; drag.settling = false; desktopDrag.cancel(); desktopLanding = null; desktopDrag.settling = false }
    }

    CompositionLocalProvider(LocalDockShortcutDrag provides if (enabled) drag else null,
        LocalDesktopShortcutDrag provides if (enabled) desktopDrag else null) { content() }
    (desktopLanding ?: desktopDrag.item)?.let { item ->
        val target = if (desktopLanding != null) desktopLandingTarget else SpotlightDropPolicy.target(item.position, grid?.bounds, drag.sourceBounds)
        SpotlightDropFeedback(item, drag.sourceBounds, grid, target, isZh, desktopLanding != null,
            settleCenter = desktopLandingCenter.takeIf { desktopLanding != null })
    }
    (landing ?: drag.item)?.let { item ->
        val target = if (landing != null) {
            if (accepted) SpotlightDropTarget.DESKTOP else SpotlightDropTarget.NONE
        } else SpotlightDropPolicy.target(item.position, grid?.bounds, drag.sourceBounds)
        SpotlightDropFeedback(item, null, grid, target, isZh, landing != null,
            settleCenter = landingCenter.takeIf { landing != null },
            showGridTarget = landing == null || (accepted && landingCenter != item.position))
    }
}
