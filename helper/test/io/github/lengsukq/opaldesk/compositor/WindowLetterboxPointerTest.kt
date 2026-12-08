package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Hover / wheel / pinch coordinates on a letterboxed (locked-resolution) window.
 *
 * Touch reaches the `AndroidView` child, which the `fitContentAspect` modifier already measures at the
 * fitted size and centres, so its events are local to the fitted box. Compose `pointerInput` (hover,
 * wheel, Ctrl+wheel pinch) sits on the whole window box instead, so without translating by the
 * letterbox offset and mapping against the fitted size those three paths addressed the wrong content
 * pixel — the cursor painted one place and the app reacted in another.
 */
class WindowLetterboxPointerTest {

    private val boxW = 1000
    private val boxH = 800

    /** Locked preset buffer 1200x800 (3:2) inside a 1000x800 box: fitted 1000x666 centred at y=67. */
    private fun window(locked: Boolean) = CompositorWindow(
        windowId = 3,
        pkg = "com.example.locked",
        activityClass = "",
        title = "Locked",
        profileName = "DESKTOP",
        profileCode = BridgeProtocol.Profile.DESKTOP,
        state = BridgeProtocol.WinState.LIVE,
        presentation = BridgeProtocol.Presentation.FLOATING,
        frame = WindowRect(100, 100, 1100, 900),
        contentWidth = 1200,
        contentHeight = 800,
        contentDpi = 240,
        displayId = 9,
        taskId = 103,
        zOrder = 0,
        focused = true,
        snapshotVersion = 1L,
        hasSnapshot = false,
        resolutionLocked = locked,
        orientationMode = BridgeProtocol.Orientation.FOLLOW_APP,
        displayRotation = 0,
    )

    @Test
    fun lockedWindowLetterboxesTheContentBox() {
        val fit = WindowContentFit.fittedBox(boxW, boxH, contentFitAspect(window(locked = true), null))
        assertEquals(0, fit.left)
        assertEquals(67, fit.top)
        assertEquals(1000, fit.width)
        assertEquals(666, fit.height)
    }

    @Test
    fun unlockedWindowKeepsTheWholeBox() {
        assertNull(contentFitAspect(window(locked = false), null))
        assertEquals(FittedBox(0, 0, boxW, boxH), WindowContentFit.fittedBox(boxW, boxH, null))
    }

    /** A rotated window is letterboxed by its rotation matrix, so it must not be fitted a second time. */
    @Test
    fun rotatedWindowIsNotFittedTwice() {
        val rotation = RotationTransform(1, 1200, 800, 0, letterbox = true)
        assertNull(contentFitAspect(window(locked = true), rotation))
    }

    /**
     * The wheel/hover path and the touch path must resolve the same content pixel for the same pointer
     * position. The touch path receives fitted-box-local coordinates from the child view, so the Compose
     * path has to translate by the letterbox offset and use the fitted size.
     */
    @Test
    fun hoverAndTouchResolveTheSameContentPixel() {
        val aspect = contentFitAspect(window(locked = true), null)!!
        val fit = WindowContentFit.fittedBox(boxW, boxH, aspect)
        // The child view measures itself at the fitted size, so its own box is the fitted box.
        val hover = WindowViewPointerMap(fit.width, fit.height, 1200, 800, 0, null)
        val touch = WindowViewPointerMap(1000, 666, 1200, 800, 0, null)

        for (point in listOf(500f to 400f, 200f to 300f, 900f to 700f)) {
            val boxX = point.first
            val boxY = point.second
            val hoverX = hover.x(fit.localX(boxX), fit.localY(boxY))
            val hoverY = hover.y(fit.localX(boxX), fit.localY(boxY))
            val touchX = touch.x(boxX - fit.left.toFloat(), boxY - fit.top.toFloat())
            val touchY = touch.y(boxX - fit.left.toFloat(), boxY - fit.top.toFloat())
            assertEquals("x @ $point", touchX, hoverX, 0.01f)
            assertEquals("y @ $point", touchY, hoverY, 0.01f)
        }
    }

    /**
     * Negative control: mapping against the full window box is what the pre-fix hover/wheel path did, and
     * it lands on a different content pixel. Hovering the top edge of the letterboxed picture must hit
     * content row 0; the full box reports the letterbox height instead.
     */
    @Test
    fun mappingAgainstTheFullBoxIsTheBug() {
        val aspect = contentFitAspect(window(locked = true), null)!!
        val fit = WindowContentFit.fittedBox(boxW, boxH, aspect)
        val fitted = WindowViewPointerMap(fit.width, fit.height, 1200, 800, 0, null)
        val fullBox = WindowViewPointerMap(boxW, boxH, 1200, 800, 0, null)

        val topEdgeY = fit.top.toFloat()
        assertEquals(0f, fitted.y(fit.localX(500f), fit.localY(topEdgeY)), 0.01f)
        assertNotEquals(0f, fullBox.y(500f, topEdgeY), 0.01f)
    }

    /** The fitted box is centred, so its right edge is the content's right edge and not the box's. */
    @Test
    fun horizontalLetterboxIsTranslatedToo() {
        // Preset 800x1200 (2:3) inside a 1000x800 box: fitted 533x800 at x=233.
        val fit = WindowContentFit.fittedBox(boxW, boxH, 800f / 1200f)
        assertEquals(233, fit.left)
        assertEquals(0, fit.top)
        val pointer = WindowViewPointerMap(fit.width, fit.height, 800, 1200, 0, null)
        assertEquals(0f, pointer.x(fit.localX(fit.left.toFloat()), 400f), 0.01f)
        assertEquals(799f, pointer.x(fit.localX(1000f), 400f), 0.01f)
    }
}
