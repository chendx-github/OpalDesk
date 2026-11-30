package io.github.lengsukq.opaldesk.compositor

import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.prefs.DockPosition
import io.github.lengsukq.opaldesk.ui.*
import io.github.lengsukq.opaldesk.widgets.DesktopDropGrid
import kotlin.math.roundToInt

internal enum class SpotlightDropTarget { DESKTOP, DOCK, NONE }
internal object SpotlightDropPolicy {
    fun dockBounds(width: Float, height: Float, inset: Float, position: DockPosition): Rect {
        val band = inset.coerceIn(1f, if (position.isVertical) width.coerceAtLeast(1f) else height.coerceAtLeast(1f))
        return when(position) {
            DockPosition.BOTTOM -> Rect(0f, height-band, width, height)
            DockPosition.TOP -> Rect(0f, 0f, width, band)
            DockPosition.LEFT -> Rect(0f, 0f, band, height)
            DockPosition.RIGHT -> Rect(width-band, 0f, width, height)
        }
    }
    fun target(position: Offset, desktop: Rect?, dock: Rect?): SpotlightDropTarget = when {
        dock?.contains(position) == true -> SpotlightDropTarget.DOCK
        desktop?.contains(position) == true -> SpotlightDropTarget.DESKTOP
        else -> SpotlightDropTarget.NONE
    }
}

@Composable
internal fun SpotlightDropFeedback(
    item: SpotlightDragItem,
    dock: Rect?,
    grid: DesktopDropGrid?,
    target: SpotlightDropTarget,
    isZh: Boolean,
    settling: Boolean,
    settleCenter: Offset? = null,
    showGridTarget: Boolean = true,
) {
    val density = LocalDensity.current
    var lifted by remember(item.appKey, item.start) { mutableStateOf(false) }
    LaunchedEffect(item.appKey, item.start) { lifted = true }
    val scale by animateFloatAsState(if (settling) .82f else if (lifted) 1.12f else .84f, spring(dampingRatio = .75f, stiffness = Spring.StiffnessMedium), label = "liftScale")
    val opacity by animateFloatAsState(if (settling) .1f else if (lifted) .98f else .55f, tween(170), label = "dropAlpha")
    val targetAlpha by animateFloatAsState(if (target == SpotlightDropTarget.DOCK) .24f else .10f, tween(120), label = "dockTarget")
    val center = if (settling) settleCenter ?: (if (target == SpotlightDropTarget.DESKTOP) grid?.cellCenter(item.position) else null) ?: item.position else item.position
    val x by animateFloatAsState(center.x, if (settling) tween(160) else snap(), label = "dropX")
    val y by animateFloatAsState(center.y, if (settling) tween(160) else snap(), label = "dropY")
    val accent = OpalPalette.AccentBlue
    Box(Modifier.fillMaxSize().zIndex(10_060f)) {
        if (dock != null) {
            val margin = with(density) { 5.dp.toPx() }
            Box(Modifier.offset { IntOffset((dock.left+margin).roundToInt(),(dock.top+margin).roundToInt()) }
                .size(with(density) {(dock.width-2*margin).coerceAtLeast(1f).toDp()},with(density) {(dock.height-2*margin).coerceAtLeast(1f).toDp()})
                .clip(RoundedCornerShape(16.dp)).background(accent.copy(alpha = targetAlpha))
                .border(1.4.dp, accent.copy(alpha = if (target == SpotlightDropTarget.DOCK) .9f else .4f), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center) {
                OpalText(if (isZh) "固定到 Dock" else "Pin to Dock", color = accent, fontSize = 12.sp)
            }
        }
        if (showGridTarget && target == SpotlightDropTarget.DESKTOP && grid != null) {
            val cell = grid.cellCenter(item.position)
            val pad = with(density) { 4.dp.toPx() }
            Box(Modifier.offset { IntOffset((cell.x-grid.cellW/2+pad).roundToInt(),(cell.y-grid.cellH/2+pad).roundToInt()) }
                .size(with(density){(grid.cellW-2*pad).coerceAtLeast(1f).toDp()},with(density){(grid.cellH-2*pad).coerceAtLeast(1f).toDp()})
                .clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha=.16f)).border(1.5.dp,accent.copy(alpha=.8f),RoundedCornerShape(12.dp)))
        }
        val half = with(density) { 28.dp.toPx() }
        Box(Modifier.offset { IntOffset((x-half).roundToInt(), (y-half).roundToInt()) }
            .size(56.dp).graphicsLayer { scaleX = scale; scaleY = scale; alpha = opacity }
            .shadow(12.dp,RoundedCornerShape(14.dp)).clip(RoundedCornerShape(14.dp)).background(OpalPalette.GlassPopover.copy(alpha=1f)),
            contentAlignment = Alignment.Center) {
            val icon = item.icon
            if (icon != null) Image(icon, contentDescription = item.title, modifier = Modifier.fillMaxSize())
            else when (item.builtin) {
                BuiltinDesktopShortcut.DEX_SETTINGS -> io.github.lengsukq.opaldesk.widgets.DexSettingsShortcutIcon(Modifier.fillMaxSize())
                BuiltinDesktopShortcut.GUIDE -> OpalGuideVectorMark(size = 30.dp)
                null -> OpalText(item.title.take(1), color=accent, fontSize=24.sp)
            }
        }
    }
}
