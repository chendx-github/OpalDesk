package io.github.lengsukq.opaldesk.compositor

import android.graphics.Matrix
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.injectNativeWindowMotionOneway
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.input.LocalInputBindingExecutor
import io.github.lengsukq.opaldesk.input.extractMouseButtonCode
import io.github.lengsukq.opaldesk.input.findMatchingMouseBinding
import io.github.lengsukq.opaldesk.input.normalizeAndroidMetaState
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow

private const val META_CTRL_MASK =
    KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_CTRL_RIGHT_ON

private val windowPointerDropLog = PointerDropLogger()

/**
 * Returns `true` when the wheel detent was consumed as a Ctrl+wheel zoom instead of a scroll.
 *
 * <p>The detent never changes the window resolution/DPI: it becomes a stepped two-finger pinch at
 * the pointer position, which is the only shape app-side zoom detectors react to. Disabled until
 * the user turns on Ctrl+wheel zoom, so a wheel keeps scrolling exactly as before.
 */
private fun dispatchCtrlWheelPinch(
    win: CompositorWindow,
    mappedX: Float,
    mappedY: Float,
    rawV: Float,
    contentWidthPx: Int,
    contentHeightPx: Int,
): Boolean {
    if (rawV == 0f) return false
    if (!io.github.lengsukq.opaldesk.prefs.AppPrefs.ctrlWheelPinchEnabledFlow.value) return false
    WindowSmoothScrollDispatcher.cancelWindow(win.windowId)
    WindowPinchDispatcher.onWheel(
        windowId = win.windowId,
        mappedX = mappedX,
        mappedY = mappedY,
        contentWidthPx = contentWidthPx.coerceAtLeast(2).toFloat(),
        contentHeightPx = contentHeightPx.coerceAtLeast(2).toFloat(),
        notches = if (rawV > 0f) 1 else -1,
    )
    return true
}

/**
 * Per-event pointer mapping from the window surface view pixels to VirtualDisplay pixels.
 *
 * <p>When [rotation] is `null` (the default orientation modes) this is byte-for-byte the historic
 * axis mapping. When the hosted app rotated its own display it delegates to the *same*
 * [RotationTransform] that built the texture matrix, so a pointer can never land anywhere other than
 * the pixel drawn under it, and coordinates are expressed in the display's upright (logical) space,
 * which is what `IInputManager` expects after a rotation.
 */
internal class WindowViewPointerMap(
    private val viewW: Int,
    private val viewH: Int,
    private val contentWidth: Int,
    private val contentHeight: Int,
    private val cropTopDisplayPx: Int,
    private val rotation: RotationTransform?,
) {
    private val inverse: Affine2D? = rotation?.viewToContent(viewW, viewH)
    private val maxX: Float = (((rotation?.uprightWidth ?: contentWidth) - 1).coerceAtLeast(0)).toFloat()
    private val maxY: Float = (((rotation?.uprightHeight ?: contentHeight) - 1).coerceAtLeast(0)).toFloat()

    /** Pixels to use for anything that needs the pointer space size (e.g. pinch spacing). */
    val pointerWidth: Int get() = rotation?.uprightWidth ?: contentWidth
    val pointerHeight: Int get() = rotation?.uprightHeight ?: contentHeight

    fun x(viewX: Float, viewY: Float): Float {
        val map = inverse ?: return CompositorGeometry.mapViewToDisplayCoord(viewX, viewW, contentWidth)
        return map.mapX(viewX, viewY).coerceIn(0f, maxX)
    }

    fun y(viewX: Float, viewY: Float): Float {
        val map = inverse ?: return mapViewYToDisplayY(viewY, viewH, contentHeight, cropTopDisplayPx)
        return map.mapY(viewX, viewY).coerceIn(0f, maxY)
    }
}

private fun isCtrlPressed(metaState: Int): Boolean = (metaState and META_CTRL_MASK) != 0

/**
 * Rate-limited record of a pointer that reached a window surface but cannot be delivered, which is
 * how a second finger landing on chrome/letterbox silently turns a pinch into a one-finger drag.
 */
private fun logUnownedPointer(win: CompositorWindow, action: Int, pointerCount: Int, reason: String) {
    if (!windowPointerDropLog.shouldLog(SystemClock.uptimeMillis())) return
    OpalLogStore.i(
        "Input",
        "OPALDESK_POINTER_DROP wid=${win.windowId} action=${WindowPointerRouting.maskAction(action)} " +
            "pointers=$pointerCount reason=$reason",
    )
}

