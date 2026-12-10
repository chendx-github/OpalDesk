package io.github.lengsukq.opaldesk.compositor

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.foundation.gestures.detectTapGestures
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.DesktopMotion
import io.github.lengsukq.opaldesk.ui.OpalLiquidGlassScrimBackdrop
import io.github.lengsukq.opaldesk.ui.OpalPalette
import io.github.lengsukq.opaldesk.ui.OpalText
import io.github.lengsukq.opaldesk.ui.liquidGlassSurface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Snapshot the row renders: MRU-ordered windows plus the highlighted index. */
data class AltTabSwitcherState(
    val windows: List<CompositorWindow>,
    val selectedIndex: Int,
) {
    val selectedWindow: CompositorWindow? get() = windows.getOrNull(selectedIndex)
}

/**
 * Host-side glue between the pure [AltTabPolicy] and the live compositor.
 *
 * The gesture is owned here because the keyboard dispatcher is shared by every workstation host
 * (local desktop, external monitor, IME service). The UI only observes [stateFlow]; commit sends a
 * single `FOCUS` action through the registered handler, so no other window is minimized or re-laid
 * out. `focusHandler` is installed by [AltTabSwitcherHost] to honour Stage group switching; the
 * raw daemon focus is the fallback when no workspace is mounted.
 */
object AltTabSwitcherController {
    private val policy = AltTabPolicy()
    private val _stateFlow = MutableStateFlow<AltTabSwitcherState?>(null)
    val stateFlow: StateFlow<AltTabSwitcherState?> = _stateFlow.asStateFlow()

    private var focusHandler: ((CompositorWindow) -> Unit)? = null

    fun setFocusHandler(handler: (CompositorWindow) -> Unit) {
        focusHandler = handler
    }

    fun clearFocusHandler(expected: (CompositorWindow) -> Unit) {
        if (focusHandler === expected) focusHandler = null
    }

    /** True while the row is on screen or the gesture still owns the keyboard. */
    val isActive: Boolean get() = policy.isOpen || _stateFlow.value != null

    /** Host dispatcher entry. Returns true when this event belongs to the switcher (consume it). */
    internal fun handleHostKey(
        event: KeyEvent,
        enabled: Boolean,
        scene: CompositorScene,
        allowOpen: Boolean,
    ): Boolean {
        val needsOrder = policy.isOpen ||
            (allowOpen && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_TAB &&
                (policy.isAltHeld || AltTabPolicy.isAltDown(event.metaState)))
        val order = if (needsOrder) WindowSwitchOrder.of(scene.windows) else emptyList()
        val decision = policy.onKey(
            keyCode = event.keyCode,
            action = event.action,
            metaState = event.metaState,
            repeatCount = event.repeatCount,
            windowCount = order.size,
            nowMs = SystemClock.uptimeMillis(),
            enabled = enabled,
        )
        return when (decision) {
            is AltTabDecision.Opened -> {
                _stateFlow.value = AltTabSwitcherState(order, decision.selectedIndex)
                true
            }
            is AltTabDecision.Moved -> {
                if (order.isEmpty()) false else {
                    // Re-using the fresh order keeps a window that closed mid-gesture out of the row.
                    _stateFlow.value = AltTabSwitcherState(order, decision.selectedIndex)
                    true
                }
            }
            is AltTabDecision.Committed -> {
                val selected = order.getOrNull(decision.selectedIndex) ?: _stateFlow.value?.selectedWindow
                _stateFlow.value = null
                selected?.let(::commitSelection)
                // The Alt release keeps its normal owner path: the guest that received the Alt press
                // must also receive its release, otherwise some apps stay in an Alt-held state.
                false
            }
            AltTabDecision.Cancelled -> {
                _stateFlow.value = null
                true
            }
            AltTabDecision.Consumed -> true
            AltTabDecision.PassThrough -> false
        }
    }

    /** Card click: switch immediately without waiting for the Alt release. */
    fun commitSelection(window: CompositorWindow) {
        policy.reset()
        _stateFlow.value = null
        val handler = focusHandler
        if (handler != null) {
            handler(window)
        } else {
            BridgeClient.sendWindowActionAsync(window.windowId, BridgeProtocol.WinAction.FOCUS)
        }
    }

    /** Esc / outside click: close, leaving the previously focused window untouched. */
    fun cancel() {
        policy.reset()
        _stateFlow.value = null
    }

    /** Host focus loss, Activity stop, disconnect: drop the gesture and its overlay. */
    internal fun clearHostState() {
        policy.reset()
        _stateFlow.value = null
    }
}

/**
 * Windows 11-style Alt+Tab row: one horizontal strip of live thumbnails ordered by real usage.
 * Thumbnails come from [LiveWindowPreviewRegistry]'s cache exactly once when the row opens; no
 * VirtualDisplay, no periodic capture, and no daemon snapshot IPC. Opening/closing is a short
 * fade + slight scale so the live desktop underneath is not animated.
 */
