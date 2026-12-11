package io.github.lengsukq.opaldesk.compositor

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.DesktopRenderGrant
import io.github.lengsukq.opaldesk.DesktopSessionCoordinator
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.prefs.ProfileConfigStore
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.ui.OpalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal val LocalDesktopRenderGrant = staticCompositionLocalOf<DesktopRenderGrant?> { null }

@androidx.compose.runtime.Composable
internal fun rememberDesktopCommandScope(): kotlinx.coroutines.CoroutineScope {
    val grant = LocalDesktopRenderGrant.current ?: DesktopSessionCoordinator.commandGrant()
    return androidx.compose.runtime.rememberCoroutineScope { DesktopSessionCoordinator.commandContext(grant) }
}

internal fun drainWindowSurfaceOperations(onDrained: () -> Unit) =
    WindowSurfaceCoordinator.drain(onDrained)

internal fun completeWindowSurfaceRelease(grant: DesktopRenderGrant) =
    WindowSurfaceCoordinator.completeRelease(grant)

/**
 * Frames the new VirtualDisplay buffer must deliver before the resize freeze overlay is dropped.
 * SurfaceFlinger composes one transitional frame as soon as the `Surface` is re-attached after
 * `VirtualDisplay.resize()`; releasing the overlay onto that frame is what the user reads as
 * "拖完尺寸重新刷一下".
 */
private const val RESIZE_STABLE_FRAMES = 2L

/**
 * One resize commit's visual bookkeeping, plain counters and stamps only so it runs on the JVM. It lets
 * the `OPALDESK_VIS resize` anchor report measured numbers: when the commit was armed, how many live
 * frames existed then, when the first frame of the new buffer arrived, and whether the surface was
 * torn down while the commit was in flight.
 */
internal class ResizeCommitObservation {
    private val commitAtMs = AtomicLong(0L)
    private val frameBase = AtomicLong(-1L)
    private val firstFrameAtMs = AtomicLong(0L)
    private val teardowns = AtomicLong(0L)

    /** True while a commit is being observed (armed and not yet released). */
    fun armed(): Boolean = frameBase.get() >= 0L

    /** Starts observing a commit; the first arm wins so frames between the commit and the scene push stay counted. */
    fun arm(nowMs: Long, framesNow: Long) {
        if (frameBase.get() >= 0L) return
        commitAtMs.set(nowMs)
        frameBase.set(framesNow)
        firstFrameAtMs.set(0L)
        teardowns.set(0L)
    }

    /** Records the arrival of frame number [framesNow]; only the first one after the commit matters. */
    fun noteFrame(nowMs: Long, framesNow: Long) {
        if (framesNow == frameBase.get() + 1L) firstFrameAtMs.compareAndSet(0L, nowMs)
    }

    /** A surface teardown during a commit is a frame the user could have seen blank. */
    fun noteTeardown() {
        teardowns.incrementAndGet()
    }

    /** Milliseconds from the commit to the new buffer's first frame, or -1 when none arrived. */
    fun firstFrameElapsedMs(): Long {
        val first = firstFrameAtMs.get()
        return if (first <= 0L) -1L else first - commitAtMs.get()
    }

    fun teardownCount(): Int = teardowns.get().toInt()

    /** Frames the user could have seen empty: a torn-down surface, or a commit that ran uncovered. */
    fun blackFrameCount(bridgeShown: Boolean): Int =
        teardownCount() + if (bridgeShown) 0 else 1

    fun clear() {
        frameBase.set(-1L)
        firstFrameAtMs.set(0L)
        teardowns.set(0L)
    }
}

/**
 * Hardware-accelerated `TextureView` (`GL_TEXTURE_EXTERNAL_OES`) client surface host for a single
 * isolated VirtualDisplay window, paired with seamless LRU hibernation snapshot fallback.
 *
 * Because `TextureView` participates directly in the parent RenderNode tree (unlike `SurfaceView`
 * holes), moving, clipping, rounding corners, and scaling the window happens in strict 0-frame-lag
 * lockstep with the integrated macOS window chrome at native display refresh rate (60–165Hz).
 *
 * <p>Fullscreen belongs to the window the user put there: a window that another window's fullscreen box
 * merely covers keeps its live surface, task and position. Only hibernation (an LRU snapshot fallback)
 * replaces the picture, so entering fullscreen never makes the rest of the desktop look collapsed.
 */
