package io.github.lengsukq.opaldesk.fileshelf

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.*
import kotlinx.coroutines.launch

/** A shelf is a desktop surface, not a second window compositor. Only explicit drops dispatch. */
@Composable
internal fun FileShelfOverlay(
    windows: List<CompositorWindow>,
    onDismiss: () -> Unit,
    panelModifier: Modifier,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val files by FileShelfStore.files.collectAsState()
    val latestWindows by rememberUpdatedState(windows)
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    var panelBounds by remember { mutableStateOf<Rect?>(null) }
    var dragIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var dragPoint by remember { mutableStateOf<Offset?>(null) }
    val currentSelected by rememberUpdatedState(selected)
    val latestFiles by rememberUpdatedState(files)
    LaunchedEffect(Unit) { FileShelfStore.load(ctx) }
    LaunchedEffect(files) { selected = selected.intersect(files.map { it.id }.toSet()) }

    fun targetAt(point: Offset): CompositorWindow? {
        if (panelBounds?.contains(point) != false) return null
        val x = point.x - rootOrigin.x
        val y = point.y - rootOrigin.y
        return latestWindows.sortedByDescending { it.zOrder }.firstOrNull {
            !it.isMinimized && x >= it.frame.left && x < it.frame.right &&
                y >= it.frame.top && y < it.frame.bottom
        }?.takeIf(FileShelfDelivery::isEligible)
    }

    val target = dragPoint?.let(::targetAt)
    Box(Modifier.fillMaxSize().zIndex(10_028f).onGloballyPositioned { rootOrigin = it.positionInRoot() }) {
        if (target != null) {
            Box(Modifier.offset { IntOffset(target.frame.left, target.frame.top) }
                .size(with(density) { target.frame.width.toDp() }, with(density) { target.frame.height.toDp() })
                .border(2.dp, OpalPalette.AccentBlue, OpalShapes.card)
                .background(OpalPalette.AccentBlue.copy(alpha = .12f), OpalShapes.card),
                contentAlignment = Alignment.Center) {
                OpalText(stringResource(R.string.file_shelf_drop_here, target.title),
                    fontWeight = FontWeight.SemiBold, modifier = Modifier
                        .background(OpalPalette.LiquidPopoverFill, OpalShapes.compact).padding(12.dp))
            }
        }
        Column(panelModifier.align(Alignment.BottomCenter).widthIn(max = 380.dp).fillMaxWidth()
            .onGloballyPositioned { panelBounds = it.boundsInRoot() }
            .desktopPanelEntrance(travelDp = 5f)
            .liquidGlassSurface(OpalShapes.card, fill = OpalPalette.LiquidPopoverFill,
                rim = OpalPalette.LiquidGlassRim, elevation = 16.dp).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OpalGlyphIcon(ChromeGlyph.FILE_SHELF, size = 22.dp)
                Spacer(Modifier.width(8.dp))
                OpalText(stringResource(R.string.file_shelf_title), fontWeight = FontWeight.SemiBold,
                    fontSize = 16.sp, modifier = Modifier.weight(1f))
                OpalGlyphButton(ChromeGlyph.CLOSE, onClick = onDismiss)
            }
            OpalText(stringResource(if (files.isEmpty()) R.string.file_shelf_empty else R.string.file_shelf_hint),
                color = OpalPalette.TextSecondary, fontSize = 12.sp)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 228.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(files, key = { it.id }) { file ->
                    var handleOrigin by remember { mutableStateOf(Offset.Zero) }
                    Row(Modifier.fillMaxWidth()
                        .clip(OpalShapes.compact)
                        .background(if (file.id in selected) OpalPalette.ChipActiveFill else OpalPalette.GlassSurface)
                        .desktopMotionClick(onClick = {
                            selected = if (file.id in selected) selected - file.id else selected + file.id
                        }).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        OpalText(if (file.id in selected) "✓" else "○", color = OpalPalette.AccentBlue)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            OpalText(file.name, fontSize = 13.sp, maxLines = 1)
                            OpalText(file.mime, fontSize = 10.sp, color = OpalPalette.TextSecondary, maxLines = 1)
                        }
                        Box(Modifier.size(32.dp).onGloballyPositioned { handleOrigin = it.positionInRoot() }
                            .pointerInput(file.id) {
                            detectDragGestures(
                                onDragStart = { point ->
                                    dragIds = if (file.id in currentSelected) currentSelected else setOf(file.id)
                                    dragPoint = handleOrigin + point
                                },
                                onDrag = { change, _ -> change.consume(); dragPoint = handleOrigin + change.position },
                                onDragCancel = { dragIds = emptySet(); dragPoint = null },
                                onDragEnd = {
                                    val destination = dragPoint?.let(::targetAt)
                                    val payload = latestFiles.filter { it.id in dragIds }
                                    val message = when {
                                        destination == null -> R.string.file_shelf_target_missing
                                        FileShelfDelivery.shareTo(ctx, destination, payload) -> R.string.file_shelf_dispatched
                                        else -> R.string.file_shelf_target_failed
                                    }
                                    dragIds = emptySet(); dragPoint = null
                                    Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                                    if (message == R.string.file_shelf_dispatched) onDismiss()
                                })
                            }, contentAlignment = Alignment.Center) {
                            OpalText("⠿", color = OpalPalette.TextSecondary, fontSize = 20.sp)
                        }
                        OpalGlyphButton(ChromeGlyph.TRASH, size = 24.dp, onClick = {
                            scope.launch { FileShelfStore.remove(ctx, setOf(file.id)) }
                        })
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                ShelfAction(stringResource(R.string.file_shelf_add)) {
                    runCatching {
                        ctx.startActivity(Intent(ctx, FileShelfImportActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.onFailure { Toast.makeText(ctx, R.string.file_shelf_failed, Toast.LENGTH_SHORT).show() }
                }
                if (selected.isNotEmpty()) {
                    ShelfAction(stringResource(R.string.file_shelf_share)) {
                        if (FileShelfDelivery.share(ctx, files.filter { it.id in selected })) onDismiss()
                        else
                            Toast.makeText(ctx, R.string.file_shelf_failed, Toast.LENGTH_SHORT).show()
                    }
                    ShelfAction(stringResource(R.string.file_shelf_remove)) {
                        val ids = selected
                        scope.launch { FileShelfStore.remove(ctx, ids) }
                    }
                }
            }
            OpalText(stringResource(R.string.file_shelf_limit), color = OpalPalette.TextSecondary, fontSize = 10.sp)
        }
        dragPoint?.let { point ->
            val count = dragIds.size
            if (count > 0) Box(Modifier.offset {
                IntOffset((point.x - rootOrigin.x + 12.dp.toPx()).toInt(), (point.y - rootOrigin.y + 12.dp.toPx()).toInt())
            }.background(OpalPalette.LiquidPopoverFill, OpalShapes.compact).padding(8.dp)) {
                OpalText(stringResource(R.string.file_shelf_selected, count), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ShelfAction(label: String, action: () -> Unit) {
    OpalText(label, color = OpalPalette.AccentBlue, fontSize = 12.sp,
        modifier = Modifier.clip(OpalShapes.compact).background(OpalPalette.ChipFill)
            .desktopMotionClick(onClick = action).padding(horizontal = 9.dp, vertical = 8.dp))
}
