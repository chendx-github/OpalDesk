package io.github.lengsukq.opaldesk.compositor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isBackPressed
import androidx.compose.ui.input.pointer.isForwardPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.ui.CompositorWindowFocusFlags
import io.github.lengsukq.opaldesk.ui.OpalImeFocusTracker
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Topmost workspace layer for the Ctrl+Alt+Q region snipping tool (issue #14 points 2 & 3): the
 * frozen-frame marquee plus the bottom-right result thumbnail card.
 *
 * It is mounted last inside [WorkspaceOverlayHost], above the Dock, Top Bar, every popover, the
 * context menus and the notification banner, and it consumes **all** pointer events so a drag can
 * never reach a window, Dock or popover underneath. Keys are grabbed one level up by
 * [RegionScreenshotController.handleHostKey], called from `WorkstationKeyDispatcher.handleGlobalShortcut`,
 * because physical / remote keys are routed by the host window dispatcher and never reach this
 * Compose node. Back via gesture navigation or a mouse side button is caught by
 * [io.github.lengsukq.opaldesk.ui.OpalModalPortal]'s dispatcher owner in the same way.
 *
 * Compose only draws and forwards gestures here: tap-vs-area, clamping, frame cropping and label
 * flipping are pure logic in [RegionSelectGeometry] / [RegionScreenshotPolicy].
 */
private const val REGION_TAP_SLOP_DP = 6f
private const val REGION_MIN_SIDE_DP = 4f

/** Matches macdesk's `PREVIEW_MS`: long enough to read, short enough to never get in the way. */
private const val REGION_THUMB_AUTO_MS = 4200L

/** ~60 % black dim; the live selection keeps its original brightness (Windows snipping look). */
private val RegionDimColor = Color(0x99000000L)
private val RegionSelectionStroke = Color(0xFF0A84FFL)
private val RegionHoverCrosshair = Color(0x66FFFFFFL)
private val RegionLabelBg = Color(0xE60A84FFL)
private val RegionHintBg = Color(0xD9000000)
private val RegionHintText = Color(0xFFEDEDF2L)
private val RegionCardBg = Color(0xF214161CL)
private val RegionCardBorder = Color(0x33FFFFFFL)
private val RegionCardImageBg = Color(0xFF0A0B0FL)

private val nextRegionHostId = AtomicLong(1L)

/** Workspace-side adapter: resolves the capture window and clears popovers for one host surface. */
private class WorkspaceRegionCaptureHost(
    private val captureWindow: () -> Window?,
    private val onBeforeCapture: () -> Unit,
) : RegionCaptureHost {
    override val hostId: Long = nextRegionHostId.getAndIncrement()

    private var canvasW: Int = 0
    private var canvasH: Int = 0
    override val canvasWidthPx: Int get() = canvasW
    override val canvasHeightPx: Int get() = canvasH

    fun updateCanvasSize(width: Int, height: Int) {
        canvasW = width
        canvasH = height
    }

    override fun requestFrame(onFrame: (frame: Bitmap?, reason: String?) -> Unit) {
        ScreenCaptureFrame.capture(captureWindow(), onFrame)
    }

    override fun dismissWorkspacePopovers() = onBeforeCapture()
}

/**
 * Mounts the marquee + thumbnail card and registers this workspace surface as a capture host. Also
 * owns the two entry points that need composition context: the runtime adb broadcast receiver and
 * the Back callback for gesture navigation / mouse side buttons.
 */
@Composable
internal fun RegionScreenshotLayerHost(
    ui: WorkspaceUiState,
    canvasW: Int,
    canvasH: Int,
) {
    val ctx = LocalContext.current
    val activityWindow = remember(ctx) { ControlCenterActions.findActivity(ctx)?.window }
    // `LocalDesktopCaptureWindow` is what an external `Presentation` provides; falling back to the
    // host Activity window mirrors ControlCenterActions.captureDesktopScreenshot on Display 0.
    val captureWindow = LocalDesktopCaptureWindow.current ?: activityWindow
    val host = remember(captureWindow) {
        WorkspaceRegionCaptureHost(
            captureWindow = { captureWindow },
            onBeforeCapture = { ui.dismissAllPopovers() },
        )
    }
    SideEffect { host.updateCanvasSize(canvasW, canvasH) }
    // The broadcast receivers survive recomposition, so read the freshest canvas through delegates
    // instead of re-registering them (a re-register window would drop an arm-and-fire broadcast).
    val liveCanvasW by rememberUpdatedState(canvasW)
    val liveCanvasH by rememberUpdatedState(canvasH)
    val liveCaptureWindow by rememberUpdatedState(captureWindow)
    val shot by RegionScreenshotController.resultFlow.collectAsState()
    val session by RegionScreenshotController.sessionFlow.collectAsState()
    val sessionActive = session?.let { it.hostId == host.hostId } == true
    DisposableEffect(host) {
        RegionScreenshotController.attachHost(host)
        onDispose { RegionScreenshotController.detachHost(host) }
    }
    DisposableEffect(host, ctx) {
        val receiver = RegionScreenshotRequestReceiver(
            host = host,
            runSelfTest = {
                runRegionScreenshotSelfTest(
                    host = host,
                    ctx = ctx,
                    captureWindow = liveCaptureWindow,
                    canvasW = liveCanvasW,
                    canvasH = liveCanvasH,
                )
            },
        )
        val filter = IntentFilter(RegionScreenshotController.ACTION_REGION_SCREENSHOT)
            .apply { addAction(ACTION_REGION_SCREENSHOT_SELFTEST) }
        // Runtime (not manifest) registration keeps the adb entry point tied to a live workspace:
        // with no mounted host there is nothing to freeze. RECEIVER_EXPORTED so a plain
        // `adb shell am broadcast -a io.github.lengsukq.opaldesk.REGION_SCREENSHOT` gets delivered.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                ctx.registerReceiver(receiver, filter)
            }
        }
        onDispose { runCatching { ctx.unregisterReceiver(receiver) } }
    }
    // Back through gesture nav / mouse side button must cancel the marquee and never reach the
    // desktop back policy (minimize window, leave DeX, ...) while a selection is live.
    val backDispatcherOwner = LocalOnBackPressedDispatcherOwner.current
    DisposableEffect(backDispatcherOwner, sessionActive) {
        if (backDispatcherOwner == null || !sessionActive) return@DisposableEffect onDispose { }
        val callback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                RegionScreenshotController.cancelActiveSession("back-gesture")
            }
        }
        backDispatcherOwner.onBackPressedDispatcher.addCallback(callback)
        onDispose { callback.remove() }
    }
    // The marquee is a local overlay that owns the keyboard, so on the external `Presentation` path
    // (where the window may legitimately run FLAG_NOT_FOCUSABLE because a guest display holds focus)
    // Esc/right-click would otherwise never reach `dispatchKeyEvent`. Take the focus bits for the
    // duration of the selection and hand them straight back to whatever the host decides next.
    DisposableEffect(captureWindow, sessionActive) {
        val win = captureWindow?.takeIf { sessionActive } ?: return@DisposableEffect onDispose { }
        val mask = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val savedFlags = runCatching { (win.attributes?.flags ?: 0) and mask }.getOrDefault(0)
        WorkstationKeyDispatcher.applyCompositorWindowFocusFlags(
            win,
            CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = false),
        )
        // Clearing FLAG_NOT_FOCUSABLE does not move WindowManager's keyboard focus: while a guest
        // `OpalWin-*` display owns it (the normal state after opening any app, and the only state in
        // which the focus-independent evdev/Control-Center/adb entries are needed at all) Esc keeps
        // being delivered to the guest app and the marquee can never be cancelled. Verified on
        // API 36: the frozen frame stays up while the guest navigates underneath it. Ask the daemon
        // for the same local-focus handshake the soft-IME host uses (`TX_SET_LOCAL_IME_FOCUS`), and
        // release it on every exit path (commit, cancel, host switch, dispose).
        val hostDisplayId = runCatching { win.decorView.display?.displayId }.getOrNull()
            ?: android.view.Display.DEFAULT_DISPLAY
        val claimHostKeyboard = !OpalImeFocusTracker.localComposeTextFieldFocused
        if (claimHostKeyboard) {
            BridgeClient.setLocalTextFieldFocusedOneway(true, hostDisplayId)
        }
        onDispose {
            WorkstationKeyDispatcher.applyCompositorWindowFocusFlags(
                win,
                CompositorWindowFocusFlags(
                    notFocusable = savedFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0,
                    altFocusableIm = savedFlags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM != 0,
                ),
            )
            if (claimHostKeyboard) {
                BridgeClient.setLocalTextFieldFocusedOneway(false, hostDisplayId)
            }
        }
    }

    val liveShot = shot?.takeIf { !it.shot.isRecycled }
    if (liveShot != null) {
        // The card only claims its own bounds: taps outside still drive the desktop underneath.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10_090f),
            contentAlignment = Alignment.BottomEnd,
        ) {
            RegionShotThumbnailCard(result = liveShot, onDismiss = { RegionScreenshotController.dismissResult() })
        }
    }

    val liveSession = session?.takeIf { it.hostId == host.hostId && !it.frame.isRecycled }
    if (liveSession != null) {
        RegionScreenshotSelectionLayer(
            session = liveSession,
            modifier = Modifier
                .fillMaxSize()
                .zIndex(10_091f),
        )
    }
}

