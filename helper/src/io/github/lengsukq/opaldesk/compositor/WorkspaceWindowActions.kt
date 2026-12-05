package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry

internal data class StageGroupSwitchRequest(val groupId: Int, val focusId: Int? = null)
internal data class StageSnapRequest(val windowId: Int, val presentation: String)
internal data class StageSnapPlan(val frames: Map<Int, WindowRect>, val assist: StageSplitAssist? = null)

/** Shared policy for UI entry points. Stage layout remains owned by StageManagerHost. */
internal object WorkspaceWindowActions {
    fun scopedWindows(scene: CompositorScene, ui: WorkspaceUiState): List<CompositorWindow> =
        if (!ui.stageRequested) scene.windows else scene.windows.filter { it.windowId in ui.stage.groups?.active?.windows.orEmpty() }

    fun tilingWindowCount(scene: CompositorScene, ui: WorkspaceUiState): Int =
        if (!ui.stageRequested) scene.windows.size else scopedWindows(scene, ui).count { !it.isMinimized && !it.isFullscreen }

    fun closeAll(scene: CompositorScene, ui: WorkspaceUiState, removeTasks: Boolean) {
        if (!ui.stageRequested) BridgeClient.closeAllWindowsAsync(removeTasks = removeTasks)
        else if (!ui.stage.busy) scopedWindows(scene, ui).forEach {
            BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.CLOSE)
        }
    }

    fun minimizeAll(scene: CompositorScene, ui: WorkspaceUiState) {
        if (!ui.stageRequested) minimizeAllVisibleWindows(scene)
        else if (!ui.stage.busy) scopedWindows(scene, ui).filterNot { it.isMinimized }.forEach {
            BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.MINIMIZE)
        }
    }

    /** Returns true when stage owns the action, even if temporarily busy. Never fall through to desktop IPC. */
    fun requestSnap(ui: WorkspaceUiState, windowId: Int, presentation: String): Boolean {
        if (!ui.stageRequested) return false
        if (!ui.stage.busy && ui.stage.groups?.groups?.any { windowId in it.windows } == true) {
            ui.stage.snapRequest = StageSnapRequest(windowId, presentation)
        }
        return true
    }

    fun requestTiling(ui: WorkspaceUiState, layout: WindowTilingLayout): Boolean {
        if (!ui.stageRequested) return false
        if (!ui.stage.busy && ui.stage.groups != null) ui.stage.tilingRequest = layout
        return true
    }

    fun focus(ui: WorkspaceUiState, window: CompositorWindow) {
        if (ui.stageRequested) {
            if (ui.stage.busy) return
            val groups = ui.stage.groups
            val owner = groups?.groups?.firstOrNull { window.windowId in it.windows }
            if (owner != null && owner.id != groups.activeId) {
                ui.stage.switchRequest = StageGroupSwitchRequest(owner.id, window.windowId)
                return
            }
        }
        BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.FOCUS)
    }

    fun selectSplitCompanion(ui: WorkspaceUiState, appKey: String, scene: CompositorScene): Boolean {
        if (!ui.stageRequested || ui.stage.busy) return false
        val assist = ui.stage.splitAssist ?: return false
        if (scene.windows.any { it.windowId == assist.anchorId && it.appKey == appKey }) return true
        if (ui.stage.groups?.activeId != assist.groupId) return false
        ui.dismissAllPopovers()
        ui.stage.splitSelection = StageSplitSelection(assist, appKey)
        return true
    }

    fun snap(ui: WorkspaceUiState, window: CompositorWindow, presentation: String,
        canvasW: Int, canvasH: Int, density: Float, dockInsetDp: Float, topBarDp: Float) {
        if (requestSnap(ui, window.windowId, presentation)) return
        if (presentation == BridgeProtocol.Presentation.MAXIMIZED) {
            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.TOGGLE_MAXIMIZE)
            return
        }
        val r = CompositorGeometry.computeSnapPreviewRect(presentation, canvasW, canvasH, density, dockInsetDp, topBarDp)
        BridgeClient.updateWindowFrameAsync(window.windowId, r.left, r.top, r.right, r.bottom, presentation)
    }
}

internal object StageQuickLayoutPolicy {
    fun canApplyPreset(layout: WindowTilingLayout, count: Int): Boolean =
        count > 0 && (layout == WindowTilingLayout.CASCADE || count <= layout.maxSlots) &&
            (count > 1 || layout == WindowTilingLayout.SPLIT_2_COLS || layout == WindowTilingLayout.SPLIT_2_MAIN_SIDE)

    fun snap(groupId: Int, ids: List<Int>, request: StageSnapRequest, area: WindowRect, gap: Int): StageSnapPlan? {
        if (request.windowId !in ids) return null
        val anchor = StageWorkspaceLayout.snap(area, request.presentation, gap)
        val opposite = when (request.presentation) {
            BridgeProtocol.Presentation.SNAP_LEFT -> BridgeProtocol.Presentation.SNAP_RIGHT
            BridgeProtocol.Presentation.SNAP_RIGHT -> BridgeProtocol.Presentation.SNAP_LEFT
            else -> null
        }
        if (opposite == null || anchor == area) return StageSnapPlan(mapOf(request.windowId to anchor))
        val vacant = StageWorkspaceLayout.snap(area, opposite, gap)
        if (ids.size == 1) return StageSnapPlan(mapOf(request.windowId to anchor),
            StageSplitAssist(groupId, request.windowId, anchor, vacant))
        return StageSnapPlan(mapOf(request.windowId to anchor) +
            StageWorkspaceLayout.defaultFrames(ids.filterNot { it == request.windowId }, vacant, gap))
    }
}