/**
 * Intercepts Compose [PointerEventType.Scroll] and unpressed mouse/stylus hover directly:
 * `AndroidComposeView` intercepts `GenericMotionEvent` (`ACTION_SCROLL` & `ACTION_HOVER_MOVE`)
 * into Compose `PointerInput` rather than `AndroidView.onGenericMotionListener` whenever
 * ancestor `pointerInput` modifiers exist. Forwarding hover here keeps the VirtualDisplay
 * cursor and stylus hover state synchronized before press transitions.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.windowSurfaceHoverAndScrollInput(
    windowId: Int,
    getCurrentWindow: () -> CompositorWindow,
    getCurrentHeaderPx: () -> Int,
    getCurrentCropTopPx: () -> Int,
    getCurrentRotation: () -> RotationTransform?,
    hoverInputState: WindowHoverInputState,
    visualGeometry: WindowVisualGeometryRegistry?,
): Modifier = pointerInput(windowId, "mouse_hover_and_scroll") {
    awaitPointerEventScope {
        while (true) {
            val ev = awaitPointerEvent(PointerEventPass.Initial)
            val change = if (ev.type == PointerEventType.Scroll) {
                ev.changes.firstOrNull { it.scrollDelta.x != 0f || it.scrollDelta.y != 0f }
            } else {
                ev.changes.firstOrNull {
                    (it.type == PointerType.Mouse || it.type == PointerType.Stylus || it.type == PointerType.Eraser) &&
                        !it.pressed && !it.previousPressed
                }
            } ?: continue
            // Compose pointerInput may consume generic events before the AndroidView
            // listener sees them. Use its original MotionEvent when available.
            val original = ev.motionEvent
            if (original != null && original.pointerCount == 1 &&
                isNativeGeneric(original.actionMasked) && nativeMotionEligible(original)) {
                val win = getCurrentWindow()
                val localX = change.position.x
                val localY = (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                val occluded = original.actionMasked != MotionEvent.ACTION_HOVER_EXIT &&
                    visualGeometry.isWindowPointOccluded(win, localX, localY, BridgeClient.sceneFlow.value.visibleWindows)
                if (!occluded && win.isLive && win.displayId > 0 && size.width > 1 && size.height > 1) {
                    if (hoverInputState.claimRawGeneric(original.actionMasked, original.eventTime, original.deviceId)) {
                        val local = MotionEvent.obtain(original)
                        try {
                            local.offsetLocation(change.position.x - local.x, change.position.y - local.y)
                            BridgeClient.injectNativeWindowMotionOneway(win, local, size.width, size.height, getCurrentCropTopPx())
                        } finally { local.recycle() }
                    }
                    if (ev.type == PointerEventType.Scroll) change.consume()
                    continue
                }
            }
            if (ev.type == PointerEventType.Scroll) {
                val delta = change.scrollDelta
                val vScroll = -delta.y
                val hScroll = delta.x
                if (vScroll != 0f || hScroll != 0f) {
                    val win = getCurrentWindow()
                    val rotation = getCurrentRotation()
                    val localX = change.position.x
                    val localY = (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                    val occluded = visualGeometry.isWindowPointOccluded(
                        target = win,
                        localX = localX,
                        localY = localY,
                        visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                    )
                    if (!occluded && win.isLive && win.displayId > 0 &&
                        hoverInputState.tryClaimScroll(change.uptimeMillis)) {
                        change.consume()
                        // Same fitted box the child view is laid out in: this pointerInput sees the whole
                        // window box, so a locked (letterboxed) window must be translated and mapped
                        // against the fitted size or the wheel lands on the wrong content pixel.
                        val fit = WindowContentFit.fittedBox(
                            size.width, size.height, contentFitAspect(win, rotation),
                        )
                        val pointerMap = WindowViewPointerMap(
                            viewW = fit.width,
                            viewH = fit.height,
                            contentWidth = win.contentWidth.coerceAtLeast(2),
                            contentHeight = win.contentHeight.coerceAtLeast(2),
                            cropTopDisplayPx = getCurrentCropTopPx(),
                            rotation = rotation,
                        )
                        val contentX = fit.localX(change.position.x)
                        val contentY = fit.localY(change.position.y)
                        val mappedX = pointerMap.x(contentX, contentY)
                        val mappedY = pointerMap.y(contentX, contentY)
                        if (ev.keyboardModifiers.isCtrlPressed &&
                            dispatchCtrlWheelPinch(
                                win, mappedX, mappedY, vScroll,
                                pointerMap.pointerWidth, pointerMap.pointerHeight,
                            )
                        ) {
                            continue
                        }
                        WindowSmoothScrollDispatcher.enqueue(
                            windowId = win.windowId,
                            mappedX = mappedX,
                            mappedY = mappedY,
                            rawH = hScroll,
                            rawV = vScroll,
                        )
                    }
                }
            } else {
                val isStylusOrEraser = change.type == PointerType.Stylus || change.type == PointerType.Eraser
                if ((change.type == PointerType.Mouse || isStylusOrEraser) &&
                    !change.pressed &&
                    !change.previousPressed &&
                    (ev.type == PointerEventType.Move ||
                        ev.type == PointerEventType.Enter ||
                        ev.type == PointerEventType.Exit)
                ) {
                    val win = getCurrentWindow()
                    if (win.isLive && win.displayId > 0 && size.width > 0 && size.height > 0) {
                        val localX = change.position.x
                        val localY = (if (win.isFullscreen) 0 else getCurrentHeaderPx()) + change.position.y
                        val occluded = ev.type != PointerEventType.Exit && visualGeometry.isWindowPointOccluded(
                            target = win,
                            localX = localX,
                            localY = localY,
                            visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                        )
                        val hoverAction = when (ev.type) {
                            PointerEventType.Enter -> MotionEvent.ACTION_HOVER_ENTER
                            PointerEventType.Exit -> MotionEvent.ACTION_HOVER_EXIT
                            else -> MotionEvent.ACTION_HOVER_MOVE
                        }
                        val evtTime = change.uptimeMillis.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
                        if (!occluded && hoverInputState.tryClaimHover(isStylusOrEraser, hoverAction, evtTime, nativePenRoutingEnabled())) {
                            val rotation = getCurrentRotation()
                            val fit = WindowContentFit.fittedBox(
                                size.width, size.height, contentFitAspect(win, rotation),
                            )
                            val pointerMap = WindowViewPointerMap(
                                viewW = fit.width,
                                viewH = fit.height,
                                contentWidth = win.contentWidth.coerceAtLeast(2),
                                contentHeight = win.contentHeight.coerceAtLeast(2),
                                cropTopDisplayPx = getCurrentCropTopPx(),
                                rotation = rotation,
                            )
                            val contentX = fit.localX(change.position.x)
                            val contentY = fit.localY(change.position.y)
                            val mappedX = pointerMap.x(contentX, contentY)
                            val mappedY = pointerMap.y(contentX, contentY)
                            val toolType = when (change.type) {
                                PointerType.Eraser -> MotionEvent.TOOL_TYPE_ERASER
                                PointerType.Stylus -> MotionEvent.TOOL_TYPE_STYLUS
                                else -> MotionEvent.TOOL_TYPE_MOUSE
                            }
                            val toolTypes = intArrayOf(toolType)
                            if (isStylusOrEraser) {
                                if (hoverAction == MotionEvent.ACTION_HOVER_EXIT) {
                                    hoverInputState.activeStylusHover.set(null)
                                } else {
                                    hoverInputState.activeStylusHover.set(
                                        StylusHoverSnapshot(0, toolType, mappedX, mappedY, evtTime),
                                    )
                                }
                            }
                            BridgeClient.injectWindowMotionOneway(
                                windowId = win.windowId,
                                action = hoverAction,
                                downTime = evtTime,
                                eventTime = evtTime,
                                source = WindowStylusInputPolicy.resolveMotionSource(
                                    isMouse = change.type == PointerType.Mouse,
                                    toolTypes = toolTypes,
                                ),
                                buttonState = 0,
                                actionButton = 0,
                                hScroll = 0f,
                                vScroll = 0f,
                                pointerIds = intArrayOf(0),
                                toolTypes = toolTypes,
                                xs = floatArrayOf(mappedX),
                                ys = floatArrayOf(mappedY),
                                pressures = floatArrayOf(0f),
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun isMouseMotionEvent(ev: MotionEvent): Boolean =
    !(ev.pointerCount > 0 && WindowStylusInputPolicy.isStylusToolType(ev.getToolType(0))) &&
        ((ev.source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE))

private fun nativePenRoutingEnabled(): Boolean =
    io.github.lengsukq.opaldesk.input.BetaPeripheralLockClient.state.value.enabled

private fun isNativeGeneric(action: Int): Boolean =
    action == MotionEvent.ACTION_SCROLL || action == MotionEvent.ACTION_HOVER_ENTER ||
        action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_EXIT

private fun nativeMotionEligible(ev: MotionEvent): Boolean {
    val status = BridgeClient.statusFlow.value
    if (!status.connected || !status.nativeMotionPassthrough || status.restartRequired ||
        status.inputBackendMode == BridgeProtocol.InputBackend.UHID ||
        status.injectStatus == BridgeProtocol.InputBackend.STATUS_UHID ||
        io.github.lengsukq.opaldesk.external.AirMouseDispatchScope.active ||
        ev.pointerCount !in 1..32 || ev.historySize > 256 ||
        ev.source and InputDevice.SOURCE_CLASS_POINTER == 0) return false
    if (isMouseMotionEvent(ev)) {
        // Local generated trackpad events have deviceId=0 and do not contain native button edges.
        // AOSP injected remote events normally have VIRTUAL_KEYBOARD_ID (-1).
        return !status.mouseTouchCompatibility && ev.deviceId != 0
    }
    if (WindowStylusInputPolicy.isStylusToolType(ev.getToolType(0))) return nativePenRoutingEnabled()
    return ev.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
}

/**
 * Identity of the matrix [applyTopCropTransform] pushes into `TextureView#setTransform`.
 *
 * <p>Only inputs that enter the matrix belong here, and <em>all</em> of them must: a missing input
 * makes the view keep a stale matrix while the pointer map, which re-derives from the current window,
 * has already moved — the picture and the cursor disagree. `viewW` and `letterbox` were the ones that
 * went missing on the rotated path: a border drag that only changed the width, or toggling the
 * per-app resolution lock (which letterboxes), left the previous rotation matrix on screen.
 */
