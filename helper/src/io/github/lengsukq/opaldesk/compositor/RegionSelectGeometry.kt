package io.github.lengsukq.opaldesk.compositor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure pixel geometry for the Ctrl+Alt+Q region screenshot marquee (issue #14).
 *
 * Everything here is expressed in *root-container pixels* (the coordinate space the marquee lives
 * in) or *frozen-frame pixels* (the `PixelCopy` bitmap), never in dp: the Compose layer converts
 * dp to px once and hands plain floats in, which keeps this file free of Android and Compose types
 * so clamping, tap detection and frame cropping stay JVM unit-testable.
 */

/** A point in root-container pixels. */
data class RegionPointPx(val x: Float, val y: Float)

/** An axis-aligned rectangle in root-container pixels (`right`/`bottom` are exclusive edges). */
data class RegionBoxPx(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = max(0f, right - left)
    val height: Float get() = max(0f, bottom - top)
}

/** An axis-aligned rectangle in bitmap pixels, ready for `Bitmap.createBitmap(src, l, t, w, h)`. */
data class RegionCropBox(val left: Int, val top: Int, val width: Int, val height: Int) {
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

/** What releasing the marquee pointer means: whole frame, an area, or an unusable sliver. */
sealed interface RegionCommitOutcome {
    /** Movement stayed inside the tap slop → capture the entire frozen frame (Windows behaviour). */
    data object FullFrame : RegionCommitOutcome

    /** A usable marquee area, already normalized and clamped to the canvas. */
    data class Area(val box: RegionBoxPx) : RegionCommitOutcome

    /** Dragged past the tap slop but narrower/shorter than the minimum side → drop the attempt. */
    data object TooSmall : RegionCommitOutcome
}

object RegionSelectGeometry {

    /** Normalizes a drag pair into an ordered rectangle clamped to the canvas bounds. */
    fun normalizedBox(start: RegionPointPx, current: RegionPointPx, canvasW: Float, canvasH: Float): RegionBoxPx {
        if (canvasW <= 0f || canvasH <= 0f) return RegionBoxPx(0f, 0f, 0f, 0f)
        val sx = start.x.coerceIn(0f, canvasW)
        val sy = start.y.coerceIn(0f, canvasH)
        val cx = current.x.coerceIn(0f, canvasW)
        val cy = current.y.coerceIn(0f, canvasH)
        return RegionBoxPx(left = min(sx, cx), top = min(sy, cy), right = max(sx, cx), bottom = max(sy, cy))
    }

    /**
     * Click without movement → whole-screen capture. Both axes must stay inside [tapSlopPx], which
     * mirrors the Windows snipping tool and macdesk's `dx < 6dp && dy < 6dp` rule (a strictly
     * diagonal flick still selects a thin area instead of silently grabbing the full frame).
     */
    fun isClickMovement(start: RegionPointPx, current: RegionPointPx, tapSlopPx: Float): Boolean =
        abs(current.x - start.x) < tapSlopPx && abs(current.y - start.y) < tapSlopPx

    /** Resolves the release of a marquee drag into the capture decision. */
    fun resolveCommit(
        start: RegionPointPx,
        current: RegionPointPx,
        canvasW: Float,
        canvasH: Float,
        tapSlopPx: Float,
        minSidePx: Float,
    ): RegionCommitOutcome {
        if (canvasW <= 0f || canvasH <= 0f) return RegionCommitOutcome.TooSmall
        if (isClickMovement(start, current, tapSlopPx)) return RegionCommitOutcome.FullFrame
        val box = normalizedBox(start, current, canvasW, canvasH)
        if (box.width < minSidePx || box.height < minSidePx) return RegionCommitOutcome.TooSmall
        return RegionCommitOutcome.Area(box)
    }

    /**
     * Maps a marquee rectangle in canvas space onto the frozen frame. The two coordinate systems
     * only coincide when the overlay fills the window exactly; the explicit scale keeps the crop
     * correct if a host ever letterboxes or scales the canvas (external UI scale, letterboxed
     * `Presentation`, future split hosts).
     */
    fun bitmapCropBox(
        box: RegionBoxPx,
        overlayW: Int,
        overlayH: Int,
        frameW: Int,
        frameH: Int,
    ): RegionCropBox? {
        if (overlayW <= 0 || overlayH <= 0 || frameW <= 0 || frameH <= 0) return null
        val scaleX = frameW.toFloat() / overlayW
        val scaleY = frameH.toFloat() / overlayH
        val left = (box.left * scaleX).roundToInt().coerceIn(0, frameW - 1)
        val top = (box.top * scaleY).roundToInt().coerceIn(0, frameH - 1)
        val right = (box.right * scaleX).roundToInt().coerceIn(left + 1, frameW)
        val bottom = (box.bottom * scaleY).roundToInt().coerceIn(top + 1, frameH)
        return RegionCropBox(left = left, top = top, width = right - left, height = bottom - top)
    }

    /** The whole frame as an area commit (single click entry point). */
    fun fullFrameBox(canvasW: Int, canvasH: Int): RegionBoxPx =
        RegionBoxPx(0f, 0f, canvasW.toFloat(), canvasH.toFloat())

    /**
     * Anchors the live size label next to the marquee: outside above the selection, flipped
     * inside below the top edge when it would leave the canvas, and pushed back horizontally so it
     * never runs off the right/left edge ([edgePadPx] keeps it off the bezel).
     */
    fun labelAnchor(
        box: RegionBoxPx,
        canvasW: Float,
        canvasH: Float,
        labelW: Float,
        labelH: Float,
        edgePadPx: Float,
        topSafePx: Float,
    ): RegionPointPx {
        var x = box.left
        var y = box.top - labelH - edgePadPx
        if (y < topSafePx) y = box.top + edgePadPx
        if (x + labelW > canvasW - edgePadPx) x = canvasW - edgePadPx - labelW
        x = max(edgePadPx, x)
        // A marquee that touches the bottom edge must not push the label off-canvas vertically.
        y = y.coerceIn(edgePadPx, max(edgePadPx, canvasH - labelH - edgePadPx))
        return RegionPointPx(x, y)
    }

    /** Live size readout, in the frozen-frame pixels that will actually be written out. */
    fun formatSizeLabel(box: RegionBoxPx, overlayW: Int, overlayH: Int, frameW: Int, frameH: Int): String {
        val crop = bitmapCropBox(box, overlayW, overlayH, frameW, frameH)
            ?: return "${box.width.roundToInt()} × ${box.height.roundToInt()}"
        return "${crop.width} × ${crop.height}"
    }
}