/** adb / automation entry point; only the owning workspace surface answers. */
private class RegionScreenshotRequestReceiver(
    private val host: RegionCaptureHost,
    private val runSelfTest: () -> Unit,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            RegionScreenshotController.ACTION_REGION_SCREENSHOT -> {
                if (!RegionScreenshotController.isHostOwner(host)) return
                val source = intent.getStringExtra(RegionScreenshotController.EXTRA_SOURCE)
                    ?.takeIf { it.isNotBlank() } ?: "adb"
                RegionScreenshotController.request(context, source)
            }
            ACTION_REGION_SCREENSHOT_SELFTEST -> {
                if (!RegionScreenshotController.isHostOwner(host)) return
                runSelfTest()
            }
        }
    }
}

/** Windows-style marquee: frozen frame, dim everywhere except the selection, live size label. */
@Composable
private fun RegionScreenshotSelectionLayer(
    session: RegionScreenshotSession,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val tapSlopPx = with(density) { REGION_TAP_SLOP_DP.dp.toPx() }
    val minSidePx = with(density) { REGION_MIN_SIDE_DP.dp.toPx() }
    val edgePadPx = with(density) { 6.dp.toPx() }
    val topSafePx = with(density) { 46.dp.toPx() }
    val borderPx = with(density) { max(1f, 1.4.dp.toPx()) }

    var overlaySize by remember(session) { mutableStateOf(IntSize.Zero) }
    // First-pass estimate; the real measured size feeds back through `onSizeChanged` below.
    var labelSize by remember(session) { mutableStateOf(IntSize(96, 22)) }
    var start by remember(session) { mutableStateOf<RegionPointPx?>(null) }
    var current by remember(session) { mutableStateOf<RegionPointPx?>(null) }
    var hover by remember(session) { mutableStateOf<RegionPointPx?>(null) }
    val bitmapPaint = remember { Paint().apply { isFilterBitmap = true } }

    val startPoint = start
    val currentPoint = current
    val canvasW = overlaySize.width.toFloat()
    val canvasH = overlaySize.height.toFloat()
    val selection = remember(startPoint, currentPoint, overlaySize) {
        if (startPoint == null || currentPoint == null) null
        else RegionSelectGeometry.normalizedBox(startPoint, currentPoint, canvasW, canvasH)
    }
    val frame = session.frame
    val sizeLabel = remember(selection, overlaySize, frame) {
        selection?.let {
            RegionSelectGeometry.formatSizeLabel(
                it, overlaySize.width, overlaySize.height, frame.width, frame.height,
            )
        }
    }
    val labelAnchor = remember(selection, labelSize, overlaySize) {
        selection?.let {
            RegionSelectGeometry.labelAnchor(
                box = it,
                canvasW = canvasW,
                canvasH = canvasH,
                labelW = labelSize.width.toFloat(),
                labelH = labelSize.height.toFloat(),
                edgePadPx = edgePadPx,
                topSafePx = topSafePx,
            )
        }
    }
    // While dragging, the aiming crosshair follows the pointer; before any drag it follows hover.
    val guidePoint = if (currentPoint != null) currentPoint else hover

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { overlaySize = it }
                .pointerInput(session, tapSlopPx, minSidePx) {
                    awaitPointerEventScope {
                        awaitRegionMarqueePointer(
                            onHover = { point -> hover = point },
                            onDrag = { from, to ->
                                start = from
                                current = to
                            },
                            onRelease = { from, to ->
                                hover = null
                                RegionScreenshotController.commit(
                                    context = ctx,
                                    session = session,
                                    outcome = RegionSelectGeometry.resolveCommit(
                                        start = from,
                                        current = to,
                                        canvasW = overlaySize.width.toFloat(),
                                        canvasH = overlaySize.height.toFloat(),
                                        tapSlopPx = tapSlopPx,
                                        minSidePx = minSidePx,
                                    ),
                                    overlayW = overlaySize.width,
                                    overlayH = overlaySize.height,
                                )
                            },
                            onCancel = {
                                hover = null
                                RegionScreenshotController.cancelActiveSession("right-click")
                            },
                        )
                    }
                },
        ) {
            drawFrozenFrame(session.frame, bitmapPaint)
            if (selection == null) {
                drawRect(RegionDimColor)
                if (guidePoint != null) drawCrosshair(guidePoint)
            } else {
                drawSelectionMask(selection, guidePoint, borderPx, canvasW, canvasH)
            }
        }

        // Live size readout beside the marquee; the anchor flips inside when it would leave screen.
        if (sizeLabel != null && labelAnchor != null) {
            BasicText(
                text = sizeLabel,
                modifier = Modifier
                    .offset { IntOffset(labelAnchor.x.roundToInt(), labelAnchor.y.roundToInt()) }
                    .onSizeChanged { labelSize = it }
                    .clip(RoundedCornerShape(4.dp))
                    .background(RegionLabelBg)
                    .padding(horizontal = 7.dp, vertical = 3.dp),
                style = TextStyle(
                    color = Color.White,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                ),
            )
        }

        BasicText(
            text = stringResource(R.string.region_shot_hint),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 14.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(RegionHintBg)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            style = TextStyle(color = RegionHintText, fontSize = 12.sp),
        )
    }
}