@Composable
internal fun AltTabSwitcherHost(ui: WorkspaceUiState) {
    val state by AltTabSwitcherController.stateFlow.collectAsState()
    var retained by remember { mutableStateOf<AltTabSwitcherState?>(null) }
    SideEffect { state?.let { retained = it } }

    val commitHandler: (CompositorWindow) -> Unit = remember(ui) {
        { win -> commitAltTabWindow(ui, win) }
    }
    DisposableEffect(ui, commitHandler) {
        AltTabSwitcherController.setFocusHandler(commitHandler)
        onDispose { AltTabSwitcherController.clearFocusHandler(commitHandler) }
    }

    AnimatedVisibility(
        visible = state != null,
        enter = fadeIn(tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease)) +
            scaleIn(tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease), initialScale = 0.94f),
        exit = fadeOut(tween(DesktopMotion.EXIT, easing = DesktopMotion.Ease)) +
            scaleOut(tween(DesktopMotion.EXIT, easing = DesktopMotion.Ease), targetScale = 0.97f),
        modifier = Modifier.fillMaxSize().zIndex(10_031f),
    ) {
        val shown = state ?: retained
        if (shown != null) Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) { detectTapGestures { AltTabSwitcherController.cancel() } },
            contentAlignment = Alignment.Center,
        ) {
            OpalLiquidGlassScrimBackdrop()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 24.dp)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Exit) {
                                    AltTabSwitcherController.cancel()
                                    break
                                }
                            }
                        }
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val listState = rememberLazyListState()
                LaunchedEffect(shown.selectedIndex, shown.windows.size) {
                    if (shown.windows.isNotEmpty()) {
                        runCatching { listState.animateScrollToItem(shown.selectedIndex.coerceIn(0, shown.windows.lastIndex)) }
                    }
                }
                LazyRow(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                ) {
                    items(items = shown.windows, key = { it.windowId }) { win ->
                        AltTabWindowCard(
                            win = win,
                            selected = win.windowId == shown.selectedWindow?.windowId,
                            onClick = { AltTabSwitcherController.commitSelection(win) },
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                OpalText(
                    text = stringResource(R.string.workspace_alt_tab_hint),
                    fontSize = 11.sp,
                    color = OpalPalette.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun AltTabWindowCard(
    win: CompositorWindow,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val title = rememberWindowAppTitle(win)
    val cardShape = RoundedCornerShape(12.dp)
    val previewShape = RoundedCornerShape(8.dp)
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.04f else 1f,
        animationSpec = tween(DesktopMotion.FOCUS, easing = DesktopMotion.Ease),
        label = "altTabCardScale",
    )
    var preview by remember(win.windowId) {
        mutableStateOf(LiveWindowPreviewRegistry.getCachedPreview(win.windowId))
    }
    LaunchedEffect(win.windowId) {
        val cached = LiveWindowPreviewRegistry.getCachedPreview(win.windowId)
        preview = if (cached != null && !cached.isRecycled) {
            cached
        } else {
            LiveWindowPreviewRegistry.captureLivePreview(win.windowId)
        }
    }
    val icon = remember(win.appKey) { AppCatalogRepository.getCachedIcon(win.pkg, win.userId) }

    Column(
        modifier = Modifier
            .width(208.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(cardShape)
            .liquidGlassSurface(
                shape = cardShape,
                fill = OpalPalette.LiquidPopoverFill,
                rim = if (selected) SolidColor(OpalPalette.AccentBlue.copy(alpha = 0.75f)) else OpalPalette.LiquidGlassRim,
                elevation = if (selected) 18.dp else 10.dp,
            )
            .border(
                width = if (selected) 2.dp else 0.8.dp,
                color = if (selected) OpalPalette.AccentBlue else OpalPalette.BorderHairline,
                shape = cardShape,
            )
            .clickable(onClick = onClick)
            .padding(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(112.dp)
                .clip(previewShape)
                .background(OpalPalette.WindowCanvasBg.copy(alpha = 0.8f))
                .border(0.7.dp, OpalPalette.BorderHairline, previewShape),
            contentAlignment = Alignment.Center,
        ) {
            val bitmap = preview
            if (bitmap != null && !bitmap.isRecycled) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (icon != null) {
                        Image(
                            bitmap = icon,
                            contentDescription = title,
                            modifier = Modifier.size(40.dp),
                        )
                    } else {
                        OpalText(text = win.pkg.substringAfterLast('.'), fontSize = 12.sp, color = OpalPalette.TextMuted)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Image(
                    bitmap = icon,
                    contentDescription = title,
                    modifier = Modifier.size(18.dp).clip(RoundedCornerShape(5.dp)),
                )
                Spacer(Modifier.width(7.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                OpalText(
                    text = title,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                    color = if (selected) OpalPalette.AccentBlue else OpalPalette.TextPrimary,
                    maxLines = 1,
                )
                OpalText(
                    text = when {
                        win.isHibernated -> stringResource(R.string.workspace_win_hibernated)
                        win.isMinimized -> stringResource(R.string.workspace_win_minimized)
                        else -> stringResource(R.string.workspace_win_live)
                    },
                    fontSize = 9.5.sp,
                    color = OpalPalette.TextMuted,
                    maxLines = 1,
                )
            }
        }
    }
}
