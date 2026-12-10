package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import kotlin.math.abs
import kotlin.math.min

/**
 * Planar 2x3 affine map in Android's y-down screen space:
 * `x' = a*x + b*y + c`, `y' = d*x + e*y + f`.
 *
 * Think of it as the only vocabulary the rotation presentation needs, so the draw matrix and the
 * pointer inverse are built from the same primitives instead of two hand-written copies.
 */
internal data class Affine2D(
    val a: Float,
    val b: Float,
    val c: Float,
    val d: Float,
    val e: Float,
    val f: Float,
) {
    fun mapX(x: Float, y: Float): Float = a * x + b * y + c

    fun mapY(x: Float, y: Float): Float = d * x + e * y + f

    /** Applies this map first and [next] second, i.e. `(this then next)(p) == next(this(p))`. */
    fun then(next: Affine2D): Affine2D = Affine2D(
        a = next.a * a + next.b * d,
        b = next.a * b + next.b * e,
        c = next.a * c + next.b * f + next.c,
        d = next.d * a + next.e * d,
        e = next.d * b + next.e * e,
        f = next.d * c + next.e * f + next.f,
    )

    /** Exact inverse, or `null` when the map collapses an axis (degenerate sizes). */
    fun inverse(): Affine2D? {
        val det = a * e - b * d
        if (!det.isFinite() || abs(det) < 1e-6f) return null
        val ia = e / det
        val ib = -b / det
        val id = -d / det
        val ie = a / det
        return Affine2D(ia, ib, -(ia * c + ib * f), id, ie, -(id * c + ie * f))
    }

    companion object {
        val IDENTITY = Affine2D(1f, 0f, 0f, 0f, 1f, 0f)

        fun translate(tx: Float, ty: Float) = Affine2D(1f, 0f, tx, 0f, 1f, ty)

        fun scale(sx: Float, sy: Float) = Affine2D(sx, 0f, 0f, 0f, sy, 0f)

        /**
         * Visual clockwise quarter turns. Positive angles are clockwise here and in
         * `android.graphics.Matrix#setRotate`, because screen space has y pointing down: a
         * quarter turn maps "right" `(1, 0)` onto "down" `(0, 1)`.
         */
        fun rotateCwQuarterTurns(turns: Int): Affine2D = when (((turns % 4) + 4) % 4) {
            1 -> Affine2D(0f, -1f, 0f, 1f, 0f, 0f)
            2 -> Affine2D(-1f, 0f, 0f, 0f, -1f, 0f)
            3 -> Affine2D(0f, 1f, 0f, -1f, 0f, 0f)
            else -> IDENTITY
        }
    }
}

/**
 * Presentation math for the "the hosted app rotated its own VirtualDisplay" case of issue #8.
 *
 * <p>Why this exists: with {@code VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT} plus
 * {@code ignoreOrientationRequest=false} the platform rotates the VirtualDisplay when the app calls
 * {@code setRequestedOrientation(LANDSCAPE)}, and the daemon only *reports* that rotation
 * ({@code displayRotation}) while deliberately freezing the display geometry. The composited buffer
 * therefore keeps its committed portrait pixel size but now holds sideways content: without this
 * class the picture is stretched across the window and every pointer lands on the wrong pixel.
 *
 * <p><b>Rotation convention (must match {@code Display#getRotation()}).</b> {@code displayRotation}
 * is Android's {@code Surface.ROTATION_*} integer. {@code 1} does <em>not</em> mean "the content
 * must be turned 90° clockwise"; per the AOSP {@code Display#getRotation()} contract the angle "is
 * the rotation of the drawn graphics on the screen, which is the opposite direction of the physical
 * rotation of the device" — a device turned 90° counter-clockwise renders its graphics 90° clockwise
 * and reports {@code ROTATION_90}. So the buffer we receive already has the app's content turned
 * {@code 90 * displayRotation} degrees clockwise, and the correction is the opposite turn:
 * {@code (360 - 90 * rotation) % 360} clockwise — {@code rot=1 -> 270}, {@code rot=2 -> 180},
 * {@code rot=3 -> 90}.
 *
 * <p><b>Two coordinate spaces.</b> The <em>buffer</em> space is the VirtualDisplay's committed
 * physical pixels ([contentWidth] x [contentHeight], also the {@code SurfaceTexture} buffer size).
 * The <em>upright</em> space is what the app and the platform's input dispatcher use once the display
 * is rotated: for quarter turns its width and height are swapped. Pointer coordinates must be
 * injected in upright space, which is why [viewToContent] maps there directly.
 *
 * <p>The same convention is checked structurally by
 * {@link RotationTransformTest#contentTurnedClockwiseIsUnwoundByTheTextureMatrix}: for
 * {@code rot=1} the buffer corner holding the app content's top-left is the top-right one, exactly
 * what {@code ui::Transform(Rotation90)} produces when composing the layer stack into the display.
 */