private fun DrawScope.drawFrozenFrame(frame: Bitmap, paint: Paint) {
    if (frame.isRecycled || size.width <= 0f || size.height <= 0f) return
    drawContext.canvas.nativeCanvas.drawBitmap(
        frame,
        Rect(0, 0, frame.width, frame.height),
        Rect(0, 0, size.width.roundToInt(), size.height.roundToInt()),
        paint,
    )
}

private fun DrawScope.drawCrosshair(point: RegionPointPx) {
    drawLine(RegionHoverCrosshair, Offset(0f, point.y), Offset(size.width, point.y), 1f)
    drawLine(RegionHoverCrosshair, Offset(point.x, 0f), Offset(point.x, size.height), 1f)
}

private fun DrawScope.drawSelectionMask(
    selection: RegionBoxPx,
    guidePoint: RegionPointPx?,
    borderPx: Float,
    canvasW: Float,
    canvasH: Float,
) {
    // Four dim bands instead of scrim + clipped redraw: the selection keeps its exact frozen pixels.
    if (selection.top > 0f) {
        drawRect(RegionDimColor, Offset.Zero, Size(canvasW, selection.top))
    }
    if (selection.bottom < canvasH) {
        drawRect(RegionDimColor, Offset(0f, selection.bottom), Size(canvasW, canvasH - selection.bottom))
    }
    if (selection.left > 0f) {
        drawRect(RegionDimColor, Offset(0f, selection.top), Size(selection.left, selection.height))
    }
    if (selection.right < canvasW) {
        drawRect(RegionDimColor, Offset(selection.right, selection.top), Size(canvasW - selection.right, selection.height))
    }
    if (guidePoint != null) {
        // The crosshair is clipped to the marquee, so guides never leak into the dimmed area.
        clipRect(
            left = selection.left,
            top = selection.top,
            right = selection.right,
            bottom = selection.bottom,
        ) {
            drawCrosshair(guidePoint)
        }
    }
    drawRect(
        color = RegionSelectionStroke,
        topLeft = Offset(selection.left, selection.top),
        size = Size(selection.width, selection.height),
        style = Stroke(width = borderPx),
    )
}

