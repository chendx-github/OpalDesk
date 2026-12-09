package io.github.lengsukq.opaldesk.prefs

/**
 * Pure arithmetic behind the per-app display editor: the `像素 × DPI = 逻辑尺寸` readout, the common
 * resolution presets, and the clamp preview the editor shows *before* the daemon applies a value.
 *
 * <p>The daemon stays authoritative (it also enforces the presentation pixel budget, which this side
 * cannot know), so [preview] only reproduces the deterministic rules so the UI can say what will happen
 * instead of silently rewriting the user's input.
 */
object AppDisplayOverridePolicy {

    /** Accepted per-app DPI range; mirrors the daemon/shared hard limit (see `DisplayGeometryUtil.MAX_DPI`). */
    const val MIN_DPI = 120
    const val MAX_DPI = 560

    /** Shortest edge a pinned resolution may have, in dp at that spec's own density. */
    const val MIN_EDGE_DP = 220

    /** Longest edge a pinned resolution may have, in pixels. */
    const val MAX_EDGE_PX = 4096

    /** Resolution chips offered by the editor, in the order they are shown. */
    val RESOLUTION_PRESETS: List<Pair<Int, Int>> = listOf(
        1080 to 1920,
        1280 to 800,
        1600 to 900,
        1920 to 1080,
        1920 to 1200,
        2560 to 1600,
    )

    /** DPI shown when the user first switches the density to custom in this editor. */
    const val DEFAULT_DPI = 320

    /** `宽 × 高` converted to logical dp at [dpi] (`px * 160 / dpi`), rounded to whole dp. */
    fun dpWidth(width: Int, dpi: Int): Int = dpEdge(width, dpi)

    fun dpHeight(height: Int, dpi: Int): Int = dpEdge(height, dpi)

    private fun dpEdge(edgePx: Int, dpi: Int): Int {
        if (edgePx <= 0) return 0
        return Math.round(edgePx * 160f / clampDpi(dpi).toFloat())
    }

    fun clampDpi(dpi: Int): Int = dpi.coerceIn(MIN_DPI, MAX_DPI)

    /** True when the typed density was outside [MIN_DPI]..[MAX_DPI] and had to be clamped. */
    fun dpiNeedsClamp(dpi: Int): Boolean = dpi < MIN_DPI || dpi > MAX_DPI

    /**
     * Reproduces the daemon's pinned-resolution rules (220dp short edge at that density, then the
     * 4096px per-edge cap, then even alignment) so the editor can show the exact value that will be
     * applied instead of quietly changing what the user typed.
     */
    fun preview(requestedWidth: Int, requestedHeight: Int, dpi: Int): ResolutionPreview {
        val effDpi = clampDpi(dpi)
        if (requestedWidth <= 0 || requestedHeight <= 0) return ResolutionPreview(0, 0, effDpi, clamped = false)
        val minEdgePx = Math.round(MIN_EDGE_DP * effDpi / 160f)
        var width = requestedWidth
        var height = requestedHeight
        val shortEdge = minOf(width, height)
        if (shortEdge < minEdgePx) {
            val up = minEdgePx.toFloat() / shortEdge.toFloat()
            width = Math.round(width * up)
            height = Math.round(height * up)
        }
        width = evenAligned(minOf(width, MAX_EDGE_PX))
        height = evenAligned(minOf(height, MAX_EDGE_PX))
        val clamped = width != requestedWidth || height != requestedHeight
        return ResolutionPreview(width, height, effDpi, clamped)
    }

    private fun evenAligned(edge: Int): Int = edge.coerceIn(2, MAX_EDGE_PX) and 0x1.inv()

    /** Outcome of [preview]: the value the daemon will apply plus whether it differs from the request. */
    data class ResolutionPreview(
        val width: Int,
        val height: Int,
        val dpi: Int,
        val clamped: Boolean,
    )
}