internal class RotationTransform(
    displayRotation: Int,
    val contentWidth: Int,
    val contentHeight: Int,
    cropTopContentPx: Int,
    val letterbox: Boolean,
) {
    val displayRotation: Int = ((displayRotation % 4) + 4) % 4

    val quarterTurn: Boolean = (this.displayRotation and 1) == 1

    /** Upright (logical) content size: the displayed size once the buffer is turned upright. */
    val uprightWidth: Int = if (quarterTurn) contentHeight else contentWidth
    val uprightHeight: Int = if (quarterTurn) contentWidth else contentHeight

    val hasRotation: Boolean get() = displayRotation != 0

    /** Clockwise angle applied to the texture so the app's content reads upright again. */
    val textureRotationCwDeg: Int = if (hasRotation) (360 - 90 * displayRotation) % 360 else 0

    /**
     * Top crop (`appTopCropDps`) measured from the top of the <em>upright</em> content, clamped the
     * same way `RectInputMatrix.validTopCrop` clamps it so the draw and the pointer path never
     * disagree about it.
     */
    val cropTopPx: Int = if (cropTopContentPx > 0 && cropTopContentPx < uprightHeight - 2) cropTopContentPx else 0

    private val visibleUprightHeight: Int get() = (uprightHeight - cropTopPx).coerceAtLeast(1)

    /**
     * Upright content pixel -> view pixel inside the `viewW x viewH` content box.
     *
     * A locked (profile-preset) window letterboxes the upright aspect and centres it; an unlocked
     * window keeps filling the box exactly like the unrotated case does. Both branches fold the top
     * crop in, so the caller never applies a second transform.
     */
    fun contentToView(viewW: Int, viewH: Int): Affine2D {
        if (viewW <= 0 || viewH <= 0 || uprightWidth <= 0 || uprightHeight <= 0) return Affine2D.IDENTITY
        val sx: Float
        val sy: Float
        val ox: Float
        val oy: Float
        if (letterbox) {
            // Fit the *uncropped* upright aspect, then let the crop fill the fitted height: this is
            // exactly what fitContentAspect + the legacy top-crop matrix do for an unrotated window.
            val fit = min(viewW.toFloat() / uprightWidth.toFloat(), viewH.toFloat() / uprightHeight.toFloat())
            val drawnW = uprightWidth * fit
            val drawnH = uprightHeight * fit
            sx = drawnW / uprightWidth
            sy = drawnH / visibleUprightHeight
            ox = (viewW - drawnW) * 0.5f
            oy = (viewH - drawnH) * 0.5f
        } else {
            sx = viewW.toFloat() / uprightWidth.toFloat()
            sy = viewH.toFloat() / visibleUprightHeight.toFloat()
            ox = 0f
            oy = 0f
        }
        return Affine2D(sx, 0f, ox, 0f, sy, oy - cropTopPx * sy)
    }

    /** View pixel -> upright content pixel; the exact inverse of [contentToView]. */
    fun viewToContent(viewW: Int, viewH: Int): Affine2D? = contentToView(viewW, viewH).inverse()

    /**
     * The single `TextureView#setTransform` matrix for this window: `Matrix#setValues` row-major
     * 3x3 (9 floats). It folds buffer -> upright rotation, the top crop and the letterbox fit into
     * one matrix, because `setTransform` has exactly one slot — a second writer would silently
     * overwrite either the crop or the rotation.
     *
     * `TextureView` first stretches the buffer over the view and then applies this matrix in view
     * pixel space, which is why the chain starts with that stretch.
     */
    fun textureMatrixValues(viewW: Int, viewH: Int): FloatArray {
        val rotate = Affine2D.rotateCwQuarterTurns(4 - displayRotation)
        val bufferToUpright = Affine2D.translate(-contentWidth * 0.5f, -contentHeight * 0.5f)
            .then(rotate)
            .then(Affine2D.translate(uprightWidth * 0.5f, uprightHeight * 0.5f))
        val viewToBuffer = Affine2D.scale(
            contentWidth.toFloat() / viewW.toFloat(),
            contentHeight.toFloat() / viewH.toFloat(),
        )
        val m = viewToBuffer
            .then(bufferToUpright)
            .then(contentToView(viewW, viewH))
        return floatArrayOf(m.a, m.b, m.c, m.d, m.e, m.f, 0f, 0f, 1f)
    }

    /** `key=value` anchor logged only when the applied matrix actually changes. */
    fun logLine(windowId: Int, viewW: Int, viewH: Int): String =
        "OPALDESK_ROTATE_RENDER win=$windowId rot=$displayRotation tex=$textureRotationCwDeg " +
            "box=${viewW}x${viewH} upright=${uprightWidth}x${uprightHeight} crop=$cropTopPx " +
            "fit=${if (letterbox) "letterbox" else "stretch"}"

    companion object {
        /** Only "follow the app" lets the platform rotate the display, and rotation 0 needs nothing. */
        fun activeFor(orientationMode: Int, displayRotation: Int): Boolean =
            BridgeProtocol.Orientation.normalize(orientationMode) == BridgeProtocol.Orientation.FOLLOW_APP &&
                displayRotation != 0

        /** `null` unless the window is in the follow-the-app mode and the platform did rotate it. */
        fun forWindow(window: CompositorWindow, cropTopContentPx: Int): RotationTransform? =
            forWindow(window, cropTopContentPx, window.displayRotation)

        /**
         * [forWindow] with the rotation the presenter decided to honour this frame.
         *
         * The scene's own {@code displayRotation} is not always the value to draw with: see
         * [RotationContinuity]. Passing it in explicitly keeps one matrix, one pointer map and one log
         * line per window, because all three read the same [RotationTransform] instance.
         */
        fun forWindow(
            window: CompositorWindow,
            cropTopContentPx: Int,
            displayRotation: Int,
        ): RotationTransform? {
            if (!activeFor(window.orientationMode, displayRotation)) return null
            if (window.contentWidth <= 2 || window.contentHeight <= 2) return null
            return RotationTransform(
                displayRotation = displayRotation,
                contentWidth = window.contentWidth,
                contentHeight = window.contentHeight,
                cropTopContentPx = cropTopContentPx,
                letterbox = window.resolutionLocked,
            )
        }
    }
}

