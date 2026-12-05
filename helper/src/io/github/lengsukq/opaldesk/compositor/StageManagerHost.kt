package io.github.lengsukq.opaldesk.compositor

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.graphics.Color
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.performWindowActionSync
import io.github.lengsukq.opaldesk.updateWindowFrameSync
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.TaskLayoutPresetStore
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Stage Manager is an opt-in desktop window mode. It reuses daemon minimize/focus rather
 * than opening, closing, or reallocating apps itself. A group switch is serialized;
 * failures compensate completed IPC actions before accepting another switch.
 */
@Composable
internal fun StageManagerHost(
    ui: WorkspaceUiState,
    scene: CompositorScene,
    connected: Boolean,
    showPanel: Boolean,
    railWidthDp: Float,
    towardRight: Boolean,
    canvasW: Int,
    canvasH: Int,
    stageWorkArea: WindowRect?,
    railTopInsetDp: Float,
    railBottomInsetDp: Float,
    railSideInsetDp: Float,
    railRightInsetDp: Float,
    autoHideRail: Boolean,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val language by AppPrefs.languagePrefFlow.collectAsState()
    val zh = io.github.lengsukq.opaldesk.settings.isDexSettingsZh(language)
    fun label(zhText: String, en: String) = if (zh) zhText else en
    var draft by remember { mutableStateOf("") }
    var menuAnchor by remember { mutableStateOf(Offset.Zero) }
    var draggingId by remember { mutableStateOf<Int?>(null) }
    var dragPosition by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val currentState by rememberUpdatedState(ui.stage.groups)
    val currentBusy by rememberUpdatedState(ui.stage.busy)
    val state = ui.stage.groups
    val busy = ui.stage.busy

    fun planForGroup(groupId: Int, windows: List<io.github.lengsukq.opaldesk.protocol.CompositorWindow>): Pair<StageLayoutStamp, Map<Int, WindowRect>>? {
        val area = stageWorkArea ?: return null
        val ids = windows.map { it.windowId }.sorted()
        val stamp = StageLayoutStamp(area, ids.toSet())
        if (ui.stage.layoutStamps[groupId] == stamp || ui.stage.layoutFailures[groupId] == stamp) return null
        val pending = ui.stage.pendingSplit?.takeIf { it.assist.groupId == groupId }
        val companion = pending?.let { selection -> windows.firstOrNull { it.appKey == selection.appKey && it.windowId != selection.assist.anchorId } }
        val frames = if (pending != null && companion != null && pending.assist.anchorId in ids && ids.size == 2) {
            mapOf(pending.assist.anchorId to StageWorkspaceLayout.clamp(pending.assist.anchor, area),
                companion.windowId to StageWorkspaceLayout.clamp(pending.assist.vacant, area))
        } else StageWorkspaceLayout.planRemembered(ids, area, with(density) { 8.dp.roundToPx() }, ui.stage.savedLayouts[groupId])
        return stamp to frames
    }

    fun placeActiveWindows(active: StageTaskGroups) {
        if (!connected || ui.stage.busy || !ui.stageRequested) return
        val snapshot = BridgeClient.sceneFlow.value
        val visible = snapshot.visibleWindows.filter { it.windowId in active.active.windows }
        val (stamp, frames) = planForGroup(active.activeId, visible) ?: return
        // Stage layout is a transient daemon frame command. It neither changes the
        // saved ordinary desktop geometry nor raises windows during automatic layout.
        if (frames.isEmpty()) { ui.stage.layoutStamps[active.activeId] = stamp; return }
        ui.stage.busy = true
        visible.filter { frames[it.windowId] != it.frame }.forEach { LiveWindowPreviewRegistry.armResizeBridgeSync(it.windowId) }
        scope.launch {
            try {
                val applied = withContext(Dispatchers.IO) {
                    val success = mutableSetOf<Int>()
                    for ((id, frame) in frames) {
                        if (applyStageFrameWithRetry(id, frame)) success.add(id)
                    }
                    BridgeClient.refreshSceneSnapshot()
                    success
                }
                ui.stage.managedWindows.addAll(applied)
                if (applied.size == frames.size) {
                    ui.stage.layoutStamps[active.activeId] = stamp
                    ui.stage.layoutFailures.remove(active.activeId)
                    if (ui.stage.pendingSplit?.assist?.groupId == active.activeId && frames.size == 2) ui.stage.pendingSplit = null
                } else {
                    ui.stage.layoutFailures[active.activeId] = stamp
                    Toast.makeText(ctx, label("部分窗口未能调整，使用整理布局重试", "Some windows could not fit; retry with a layout preset"), Toast.LENGTH_SHORT).show()
                }
            } finally {
                ui.stage.busy = false
            }
        }
    }

    fun transition(next: StageTaskGroups, target: Int, disable: Boolean = false, explicit: Boolean = false, afterSuccess: () -> Unit = {}) {
        if (ui.stage.busy || !connected) return
        val current = ui.stage.groups ?: return
        val latest = BridgeClient.sceneFlow.value
        val existing = latest.windows.map { it.windowId }.toSet()
        val visible = latest.visibleWindows.map { it.windowId }.toSet()
        val planned = if (disable) StageTransition(emptySet(), current.hiddenByStage intersect existing)
            else next.transition(target, visible) ?: return
        val targetMembers = next.groups.firstOrNull { it.id == target }?.windows.orEmpty()
        val selectedCompanion = ui.stage.pendingSplit?.takeIf { it.assist.groupId == target }?.let { selection ->
            latest.windows.firstOrNull { it.appKey == selection.appKey && it.windowId in targetMembers }?.windowId
        }
        val change = when {
            !disable && selectedCompanion != null && selectedCompanion !in visible -> planned.copy(restore = planned.restore + selectedCompanion)
            !disable && explicit && planned.restore.isEmpty() && (targetMembers intersect visible).isEmpty() -> planned.copy(restore = targetMembers intersect existing)
            else -> planned
        }
        val targetVisible = (visible - change.minimize) + change.restore
        val layout = if (disable) null else planForGroup(target, latest.windows.filter { it.windowId in targetVisible && it.windowId in targetMembers })
        val targetFrames = layout?.second.orEmpty()
        ui.stage.busy = true
        val outgoing = latest.windows.filter { it.windowId in change.minimize }.take(6).mapNotNull { win ->
            LiveWindowPreviewRegistry.captureLivePreview(win.windowId)?.takeUnless { it.isRecycled }?.let {
                StageWindowGhost(win.windowId, win.frame, it, ui.stage.dropTargets[next.groups.firstOrNull { group -> win.windowId in group.windows }?.id], false)
            }
        }
        val incoming = latest.windows.filter { it.windowId in change.restore }.take(6).mapNotNull { win ->
            LiveWindowPreviewRegistry.getCachedPreview(win.windowId)?.takeUnless { it.isRecycled }?.let {
                StageWindowGhost(win.windowId, targetFrames[win.windowId] ?: win.frame, it, ui.stage.dropTargets[target], true)
            }
        }
        ui.stage.ghosts = outgoing + incoming
        val managed = ui.stage.managedWindows.toSet()
        val priorFocus = latest.focusedWindow?.windowId
        val savedFocus = ui.stage.savedLayouts[target]?.focusId
        scope.launch {
            try {
            val outcome = withContext(Dispatchers.IO) {
                val stageApplied = mutableSetOf<Int>()
                val minimized = mutableSetOf<Int>()
                val restored = mutableSetOf<Int>()
                var ok = true
                for (id in change.minimize) {
                    if (BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.MINIMIZE)) minimized.add(id)
                    else { ok = false; break }
                }
                if (ok && !disable) {
                    // Fit the incoming task before it becomes visible, eliminating the
                    // small-window flash on a first switch.
                    for ((id, frame) in targetFrames) {
                        if (applyStageFrameWithRetry(id, frame)) stageApplied.add(id)
                        else { ok = false; break }
                    }
                }
                if (ok) {
                    val ordered = latest.windows.filter { it.windowId in change.restore }.sortedBy { it.zOrder }
                    for (win in ordered) {
                        if (BridgeClient.performWindowActionSync(win.windowId, BridgeProtocol.WinAction.FOCUS)) restored.add(win.windowId)
                        else { ok = false; break }
                    }
                }
                if (ok && !disable) {
                    val focus = savedFocus?.takeIf { it in targetVisible && it in targetMembers }
                    if (focus != null) BridgeClient.performWindowActionSync(focus, BridgeProtocol.WinAction.FOCUS)
                }
                if (!ok) {
                    // Roll back geometry as well as visibility. A failed newly managed
                    // window releases its transient stage state; existing stage windows keep theirs.
                    for (id in stageApplied.toList()) {
                        val prior = latest.windows.firstOrNull { it.windowId == id } ?: continue
                        val reverted = if (id in managed) applyStageFrameWithRetry(id, prior.frame)
                            else BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE)
                        if (reverted && id !in managed) stageApplied.remove(id)
                    }
                    for (id in restored.toList()) if (BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.MINIMIZE)) restored.remove(id)
                    for (id in minimized.toList()) if (BridgeClient.performWindowActionSync(id, BridgeProtocol.WinAction.FOCUS)) minimized.remove(id)
                    priorFocus?.let { BridgeClient.performWindowActionSync(it, BridgeProtocol.WinAction.FOCUS) }
                }
                val failedRestore = mutableSetOf<Int>()
                if (ok && disable) {
                    // Restore both visible and manually minimized stage windows without focusing them.
                    for (id in managed intersect existing) {
                        if (!BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE) && !BridgeClient.updateWindowFrameSync(id, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE)) failedRestore.add(id)
                    }
                }
                BridgeClient.refreshSceneSnapshot()
                StageSwitchResult(ok, minimized.toSet(), restored.toSet(), stageApplied, failedRestore)
            }
            ui.stage.managedWindows.addAll(outcome.stageApplied)
            if (layout != null && outcome.ok && outcome.stageApplied.containsAll(targetFrames.keys)) {
                ui.stage.layoutStamps[target] = layout.first
                ui.stage.layoutFailures.remove(target)
                if (ui.stage.pendingSplit?.assist?.groupId == target && targetFrames.size == 2) ui.stage.pendingSplit = null
            } else if (layout != null && !outcome.ok) ui.stage.layoutFailures[target] = layout.first
            if (outcome.ok) {
                ui.stage.groups = if (disable) null else next.applied(target, outcome.minimized, outcome.restored)
                if (disable) {
                    ui.stage.layoutStamps.clear()
                    ui.stage.savedLayouts.clear()
                    ui.stage.layoutFailures.clear()
                    ui.stage.clearTransientRequests()
                    ui.stage.managedWindows.clear()
                    ui.stage.managedWindows.addAll(outcome.failedRestore)
                    ui.stage.railRevealed = false
                    if (outcome.failedRestore.isNotEmpty()) Toast.makeText(ctx, label("部分原窗口布局未恢复", "Some original layouts could not be restored"), Toast.LENGTH_SHORT).show()
                }
            } else {
                ui.stage.ghosts = emptyList()
                ui.stage.groups = current.applied(current.activeId, outcome.minimized, outcome.restored)
                ui.stageRequested = true
                ui.stage.splitAssist = null
                ui.stage.pendingSplit = null
                Toast.makeText(ctx, label("任务组切换失败，已尝试恢复窗口", "Group switch failed; window recovery attempted"), Toast.LENGTH_SHORT).show()
            }
            if (outcome.ok) afterSuccess()
            } finally { ui.stage.busy = false }
        }
    }

    LaunchedEffect(connected, ui.stageRequested, busy, scene, stageWorkArea) {
        if (!connected) {
            if (!busy) { ui.stageRequested = false; ui.stage.ghosts = emptyList(); ui.stage.clearTransientRequests() }
            return@LaunchedEffect
        }
        if (busy) return@LaunchedEffect
        val current = ui.stage.groups
        if (current == null && ui.stage.managedWindows.isNotEmpty()) {
            // A failed exit restore remains pending instead of being silently forgotten.
            // Retry once on the next scene/connection change; avoid a tight busy loop.
            val existing = scene.windows.map { it.windowId }.toSet()
            val pending = ui.stage.managedWindows intersect existing
            ui.stage.managedWindows.retainAll(existing)
            if (pending.isNotEmpty()) {
                val recovered = withContext(Dispatchers.IO) {
                    pending.filter { BridgeClient.updateWindowFrameSync(it, 0, 0, 0, 0, BridgeProtocol.Presentation.STAGE_RESTORE) }
                }
                ui.stage.managedWindows.removeAll(recovered.toSet())
            }
            if (ui.stage.managedWindows.isNotEmpty()) return@LaunchedEffect
        }
        if (ui.stageRequested && current == null) {
            val initial = StageTaskGroups.startDesktop(scene.windows.map { it.windowId }, scene.focusedWindow?.windowId, scene.visibleWindows.map { it.windowId }.toSet()) { label("任务组 $it", "Group $it") }
            ui.stage.groups = initial
            transition(initial, initial.activeId)
        } else if (!ui.stageRequested && current != null) {
            transition(current, current.activeId, disable = true)
        } else if (current != null) {
            val existing = scene.windows.map { it.windowId }.toSet()
            val visible = scene.visibleWindows.map { it.windowId }.toSet()
            ui.stage.managedWindows.retainAll(existing)
            ui.stage.layoutStamps.keys.retainAll(current.groups.map { it.id }.toSet())
            ui.stage.savedLayouts.keys.retainAll(current.groups.map { it.id }.toSet())
            ui.stage.layoutFailures.keys.retainAll(current.groups.map { it.id }.toSet())
            val joinIds = scene.windows.filter { it.appKey == ui.stage.joinNextAppKey }.map { it.windowId }.toSet()
            val prepared = if (joinIds.isNotEmpty()) current.joinUnassigned(joinIds).also { ui.stage.joinNextAppKey = null } else current
            val next = prepared.reconcileDesktop(existing, visible, scene.focusedWindow?.windowId) { label("任务组 $it", "Group $it") }
            if (next.first.activeId != current.activeId || next.second != current.activeId || next.first.transition(next.second, visible)?.minimize?.isNotEmpty() == true) {
                transition(next.first, next.second)
            } else {
                if (next.first != current) ui.stage.groups = next.first
                val area = stageWorkArea
                val activeWindows = scene.visibleWindows.filter { it.windowId in next.first.active.windows && !it.isFullscreen }
                val stamp = ui.stage.layoutStamps[next.first.activeId]
                if (area != null && stamp == StageLayoutStamp(area, activeWindows.map { it.windowId }.toSet()) && activeWindows.isNotEmpty()) {
                    val frames = activeWindows.associate { it.windowId to it.frame }
                    val defaults = StageWorkspaceLayout.defaultFrames(frames.keys.sorted(), area, with(density) { 8.dp.roundToPx() })
                    ui.stage.savedLayouts[next.first.activeId] = StageSavedLayout(area, frames,
                        scene.focusedWindow?.windowId?.takeIf { it in frames }, frames != defaults)
                }
                placeActiveWindows(next.first)
            }
        }
    }
    val request = ui.stage.moveRequest
    val frameRequest = ui.stage.frameRequest
    val tilingRequest = ui.stage.tilingRequest
    val snapRequest = ui.stage.snapRequest
    LaunchedEffect(frameRequest, tilingRequest, snapRequest, busy, connected) {
        if (ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        val active = ui.stage.groups ?: return@LaunchedEffect
        val area = stageWorkArea ?: return@LaunchedEffect
        if (frameRequest == null && tilingRequest == null && snapRequest == null) return@LaunchedEffect
        ui.stage.frameRequest = null
        ui.stage.tilingRequest = null
        ui.stage.snapRequest = null
        val snapshot = BridgeClient.sceneFlow.value
        if (snapRequest != null) {
            val owner = active.groups.firstOrNull { snapRequest.windowId in it.windows } ?: return@LaunchedEffect
            if (owner.id != active.activeId) {
                transition(active, owner.id, explicit = true, afterSuccess = { ui.stage.snapRequest = snapRequest })
                return@LaunchedEffect
            }
            if (snapshot.visibleWindows.none { it.windowId == snapRequest.windowId }) {
                ui.stage.busy = true
                scope.launch {
                    try {
                        val ok = withContext(Dispatchers.IO) {
                            BridgeClient.performWindowActionSync(snapRequest.windowId, BridgeProtocol.WinAction.FOCUS).also {
                                BridgeClient.refreshSceneSnapshot()
                            }
                        }
                        if (ok && BridgeClient.sceneFlow.value.visibleWindows.any { it.windowId == snapRequest.windowId }) ui.stage.snapRequest = snapRequest
                    } finally { ui.stage.busy = false }
                }
                return@LaunchedEffect
            }
        }
        val windows = snapshot.visibleWindows.filter { it.windowId in active.active.windows && !it.isFullscreen }
        val before = windows.associate { it.windowId to it.frame }
        val snapPlan = snapRequest?.let { StageQuickLayoutPolicy.snap(active.activeId, windows.map { it.windowId }, it, area, with(density) { 8.dp.roundToPx() }) }
        if (snapRequest != null && snapPlan == null) return@LaunchedEffect
        if (tilingRequest != null && !StageQuickLayoutPolicy.canApplyPreset(tilingRequest, windows.size)) return@LaunchedEffect
        // A two-window preset with only one visible app previously returned the full
        // work area, making the split button appear to do nothing. Reuse split assist.
        val splitAssist = snapPlan?.assist ?: if (snapRequest == null && frameRequest == null && windows.size == 1 &&
            (tilingRequest == WindowTilingLayout.SPLIT_2_COLS || tilingRequest == WindowTilingLayout.SPLIT_2_MAIN_SIDE)) {
            val fraction = if (tilingRequest == WindowTilingLayout.SPLIT_2_MAIN_SIDE) 2f / 3f else .5f
            StageWorkspaceLayout.splitPair(area, area.left + (area.width * fraction).roundToInt(),
                with(density) { 8.dp.roundToPx() })?.let { (anchor, vacant) ->
                StageSplitAssist(active.activeId, windows.single().windowId, anchor, vacant)
            }
        } else null
        val desired = snapPlan?.frames ?: frameRequest?.filterKeys { it in before }
            ?: splitAssist?.let { mapOf(it.anchorId to it.anchor) }
            ?: tilingRequest?.let { StageWorkspaceLayout.tiling(it, windows.sortedByDescending { win -> win.zOrder }.map { win -> win.windowId }, area, density.density) }.orEmpty()
        if (desired.isEmpty()) return@LaunchedEffect
        ui.stage.busy = true
        ui.stage.splitAssist = null
        desired.keys.forEach { LiveWindowPreviewRegistry.armResizeBridgeSync(it) }
        scope.launch {
        try {
            val success = withContext(Dispatchers.IO) {
                val applied = mutableListOf<Int>()
                for ((id, raw) in desired) {
                    if (applyStageFrameWithRetry(id, StageWorkspaceLayout.clamp(raw, area))) applied.add(id) else break
                }
                if (applied.size != desired.size) applied.forEach { id -> before[id]?.let { applyStageFrameWithRetry(id, it) } }
                BridgeClient.refreshSceneSnapshot()
                applied.size == desired.size
            }
            if (success) {
                ui.stage.managedWindows.addAll(desired.keys)
                ui.stage.layoutStamps[active.activeId] = StageLayoutStamp(area, before.keys)
                ui.stage.layoutFailures.remove(active.activeId)
                if (splitAssist != null && ui.stage.groups?.activeId == active.activeId) {
                    ui.stage.splitAssist = splitAssist
                }
            } else Toast.makeText(ctx, label("布局调整失败", "Layout adjustment failed"), Toast.LENGTH_SHORT).show()
        } finally { ui.stage.busy = false }
        }
    }
    val selection = ui.stage.splitSelection
    LaunchedEffect(selection, busy) {
        if (selection == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.splitSelection = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        if (current.activeId != selection.assist.groupId || selection.assist.anchorId !in current.active.windows) return@LaunchedEffect
        ui.stage.pendingSplit = selection
        ui.stage.appDropRequest = selection.appKey to current.activeId
    }
    val appDrop = ui.stage.appDropRequest
    LaunchedEffect(appDrop, busy) {
        if (appDrop == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.appDropRequest = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        val (appKey, target) = appDrop
        if (current.groups.none { it.id == target }) { ui.stage.pendingSplit = null; return@LaunchedEffect }
        val running = BridgeClient.sceneFlow.value.windows.firstOrNull { it.appKey == appKey }
        val entry = ui.allApps.firstOrNull { it.appKey == appKey }
        if (running != null) {
            val next = current.moveWindow(running.windowId, target)
            transition(next, target, explicit = true, afterSuccess = {
                BridgeClient.sendWindowActionAsync(running.windowId, BridgeProtocol.WinAction.FOCUS)
            })
        } else if (entry != null) {
            transition(current, target, afterSuccess = {
                ui.stage.joinNextAppKey = entry.appKey
                AppPrefs.recordAppLaunch(ctx, entry.appKey)
                scope.launch(Dispatchers.IO) {
                    val opened = BridgeClient.openWindow(entry.pkg, entry.activityClass, BridgeProtocol.Profile.AUTO, userId = entry.userId)
                    BridgeClient.refreshSceneSnapshot()
                    if (opened <= 0) withContext(Dispatchers.Main) { ui.stage.joinNextAppKey = null; ui.stage.pendingSplit = null }
                }
            })
        }
    }
    val switchRequest = ui.stage.switchRequest
    LaunchedEffect(switchRequest, busy) {
        if (switchRequest == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.switchRequest = null
        val focusId = switchRequest.focusId
        val targetId = switchRequest.groupId
        val current = ui.stage.groups ?: return@LaunchedEffect
        if (targetId != current.activeId && current.groups.any { it.id == targetId }) {
            ui.stage.splitAssist = null
            ui.stage.pendingSplit = null
            ui.stage.joinNextAppKey = null
            ui.stage.layoutFailures.remove(targetId)
            transition(current, targetId, explicit = true, afterSuccess = {
                if (focusId != null && current.groups.firstOrNull { it.id == targetId }?.windows?.contains(focusId) == true) {
                    BridgeClient.sendWindowActionAsync(focusId, BridgeProtocol.WinAction.FOCUS)
                }
            })
        }
    }
    LaunchedEffect(request, busy) {
        if (request == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.moveRequest = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        if (request.second == StageTaskGroups.NEW_GROUP_TARGET && current.active.windows == setOf(request.first)) {
            val replacement = current.groups.firstOrNull { it.id != current.activeId && it.windows.isNotEmpty() }
            if (replacement != null) transition(current, replacement.id)
            else if (current.groups.size < 16) transition(current.create(label("任务组 ${current.nextId}", "Group ${current.nextId}")), current.nextId)
            return@LaunchedEffect
        }
        val next = if (request.second == StageTaskGroups.NEW_GROUP_TARGET) current.splitWindow(request.first, label("任务组 ${current.nextId}", "Group ${current.nextId}")) else current.moveWindow(request.first, request.second)
        if (next == current && request.second == StageTaskGroups.NEW_GROUP_TARGET) {
            BridgeClient.sendWindowActionAsync(request.first, BridgeProtocol.WinAction.MINIMIZE)
        }
        if (next != current) transition(next, current.activeId)
    }
    val mergeRequest = ui.stage.mergeRequest
    LaunchedEffect(mergeRequest, busy) {
        if (mergeRequest == null || ui.stage.busy || !connected || !ui.stageRequested) return@LaunchedEffect
        ui.stage.mergeRequest = null
        val current = ui.stage.groups ?: return@LaunchedEffect
        transition(current.mergeIntoActive(mergeRequest), current.activeId)
    }
    // The rail belongs to the desktop, not to the popover stack.
    val inactive = state?.groups.orEmpty().filter { it.id != state?.activeId && it.windows.isNotEmpty() }
    val railVisible = connected && ui.stageRequested && showPanel && state != null
    val topRail = StageWorkspaceLayout.usesTopRail(canvasW, canvasH)
    DisposableEffect(railVisible, topRail) {
        onDispose {
            ui.stage.dropTargets.clear()
            ui.stage.hoverId = null
            ui.stage.railBounds = null
            ui.stage.menuGroupId = null
            draggingId = null
        }
    }
    if (!railVisible) { LaunchedEffect(Unit) { ui.stage.menuGroupId = null; draggingId = null }; return }
    val railWidth = railWidthDp.dp
    val originRef = remember { mutableStateOf(Offset.Zero) }
    val reveal = ui.stage.railRevealed || draggingId != null || ui.stage.hoverId != null
    val activeOverlaps = scene.visibleWindows.any { win ->
        val edge = with(density) { (railWidth + 10.dp).toPx() }
        if (topRail) win.frame.top < with(density) { (railTopInsetDp + StageWorkspaceLayout.TOP_RAIL_HEIGHT_DP).dp.toPx() }
        else if (towardRight) win.frame.right > canvasW - edge else win.frame.left < edge + with(density) { railSideInsetDp.dp.toPx() }
    }
    // A window may intentionally occupy the rail area. Keep a small edge handle
    // available rather than intercepting input over the application.
    val collapsed = (autoHideRail || activeOverlaps) && !reveal
    val slide by animateFloatAsState(if (collapsed) 0f else 1f, tween(230, easing = DesktopMotion.Ease), label = "stageRailReveal")
    LaunchedEffect(collapsed) {
        if (collapsed) { ui.stage.dropTargets.clear(); ui.stage.railBounds = null; ui.stage.menuGroupId = null }
    }
    LaunchedEffect(inactive.map { it.id }) {
        ui.stage.dropTargets.keys.retainAll(inactive.map { it.id }.toSet() + StageTaskGroups.NEW_GROUP_TARGET)
    }
    Box(modifier.fillMaxSize().onGloballyPositioned { originRef.value = it.positionInRoot() }) {
        val railAlignment = if (topRail) Alignment.TopCenter else if (towardRight) Alignment.CenterEnd else Alignment.CenterStart
        val railContainer = if (topRail) Modifier.align(railAlignment)
            .padding(top = (railTopInsetDp + 6f).dp, start = (railSideInsetDp + 6f).dp, end = (railRightInsetDp + 6f).dp)
            .fillMaxWidth()
        else Modifier.align(railAlignment)
            .padding(top = (railTopInsetDp + 6f).dp, bottom = (railBottomInsetDp + 6f).dp, start = (if (towardRight) 6f else railSideInsetDp + 6f).dp, end = (if (towardRight) railSideInsetDp + 6f else 6f).dp)
            .width(railWidth)
        Box(railContainer) {
        if (collapsed) {
            Box(
                Modifier.align(railAlignment)
                    .width(if (topRail) 64.dp else 16.dp).height(if (topRail) 16.dp else 64.dp).clip(RoundedCornerShape(8.dp))
                    .background(OpalPalette.GlassSurface)
                    .pointerInput(Unit) { awaitPointerEventScope { while (true) { if (awaitPointerEvent().type == PointerEventType.Enter) ui.stage.railRevealed = true } } }
                    .onTapOrContextAction(onPrimaryTap = { ui.stage.railRevealed = true }, onContextAction = { ui.stage.railRevealed = true }),
                contentAlignment = Alignment.Center
            ) {
                OpalText(if (topRail) "⌄" else if (towardRight) "‹" else "›", fontSize = 16.sp)
            }
        }
        val railContent: @Composable () -> Unit = {
            inactive.forEach { group ->
                key(group.id) {
                    val members = scene.windows.filter { it.windowId in group.windows }.sortedByDescending { it.zOrder }
                    val hovered = ui.stage.hoverId == group.id || (draggingId != null && draggingId != group.id && ui.stage.dropTargets[group.id]?.contains(dragPosition) == true)
                    var origin by remember { mutableStateOf(Offset.Zero) }
                    val scale by animateFloatAsState(if (hovered || draggingId == group.id) 1.06f else 1f, tween(160), label = "stageThumbnailScale")
                    val alpha by animateFloatAsState(if (draggingId == group.id) .45f else 1f, tween(140), label = "stageThumbnailAlpha")
                    Box((if (topRail) Modifier.width(railWidth) else Modifier.fillMaxWidth()).height(82.dp)
                        .onGloballyPositioned {
                            origin = it.positionInRoot()
                            if (!collapsed) ui.stage.dropTargets[group.id] = it.boundsInRoot()
                        }
                        .semantics { contentDescription = group.name }
                        .pointerHoverIcon(PointerIcon.Hand)
                        .onTapOrContextAction(group.id, onPrimaryTap = {
                            if (!collapsed) { ui.stage.menuGroupId = null; ui.stage.railRevealed = false; ui.stage.switchRequest = StageGroupSwitchRequest(group.id) }
                        }, onContextAction = { anchor ->
                            if (!busy && !collapsed) { ui.stage.menuGroupId = if (ui.stage.menuGroupId == group.id) null else group.id; draft = group.name; menuAnchor = anchor }
                        })
                        .pointerInput(group.id, collapsed, towardRight, topRail, canvasW, canvasH) {
                            if (collapsed) return@pointerInput
                            detectDragGestures(
                                onDragStart = { local ->
                                    if (!currentBusy) { draggingId = group.id; dragPosition = origin + local; ui.stage.menuGroupId = null }
                                },
                                onDrag = { change, delta ->
                                    if (draggingId == group.id) { change.consume(); dragPosition += delta }
                                },
                                onDragCancel = { draggingId = null },
                                onDragEnd = {
                                    if (draggingId == group.id) {
                                        val latest = currentState
                                        val rail = ui.stage.railBounds
                                        val position = dragPosition
                                        if (latest != null && rail != null && !currentBusy) {
                                            val inward = if (topRail) position.y > rail.bottom + 24.dp.toPx()
                                                else if (towardRight) position.x < rail.left - 24.dp.toPx() else position.x > rail.right + 24.dp.toPx()
                                            val insideCanvas = position.x in 0f..canvasW.toFloat() && position.y in 0f..canvasH.toFloat()
                                            if (inward && insideCanvas) {
                                                ui.stage.mergeRequest = group.id
                                            } else if (rail.contains(position)) {
                                                val target = ui.stage.dropTargets.entries.firstOrNull { it.key != group.id && it.key != StageTaskGroups.NEW_GROUP_TARGET && it.value.contains(position) }?.key
                                                if (target != null) ui.stage.groups = latest.reorderTo(group.id, target)
                                            }
                                        }
                                    }
                                    draggingId = null
                                }
                            )
                        }
                        .graphicsLayer { scaleX = scale; scaleY = scale; this.alpha = alpha },
                        contentAlignment = Alignment.Center
                    ) {
                        val previews = members.take(3).reversed()
                        if (previews.isEmpty()) {
                            Box(Modifier.fillMaxWidth(.82f).height(56.dp).clip(RoundedCornerShape(9.dp))
                                .border(1.dp, OpalPalette.BorderHairline, RoundedCornerShape(9.dp)), contentAlignment = Alignment.Center) {
                                OpalText("+", fontSize = 24.sp, color = OpalPalette.TextSecondary)
                            }
                        }
                        previews.forEachIndexed { index, win ->
                            val shape = RoundedCornerShape(8.dp)
                            val bmp = LiveWindowPreviewRegistry.getCachedPreview(win.windowId)
                            Box(Modifier.fillMaxWidth(.82f).height(56.dp)
                                .offset(x = ((index - previews.lastIndex) * 5).dp, y = ((index - previews.lastIndex) * 5 - 4).dp)
                                .clip(shape).background(OpalPalette.GlassSurface)
                                .border(1.dp, if (hovered) OpalPalette.AccentBlue else OpalPalette.BorderHairline, shape),
                                contentAlignment = Alignment.Center
                            ) {
                                if (bmp != null && !bmp.isRecycled) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                                else OpalText(win.title.take(16), fontSize = 10.sp, maxLines = 2, modifier = Modifier.padding(4.dp))
                            }
                        }
                        Box(Modifier.align(Alignment.BottomEnd).offset(x = (-4).dp, y = (-2).dp)
                            .size(25.dp).clip(RoundedCornerShape(7.dp)).background(OpalPalette.GlassSurface)
                            .border(1.dp, OpalPalette.BorderHairline, RoundedCornerShape(7.dp)),
                            contentAlignment = Alignment.Center) {
                            val win = members.firstOrNull()
                            val appIcon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(win?.let { AppCatalogRepository.getCachedIcon(it.pkg, it.userId) }, win?.appKey) {
                                value = win?.let { AppCatalogRepository.loadAppIconAsync(ctx, it.pkg, it.userId, it.profileType) }
                            }
                            if (appIcon != null) DesktopStyledAppIcon(appIcon!!, null, Modifier.size(21.dp))
                            else OpalGlyphIcon(ChromeGlyph.STAGE_MANAGER, size = 15.dp, tint = OpalPalette.TextPrimary)
                        }
                        OpalText(
                            if (members.size == 1) ui.allApps.firstOrNull { it.appKey == members.first().appKey }?.label ?: members.first().title else group.name,
                            fontSize = 10.sp, maxLines = 1,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(start = 4.dp, end = 24.dp),
                            color = OpalPalette.TextPrimary,
                        )
                    }

                }
            }
            // Drag a live window here to split; tapping opens the shared app center.
            // Groups are created only after a real app window appears.
            Box((if (topRail) Modifier.width(42.dp) else Modifier.fillMaxWidth(.72f)).height(34.dp)
                .onGloballyPositioned { if (!collapsed) ui.stage.dropTargets[StageTaskGroups.NEW_GROUP_TARGET] = it.boundsInRoot() }
                .clip(RoundedCornerShape(11.dp))
                .background(if (ui.stage.hoverId == StageTaskGroups.NEW_GROUP_TARGET) OpalPalette.ChipActiveFill else OpalPalette.GlassSurface)
                .semantics { contentDescription = label("添加并打开应用", "Add and open app") }
                .pointerHoverIcon(PointerIcon.Hand)
                .onTapOrContextAction(onPrimaryTap = {
                    ui.openStageAppPicker()
                }, onContextAction = { ui.stage.railRevealed = false }),
                contentAlignment = Alignment.Center) {
                OpalText("+", fontSize = 22.sp, color = OpalPalette.TextSecondary)
            }
            if ((autoHideRail || activeOverlaps) && reveal) OpalButton(label = if (topRail) "⌃" else if (towardRight) "›" else "‹", compact = true, filled = false, onClick = { ui.stage.railRevealed = false })
        }
        if (!collapsed || slide > .01f) {
            val railModifier = Modifier.fillMaxWidth().graphicsLayer {
                alpha = slide
                if (topRail) translationY = -(1f - slide) * 82.dp.toPx()
                else translationX = (1f - slide) * railWidth.toPx() * if (towardRight) 1f else -1f
            }.onGloballyPositioned { if (!collapsed) ui.stage.railBounds = it.boundsInRoot() }
            if (topRail) {
                Row(railModifier.height(82.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) { railContent() }
            } else {
                Column(railModifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) { railContent() }
            }
        }
        }
        // A true anchored context menu, outside the rail's narrow layout and scroll bounds.
        val editingGroup = state.groups.firstOrNull { it.id == ui.stage.menuGroupId }
        if (editingGroup != null && !collapsed) {
            val members = scene.windows.filter { it.windowId in editingGroup.windows }
            Box(Modifier.fillMaxSize().zIndex(3f).clickable(
                interactionSource = remember { MutableInteractionSource() }, indication = null
            ) { ui.stage.menuGroupId = null })
            val menuWidth = minOf(216.dp, with(density) { (canvasW - 20.dp.toPx()).coerceAtLeast(1f).toDp() })
            val (x, y) = CompositorGeometry.computeAnchoredMenuPosition(
                menuAnchor.x.roundToInt(), menuAnchor.y.roundToInt(),
                with(density) { menuWidth.roundToPx() }, with(density) { 220.dp.roundToPx() },
                canvasW, canvasH, density.density, railTopInsetDp,
            )
            Column(Modifier.offset { IntOffset(x - originRef.value.x.roundToInt(), y - originRef.value.y.roundToInt()) }
                .width(menuWidth).zIndex(4f).desktopPanelEntrance()
                .liquidGlassSurface(RoundedCornerShape(14.dp), fill = OpalPalette.LiquidPopoverFill, rim = OpalPalette.LiquidGlassRim, elevation = 12.dp)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OpalText(editingGroup.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                OpalText(label("${members.size} 个窗口", "${members.size} windows"), fontSize = 11.sp, color = OpalPalette.TextSecondary)
                OpalTextInput(value = draft, onValueChange = { draft = it.take(60) }, placeholder = label("名称", "Name"), modifier = Modifier.fillMaxWidth())
                OpalButton(label = label("重命名", "Rename"), compact = true, enabled = !busy, onClick = { ui.stage.groups = state.rename(editingGroup.id, draft); ui.stage.menuGroupId = null })
                OpalButton(label = label("合并到前台", "Merge into stage"), compact = true, enabled = !busy, onClick = { ui.stage.mergeRequest = editingGroup.id; ui.stage.menuGroupId = null })
                OpalButton(label = label("保存布局", "Save layout"), compact = true, filled = false, onClick = {
                    val saved = TaskLayoutPresetStore.saveCurrentScene(ctx, scene.copy(windows = members.map { win ->
                        if (win.windowId in state.hiddenByStage) win.copy(state = BridgeProtocol.WinState.LIVE) else win
                    }), { pkg, userId -> ui.allApps.firstOrNull { it.pkg == pkg && it.userId == userId }?.label ?: pkg }, editingGroup.name)
                    Toast.makeText(ctx, if (saved != null) label("已保存任务布局", "Layout saved") else label("没有可保存的窗口", "No windows to save"), Toast.LENGTH_SHORT).show()
                    ui.stage.menuGroupId = null
                })
            }
        }
        val dragged = draggingId?.let { id -> state.groups.firstOrNull { it.id == id } }
        if (dragged != null) {
            val win = scene.windows.filter { it.windowId in dragged.windows }.maxByOrNull { it.zOrder }
            val bmp = win?.let { LiveWindowPreviewRegistry.getCachedPreview(it.windowId) }
            val width = 96.dp
            val height = 64.dp
            Box(Modifier.offset {
                val local = dragPosition - originRef.value
                IntOffset((local.x - width.toPx()/2f).roundToInt(), (local.y - height.toPx()/2f).roundToInt())
            }.size(width, height).zIndex(2f)
                .liquidGlassSurface(RoundedCornerShape(9.dp), elevation = 12.dp)
                .border(1.dp, OpalPalette.AccentBlue, RoundedCornerShape(9.dp)), contentAlignment = Alignment.Center) {
                if (bmp != null && !bmp.isRecycled) Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize().clip(RoundedCornerShape(9.dp)), contentScale = ContentScale.Fit)
                else OpalText(dragged.name, fontSize = 10.sp, modifier = Modifier.padding(5.dp))
            }
        }
    }
}

private data class StageSwitchResult(val ok: Boolean, val minimized: Set<Int>, val restored: Set<Int>, val stageApplied: Set<Int>, val failedRestore: Set<Int>)

private fun applyStageFrameWithRetry(id: Int, frame: WindowRect): Boolean =
    BridgeClient.updateWindowFrameSync(id, frame.left, frame.top, frame.right, frame.bottom, BridgeProtocol.Presentation.STAGE_AREA) ||
        BridgeClient.updateWindowFrameSync(id, frame.left, frame.top, frame.right, frame.bottom, BridgeProtocol.Presentation.STAGE_AREA)