@SuppressLint("ClickableViewAccessibility")
@Composable
fun WindowSurfaceHost(
    window: CompositorWindow,
    headerHeightPx: Int,
    onTouchFocusRequested: () -> Unit,
    resizeCommitToken: Long = 0L,
    resizeCommitShrink: Boolean = false,
    modifier: Modifier = Modifier,
    topCropPreviewDp: Int? = null,
) {
    val hostCtx = LocalContext.current
    val renderGrant = LocalDesktopRenderGrant.current
    val visualGeometry = LocalWindowVisualGeometry.current
    val profileState by ProfileConfigStore.stateFlow.collectAsState()
    val cropDp = topCropPreviewDp ?: profileState.workingConfig.appTopCropDps[window.pkg] ?: 0
    val cropTopDisplayPx = if (cropDp > 0) {
        val dpi = window.contentDpi.coerceAtLeast(120)
        val maxCrop = (window.contentHeight * 0.14f).roundToInt().coerceAtLeast(0)
        (cropDp * (dpi / 160f)).roundToInt().coerceIn(0, maxCrop)
    } else {
        0
    }

    val currentWin by rememberUpdatedState(window)
    val currentHeaderPx by rememberUpdatedState(headerHeightPx)
    val currentFocusCb by rememberUpdatedState(onTouchFocusRequested)
    val currentCropTopPx by rememberUpdatedState(cropTopDisplayPx)

    // S1 visual continuity. `wakingForLiveFrame` spans the interval between handing the Surface back to
    // the VirtualDisplay and the first frame of the resumed app: through it the window keeps showing the
    // buffer the SurfaceTexture retained, so neither the rotation nor the letterbox may be re-derived
    // from a reading the platform has not applied yet.
    val rotationContinuity = remember(window.windowId) { RotationContinuity() }
    var wakingForLiveFrame by remember(window.windowId) { mutableStateOf(false) }
    var wakeStartedAtMs by remember(window.windowId) { mutableLongStateOf(0L) }
    var lastMountedMinimized by remember(window.windowId) { mutableStateOf(window.isMinimized) }
    val resizeCommitObs = remember(window.windowId) { ResizeCommitObservation() }
    var resizeCommitLabel by remember(window.windowId) { mutableStateOf("") }

    // Presentation math for an app that rotated its own VirtualDisplay; `null` for every other
    // orientation mode, which keeps those windows on the historic draw + pointer paths.
    //
    // Only a rotation read from a live, drawn display may move the picture. A minimized, hibernated or
    // just-woken window carries either the previous display's answer or a fresh display's not-yet-applied
    // 0, and drawing from that shows the half-updated state "landscape box + rotation 0 buffer": the
    // moment of portrait the user sees when minimizing and reopening a window (RotationContinuity).
    val rotationTrusted = !window.isMinimized && !window.isHibernated &&
        window.displayId > 0 && !wakingForLiveFrame
    val effectiveRotation = rotationContinuity.observe(window.displayRotation, rotationTrusted)
    val rotationTransform = remember(
        effectiveRotation,
        window.orientationMode,
        window.contentWidth,
        window.contentHeight,
        window.resolutionLocked,
        cropTopDisplayPx,
    ) { RotationTransform.forWindow(window, cropTopDisplayPx, effectiveRotation) }
    val currentRotation by rememberUpdatedState(rotationTransform)

    var hibernateBitmap by remember(window.windowId) { mutableStateOf<Bitmap?>(null) }
    var hasRenderedLiveFrame by remember(window.windowId) { mutableStateOf(false) }
    var surfaceEpoch by remember(window.windowId) { mutableLongStateOf(0L) }
    var restoreTimedOut by remember(window.windowId) { mutableStateOf(false) }
    val restoreReady = window.displayId > 0 && window.taskVerified && hasRenderedLiveFrame
    LaunchedEffect(window.windowId, surfaceEpoch, window.isHibernated, restoreReady) {
        restoreTimedOut = false
        if (!restoreReady && !window.isHibernated) {
            delay(8_000)
            restoreTimedOut = true
        }
    }
    var surfaceContainer by remember(window.windowId) { mutableStateOf<WindowSurfaceContainerView?>(null) }
    var resizeBridgeGen by remember(window.windowId) { mutableLongStateOf(0L) }
    var resizeBridgeSettleMs by remember(window.windowId) { mutableLongStateOf(ResizeBridgePolicy.SHRINK_MIN_SETTLE_MS) }
    var lastHandledCommitToken by remember(window.windowId) { mutableLongStateOf(resizeCommitToken) }
    var lastCommittedContentSize by remember(window.windowId) {
        mutableStateOf(window.contentWidth to window.contentHeight)
    }
    val liveFrameCounter = remember(window.windowId) { AtomicLong(0L) }
    val hoverInputState = remember(window.windowId) { WindowHoverInputState() }

    LaunchedEffect(window.windowId, window.isHibernated, window.snapshotVersion) {
        if (window.hasSnapshot) {
            val bmp = withContext(Dispatchers.IO) {
                BridgeClient.fetchWindowSnapshotBitmap(window.windowId, window.snapshotVersion)
            }
            if (bmp != null && !bmp.isRecycled) {
                hibernateBitmap = bmp
            }
        }
        if (window.isHibernated) {
            hasRenderedLiveFrame = false
            flushStylusHoverExitIfActive(currentWin, hoverInputState)
            surfaceContainer?.clearResizeBridgeImmediately()
        }
    }

    // Schedule settle/fade-out whenever CompositorWindowNode synchronously armed the native bridge overlay
    LaunchedEffect(resizeCommitToken) {
        if (resizeCommitToken != lastHandledCommitToken) {
            lastHandledCommitToken = resizeCommitToken
            if (hasRenderedLiveFrame && !window.isHibernated) {
                val container = surfaceContainer
                if (container != null && container.isResizeBridgeShowing) {
                    val animScale = readTransitionAnimationScale(hostCtx)
                    val settleMs = ResizeBridgePolicy.computeMinSettleDelayMs(
                        oldW = if (resizeCommitShrink) 1000 else 800,
                        oldH = if (resizeCommitShrink) 1000 else 800,
                        newW = if (resizeCommitShrink) 800 else 1000,
                        newH = if (resizeCommitShrink) 800 else 1000,
                        transitionAnimScale = animScale,
                    )
                    resizeBridgeSettleMs = settleMs
                    resizeBridgeGen += 1L
                    // Observed from here: the commit is armed synchronously, before BridgeClient
                    // dispatches the resize, so `firstframe` measures the real hand-off gap.
                    resizeCommitObs.arm(SystemClock.uptimeMillis(), liveFrameCounter.get())
                    if (resizeCommitLabel.isEmpty()) {
                        resizeCommitLabel = "commit src=token new=${window.contentWidth}x${window.contentHeight}"
                    }
                    OpalLogStore.i("ResizeBridge", "armedCommit wid=${window.windowId} shrink=$resizeCommitShrink settleMs=$settleMs")
                }
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .background(OpalPalette.WindowCanvasBg)
            .windowSurfaceHoverAndScrollInput(
                windowId = window.windowId,
                getCurrentWindow = { currentWin },
                getCurrentHeaderPx = { currentHeaderPx },
                getCurrentCropTopPx = { currentCropTopPx },
                getCurrentRotation = { currentRotation },
                hoverInputState = hoverInputState,
                visualGeometry = visualGeometry,
            ),
    ) {
        if (!window.isHibernated) {
            val holderState = remember(window.windowId, renderGrant) { SurfaceBindHolder(window.windowId, renderGrant) }

            DisposableEffect(window.windowId, holderState) {
                onDispose {
                    flushStylusHoverExitIfActive(currentWin, hoverInputState)
                    surfaceContainer?.let { container ->
                        container.clearResizeBridgeImmediately()
                        LiveWindowPreviewRegistry.unregisterContainer(window.windowId, container)
                    }
                    surfaceContainer = null
                    holderState.releaseAll(notifyDaemon = true)
                }
            }

            // A minimized window stays mounted on purpose: its TextureView, SurfaceTexture and client
            // Surface survive the round trip while the daemon detaches the Surface from the
            // VirtualDisplay. On the way back the SAME SurfaceTexture is handed over again - no new
            // texture, no release+create, no fresh BufferQueue that starts out empty - so the consumer
            // still shows the last live frame the moment the window is visible again instead of a blank
            // card or a sideways buffer while the app resumes drawing.
            LaunchedEffect(window.windowId, window.isMinimized) {
                val wasMinimized = lastMountedMinimized
                lastMountedMinimized = window.isMinimized
                if (window.isMinimized) {
                    surfaceContainer?.clearResizeBridgeImmediately()
                    wakingForLiveFrame = false
                } else if (wasMinimized) {
                    wakingForLiveFrame = true
                    wakeStartedAtMs = SystemClock.uptimeMillis()
                    rotationContinuity.beginWake()
                    val st = holderState.currentTexture()
                    OpalLogStore.i(
                        "Vis",
                        "OPALDESK_VIS restore win=${window.windowId} " +
                            "frames=(state=${window.state},rot=$effectiveRotation," +
                            "frame=${window.frame.width}x${window.frame.height}) " +
                            "display=${window.displayId} spec=${window.contentWidth}x${window.contentHeight} " +
                            "surface=${if (st != null) "reused" else "pending"} blankframes=0",
                    )
                    if (st != null) {
                        holderState.attachAsync(
                            st,
                            surfaceContainer?.textureView?.let { resolveHostDisplayRefreshRate(it) } ?: 60f,
                        )
                    }
                }
            }

            // Keep SurfaceTexture buffer size synchronized with daemon VirtualDisplay resolution and
            // arm/re-arm the in-hierarchy freeze-frame bridge across VirtualDisplay.resize() settle.
            LaunchedEffect(window.contentWidth, window.contentHeight) {
                val cw = window.contentWidth.coerceAtLeast(240)
                val ch = window.contentHeight.coerceAtLeast(200)
                val (prevW, prevH) = lastCommittedContentSize
                lastCommittedContentSize = window.contentWidth to window.contentHeight
                if (hasRenderedLiveFrame && prevW > 0 && prevH > 0 &&
                    (prevW != window.contentWidth || prevH != window.contentHeight)
                ) {
                    val animScale = readTransitionAnimationScale(hostCtx)
                    val settleMs = ResizeBridgePolicy.computeMinSettleDelayMs(
                        oldW = prevW,
                        oldH = prevH,
                        newW = window.contentWidth,
                        newH = window.contentHeight,
                        transitionAnimScale = animScale,
                    )
                    resizeCommitLabel = "commit old=${prevW}x${prevH} new=${window.contentWidth}x${window.contentHeight}"
                    if (settleMs > 0L) {
                        val armed = LiveWindowPreviewRegistry.armResizeBridgeSync(window.windowId)
                        // The observation stays armed from the user's own commit when there was one, so
                        // the elapsed time is measured from the moment the resize was dispatched.
                        resizeCommitObs.arm(SystemClock.uptimeMillis(), liveFrameCounter.get())
                        if (armed) {
                            resizeBridgeSettleMs = settleMs
                            resizeBridgeGen += 1L
                            OpalLogStore.i(
                                "ResizeBridge",
                                "armedScene wid=${window.windowId} ${prevW}x${prevH}->${window.contentWidth}x${window.contentHeight} settleMs=$settleMs",
                            )
                        }
                    }
                }
                holderState.updateBufferSize(cw, ch)
            }

            // Hold the pre-resize freeze frame across BLASTSync + SurfaceFlinger setDisplaySize + ShellTransition,
            // then fade out cleanly on the first settled live frame (with a bounded timeout for static apps).
            LaunchedEffect(resizeBridgeGen) {
                if (resizeBridgeGen <= 0L) return@LaunchedEffect
                val container = surfaceContainer ?: return@LaunchedEffect
                if (!container.isResizeBridgeShowing) {
                    if (resizeCommitObs.armed()) {
                        // Nothing covered the commit: report it instead of pretending the frame was kept.
                        OpalLogStore.i(
                            "Vis",
                            "OPALDESK_VIS resize win=${window.windowId} $resizeCommitLabel bridge=absent " +
                                "firstframe=${resizeCommitObs.firstFrameElapsedMs()}ms " +
                                "teardowns=${resizeCommitObs.teardownCount()} " +
                                "blackframes=${resizeCommitObs.blackFrameCount(bridgeShown = false)}",
                        )
                        resizeCommitObs.clear()
                    }
                    return@LaunchedEffect
                }
                val startMs = SystemClock.uptimeMillis()
                delay(resizeBridgeSettleMs)
                val cw = currentWin.contentWidth.coerceAtLeast(240)
                val ch = currentWin.contentHeight.coerceAtLeast(200)
                container.textureView.forceSyncBufferSize(cw, ch)
                holderState.updateBufferSize(cw, ch)
                applyTopCropTransform(container.textureView, currentCropTopPx, ch, currentRotation, window.windowId)
                val framesAtSettle = liveFrameCounter.get()
                val deadlineMs = SystemClock.uptimeMillis() + ResizeBridgePolicy.POST_SETTLE_FRAME_WAIT_MS
                // SurfaceFlinger composes one transitional frame the instant the Surface is re-attached
                // after `VirtualDisplay.resize()`, before the hosted app has re-laid out for the new
                // buffer. Dropping the overlay onto that transitional frame is the "拖完尺寸重新刷一下":
                // hold until the new buffer delivered RESIZE_STABLE_FRAMES, still bounded by the same
                // deadline so a static app can never pin the overlay.
                while (liveFrameCounter.get() < framesAtSettle + RESIZE_STABLE_FRAMES &&
                    SystemClock.uptimeMillis() < deadlineMs
                ) {
                    delay(16L)
                }
                val postFrames = liveFrameCounter.get() - framesAtSettle
                OpalLogStore.i(
                    "ResizeBridge",
                    "release wid=${window.windowId} postFrames=$postFrames elapsedMs=${SystemClock.uptimeMillis() - startMs} confirmed=${postFrames > 0}",
                )
                OpalLogStore.i(
                    "Vis",
                    "OPALDESK_VIS resize win=${window.windowId} $resizeCommitLabel bridge=shown " +
                        "firstframe=${resizeCommitObs.firstFrameElapsedMs()}ms postFrames=$postFrames " +
                        "settleMs=$resizeBridgeSettleMs teardowns=${resizeCommitObs.teardownCount()} " +
                        "blackframes=${resizeCommitObs.blackFrameCount(bridgeShown = true)}",
                )
                resizeCommitObs.clear()
                container.fadeOutResizeBridge(ResizeBridgePolicy.FADE_OUT_MS)
            }

            // Locked-resolution windows keep their preset pixel aspect while the frame changes, so the
            // picture is letterboxed inside the content box instead of being stretched. Unlocked
            // windows report null here and keep the historic fill-the-box behavior. A rotated window
            // is letterboxed by its rotation matrix instead (same letterbox, one transform).
            val lockedAspect = contentFitAspect(window, rotationTransform)
            AndroidView(
                modifier = Modifier.fillMaxSize().fitContentAspect(lockedAspect),
                factory = { ctx ->
                    WindowSurfaceContainerView(ctx).apply {
                        surfaceContainer = this
                        LiveWindowPreviewRegistry.registerContainer(window.windowId, this)
                        val tv = textureView
                        if (io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge.sessionFlow.value.isRemoteCastDisplay) {
                            tv.pointerIcon = android.view.PointerIcon.getSystemIcon(ctx, android.view.PointerIcon.TYPE_NULL)
                        }
                        // Opaque app surfaces skip per-pixel GPU alpha blending against the desktop backdrop.
                        tv.isOpaque = true
                        LiveWindowPreviewRegistry.register(window.windowId, tv)
                        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                surfaceEpoch++
                                hasRenderedLiveFrame = false
                                LiveWindowPreviewRegistry.register(currentWin.windowId, tv)
                                val w = currentWin.contentWidth.coerceAtLeast(240)
                                val h = currentWin.contentHeight.coerceAtLeast(200)
                                val activeFps = resolveHostDisplayRefreshRate(tv)
                                tv.forceSyncBufferSize(w, h)
                                tv.post {
                                    // A rotation/resize or a new texture may arrive before this runs.
                                    if (tv.surfaceTexture === st) {
                                        val latestW = currentWin.contentWidth.coerceAtLeast(240)
                                        val latestH = currentWin.contentHeight.coerceAtLeast(200)
                                        tv.forceSyncBufferSize(latestW, latestH)
                                        applyTopCropTransform(tv, currentCropTopPx, latestH, currentRotation, currentWin.windowId)
                                    }
                                }
                                holderState.attachAsync(st, activeFps)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                // Keep buffer dimensions strictly synced with the daemon's committed VirtualDisplay
                                // resolution so transient GPU resize drags or TextureView relayouts never clobber
                                // SurfaceFlinger's BufferQueue back to view bounds (which clips/zooms content).
                                val cw = currentWin.contentWidth.coerceAtLeast(240)
                                val ch = currentWin.contentHeight.coerceAtLeast(200)
                                tv.forceSyncBufferSize(cw, ch)
                                tv.post {
                                    if (tv.surfaceTexture === st) {
                                        val latestW = currentWin.contentWidth.coerceAtLeast(240)
                                        val latestH = currentWin.contentHeight.coerceAtLeast(200)
                                        tv.forceSyncBufferSize(latestW, latestH)
                                        applyTopCropTransform(tv, currentCropTopPx, latestH, currentRotation, currentWin.windowId)
                                    }
                                }
                                holderState.updateBufferSize(cw, ch)
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                flushStylusHoverExitIfActive(currentWin, hoverInputState)
                                LiveWindowPreviewRegistry.unregister(currentWin.windowId, tv)
                                resizeCommitObs.noteTeardown()
                                OpalLogStore.i("Surface", "TextureView destroyed wid=${currentWin.windowId} hadFrame=$hasRenderedLiveFrame")
                                hasRenderedLiveFrame = false
                                holderState.onTextureDestroyed(st)
                                // Return false so OpalSurfBind releases Surface BEFORE SurfaceTexture,
                                // preventing native BufferQueue/writeToParcel use-after-free races.
                                return false
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                if (tv.surfaceTexture !== st || !holderState.isCurrentTexture(st)) return
                                val frames = liveFrameCounter.incrementAndGet()
                                resizeCommitObs.noteFrame(SystemClock.uptimeMillis(), frames)
                                if (wakingForLiveFrame) {
                                    // The resumed app's first buffer is on screen: from here the scene's own
                                    // rotation may drive the presentation again.
                                    wakingForLiveFrame = false
                                    OpalLogStore.i(
                                        "Vis",
                                        "OPALDESK_VIS restore win=${currentWin.windowId} " +
                                            "firstframe=${SystemClock.uptimeMillis() - wakeStartedAtMs}ms " +
                                            "suppressed=${rotationContinuity.heldReadings()} blankframes=0",
                                    )
                                }
                                if (!hasRenderedLiveFrame) {
                                    LiveWindowPreviewRegistry.markRendered(currentWin.windowId, tv)
                                    val cw = currentWin.contentWidth.coerceAtLeast(240)
                                    val ch = currentWin.contentHeight.coerceAtLeast(200)
                                    tv.forceSyncBufferSize(cw, ch)
                                    hasRenderedLiveFrame = true
                                    OpalLogStore.i("Surface", "First live frame rendered wid=${currentWin.windowId} pkg=${currentWin.pkg}")
                                }
                            }
                        }

                        val sideNavTouchFilter = CompositorGeometry.SideNavigationTouchFilter()
                        val contactSequence = WindowContactSequence()
                        tv.setOnTouchListener { v, ev ->
                            // A minimized window is mounted for surface continuity only; its node is
                            // drawn transparent and must forward nothing (a stray tap over the area it
                            // used to occupy would otherwise focus - i.e. wake - the app).
                            if (currentWin.isMinimized) return@setOnTouchListener false
                            if (ev?.actionMasked == MotionEvent.ACTION_DOWN) {
                                v.parent?.requestDisallowInterceptTouchEvent(true)
                            }
                            if (ev == null || v.width <= 0 || v.height <= 0) return@setOnTouchListener false
                            val masked = ev.actionMasked
                            val isMouse = isMouseMotionEvent(ev)
                            if (masked == MotionEvent.ACTION_DOWN && isMouse &&
                                CompositorGeometry.isSideNavigationOnlyMouseButton(ev.buttonState)
                            ) {
                                if (visualGeometry.isWindowPointOccluded(
                                        target = currentWin,
                                        localX = ev.x,
                                        localY = (if (currentWin.isFullscreen) 0 else currentHeaderPx) + ev.y,
                                        visibleWindows = BridgeClient.sceneFlow.value.visibleWindows,
                                    )
                                ) {
                                    sideNavTouchFilter.reset()
                                    return@setOnTouchListener false
                                }
                            }
                            if (sideNavTouchFilter.shouldSuppress(masked, isMouse, ev.buttonState)) {
                                contactSequence.finish()
                                if (masked == MotionEvent.ACTION_DOWN && !currentWin.focused) {
                                    currentFocusCb()
                                }
                                return@setOnTouchListener true
                            }
                            val win = currentWin
                            val target = if (win.isLive) WindowContactSequence.Target(
                                win.displayId, win.displayUniqueId, win.taskId,
                            ) else null
                            if (masked == MotionEvent.ACTION_DOWN) {
                                contactSequence.begin(ev.downTime, target)
                            } else if (!contactSequence.accepts(ev.downTime, target)) {
                                // DOWN was discarded during restore (or belonged to a replaced
                                // display). Never inject the orphan UP/MOVE into the new task.
                                contactSequence.finish()
                                return@setOnTouchListener true
                            }
                            val handled = forwardMotionEventToWindow(
                                v.width, v.height, ev, currentWin, currentHeaderPx, currentCropTopPx,
                                currentRotation, currentFocusCb, hoverInputState, visualGeometry,
                            )
                            if (!handled || masked == MotionEvent.ACTION_UP || masked == MotionEvent.ACTION_CANCEL) {
                                contactSequence.finish()
                            }
                            handled
                        }
                        tv.setOnGenericMotionListener { v, ev ->
                            if (currentWin.isMinimized) return@setOnGenericMotionListener false
                            handleGenericMotionForWindow(
                                v.width, v.height, ev, currentWin, currentHeaderPx, currentCropTopPx,
                                currentRotation, hoverInputState, currentFocusCb, visualGeometry,
                            )
                        }
                    }
                },
                update = { container ->
                    surfaceContainer = container
                    val remoteCursor = io.github.lengsukq.opaldesk.external.ExternalTrackpadBridge.sessionFlow.value.isRemoteCastDisplay
                    val desiredPointerIcon = if (remoteCursor) android.view.PointerIcon.getSystemIcon(
                        container.context, android.view.PointerIcon.TYPE_NULL,
                    ) else null
                    if (container.textureView.pointerIcon != desiredPointerIcon) {
                        container.textureView.pointerIcon = desiredPointerIcon
                    }
                    val cw = window.contentWidth.coerceAtLeast(240)
                    val ch = window.contentHeight.coerceAtLeast(200)
                    container.textureView.syncBufferSize(cw, ch)
                    applyTopCropTransform(container.textureView, cropTopDisplayPx, ch, rotationTransform, window.windowId)
                    // Draw order and touch hit-testing across overlapping AndroidViews are driven
                    // strictly by Compose Modifier.zIndex (AndroidViewsHandler.dispatchDraw is a
                    // no-op and dispatchTouchEvent returns true) plus geometric occlusion guards.
                    // Keeping translationZ at 0f avoids HWUI RenderNode Z-barrier churn on release.
                    if (container.translationZ != 0f) container.translationZ = 0f
                    (container.parent as? View)?.let { holderView ->
                        if (holderView.translationZ != 0f) holderView.translationZ = 0f
                    }
                },
            )

            // Seamless wake bridge: keep showing frozen snapshot until the live VirtualDisplay draws frame 1
            val readiness = WindowRestoreReadiness.evaluate(window.displayId, if (window.taskVerified) window.taskId else -1, hasRenderedLiveFrame, restoreTimedOut)
            if (readiness != WindowRestoreReadiness.READY && readiness != WindowRestoreReadiness.FRAME_UNVERIFIED) {
                WindowWakeSnapshotOverlay(window = window, hibernateBitmap = hibernateBitmap, readiness = readiness,
                    showSnapshot = !hasRenderedLiveFrame || window.displayId <= 0)
            }
        } else {
            // Hibernated window view: renders frozen TaskSnapshot with one-tap instant wake
            WindowHibernateCard(window = window, hibernateBitmap = hibernateBitmap)
        }
    }
}

