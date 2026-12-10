package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The render layer of the fullscreen / restore-window round trip.
 *
 * Fullscreen only swaps the box the picture is drawn into; it must never change the *rule* used to
 * draw it. A resolution-locked (or pixel-pinned) window keeps its buffer, so it is letterboxed in the
 * floating box and letterboxed exactly the same way in the fullscreen box — "fullscreen while locked"
 * means a bigger letterbox, not new pixels (issue #7). An unlocked window follows the frame, so its
 * buffer already matches the box and it fills it 1:1 in both states.
 */
class WindowFullscreenContentFitTest {

    private fun window(presentation: String, locked: Boolean, contentW: Int, contentH: Int) =
        CompositorWindow(
            windowId = 7,
            pkg = "com.example.notes",
            activityClass = "",
            title = "Notes",
            profileName = "RESPONSIVE",
            profileCode = BridgeProtocol.Profile.RESPONSIVE,
            state = BridgeProtocol.WinState.LIVE,
            presentation = presentation,
            frame = if (presentation == BridgeProtocol.Presentation.FULLSCREEN) {
                WindowRect(0, 0, CANVAS_W, CANVAS_H)
            } else {
                WindowRect(120, 80, 760, 980)
            },
            contentWidth = contentW,
            contentHeight = contentH,
            contentDpi = 240,
            displayId = 12,
            taskId = 900,
            zOrder = 1,
            focused = true,
            snapshotVersion = 0L,
            hasSnapshot = false,
            resolutionLocked = locked,
            orientationMode = BridgeProtocol.Orientation.IGNORE,
            displayRotation = 0,
        )

    @Test
    fun lockedWindowIsLetterboxedInFullscreenJustLikeWhileFloating() {
        // The daemon re-resolves the same pinned spec in both states, so the client gets the same
        // buffer and the same aspect ratio; only the box grows.
        val pinned = 1280 to 800
        val floating = window(
            BridgeProtocol.Presentation.FLOATING, locked = true,
            contentW = pinned.first, contentH = pinned.second,
        )
        val fullscreen = window(
            BridgeProtocol.Presentation.FULLSCREEN, locked = true,
            contentW = pinned.first, contentH = pinned.second,
        )

        val floatingAspect = contentFitAspect(floating, null)
        val fullscreenAspect = contentFitAspect(fullscreen, null)
        assertNotNull(floatingAspect)
        assertEquals(floatingAspect!!, fullscreenAspect!!, 0.0001f)

        // The fullscreen canvas is wider than the pinned 16:10 buffer, so the picture is height-fitted
        // and centred: the window fills the screen, the app keeps its pixels.
        val fit = WindowContentFit.fittedBox(CANVAS_W, CANVAS_H, fullscreenAspect)
        assertEquals(1920, fit.width)
        assertEquals(1200, fit.height)
        assertEquals(0, fit.left)
        assertEquals(0, fit.top)

        val narrowCanvas = WindowContentFit.fittedBox(1000, 1000, fullscreenAspect)
        assertEquals(1000, narrowCanvas.width)
        assertEquals(625, narrowCanvas.height)
        assertEquals(0, narrowCanvas.left)
        assertEquals(187, narrowCanvas.top)
    }

    @Test
    fun unlockedWindowFillsBothStatesWithNoLetterbox() {
        val floating = window(BridgeProtocol.Presentation.FLOATING, locked = false, 640, 846)
        val fullscreen = window(BridgeProtocol.Presentation.FULLSCREEN, locked = false, CANVAS_W, CANVAS_H)
        assertNull(contentFitAspect(floating, null))
        assertNull(contentFitAspect(fullscreen, null))

        // `fittedBox` is a no-op for a null aspect: the picture owns the whole content box.
        val fit = WindowContentFit.fittedBox(CANVAS_W, CANVAS_H, contentFitAspect(fullscreen, null))
        assertEquals(0, fit.left)
        assertEquals(0, fit.top)
        assertEquals(CANVAS_W, fit.width)
        assertEquals(CANVAS_H, fit.height)
    }

    private companion object {
        const val CANVAS_W = 1920
        const val CANVAS_H = 1200
    }
}