/**
 * Which `displayRotation` a window may be drawn with this frame.
 *
 * <p>The daemon's scene push always carries a {@code Surface.ROTATION_*} integer, but three states a
 * window passes through are not described by it: a minimized or hibernated window has no
 * {@code VirtualDisplay} left to rotate, and a display that was just re-bound (woken, re-surfaced) or
 * re-sized reports rotation 0 until the hosted app re-applies its own orientation request. Drawing
 * from that reading shows the half-updated state "landscape window box + rotation 0 buffer", which is
 * the momentary portrait picture the user reports when minimizing and reopening a window.
 *
 * <p>So an untrusted reading reuses the last rotation observed while the window had a live, drawn
 * display. {@code 0} is only used when nothing was ever observed, which is the only case where 0 is
 * the truth (a window that never rotated). This mirrors the daemon side, which never resets a known
 * rotation on purpose: a value that merely has not been re-read yet is *unknown*, not portrait.
 */
internal class RotationContinuity {
    /** Last rotation read from a live display, or `null` when this window never had one. */
    private var lastKnown: Int? = null

    private var lastReported: Int = -1
    private var lastTrusted: Boolean? = null

    /** Readings that were held back instead of drawn; only a wake interval asks for it. */
    private var heldReadings: Int = 0

    /**
     * @param reported the scene's `displayRotation`
     * @param trusted whether that value describes a live VirtualDisplay the window is drawing to
     * @return the rotation the presenter must use; [reported] once it is trustworthy
     */
    fun observe(reported: Int, trusted: Boolean): Int {
        // `observe` runs during composition, which can run more than once per frame. A repeated reading
        // is the same observation, so it must not inflate `heldReadings`.
        val repeat = reported == lastReported && trusted == lastTrusted
        lastReported = reported
        lastTrusted = trusted
        if (!trusted) {
            if (!repeat && lastKnown != null && lastKnown != reported) heldReadings++
            return lastKnown ?: reported
        }
        lastKnown = reported
        return reported
    }

    /** Starts counting for the next `OPALDESK_VIS restore` anchor. */
    fun beginWake() {
        heldReadings = 0
    }

    /** Wrong-direction readings the presenter refused since [beginWake]. */
    fun heldReadings(): Int = heldReadings

    /** The rotation currently presented, or `null` while none was ever observed. */
    fun held(): Int? = lastKnown
}