internal data class TopCropTransformKey(
    val rotationTurns: Int,
    val cropTopPx: Int,
    val contentH: Int,
    val viewW: Int,
    val viewH: Int,
    val letterbox: Boolean,
)

/** What [applyTopCropTransform] has to do for the current inputs. */
internal sealed class TopCropTransformPlan {
    /** Nothing to write: the view already shows the matrix these inputs describe. */
    internal object Keep : TopCropTransformPlan()

    /** Reset to the identity transform (no crop, no rotation). */
    internal object Clear : TopCropTransformPlan()

    /** Push [matrixValues] (row-major 3x3, i.e. `Matrix#setValues`) and remember [key]. */
    internal class Push(val key: TopCropTransformKey, val matrixValues: FloatArray) : TopCropTransformPlan()
}

/**
 * Pure decision for [applyTopCropTransform]: which matrix (if any) the view must show, tagged with the
 * key that dedupes it. Kept free of `View` access so the dedupe contract is unit-testable on the JVM.
 */
internal fun planTopCropTransform(
    rotation: RotationTransform?,
    cropTopDisplayPx: Int,
    contentH: Int,
    viewW: Int,
    viewH: Int,
): TopCropTransformPlan {
    if (rotation == null) {
        if (cropTopDisplayPx <= 0 || contentH <= 2 || viewH <= 0 || cropTopDisplayPx >= contentH - 2) {
            return TopCropTransformPlan.Clear
        }
        val cropRatio = cropTopDisplayPx.toFloat() / contentH.toFloat()
        val scaleY = 1f / (1f - cropRatio)
        return TopCropTransformPlan.Push(
            key = TopCropTransformKey(
                rotationTurns = 0,
                cropTopPx = cropTopDisplayPx,
                contentH = contentH,
                // The unrotated top crop is a vertical-only matrix, so the width cannot affect it and
                // must stay out of the key to avoid pointless `setTransform` writes on every drag.
                viewW = 0,
                viewH = viewH,
                letterbox = false,
            ),
            matrixValues = floatArrayOf(1f, 0f, 0f, 0f, scaleY, -cropRatio * viewH * scaleY, 0f, 0f, 1f),
        )
    }
    // A rotated matrix is undefined for a zero-sized box; keep whatever the view already shows.
    if (viewW <= 0 || viewH <= 0) return TopCropTransformPlan.Keep
    return TopCropTransformPlan.Push(
        key = TopCropTransformKey(
            rotationTurns = rotation.displayRotation,
            cropTopPx = cropTopDisplayPx,
            contentH = contentH,
            viewW = viewW,
            viewH = viewH,
            letterbox = rotation.letterbox,
        ),
        matrixValues = rotation.textureMatrixValues(viewW, viewH),
    )
}

