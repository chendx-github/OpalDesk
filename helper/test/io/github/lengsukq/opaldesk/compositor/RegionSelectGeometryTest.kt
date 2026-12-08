package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the pure region-screenshot marquee geometry (issue #14): drag normalization,
 * single-click full-frame rule, crop mapping onto the frozen frame and size-label flipping.
 */
class RegionSelectGeometryTest {

    private fun pt(x: Float, y: Float) = RegionPointPx(x, y)

    @Test
    fun `normalizedBox orders reversed drags and clamps outside the canvas`() {
        val box = RegionSelectGeometry.normalizedBox(pt(600f, 900f), pt(120f, 40f), 1080f, 2400f)
        assertEquals(120f, box.left, 0.001f)
        assertEquals(40f, box.top, 0.001f)
        assertEquals(600f, box.right, 0.001f)
        assertEquals(900f, box.bottom, 0.001f)
        assertEquals(480f, box.width, 0.001f)
        assertEquals(860f, box.height, 0.001f)

        val clamped = RegionSelectGeometry.normalizedBox(pt(-80f, -40f), pt(4000f, 4000f), 1080f, 2400f)
        assertEquals(RegionBoxPx(0f, 0f, 1080f, 2400f), clamped)
    }

    @Test
    fun `normalizedBox degenerates when the canvas is not laid out yet`() {
        assertEquals(RegionBoxPx(0f, 0f, 0f, 0f), RegionSelectGeometry.normalizedBox(pt(4f, 4f), pt(9f, 9f), 0f, 0f))
    }

    @Test
    fun `click detection needs both axes inside the slop`() {
        // Windows-style 6dp tap: a jitter still captures the whole screen.
        assertTrue(RegionSelectGeometry.isClickMovement(pt(10f, 10f), pt(15f, 9f), 18f))
        assertTrue(RegionSelectGeometry.isClickMovement(pt(10f, 10f), pt(10f, 10f), 18f))
        // A strictly diagonal flick selects a thin area instead of silently grabbing everything.
        assertTrue(!RegionSelectGeometry.isClickMovement(pt(10f, 10f), pt(30f, 9f), 18f))
        assertTrue(!RegionSelectGeometry.isClickMovement(pt(10f, 10f), pt(9f, 40f), 18f))
    }

    @Test
    fun `resolveCommit splits tap, too-small sliver and real area`() {
        assertEquals(
            RegionCommitOutcome.FullFrame,
            RegionSelectGeometry.resolveCommit(pt(50f, 50f), pt(56f, 52f), 1080f, 2400f, tapSlopPx = 18f, minSidePx = 12f),
        )
        assertEquals(
            RegionCommitOutcome.TooSmall,
            RegionSelectGeometry.resolveCommit(pt(50f, 50f), pt(70f, 54f), 1080f, 2400f, tapSlopPx = 18f, minSidePx = 12f),
        )
        val area = RegionSelectGeometry.resolveCommit(pt(50f, 50f), pt(400f, 800f), 1080f, 2400f, tapSlopPx = 18f, minSidePx = 12f)
        assertTrue(area is RegionCommitOutcome.Area)
        assertEquals(RegionBoxPx(50f, 50f, 400f, 800f), (area as RegionCommitOutcome.Area).box)
        assertEquals(
            RegionCommitOutcome.TooSmall,
            RegionSelectGeometry.resolveCommit(pt(5f, 5f), pt(300f, 30f), 0f, 0f, tapSlopPx = 18f, minSidePx = 12f),
        )
    }

    @Test
    fun `bitmapCropBox scales canvas coordinates onto the frozen frame`() {
        // Retina-style host: the frame is 2x the layout size of the overlay.
        val crop = RegionSelectGeometry.bitmapCropBox(
            box = RegionBoxPx(100f, 200f, 300f, 400f),
            overlayW = 1000,
            overlayH = 2000,
            frameW = 2000,
            frameH = 4000,
        )
        assertNotNull(crop)
        assertEquals(RegionCropBox(200, 400, 400, 400), crop)
        assertTrue(!crop!!.isEmpty)
    }

    @Test
    fun `bitmapCropBox clamps to frame bounds and never returns an empty crop`() {
        val frame = RegionBoxPx(0f, 0f, 1080f, 2400f)
        val full = RegionSelectGeometry.bitmapCropBox(frame, 1080, 2400, 1080, 2400)
        assertEquals(RegionCropBox(0, 0, 1080, 2400), full)

        val hairline = RegionSelectGeometry.bitmapCropBox(RegionBoxPx(1079.4f, 0f, 1079.6f, 0.2f), 1080, 2400, 1080, 2400)
        assertNotNull(hairline)
        assertTrue(!hairline!!.isEmpty)
        assertTrue(hairline.left < hairline.left + hairline.width && hairline.left + hairline.width <= 1080)
        assertTrue(hairline.top < hairline.top + hairline.height && hairline.top + hairline.height <= 2400)

        assertNull(RegionSelectGeometry.bitmapCropBox(frame, 0, 2400, 1080, 2400))
        assertNull(RegionSelectGeometry.bitmapCropBox(frame, 1080, 2400, 1080, 0))
    }

    @Test
    fun `labelAnchor sits above the marquee and flips inside near the top edge`() {
        val canvas = 2400f
        val base = RegionSelectGeometry.labelAnchor(
            box = RegionBoxPx(300f, 600f, 900f, 900f),
            canvasW = 1080f,
            canvasH = canvas,
            labelW = 120f,
            labelH = 40f,
            edgePadPx = 12f,
            topSafePx = 92f,
        )
        assertEquals(300f, base.x, 0.001f)
        assertEquals(548f, base.y, 0.001f)

        val flipped = RegionSelectGeometry.labelAnchor(
            box = RegionBoxPx(300f, 20f, 900f, 400f),
            canvasW = 1080f,
            canvasH = canvas,
            labelW = 120f,
            labelH = 40f,
            edgePadPx = 12f,
            topSafePx = 92f,
        )
        assertEquals(300f, flipped.x, 0.001f)
        assertEquals(32f, flipped.y, 0.001f)
    }

    @Test
    fun `labelAnchor never leaves the canvas horizontally or vertically`() {
        val rightEdge = RegionSelectGeometry.labelAnchor(
            box = RegionBoxPx(1020f, 600f, 1078f, 700f),
            canvasW = 1080f,
            canvasH = 2400f,
            labelW = 120f,
            labelH = 40f,
            edgePadPx = 12f,
            topSafePx = 92f,
        )
        assertEquals(1080f - 12f - 120f, rightEdge.x, 0.001f)
        assertTrue(rightEdge.x >= 12f)

        val bottomEdge = RegionSelectGeometry.labelAnchor(
            box = RegionBoxPx(10f, 2380f, 400f, 2400f),
            canvasW = 1080f,
            canvasH = 2400f,
            labelW = 120f,
            labelH = 40f,
            edgePadPx = 12f,
            topSafePx = 92f,
        )
        assertTrue(bottomEdge.y >= 12f)
        assertTrue(bottomEdge.y <= 2400f - 40f)

        val leftEdge = RegionSelectGeometry.labelAnchor(
            box = RegionBoxPx(0f, 500f, 300f, 700f),
            canvasW = 1080f,
            canvasH = 2400f,
            labelW = 0f,
            labelH = 40f,
            edgePadPx = 12f,
            topSafePx = 92f,
        )
        assertEquals(12f, leftEdge.x, 0.001f)
    }

    @Test
    fun `formatSizeLabel reports frozen-frame pixels not canvas dp`() {
        val box = RegionBoxPx(100f, 100f, 200f, 250f)
        assertEquals("200 × 300", RegionSelectGeometry.formatSizeLabel(box, 1000, 2000, 2000, 4000))
        assertEquals("100 × 150", RegionSelectGeometry.formatSizeLabel(box, 1000, 2000, 1000, 2000))
        // Unlaid-out canvas falls back to the canvas-space numbers instead of throwing.
        assertEquals("100 × 150", RegionSelectGeometry.formatSizeLabel(box, 0, 0, 1000, 2000))
    }
}