/**
 * Native View container pairing [FixedBufferTextureView] (child 0) with a non-interactive sibling
 * [ImageView] freeze overlay (child 1) inside the same `AndroidView` host.
 *
 * `bridgeOverlayView` stays permanently at [View.INVISIBLE] (never [View.GONE], never `bringToFront()`)
 * so its laid-out `(0, 0, w, h)` bounds ALWAYS match `textureView` on Frame 0 of finger release
 * without triggering a `requestLayout()` pass on `AndroidViewHolder`.
 */
internal class WindowSurfaceContainerView(context: android.content.Context) : FrameLayout(context) {
    val textureView = FixedBufferTextureView(context)
    private val bridgeOverlayView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        setBackgroundColor(0xFF0E1118.toInt())
        visibility = View.INVISIBLE
        isClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
    }

    @Volatile
    var isResizeBridgeShowing: Boolean = false
        private set

    // The native overlay owns its pristine frame until the fade has actually completed.
    var resizeBridgeBitmap: Bitmap? = null
        private set

    init {
        addView(
            textureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
        addView(
            bridgeOverlayView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = (right - left).coerceAtLeast(0)
        val h = (bottom - top).coerceAtLeast(0)
        textureView.layout(0, 0, w, h)
        bridgeOverlayView.layout(0, 0, w, h)
    }

    fun showResizeBridgeSync(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        bridgeOverlayView.animate().cancel()
        val w = width
        val h = height
        if (w > 0 && h > 0 && (bridgeOverlayView.width != w || bridgeOverlayView.height != h)) {
            bridgeOverlayView.measure(
                MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
            )
            bridgeOverlayView.layout(0, 0, w, h)
        }
        resizeBridgeBitmap = bitmap
        bridgeOverlayView.setImageBitmap(bitmap)
        bridgeOverlayView.alpha = 1f
        bridgeOverlayView.visibility = View.VISIBLE
        isResizeBridgeShowing = true
        invalidate()
    }

    fun fadeOutResizeBridge(durationMs: Long) {
        if (!isResizeBridgeShowing) return
        isResizeBridgeShowing = false
        if (bridgeOverlayView.visibility != View.VISIBLE) {
            resizeBridgeBitmap = null
            bridgeOverlayView.setImageDrawable(null)
            return
        }
        bridgeOverlayView.animate().cancel()
        bridgeOverlayView.animate()
            .alpha(0f)
            .setDuration(durationMs)
            .withEndAction {
                if (!isResizeBridgeShowing) {
                    bridgeOverlayView.visibility = View.INVISIBLE
                    bridgeOverlayView.alpha = 1f
                    resizeBridgeBitmap = null
                    bridgeOverlayView.setImageDrawable(null)
                }
            }
            .start()
    }

    fun clearResizeBridgeImmediately() {
        isResizeBridgeShowing = false
        bridgeOverlayView.animate().cancel()
        bridgeOverlayView.visibility = View.INVISIBLE
        bridgeOverlayView.alpha = 1f
        resizeBridgeBitmap = null
        bridgeOverlayView.setImageDrawable(null)
    }
}

/**
 * `TextureView` subclass that preserves the committed VirtualDisplay `SurfaceTexture` buffer size
 * across Android visibility/layout/resume transitions (preventing Android/OEM `TextureView`
 * internals from silently resetting `defaultBufferSize` back to view pixel dimensions and zooming
 * or clipping VirtualDisplay content).
 */
internal class FixedBufferTextureView(context: android.content.Context) : TextureView(context) {
    @Volatile
    private var targetBufferWidth: Int = 0

    @Volatile
    private var targetBufferHeight: Int = 0

    /**
     * The key of the matrix currently pushed into [setTransform]; `null` when the view shows the plain
     * identity transform. Compared — never partially read — so two writers cannot leave the view with a
     * matrix that no longer matches the window it is drawing.
     */
    internal var appliedTopCropTransform: TopCropTransformKey? = null

    fun syncBufferSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val changed = (targetBufferWidth != w || targetBufferHeight != h)
        targetBufferWidth = w
        targetBufferHeight = h
        if (changed) {
            surfaceTexture?.setDefaultBufferSize(w, h)
        }
    }

    fun forceSyncBufferSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        targetBufferWidth = w
        targetBufferHeight = h
        surfaceTexture?.setDefaultBufferSize(w, h)
    }

    private fun reapplyBufferSize() {
        val w = targetBufferWidth
        val h = targetBufferHeight
        if (w > 0 && h > 0) {
            surfaceTexture?.setDefaultBufferSize(w, h)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reapplyBufferSize()
        post { reapplyBufferSize() }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE) {
            reapplyBufferSize()
            post { reapplyBufferSize() }
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) {
            reapplyBufferSize()
            post { reapplyBufferSize() }
        }
    }
}