/**
 * Marquee gesture loop. A raw [PointerEventPass.Main] loop instead of `detectDragGestures`, because
 * the layer must also swallow hover, scroll-wheel and secondary/tertiary/side button events: nothing
 * under the frozen frame may react while a selection is live.
 */
private suspend fun AwaitPointerEventScope.awaitRegionMarqueePointer(
    onHover: (RegionPointPx?) -> Unit,
    onDrag: (start: RegionPointPx, current: RegionPointPx) -> Unit,
    onRelease: (start: RegionPointPx, current: RegionPointPx) -> Unit,
    onCancel: () -> Unit,
) {
    var trackedId: PointerId? = null
    var downAt = RegionPointPx(0f, 0f)
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        if (event.type == PointerEventType.Exit) {
            if (trackedId == null) onHover(null)
            continue
        }
        for (change in event.changes) {
            when {
                trackedId == null && change.pressed -> {
                    val buttons = currentEvent.buttons
                    if (buttons.isSecondaryPressed || buttons.isTertiaryPressed ||
                        buttons.isBackPressed || buttons.isForwardPressed
                    ) {
                        change.consume()
                        onCancel()
                        return
                    }
                    trackedId = change.id
                    downAt = RegionPointPx(change.position.x, change.position.y)
                    onDrag(downAt, downAt)
                }

                change.id == trackedId && change.pressed -> {
                    onDrag(downAt, RegionPointPx(change.position.x, change.position.y))
                }

                change.id == trackedId -> {
                    trackedId = null
                    onRelease(downAt, RegionPointPx(change.position.x, change.position.y))
                    return
                }

                trackedId == null && !change.pressed && change.type == PointerType.Mouse -> {
                    onHover(RegionPointPx(change.position.x, change.position.y))
                }
            }
            change.consume()
        }
    }
}