/**
 * The only writer of `TextureView#setTransform` for a window surface.
 *
 * <p>[rotation] `null` is the historic top-crop path and stays untouched. When the hosted app
 * rotated its own display the rotation is <em>composed with</em> the top crop inside one matrix
 * ([RotationTransform.textureMatrixValues]) instead of being applied on top of it, because
 * `setTransform` keeps a single matrix: two writers would silently drop one of the two effects.
 */
internal fun applyTopCropTransform(
    view: FixedBufferTextureView,
    cropTopDisplayPx: Int,
    contentH: Int,
    rotation: RotationTransform? = null,
    windowId: Int = -1,
) {
    val viewW = view.width
    val viewH = view.height
    when (val plan = planTopCropTransform(rotation, cropTopDisplayPx, contentH, viewW, viewH)) {
        is TopCropTransformPlan.Keep -> return
        is TopCropTransformPlan.Clear -> {
            if (view.appliedTopCropTransform == null) return
            view.appliedTopCropTransform = null
            view.setTransform(null)
        }
        is TopCropTransformPlan.Push -> {
            if (view.appliedTopCropTransform == plan.key) return
            view.setTransform(Matrix().apply { setValues(plan.matrixValues) })
            view.appliedTopCropTransform = plan.key
            if (windowId > 0 && rotation != null) {
                OpalLogStore.i("Display", rotation.logLine(windowId, viewW, viewH))
            }
        }
    }
}

