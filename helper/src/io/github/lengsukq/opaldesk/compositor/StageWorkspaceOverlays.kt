package io.github.lengsukq.opaldesk.compositor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.WindowRect
import io.github.lengsukq.opaldesk.ui.*
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun StageWorkspaceOverlays(ui: WorkspaceUiState, scene: CompositorScene, area: WindowRect, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val group = ui.stage.groups?.active ?: return
    val windows = scene.visibleWindows.filter { it.windowId in group.windows && !it.isFullscreen }
    val assist = ui.stage.splitAssist?.takeIf { it.groupId == group.id && windows.singleOrNull()?.windowId == it.anchorId }
    LaunchedEffect(group.id, windows.map { it.windowId }, area) {
        if (ui.stage.splitAssist != null && (assist == null || StageWorkspaceLayout.clamp(assist.vacant, area) != assist.vacant)) ui.stage.splitAssist = null
    }
    Box(modifier.fillMaxSize()) {
        if (assist != null) StageSplitAssistant(ui, scene, assist)
        if (assist == null && windows.size == 2 && !ui.stage.busy) {
            val (left, right) = windows.sortedBy { it.frame.left }
            val l = left.frame
            val r = right.frame
            val gap = r.left - l.right
            val tolerance = with(density) { 4.dp.roundToPx() }
            if (gap >= 0 && gap <= with(density) { 24.dp.roundToPx() } &&
                abs(l.left - area.left) <= tolerance && abs(r.right - area.right) <= tolerance &&
                abs(l.top - area.top) <= tolerance && abs(r.top - area.top) <= tolerance &&
                abs(l.bottom - area.bottom) <= tolerance && abs(r.bottom - area.bottom) <= tolerance) {
                StageSplitDivider(area, l, r, gap, left.windowId, right.windowId) { ui.stage.frameRequest = it }
            }
        }
    }
}

@Composable
private fun StageSplitAssistant(ui: WorkspaceUiState, scene: CompositorScene, assist: StageSplitAssist) {
    val density = LocalDensity.current
    val ctx = LocalContext.current
    val zh = ctx.resources.configuration.locales[0].language == "zh"
    val anchorKey = scene.windows.firstOrNull { it.windowId == assist.anchorId }?.appKey
    val recent = remember(scene.windows) { scene.windows.sortedByDescending { it.zOrder }.map { it.appKey }.distinct() }
    var search by remember(assist) { mutableStateOf("") }
    val apps = remember(ui.allApps, anchorKey, recent, search) {
        ui.allApps.filter { it.appKey != anchorKey && (search.isBlank() || it.label.contains(search, true) || it.pkg.contains(search, true)) }
            .sortedWith(compareBy<InstalledAppEntry> { recent.indexOf(it.appKey).let { i -> if (i < 0) Int.MAX_VALUE else i } }.thenBy { it.label.lowercase() })
    }
    val shape = RoundedCornerShape(16.dp)
    Column(Modifier.offset { IntOffset(assist.vacant.left, assist.vacant.top) }
        .size(with(density) { assist.vacant.width.toDp() }, with(density) { assist.vacant.height.toDp() })
        .desktopPanelEntrance(travelDp = 5f)
        .liquidGlassSurface(shape, fill = OpalPalette.LiquidPopoverFill, rim = OpalPalette.LiquidGlassRim, elevation = 8.dp)
        .clip(shape).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                OpalText(if (zh) "选择另一侧应用" else "Choose another app", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                OpalText(if (zh) "加入当前任务组" else "Add to this stage", color = OpalPalette.TextSecondary, fontSize = 11.sp)
            }
            OpalGlyphButton(ChromeGlyph.CLOSE, size = 26.dp, onClick = { ui.stage.splitAssist = null })
        }
        OpalTextInput(value = search, onValueChange = { search = it }, placeholder = if (zh) "搜索应用" else "Search apps", modifier = Modifier.fillMaxWidth())
        LazyVerticalGrid(columns = GridCells.Adaptive(82.dp), modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(apps, key = { it.appKey }) { app ->
                val icon by produceState<androidx.compose.ui.graphics.ImageBitmap?>(AppCatalogRepository.getCachedIcon(app.pkg, app.userId), app.appKey) {
                    value = AppCatalogRepository.loadAppIconAsync(ctx, app.pkg, app.userId, app.profileType)
                }
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(OpalPalette.GlassSurface)
                    .desktopMotionClick(onClick = {
                        ui.stage.splitSelection = StageSplitSelection(assist, app.appKey)
                        ui.stage.splitAssist = null
                    }).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (icon != null) DesktopStyledAppIcon(icon!!, app.label, Modifier.size(32.dp))
                    else OpalGlyphIcon(ChromeGlyph.STAGE_MANAGER, size = 30.dp)
                    OpalText(app.label, fontSize = 11.sp, maxLines = 1)
                }
            }
        }
        if (apps.isEmpty()) OpalText(if (zh) "没有匹配的应用" else "No matching apps", color = OpalPalette.TextSecondary, fontSize = 11.sp)
    }
}

@Composable
private fun StageSplitDivider(area: WindowRect, left: WindowRect, right: WindowRect, gap: Int, leftId: Int, rightId: Int, onCommit: (Map<Int, WindowRect>) -> Unit) {
    val density = LocalDensity.current
    val center = (left.right + right.left) / 2
    var delta by remember(left, right) { mutableFloatStateOf(0f) }
    var dragging by remember(left, right) { mutableStateOf(false) }
    val pair = StageWorkspaceLayout.splitPair(area, center + delta.roundToInt(), gap) ?: return
    val latestCommit by rememberUpdatedState(onCommit)
    if (dragging) {
        listOf(pair.first, pair.second).forEach { frame ->
            Box(Modifier.offset { IntOffset(frame.left, frame.top) }
                .size(with(density) { frame.width.toDp() }, with(density) { frame.height.toDp() })
                .clip(RoundedCornerShape(12.dp)).background(OpalPalette.AccentBlue.copy(alpha = .10f))
                .border(1.5.dp, OpalPalette.AccentBlue.copy(alpha = .85f), RoundedCornerShape(12.dp)))
        }
    }
    val width = 16.dp
    val handleCenter = if (dragging) (pair.first.right + pair.second.left) / 2 else center
    Box(Modifier.offset { IntOffset(center - with(density) { width.roundToPx() } / 2, area.top) }
        .width(width).height(with(density) { area.height.toDp() })
        .pointerHoverIcon(PointerIcon(android.view.PointerIcon.getSystemIcon(LocalContext.current, android.view.PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW)))
        .pointerInput(area, left, right, leftId, rightId) {
            detectDragGestures(onDragStart = { dragging = true; delta = 0f },
                onDrag = { change, amount -> change.consume(); delta += amount.x },
                onDragCancel = { dragging = false; delta = 0f },
                onDragEnd = {
                    StageWorkspaceLayout.splitPair(area, center + delta.roundToInt(), gap)?.let { latestCommit(mapOf(leftId to it.first, rightId to it.second)) }
                    dragging = false; delta = 0f
                })
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.offset { IntOffset(handleCenter - center, 0) }.width(4.dp).height(if (dragging) 50.dp else 36.dp).clip(RoundedCornerShape(4.dp))
            .background(if (dragging) OpalPalette.AccentBlue else OpalPalette.TextSecondary.copy(alpha = .65f)))
    }
}
