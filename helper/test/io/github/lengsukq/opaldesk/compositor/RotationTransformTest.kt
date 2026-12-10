package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorGeometry
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Host-side presentation of an app that rotated its own VirtualDisplay (issue #8).
 *
 * The two properties under test are the ones that decide whether the feature is usable at all:
 * the correction angle really matches `Display.getRotation()` semantics, and the pointer inverse is
 * the exact inverse of the matrix that is pushed into `TextureView.setTransform`.
 */
class RotationTransformTest {

    private val tolerance = 0.02f

    private fun transform(
        rotation: Int,
        contentW: Int = 1080,
        contentH: Int = 1920,
        crop: Int = 0,
        letterbox: Boolean = false,
    ) = RotationTransform(rotation, contentW, contentH, crop, letterbox)

    private fun assertClose(expected: Float, actual: Float, message: String = "") {
        assertTrue("$message expected=$expected actual=$actual", abs(expected - actual) <= tolerance)
    }

    private fun displayedX(m: FloatArray, x: Float, y: Float) = m[0] * x + m[1] * y + m[2]

    private fun displayedY(m: FloatArray, x: Float, y: Float) = m[3] * x + m[4] * y + m[5]

    @Test
    fun correctionTurnIsTheOppositeOfTheContentTurn() {
        // Display.getRotation() reports the clockwise turn of the *drawn graphics*, so the texture
        // must be turned the other way round: 0/90/180/270 for rotation 0/3/2/1.
        assertEquals(0, transform(0).textureRotationCwDeg)
        assertEquals(270, transform(1).textureRotationCwDeg)
        assertEquals(180, transform(2).textureRotationCwDeg)
        assertEquals(90, transform(3).textureRotationCwDeg)
        for (rotation in 0..3) {
            val t = transform(rotation)
            assertEquals(
                "rotation=$rotation quarter turns",
                (4 - rotation) % 4,
                t.textureRotationCwDeg / 90,
            )
        }
    }

    @Test
    fun contentTurnedClockwiseIsUnwoundByTheTextureMatrix() {
        // View == buffer, so the matrix acts on buffer pixels directly and the corner that carries
        // the app content's top-left must land on the displayed top-left.
        val topLeftCornerInBuffer = arrayOf(
            0 to 0,
            1080 to 0,      // content turned 90° clockwise: its top-left sits on the buffer's right edge
            1080 to 1920,   // 180°
            0 to 1920,      // 270°
        )
        for (rotation in 0..3) {
            val matrix = transform(rotation).textureMatrixValues(1080, 1920)
            val (bx, by) = topLeftCornerInBuffer[rotation]
            assertClose(0f, displayedX(matrix, bx.toFloat(), by.toFloat()), "rotation=$rotation x")
            assertClose(0f, displayedY(matrix, bx.toFloat(), by.toFloat()), "rotation=$rotation y")
        }
    }

    @Test
    fun quarterTurnSwapsTheUprightContentSize() {
        val upright = transform(1)
        assertEquals(1920, upright.uprightWidth)
        assertEquals(1080, upright.uprightHeight)
        assertTrue(upright.quarterTurn)

        val straight = transform(2)
        assertEquals(1080, straight.uprightWidth)
        assertEquals(1920, straight.uprightHeight)
        assertFalse(straight.quarterTurn)
    }

    @Test
    fun onlyFollowingTheAppOnARotatedDisplayIsPresented() {
        assertNotNull(
            RotationTransform.forWindow(sampleWindow(BridgeProtocol.Orientation.FOLLOW_APP, 1), 0),
        )
        // Rotation 0 needs no presentation, and every other mode must stay byte-identical to today.
        assertNull(RotationTransform.forWindow(sampleWindow(BridgeProtocol.Orientation.FOLLOW_APP, 0), 0))
        assertNull(RotationTransform.forWindow(sampleWindow(BridgeProtocol.Orientation.IGNORE, 1), 0))
        assertNull(RotationTransform.forWindow(sampleWindow(BridgeProtocol.Orientation.LANDSCAPE, 3), 0))
        assertNull(RotationTransform.forWindow(sampleWindow(BridgeProtocol.Orientation.PORTRAIT, 3), 0))
        assertNull(RotationTransform.forWindow(sampleWindow(BridgeProtocol.Orientation.IGNORE, 0), 0))
    }

    @Test
    fun switchingTheModeOnALiveWindowPresentsTheRotationWithoutRecreatingAnything() {
        // Same window, same committed buffer, same display/task: only the scene's
        // (orientationMode, displayRotation) pair changed, which is what a daemon-side mode switch
        // pushes. The presentation has to follow from the scene alone — no surface re-creation.
        val before = sampleWindow(BridgeProtocol.Orientation.IGNORE, 0)
        assertNull(RotationTransform.forWindow(before, 0))

        val switched = before.copy(
            orientationMode = BridgeProtocol.Orientation.FOLLOW_APP,
            displayRotation = 1,
        )
        val t = RotationTransform.forWindow(switched, 0)
        assertNotNull(t)
        assertEquals(1, t!!.displayRotation)
        assertEquals(before.contentWidth, switched.contentWidth)
        assertEquals(before.contentHeight, switched.contentHeight)
        assertEquals(1920, t.uprightWidth)
        assertEquals(1080, t.uprightHeight)
    }

    @Test
    fun rotationZeroReproducesTheLegacyTopCropMatrix() {
        // The generalised transform must collapse onto the historic crop-only matrix, otherwise the
        // "no rotation" modes would change behaviour.
        val contentH = 1920
        val crop = 192
        val viewW = 1080
        val viewH = 1920
        val cropRatio = crop.toFloat() / contentH.toFloat()
        val legacyScaleY = 1f / (1f - cropRatio)
        val legacyTranslateY = -cropRatio * viewH * legacyScaleY

        val m = transform(0, 1080, contentH, crop).textureMatrixValues(viewW, viewH)
        assertClose(1f, m[0])
        assertClose(0f, m[1])
        assertClose(0f, m[2])
        assertClose(legacyScaleY, m[4])
        assertClose(legacyTranslateY, m[5])
    }

    @Test
    fun screenToContentRoundTripsForEveryRotation() {
        val boxes = listOf(1600 to 900, 900 to 1600, 1080 to 1920, 2560 to 1080)
        for (rotation in 0..3) {
            for (letterbox in listOf(false, true)) {
                for ((boxW, boxH) in boxes) {
                    val t = transform(rotation, crop = 0, letterbox = letterbox)
                    val inverse = t.viewToContent(boxW, boxH)
                    assertNotNull("rotation=$rotation box=${boxW}x$boxH", inverse)
                    val inv = inverse!!
                    val forward = t.contentToView(boxW, boxH)
                    for (point in listOf(0f to 0f, boxW / 2f to boxH / 2f, boxW - 1f to boxH - 1f)) {
                        val cx = forward.mapX(point.first, point.second)
                        val cy = forward.mapY(point.first, point.second)
                        // content -> screen -> content
                        assertClose(
                            point.first,
                            inv.mapX(cx, cy),
                            "rotation=$rotation letterbox=$letterbox box=${boxW}x$boxH",
                        )
                        assertClose(
                            point.second,
                            inv.mapY(cx, cy),
                            "rotation=$rotation letterbox=$letterbox box=${boxW}x$boxH",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun rotationOneRoundTripsScreenToContentToScreen() {
        val t = transform(1, letterbox = true)
        val boxW = 1600
        val boxH = 1200
        val inverse = t.viewToContent(boxW, boxH)!!
        val forward = t.contentToView(boxW, boxH)
        for (point in listOf(0f to 0f, 640f to 480f, 1599f to 1199f)) {
            val cx = inverse.mapX(point.first, point.second)
            val cy = inverse.mapY(point.first, point.second)
            assertClose(point.first, forward.mapX(cx, cy), "x @ $point")
            assertClose(point.second, forward.mapY(cx, cy), "y @ $point")
        }
    }

    @Test
    fun letterboxFitsAndCentresTheUprightAspectInsideTheBox() {
        // Upright 1920x1080 inside a 1600x1200 box: width-limited, so 1600x900 centred vertically.
        val t = transform(1, letterbox = true)
        val forward = t.contentToView(1600, 1200)
        assertClose(0f, forward.mapX(0f, 0f))
        assertClose(150f, forward.mapY(0f, 0f))
        assertClose(1600f, forward.mapX(1920f, 1080f))
        assertClose(1050f, forward.mapY(1920f, 1080f))
    }

    @Test
    fun topCropIsMeasuredOnTheUprightContentAndSharedWithThePointerInverse() {
        val crop = 160
        val t = transform(1, crop = crop)
        // The visible top of the view is the first row below the crop, in upright pixels.
        val inverse = t.viewToContent(1080, 1920)!!
        assertClose(crop.toFloat(), inverse.mapY(0f, 0f), "view top row")
        assertClose(crop.toFloat(), t.cropTopPx.toFloat(), "clamped crop")
        // An oversized crop is dropped instead of inverting the mapping.
        assertEquals(0, transform(1, contentW = 200, contentH = 300, crop = 400).cropTopPx)
    }

    @Test
    fun pointerMapIsTheLegacyMappingWhenNotRotated() {
        val viewW = 1080
        val viewH = 1600
        val contentW = 1080
        val contentH = 1920
        val crop = 96
        val map = WindowViewPointerMap(viewW, viewH, contentW, contentH, crop, rotation = null)
        for (point in listOf(0f to 0f, 540f to 800f, 1079f to 1599f)) {
            assertEquals(
                CompositorGeometry.mapViewToDisplayCoord(point.first, viewW, contentW),
                map.x(point.first, point.second),
                0.01f,
            )
            assertEquals(mapViewYToDisplayY(point.second, viewH, contentH, crop), map.y(point.first, point.second), 0.01f)
        }
        assertEquals(contentW, map.pointerWidth)
        assertEquals(contentH, map.pointerHeight)
    }

    @Test
    fun pointerMapStaysInsideTheUprightContentWhenLetterboxed() {
        val t = transform(1, letterbox = true)
        val map = WindowViewPointerMap(1600, 1200, 1080, 1920, 0, t)
        assertEquals(1920, map.pointerWidth)
        assertEquals(1080, map.pointerHeight)
        // Centre of the box is the centre of the upright content.
        assertEquals(960f, map.x(800f, 600f), 0.01f)
        assertEquals(540f, map.y(800f, 600f), 0.01f)
        // Top letterbox band clamps to the content edge instead of injecting a negative pixel.
        assertEquals(0f, map.y(800f, 0f), 0.01f)
        assertEquals(1919f, map.x(9999f, 600f), 0.01f)
    }

    @Test
    fun landscapeWindowBoxDrawsTheRotatedPictureWithoutASecondLetterbox() {
        // The daemon swaps the window box's edges when the app turns its own display (issue #8), so a
        // 640x900 buffer becomes a 900x640 window. The upright content and the box then share one
        // aspect: the texture matrix alone has to fill it, with no layout fit on top of it.
        val rotated = transform(1, contentW = 640, contentH = 900)
        assertEquals(900, rotated.uprightWidth)
        assertEquals(640, rotated.uprightHeight)

        val filled = rotated.contentToView(900, 640)
        assertClose(1f, filled.a, "unlocked x scale")
        assertClose(1f, filled.e, "unlocked y scale")
        assertClose(0f, filled.c, "unlocked x offset")
        assertClose(0f, filled.f, "unlocked y offset")

        // A locked (pixel-pinned) window fits the same aspect into the same box: scale 1, no bands.
        val locked = transform(1, contentW = 640, contentH = 900, letterbox = true)
        val fitted = locked.contentToView(900, 640)
        assertClose(1f, fitted.a, "locked x scale")
        assertClose(1f, fitted.e, "locked y scale")
        assertClose(0f, fitted.c, "locked x offset")
        assertClose(0f, fitted.f, "locked y offset")

        // ... and the layout must never letterbox a rotated window again (the matrix owns the fit).
        val window = sampleWindow(BridgeProtocol.Orientation.FOLLOW_APP, 1).copy(
            contentWidth = 640,
            contentHeight = 900,
            resolutionLocked = true,
        )
        assertNull(contentFitAspect(window, RotationTransform.forWindow(window, 0)))
    }

    @Test
    fun logAnchorCarriesTheAppliedRotation() {
        val line = transform(1).logLine(windowId = 7, viewW = 1600, viewH = 900)
        assertTrue(line.startsWith("OPALDESK_ROTATE_RENDER win=7 rot=1 tex=270 box=1600x900"))
        assertTrue(line.contains("upright=1920x1080"))
    }

    private fun sampleWindow(orientationMode: Int, displayRotation: Int) = CompositorWindow(
        windowId = 7,
        pkg = "com.example.rotated",
        activityClass = "",
        title = "Rotated",
        profileName = "DESKTOP",
        profileCode = BridgeProtocol.Profile.DESKTOP,
        state = BridgeProtocol.WinState.LIVE,
        presentation = BridgeProtocol.Presentation.FLOATING,
        frame = WindowRect(100, 100, 1180, 2020),
        contentWidth = 1080,
        contentHeight = 1920,
        contentDpi = 240,
        displayId = 17,
        taskId = 107,
        zOrder = 0,
        focused = true,
        snapshotVersion = 1L,
        hasSnapshot = false,
        orientationMode = orientationMode,
        displayRotation = displayRotation,
    )
}