internal fun mapViewYToDisplayY(viewY: Float, viewH: Int, contentH: Int, cropTopDisplayPx: Int): Float {
    return io.github.lengsukq.opaldesk.input.RectInputMatrix.mapCroppedY(viewY, viewH, contentH, cropTopDisplayPx)
}

internal fun handleGenericMotionForWindow(
    viewW: Int,
    viewH: Int,
    ev: MotionEvent?,
    win: CompositorWindow,
    headerHeightPx: Int,
    cropTopDisplayPx: Int,
    rotation: RotationTransform?,
    hoverInputState: WindowHoverInputState,
    onFocusRequested: () -> Unit,
    visualGeometry: WindowVisualGeometryRegistry? = null,
): Boolean {
    if (ev == null || viewW <= 0 || viewH <= 0) return false
    val masked = ev.actionMasked
    if (masked == MotionEvent.ACTION_BUTTON_PRESS || masked == MotionEvent.ACTION_BUTTON_RELEASE) {
        val localX = ev.x
        val localY = (if (win.isFullscreen) 0 else headerHeightPx) + ev.y
        if (visualGeometry.isWindowPointOccluded(
                target = win,
                localX = localX,
                localY = localY,
                visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
            )
        ) {
            return false
        }
        if (masked == MotionEvent.ACTION_BUTTON_PRESS) {
            val btnCode = extractMouseButtonCode(ev.actionButton, ev.buttonState)
            // Primary DOWN is already focused by the daemon before injection. A second
            // asynchronous focus operation here can reorder the Compose hit path.
            if (!win.focused && btnCode != MotionEvent.BUTTON_PRIMARY) onFocusRequested()
            if (btnCode > 0 && btnCode != MotionEvent.BUTTON_PRIMARY) {
                val matched = findMatchingMouseBinding(
                    rules = BridgeClient.inputBindingsFlow.value,
                    buttonCode = btnCode,
                    androidMetaState = ev.metaState,
                    appKey = win.appKey,
                )
                if (matched != null) {
                    LocalInputBindingExecutor.execute(
                        actionId = matched.actionId,
                        targetWindow = win,
                        triggerType = InputBindingRule.TRIGGER_MOUSE,
                        code = btnCode,
                        metaMask = normalizeAndroidMetaState(ev.metaState),
                    )
                    return true
                }
            }
        }
        if (hoverInputState.hasNativeContact(ev.downTime) && win.isLive && win.displayId > 0 &&
            ev.actionButton != 0 && viewW > 1 && viewH > 1) {
            val bound = ev.actionButton != MotionEvent.BUTTON_PRIMARY &&
                findMatchingMouseBinding(
                    BridgeClient.inputBindingsFlow.value, ev.actionButton, ev.metaState, win.appKey,
                ) != null
            if (!bound) BridgeClient.injectNativeWindowMotionOneway(win, ev, viewW, viewH, cropTopDisplayPx)
            return true
        }
        // Reconstructed compatibility path owns its own supplementary edges.
        return isMouseMotionEvent(ev)
    }
    if (masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE ||
        masked == MotionEvent.ACTION_HOVER_EXIT
    ) {
        val tool0 = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val isStylusOrEraser = WindowStylusInputPolicy.isStylusToolType(tool0)
        if (!nativeMotionEligible(ev) &&
            !hoverInputState.tryClaimHover(isStylusOrEraser, masked, ev.eventTime, nativePenRoutingEnabled())) {
            return true
        }
        return forwardMotionEventToWindow(
            viewW, viewH, ev, win, headerHeightPx, cropTopDisplayPx, rotation, onFocusRequested, hoverInputState, visualGeometry,
        )
    }
    if (masked == MotionEvent.ACTION_SCROLL) {
        return forwardMotionEventToWindow(
            viewW, viewH, ev, win, headerHeightPx, cropTopDisplayPx, rotation, onFocusRequested, hoverInputState, visualGeometry,
        )
    }
    return false
}

