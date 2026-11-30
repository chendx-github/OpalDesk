package io.github.lengsukq.opaldesk.compositor

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import io.github.lengsukq.opaldesk.ui.desktopPanelEntrance
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.ChromeGlyph
import io.github.lengsukq.opaldesk.ui.OpalButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphButton
import io.github.lengsukq.opaldesk.ui.OpalGlyphIcon
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * macOS Mission Control / Liquid Glass multi-window overview overlay.
 */
@Composable
internal fun ExposeWindowSwitcherOverlay(
    windows: List<CompositorWindow>,
    isCompactWidth: Boolean = false,
    onSelectWindow: (CompositorWindow) -> Unit,
    onCloseWindow: (CompositorWindow) -> Unit,
    onMinimizeAll: () -> Unit,
    onCloseAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val dismissInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xB8090D16),
                        Color(0xCC0B101B),
                    ),
                ),
            )
            .clickable(interactionSource = dismissInteraction, indication = null, onClick = onDismiss)
            .padding(
                horizontal = if (isCompactWidth) 16.dp else 32.dp,
                vertical = if (isCompactWidth) 22.dp else 34.dp,
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .desktopPanelEntrance()
                .widthIn(max = 1120.dp)
                .align(Alignment.TopCenter),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .liquidGlassSurface(
                        shape = RoundedCornerShape(18.dp),
                        fill = OpalPalette.SolidPopoverFill,
                        rim = OpalPalette.LiquidGlassRim,
                        elevation = 16.dp,
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = if (isCompactWidth) 14.dp else 18.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(OpalPalette.AccentBlue.copy(alpha = 0.16f))
                            .border(0.8.dp, OpalPalette.AccentBlue.copy(alpha = 0.35f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        OpalGlyphIcon(
                            glyph = ChromeGlyph.EXPOSE,
                            tint = OpalPalette.AccentBlue,
                            size = 16.dp,
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OpalText(
                            text = stringResource(R.string.workspace_expose_title),
                            fontSize = if (isCompactWidth) 15.sp else 17.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(OpalPalette.ChipFill)
                                .border(0.6.dp, OpalPalette.BorderHairline, RoundedCornerShape(999.dp))
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            OpalText(
                                text = stringResource(R.string.workspace_expose_sub, windows.size),
                                fontSize = 11.sp,
                                color = OpalPalette.TextSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (windows.isNotEmpty()) {
                        OpalButton(
                            label = stringResource(R.string.taskbar_cc_minimize_all),
                            filled = false,
                            compact = true,
                            onClick = onMinimizeAll,
                        )
                        OpalButton(
                            label = stringResource(R.string.workspace_expose_close_all),
                            accent = OpalPalette.AccentDanger,
                            filled = false,
                            compact = true,
                            onClick = onCloseAll,
                        )
                    }
                    OpalGlyphButton(glyph = ChromeGlyph.CLOSE, size = 28.dp) {
                        onDismiss()
                    }
                }
            }
            Spacer(Modifier.height(if (isCompactWidth) 14.dp else 20.dp))
            if (windows.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 320.dp)
                            .liquidGlassSurface(
                                shape = RoundedCornerShape(22.dp),
                                fill = OpalPalette.SolidPopoverFill,
                                rim = OpalPalette.LiquidGlassRim,
                                elevation = 18.dp,
                            )
                            .padding(horizontal = 28.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(OpalPalette.ChipFill)
                                .border(0.8.dp, OpalPalette.BorderHairline, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            OpalGlyphIcon(
                                glyph = ChromeGlyph.EXPOSE,
                                tint = OpalPalette.TextSecondary,
                                size = 20.dp,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        OpalText(
                            text = stringResource(R.string.workspace_expose_empty),
                            color = OpalPalette.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = if (isCompactWidth) 180.dp else 276.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(windows, key = { it.windowId }) { win ->
                        ExposeWindowCard(
                            win = win,
                            isCompactWidth = isCompactWidth,
                            onSelect = { onSelectWindow(win) },
                            onClose = { onCloseWindow(win) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExposeWindowCard(
    win: CompositorWindow,
    isCompactWidth: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    var icon by remember(win.appKey) { mutableStateOf(AppCatalogRepository.getCachedIcon(win.pkg, win.userId)) }
    val displayTitle = rememberWindowAppTitle(win)
    LaunchedEffect(win.appKey) { if (icon == null) icon = AppCatalogRepository.loadAppIconAsync(ctx, win.pkg, win.userId, win.profileType) }
    var previewBmp by remember(win.windowId) { mutableStateOf<Bitmap?>(LiveWindowPreviewRegistry.getCachedPreview(win.windowId)) }
    LaunchedEffect(win.windowId, win.snapshotVersion) {
        val liveSnap = LiveWindowPreviewRegistry.captureLivePreview(win.windowId)
        if (liveSnap != null && !liveSnap.isRecycled) {
            previewBmp = liveSnap
        } else {
            previewBmp = withContext(Dispatchers.IO) {
                BridgeClient.fetchWindowSnapshotBitmap(win.windowId, win.snapshotVersion)
            } ?: LiveWindowPreviewRegistry.getCachedPreview(win.windowId)
        }
    }

    val stateLabel = when {
        win.isMinimized -> stringResource(R.string.workspace_win_minimized)
        win.isHibernated -> stringResource(R.string.workspace_win_hibernated)
        win.focused -> stringResource(R.string.workspace_win_active)
        else -> stringResource(R.string.workspace_win_live)
    }
    val stateDotColor = when {
        win.focused -> OpalPalette.AccentBlue
        win.isMinimized -> OpalPalette.AccentAmber
        win.isHibernated -> OpalPalette.TextMuted
        else -> Color(0xFF34C759)
    }
    val cardShape = RoundedCornerShape(18.dp)

    Column(
        modifier = Modifier
            .liquidGlassSurface(
                shape = cardShape,
                fill = OpalPalette.SolidPopoverFill,
                rim = OpalPalette.LiquidGlassRim,
                elevation = if (win.focused) 22.dp else 12.dp,
            )
            .border(
                width = if (win.focused) 1.6.dp else 0.75.dp,
                color = if (win.focused) OpalPalette.AccentBlue.copy(alpha = 0.85f) else OpalPalette.BorderHairline,
                shape = cardShape,
            )
            .clickable(onClick = onSelect)
            .padding(10.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isCompactWidth) 122.dp else 164.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(OpalPalette.WindowCanvasBg)
                .border(0.75.dp, OpalPalette.BorderHairline, RoundedCornerShape(12.dp)),
        ) {
            val bmp = previewBmp
            if (bmp != null && !bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = displayTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    OpalText(
                        text = if (win.isLive) {
                            stringResource(R.string.workspace_expose_live_vd, win.displayId)
                        } else {
                            stringResource(R.string.workspace_expose_tap_wake)
                        },
                        fontSize = 11.5.sp,
                        color = OpalPalette.TextMuted,
                    )
                }
            }
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color(0xA60B101B))
                    .border(0.5.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(stateDotColor),
                )
                Spacer(Modifier.width(5.dp))
                OpalText(
                    text = stateLabel,
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White.copy(alpha = 0.92f),
                    maxLines = 1,
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(7.dp),
            ) {
                OpalGlyphButton(glyph = ChromeGlyph.CLOSE, size = 24.dp, dangerHover = true, onClick = onClose)
            }
        }
        Spacer(Modifier.height(9.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
        ) {
            val loadedIcon = icon
            if (loadedIcon != null) {
                Image(
                    bitmap = loadedIcon,
                    contentDescription = displayTitle,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(7.dp)),
                )
                Spacer(Modifier.width(9.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                OpalText(
                    text = displayTitle,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
                OpalText(
                    text = "${win.contentWidth}×${win.contentHeight} · ${win.contentDpi} dpi",
                    fontSize = 10.5.sp,
                    color = OpalPalette.TextSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}