private fun resolveHostDisplayRefreshRate(view: TextureView): Float {
    val disp = view.display ?: return 60f
    val active = disp.mode?.refreshRate ?: disp.refreshRate
    return active.coerceIn(60f, 165f)
}

/**
 * Pure JVM-testable per-window Surface ownership & generation gate.
 * Prevents stale `onDispose` callbacks from detaching a newly mounted `TextureView` for the same
 * `windowId` and cancels queued attach tasks if the `SurfaceTexture` is destroyed first.
 */
internal class WindowSurfaceGenerationGate {
    private val lock = Any()
    private var nextOpGen = 0L
    private val activeHolderByWindow = HashMap<Int, Long>()
    private val latestOpGenByWindow = HashMap<Int, Long>()
    private val pendingDaemonDetachByWindow = HashMap<Int, Boolean>()

    fun onAttachRequested(windowId: Int, holderToken: Long): Long = synchronized(lock) {
        val gen = ++nextOpGen
        activeHolderByWindow[windowId] = holderToken
        latestOpGenByWindow[windowId] = gen
        pendingDaemonDetachByWindow[windowId] = true
        gen
    }

    fun isAttachStillValid(windowId: Int, holderToken: Long, opGen: Long): Boolean = synchronized(lock) {
        activeHolderByWindow[windowId] == holderToken && latestOpGenByWindow[windowId] == opGen
    }