internal fun flushStylusHoverExitIfActive(
    win: CompositorWindow,
    hoverInputState: WindowHoverInputState?,
    eventTimeMs: Long = SystemClock.uptimeMillis(),
) {
    val snapshot = hoverInputState?.activeStylusHover?.getAndSet(null) ?: return
    if (!win.isLive || win.displayId <= 0) return
    val exitTime = eventTimeMs.coerceAtLeast(snapshot.eventTimeMs)
    hoverInputState.tryClaimHover(isStylus = true, actionMasked = MotionEvent.ACTION_HOVER_EXIT, eventTimeMs = exitTime)
    val toolTypes = intArrayOf(snapshot.toolType)
    BridgeClient.injectWindowMotionOneway(
        windowId = win.windowId,
        action = MotionEvent.ACTION_HOVER_EXIT,
        downTime = exitTime,
        eventTime = exitTime,
        source = WindowStylusInputPolicy.resolveMotionSource(isMouse = false, toolTypes = toolTypes),
        buttonState = 0,
        actionButton = 0,
        hScroll = 0f,
        vScroll = 0f,
        pointerIds = intArrayOf(snapshot.pointerId),
        toolTypes = toolTypes,
        xs = floatArrayOf(snapshot.mappedX),
        ys = floatArrayOf(snapshot.mappedY),
        pressures = floatArrayOf(0f),
    )
}

