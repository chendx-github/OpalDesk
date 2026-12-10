package io.github.lengsukq.opaldesk.compositor

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import io.github.lengsukq.opaldesk.protocol.CompositorWindow

/**
 * Client-side presentation math for a window whose VirtualDisplay is resolution-locked.
 *
 * <p>An unlocked window derives its VirtualDisplay pixels from the host frame, so the texture buffer
 * and the content box always share an aspect ratio and simply fill it. A locked window keeps the
 * profile preset pixels while the frame changes, so the picture must be fitted (letterboxed) instead
 * of stretched — otherwise a narrow frame would squeeze the app's UI horizontally.
 */
internal object WindowContentFit {

    /**
     * Largest {@code (width, height)} inside {@code maxW x maxH} that preserves {@code aspect}
     * ({@code width / height}). Returns the box itself when the aspect is unusable.
     */
    fun fittedSize(maxW: Int, maxH: Int, aspect: Float): Pair<Int, Int> {
        if (maxW <= 0 || maxH <= 0 || !aspect.isFinite() || aspect <= 0f) return maxW to maxH
        val boxAspect = maxW.toFloat() / maxH.toFloat()
        return if (aspect >= boxAspect) {
            maxW to (maxW / aspect).toInt().coerceAtLeast(1)
        } else {
            (maxH * aspect).toInt().coerceAtLeast(1) to maxH
        }
    }

    /** Aspect ratio to fit, or {@code null} when the picture should keep filling the content box. */
    fun lockedAspectOrNull(locked: Boolean, contentWidth: Int, contentHeight: Int): Float? {
        if (!locked || contentWidth <= 0 || contentHeight <= 0) return null
        return contentWidth.toFloat() / contentHeight.toFloat()
    }

    /** The centred content box inside a {@code boxW x boxH} window box (the full box when [aspect] is null). */
    fun fittedBox(boxW: Int, boxH: Int, aspect: Float?): FittedBox {
        if (aspect == null || aspect <= 0f || !aspect.isFinite()) return FittedBox(0, 0, boxW, boxH)
        val (fitW, fitH) = fittedSize(boxW, boxH, aspect)
        return FittedBox((boxW - fitW) / 2, (boxH - fitH) / 2, fitW, fitH)
    }
}

/**
 * The letterboxed content box a window's surface is laid out in.
 *
 * <p>It exists so the layout and <em>every</em> input path agree on one box: the touch stream reaches
 * the child view in these local coordinates already, while Compose `pointerInput` (hover, wheel,
 * pinch) sees the whole window box, so it has to translate by [left]/[top] and map against
 * [width]/[height] — mapping the wheel against the full box sends every event to the wrong content
 * pixel as soon as a locked window is letterboxed.
 */
internal data class FittedBox(val left: Int, val top: Int, val width: Int, val height: Int) {
    fun localX(boxX: Float): Float = boxX - left

    fun localY(boxY: Float): Float = boxY - top
}

/**
 * Aspect ratio the content box is letterboxed with, or `null` when the picture fills it.
 *
 * <p>A rotated window is letterboxed by its rotation matrix instead, so it must not be fitted twice.
 */
internal fun contentFitAspect(window: CompositorWindow, rotation: RotationTransform?): Float? =
    if (rotation != null) {
        null
    } else {
        // Letterbox whenever the VD spec does not track the window box: a locked window pins the
        // profile preset, a per-App override pins the user's pixels and a global default pins the
        // default spec. `profile` (and an older daemon that sends no source) keeps the legacy path.
        val pinnedBySpec = !window.resolutionLocked &&
            window.vdSrc.isNotEmpty() && window.vdSrc != "profile"
        WindowContentFit.lockedAspectOrNull(
            window.resolutionLocked || pinnedBySpec, window.contentWidth, window.contentHeight,
        )
    }

/**
 * Centres the content inside its incoming box at [aspect] (letterbox), leaving the box itself
 * untouched so window chrome, occlusion hit-testing and touch mapping keep using the full rect.
 * A {@code null} aspect is a no-op, which keeps unlocked windows byte-identical to the old layout.
 */
internal fun Modifier.fitContentAspect(aspect: Float?): Modifier {
    if (aspect == null) return this
    return layout { measurable, constraints ->
        val box = WindowContentFit.fittedBox(constraints.maxWidth, constraints.maxHeight, aspect)
        val placeable = measurable.measure(
            constraints.copy(minWidth = box.width, maxWidth = box.width, minHeight = box.height, maxHeight = box.height),
        )
        layout(constraints.maxWidth, constraints.maxHeight) {
            placeable.place(box.left, box.top)
        }
    }
}