/** Bottom-right result card: tap to close, auto-hides after a few seconds. */
@Composable
private fun RegionShotThumbnailCard(
    result: RegionShotResult,
    onDismiss: () -> Unit,
) {
    LaunchedEffect(result) {
        delay(REGION_THUMB_AUTO_MS)
        onDismiss()
    }
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .padding(end = 16.dp, bottom = 76.dp)
            .width(292.dp)
            .clip(shape)
            .background(RegionCardBg)
            .border(1.dp, RegionCardBorder, shape)
            .pointerInput(result) { detectTapGestures { onDismiss() } },
    ) {
        if (!result.shot.isRecycled) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(168.dp)
                    .background(RegionCardImageBg),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = result.shot.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(8.dp),
                    contentScale = ContentScale.Fit,
                )
            }
        }
        val savedLine = stringResource(
            if (result.galleryUri != null) R.string.region_shot_thumb_gallery else R.string.region_shot_thumb_private,
        )
        BasicText(
            text = "$savedLine · ${result.fileName}",
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 9.dp),
            style = TextStyle(color = RegionHintText, fontSize = 11.5.sp, fontWeight = FontWeight.Medium),
        )
        BasicText(
            text = stringResource(R.string.region_shot_thumb_hint),
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 11.dp),
            style = TextStyle(color = RegionHoverCrosshair, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace),
        )
    }
}