internal fun forwardMotionEventToWindow(
    viewW: Int,
    viewH: Int,
    ev: MotionEvent?,
    win: CompositorWindow,
    headerHeightPx: Int,
    cropTopDisplayPx: Int,
    rotation: RotationTransform?,
    onFocusRequested: () -> Unit,
    hoverInputState: WindowHoverInputState? = null,
    visualGeometry: WindowVisualGeometryRegistry? = null,
): Boolean {
    if (ev == null || viewW <= 0 || viewH <= 0) return false
    val masked = ev.actionMasked
    val localX = ev.x
    val localY = (if (win.isFullscreen) 0 else headerHeightPx) + ev.y
    // Geometric Z-order occlusion guard: never accept clicks/hovers underneath a higher-Z floating window
    if (masked == MotionEvent.ACTION_DOWN ||
        masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE ||
        masked == MotionEvent.ACTION_SCROLL
    ) {
        if (visualGeometry.isWindowPointOccluded(
                target = win,
                localX = localX,
                localY = localY,
                visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
            )
        ) {
            return false
        }
    }
    if (isMouseMotionEvent(ev) && !io.github.lengsukq.opaldesk.external.AirMouseDispatchScope.secondary) {
        val nonPrimaryButtons = ev.buttonState and MotionEvent.BUTTON_PRIMARY.inv()
        if (nonPrimaryButtons != 0 &&
            (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_POINTER_DOWN)
        ) {
            val matched = findMatchingMouseBinding(
                rules = BridgeClient.inputBindingsFlow.value,
                buttonCode = nonPrimaryButtons,
                androidMetaState = ev.metaState,
                appKey = win.appKey,
            )
            if (matched != null) {
                // Suppress raw app injection; ACTION_BUTTON_PRESS dispatches the bound action cleanly.
                return true
            }
        }
    }
    if (masked == MotionEvent.ACTION_DOWN) {
        WindowSmoothScrollDispatcher.cancelWindow(win.windowId)
    }
    if (!win.isLive || win.displayId <= 0) {
        if (!win.focused && masked == MotionEvent.ACTION_DOWN) {
            onFocusRequested()
        }
        if (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_POINTER_DOWN) {
            logUnownedPointer(win, ev.action, ev.pointerCount, "no-live-display")
        }
        return true
    }

    // Retain the actual MotionEvent rather than flattening its pointer/axis/history data.
    // The compatibility path is still selected for synthetic trackpads, older daemons,
    // explicit touch compatibility and an already-active UHID backend.
    val raw = if (isNativeGeneric(masked)) nativeMotionEligible(ev)
        else hoverInputState?.selectNativeContact(masked, ev.downTime, nativeMotionEligible(ev)) ?: false
    if (raw && viewW > 1 && viewH > 1) {
        if (!isNativeGeneric(masked) || hoverInputState == null ||
            hoverInputState.claimRawGeneric(masked, ev.eventTime, ev.deviceId)) {
            if (masked == MotionEvent.ACTION_DOWN) {
                if (!isMouseMotionEvent(ev) && !WindowStylusInputPolicy.isStylusToolType(ev.getToolType(0))) {
                    flushStylusHoverExitIfActive(win, hoverInputState, ev.eventTime)
                } else hoverInputState?.activeStylusHover?.set(null)
            }
            BridgeClient.injectNativeWindowMotionOneway(win, ev, viewW, viewH, cropTopDisplayPx)
        }
        return true
    }

    val count = ev.pointerCount.coerceIn(1, 10)
    val ids = IntArray(count)
    val toolTypes = IntArray(count)
    val xs = FloatArray(count)
    val ys = FloatArray(count)
    val pressures = FloatArray(count)
    val touchMajors = FloatArray(count)
    val touchMinors = FloatArray(count)

    val cw = win.contentWidth.coerceAtLeast(2)
    val ch = win.contentHeight.coerceAtLeast(2)
    val pointerMap = WindowViewPointerMap(viewW, viewH, cw, ch, cropTopDisplayPx, rotation)
    // Touch-axis scaling must follow the pointer space, which is swapped after a quarter turn.
    val pointerW = pointerMap.pointerWidth
    val pointerH = pointerMap.pointerHeight
    val pointerCrop = if (rotation != null) rotation.cropTopPx else cropTopDisplayPx
    val visibleHeight = if (pointerCrop in 1 until (pointerH - 2)) pointerH - pointerCrop else pointerH
    val avgScale = ((pointerW.toFloat() / viewW.coerceAtLeast(1).toFloat()) +
        (visibleHeight.toFloat() / viewH.coerceAtLeast(1).toFloat())) * 0.5f
    for (i in 0 until count) {
        ids[i] = ev.getPointerId(i)
        val tt = ev.getToolType(i)
        toolTypes[i] = tt
        xs[i] = pointerMap.x(ev.getX(i), ev.getY(i))
        ys[i] = pointerMap.y(ev.getX(i), ev.getY(i))
        pressures[i] = ev.getPressure(i)
        touchMajors[i] = WindowStylusInputPolicy.scaleTouchAxisForDisplay(
            ev.getTouchMajor(i), tt, masked, avgScale,
        )
        touchMinors[i] = WindowStylusInputPolicy.scaleTouchAxisForDisplay(
            ev.getTouchMinor(i), tt, masked, avgScale,
        )
    }

    val isMouse = isMouseMotionEvent(ev)
    val hasStylus = WindowStylusInputPolicy.hasStylusTool(toolTypes)
    if ((masked == MotionEvent.ACTION_HOVER_ENTER || masked == MotionEvent.ACTION_HOVER_MOVE) && hasStylus) {
        hoverInputState?.activeStylusHover?.set(
            StylusHoverSnapshot(ids[0], toolTypes[0], xs[0], ys[0], ev.eventTime),
        )
    } else if (masked == MotionEvent.ACTION_HOVER_EXIT && hasStylus) {
        hoverInputState?.activeStylusHover?.set(null)
    } else if (masked == MotionEvent.ACTION_DOWN) {
        if (hasStylus) {
            hoverInputState?.activeStylusHover?.set(null)
        } else if (!isMouse) {
            flushStylusHoverExitIfActive(win, hoverInputState, ev.eventTime)
        }
    }
    // Keep the native stream identity stable when an additional finger or pen
    // enters an existing gesture. Reclassifying MOVE/POINTER_UP can cancel it.
    val isHover = masked == MotionEvent.ACTION_HOVER_ENTER ||
        masked == MotionEvent.ACTION_HOVER_MOVE || masked == MotionEvent.ACTION_HOVER_EXIT
    val nativePen = hasStylus && nativePenRoutingEnabled()
    val candidateSource = WindowStylusInputPolicy.resolveNativeContactCandidate(
        isMouse, toolTypes, ev.source, isHover, nativePen,
    )
    // Track contact identity even before a pen joins a finger gesture. Mouse input and
    // passive hover/scroll keep their existing fast paths and do not mutate contact state.
    val effSource = if (!isMouse && !isHover && masked != MotionEvent.ACTION_SCROLL) {
        hoverInputState?.resolveContactSource(masked, ev.downTime, candidateSource) ?: candidateSource
    } else candidateSource
    val motionFlags = WindowStylusInputPolicy.sanitizeForwardedMotionFlags(ev.flags)
    val normButtonState = if (
        isMouse &&
        (masked == MotionEvent.ACTION_DOWN || masked == MotionEvent.ACTION_MOVE) &&
        ev.buttonState == 0
    ) {
        MotionEvent.BUTTON_PRIMARY
    } else {
        ev.buttonState
    }
    if (masked == MotionEvent.ACTION_SCROLL) {
        if (hoverInputState != null && !hoverInputState.tryClaimScroll(ev.eventTime)) return true
        val rawV = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (isCtrlPressed(ev.metaState) &&
            dispatchCtrlWheelPinch(win, xs[0], ys[0], rawV, pointerW, pointerH)
        ) {
            return true
        }
        WindowSmoothScrollDispatcher.enqueue(
            windowId = win.windowId,
            mappedX = xs[0],
            mappedY = ys[0],
            rawH = ev.getAxisValue(MotionEvent.AXIS_HSCROLL),
            rawV = rawV,
        )
        return true
    }
    val hScroll = 0f
    val vScroll = 0f

    // Only pen streams allocate the optional advanced-axis payload.
    val penAxes = if (hasStylus) FloatArray(count * 3).also { axes ->
        for (i in 0 until count) {
            axes[i * 3] = ev.getOrientation(i)
            axes[i * 3 + 1] = ev.getAxisValue(MotionEvent.AXIS_TILT, i)
            axes[i * 3 + 2] = ev.getAxisValue(MotionEvent.AXIS_DISTANCE, i)
        }
    } else null
    val historyCount = if (hasStylus && masked == MotionEvent.ACTION_MOVE) ev.historySize.coerceAtMost(16) else 0
    val historyStart = ev.historySize - historyCount
    val penHistoryTimes = if (historyCount > 0) LongArray(historyCount) { ev.getHistoricalEventTime(historyStart + it) } else null
    val penHistorySamples = if (historyCount > 0) FloatArray(historyCount * count * 6).also { samples ->
        for (frame in 0 until historyCount) for (i in 0 until count) {
            val pos = historyStart + frame
            val base = (frame * count + i) * 6
            samples[base] = pointerMap.x(ev.getHistoricalX(i, pos), ev.getHistoricalY(i, pos))
            samples[base + 1] = pointerMap.y(ev.getHistoricalX(i, pos), ev.getHistoricalY(i, pos))
            samples[base + 2] = ev.getHistoricalPressure(i, pos)
            samples[base + 3] = ev.getHistoricalOrientation(i, pos)
            samples[base + 4] = ev.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, pos)
            samples[base + 5] = ev.getHistoricalAxisValue(MotionEvent.AXIS_DISTANCE, i, pos)
        }
    } else null
    // One host event may have to become several injected events: Android collapses a
    // multi-pointer ACTION_DOWN/ACTION_UP into a single pointer, and POINTER_DOWN/POINTER_UP must
    // carry an index that exists in the forwarded array. Pen streams stay single-frame so their
    // batched history payload keeps its (frame x pointer) layout.
    val frames = if (hasStylus) {
        listOf(
            WindowPointerRouting.InjectionFrame(
                WindowPointerRouting.maskAction(ev.action),
                (0 until count).toList(),
            ),
        )
    } else {
        WindowPointerRouting.resolveInjectionFrames(ev.action, count)
    }
    for (frame in frames) {
        val slot = frame.activeIndices
        BridgeClient.injectWindowMotionOneway(
            windowId = win.windowId,
            action = frame.action,
            downTime = ev.downTime,
            eventTime = ev.eventTime,
            source = effSource,
            buttonState = normButtonState,
            actionButton = 0,
            hScroll = hScroll,
            vScroll = vScroll,
            pointerIds = IntArray(slot.size) { ids[slot[it]] },
            toolTypes = IntArray(slot.size) { toolTypes[slot[it]] },
            xs = FloatArray(slot.size) { xs[slot[it]] },
            ys = FloatArray(slot.size) { ys[slot[it]] },
            pressures = FloatArray(slot.size) { pressures[slot[it]] },
            motionFlags = motionFlags,
            touchMajors = FloatArray(slot.size) { touchMajors[slot[it]] },
            touchMinors = FloatArray(slot.size) { touchMinors[slot[it]] },
            penAxes = penAxes,
            penHistoryTimes = penHistoryTimes,
            penHistorySamples = penHistorySamples,
        )
    }
    return true
}