    /**
     * Invalidates queued attaches for [holderToken] and returns `true` iff the daemon's
     * VirtualDisplay should detach its Surface immediately BEFORE `st.release()` abandons the
     * BufferQueue consumer.
     */
    fun onTextureDestroyed(windowId: Int, holderToken: Long): Boolean = synchronized(lock) {
        if (activeHolderByWindow[windowId] == holderToken) {
            latestOpGenByWindow[windowId] = ++nextOpGen
            pendingDaemonDetachByWindow.remove(windowId) == true
        } else {
            false
        }
    }

    /**
     * Returns `true` iff [holderToken] is still the active owner of [windowId] and has not yet
     * detached the daemon surface in [onTextureDestroyed].
     */
    fun onHolderDisposed(windowId: Int, holderToken: Long): Boolean = synchronized(lock) {
        if (activeHolderByWindow[windowId] == holderToken) {
            activeHolderByWindow.remove(windowId)
            latestOpGenByWindow[windowId] = ++nextOpGen
            pendingDaemonDetachByWindow.remove(windowId) == true
        } else {
            false
        }
    }
}

private object WindowSurfaceCoordinator {
    private val nextHolderToken = AtomicLong(1L)
    val gate = WindowSurfaceGenerationGate()
    private val bindExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpalSurfBind").apply { isDaemon = true }
    }
    // Confined strictly to bindExec so Surface creation, Parcel marshaling, and release() never race.
    private val boundSurfaceByHolder = HashMap<Long, Surface>()
    private data class DeferredRelease(val grant: DesktopRenderGrant, val surface: Surface?,
                                       val texture: SurfaceTexture?, var destroyed: Boolean)
    private val deferred = mutableListOf<DeferredRelease>()

    fun completeRelease(grant: DesktopRenderGrant) {
        bindExec.execute {
            val done = deferred.filter { it.grant === grant }
            deferred.removeAll(done.toSet())
            done.forEach {
                runCatching { it.surface?.release() }
                if (it.destroyed) runCatching { it.texture?.release() }
            }
        }
    }

    fun allocateHolderToken(): Long = nextHolderToken.getAndIncrement()

    fun drain(onDrained: () -> Unit) {
        bindExec.execute { onDrained() }
    }

    fun attachAsync(
        grant: DesktopRenderGrant?,
        windowId: Int,
        holderToken: Long,
        st: SurfaceTexture,
        fps: Float,
    ) {
        if (grant == null || !DesktopSessionCoordinator.isCurrent(grant)) return
        val opGen = gate.onAttachRequested(windowId, holderToken)
        bindExec.execute {
            if (!DesktopSessionCoordinator.isCurrent(grant) || !gate.isAttachStillValid(windowId, holderToken, opGen)) {
                return@execute
            }
            val surf = try {
                Surface(st)
            } catch (_: Throwable) {
                return@execute
            }
            val prev = boundSurfaceByHolder.put(holderToken, surf)
            try {
                prev?.release()
            } catch (_: Throwable) {
            }
            if (!DesktopSessionCoordinator.isCurrent(grant) || !gate.isAttachStillValid(windowId, holderToken, opGen)) {
                boundSurfaceByHolder.remove(holderToken, surf)
                try {
                    surf.release()
                } catch (_: Throwable) {
                }
                return@execute
            }
            // Use daemon committed geometry, not a stale client-side snapshot.
            BridgeClient.attachWindowSurface(grant, windowId, surf, 0, 0, 0, fps)
        }
    }

    fun releaseDestroyedTexture(grant: DesktopRenderGrant?, windowId: Int, holderToken: Long, st: SurfaceTexture) {
        val shouldDetachFirst = gate.onTextureDestroyed(windowId, holderToken)
        bindExec.execute {
            // Detach VirtualDisplay producer BEFORE releasing Surface & SurfaceTexture consumer
            // so high-FPS MediaCodec/GLES producers never hit an abandoned BufferQueue.
            val prev = boundSurfaceByHolder.remove(holderToken)
            if (shouldDetachFirst && grant != null &&
                !BridgeClient.detachWindowSurface(grant, windowId, releaseDisplay = false) &&
                DesktopSessionCoordinator.hasGrant(grant)) {
                deferred.add(DeferredRelease(grant, prev, st, true))
                return@execute
            }
            try {
                prev?.release()
            } catch (_: Throwable) {
            }
            try {
                st.release()
            } catch (_: Throwable) {
            }
        }
    }

    fun releaseObsoleteTexture(st: SurfaceTexture) {
        bindExec.execute {
            val retained = deferred.firstOrNull { it.texture === st }
            if (retained != null) {
                retained.destroyed = true
                return@execute
            }
            try { st.release() } catch (_: Throwable) {}
        }
    }

    fun disposeHolder(grant: DesktopRenderGrant?, windowId: Int, holderToken: Long, notifyDaemon: Boolean, texture: SurfaceTexture?) {
        val shouldDetach = gate.onHolderDisposed(windowId, holderToken) && notifyDaemon
        bindExec.execute {
            val prev = boundSurfaceByHolder.remove(holderToken)
            if (shouldDetach && grant != null &&
                !BridgeClient.detachWindowSurface(grant, windowId, releaseDisplay = false) &&
                DesktopSessionCoordinator.hasGrant(grant)) {
                deferred.add(DeferredRelease(grant, prev, texture, false))
                return@execute
            }
            try {
                prev?.release()
            } catch (_: Throwable) {
            }
        }
    }
}

