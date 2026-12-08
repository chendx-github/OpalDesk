package io.github.lengsukq.opaldesk.compositor

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout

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
}

/**
 * Centres the content inside its incoming box at [aspect] (letterbox), leaving the box itself
 * untouched so window chrome, occlusion hit-testing and touch mapping keep using the full rect.
 * A {@code null} aspect is a no-op, which keeps unlocked windows byte-identical to the old layout.
 */
internal fun Modifier.fitContentAspect(aspect: Float?): Modifier {
    if (aspect == null) return this
    return layout { measurable, constraints ->
        val boxW = constraints.maxWidth
        val boxH = constraints.maxHeight
        val (fitW, fitH) = WindowContentFit.fittedSize(boxW, boxH, aspect)
        val placeable = measurable.measure(constraints.copy(minWidth = fitW, maxWidth = fitW, minHeight = fitH, maxHeight = fitH))
        layout(boxW, boxH) {
            placeable.place((boxW - placeable.width) / 2, (boxH - placeable.height) / 2)
        }
    }
}