private class SurfaceBindHolder(private val windowId: Int, private val grant: DesktopRenderGrant?) {
    private val holderToken = WindowSurfaceCoordinator.allocateHolderToken()

    @Volatile
    private var surfaceTexture: SurfaceTexture? = null

    fun attachAsync(st: SurfaceTexture, fps: Float) {
        surfaceTexture = st
        WindowSurfaceCoordinator.attachAsync(grant, windowId, holderToken, st, fps)
    }

    fun isCurrentTexture(st: SurfaceTexture): Boolean = surfaceTexture === st

    /**
     * The `SurfaceTexture` this holder currently owns, or `null` when the view has none. Waking a
     * minimized window re-attaches this same texture instead of waiting for a new one.
     */
    fun currentTexture(): SurfaceTexture? = surfaceTexture

    fun updateBufferSize(w: Int, h: Int) {
        try {
            surfaceTexture?.setDefaultBufferSize(w, h)
        } catch (_: Throwable) {
        }
    }

    fun onTextureDestroyed(st: SurfaceTexture) {
        if (surfaceTexture !== st) {
            WindowSurfaceCoordinator.releaseObsoleteTexture(st)
            return
        }
        surfaceTexture = null
        WindowSurfaceCoordinator.releaseDestroyedTexture(grant, windowId, holderToken, st)
    }

    fun releaseAll(notifyDaemon: Boolean) {
        val previous = surfaceTexture
        surfaceTexture = null
        WindowSurfaceCoordinator.disposeHolder(grant, windowId, holderToken, notifyDaemon, previous)
    }
}
