package io.github.lengsukq.opaldesk.compositor

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorWindow
import io.github.lengsukq.opaldesk.protocol.WindowRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The rotation a window may be *drawn* with, which is not always the number the scene carries.
 *
 * A minimized, hibernated or just-woken window has no live `VirtualDisplay` to rotate: the pushed
 * `displayRotation` there is either the previous display's answer or a fresh display's
 * not-yet-applied 0. Adopting it is the "恢复时突然竖屏一下" — the picture is re-fitted and re-turned
 * for a moment before the hosted app re-applies its own orientation request. The presenter therefore
 * reuses the last rotation observed while the display was live, and 0 only ever drives the picture when
 * this window was never observed rotated at all.
 */
class RotationContinuityTest {

    @Test
    fun liveReadingsAreAdoptedAsIs() {
        val continuity = RotationContinuity()
        assertEquals(0, continuity.observe(0, trusted = true))
        assertEquals(1, continuity.observe(1, trusted = true))
        assertEquals(3, continuity.observe(3, trusted = true))
        assertEquals(0, continuity.observe(0, trusted = true))
        assertEquals(0, continuity.held())
    }

    @Test
    fun untrustedReadingsReuseTheLastObservedTurnEvenWhenTheyCarryAnotherTurn() {
        val continuity = RotationContinuity()
        continuity.observe(1, trusted = true)

        // Minimized / hibernated: the window has no display left, so the reading describes nothing.
        assertEquals(1, continuity.observe(0, trusted = false))
        assertEquals(1, continuity.observe(0, trusted = false))
        // A wake whose first frames have not arrived yet: the kept buffer still needs the kept matrix.
        assertEquals(1, continuity.observe(0, trusted = false))
        // A value read from a display that is being re-created is just as meaningless, whatever it says.
        assertEquals(1, continuity.observe(3, trusted = false))
    }

    @Test
    fun untrustedReadingsFallBackToTheReportedValueOnlyWhenNothingWasKnown() {
        val continuity = RotationContinuity()
        assertNull(continuity.held())
        // Never observed a rotation: 0 is the truth, and a reported turn is still better than nothing.
        assertEquals(0, continuity.observe(0, trusted = false))
        assertEquals(2, continuity.observe(2, trusted = false))
    }

    @Test
    fun wakeAnchorCountsEachRefusedReadingOnce() {
        val continuity = RotationContinuity()
        continuity.observe(1, trusted = true)
        continuity.beginWake()

        // The same untrusted reading is observed by several recompositions of one frame; counting it
        // per recomposition would make the `suppressed=` field meaningless.
        assertEquals(1, continuity.observe(0, trusted = false))
        assertEquals(1, continuity.observe(0, trusted = false))
        assertEquals(1, continuity.observe(0, trusted = false))
        assertEquals(1, continuity.heldReadings())

        assertEquals(1, continuity.observe(1, trusted = false))
        assertEquals(1, continuity.heldReadings())

        // A different value the presenter still has to refuse is one more suppressed reading.
        assertEquals(1, continuity.observe(2, trusted = false))
        assertEquals(2, continuity.heldReadings())

        // The resumed app's frame arrived: the scene's own value drives the picture again, and that
        // adoption is not a refused reading.
        assertEquals(0, continuity.observe(0, trusted = true))
        assertEquals(2, continuity.heldReadings())

        continuity.beginWake()
        assertEquals(0, continuity.heldReadings())
    }

    @Test
    fun anUntrustedHeldTurnStillBuildsTheRotatedPresentation() {
        val continuity = RotationContinuity()
        continuity.observe(1, trusted = true)
        val rotation = continuity.observe(0, trusted = false)
        val window = rotatedWindow(rotation)
        val transform = RotationTransform.forWindow(window, 0, rotation)

        assertEquals(true, transform != null)
        assertEquals(1, transform!!.displayRotation)
        // The frozen buffer is landscape-wide and the upright content is tall: the half-updated state the
        // user sees is this pair drawn with rotation 0 instead, which has no matrix at all.
        assertEquals(720, transform.uprightWidth)
        assertEquals(1280, transform.uprightHeight)
        assertNull(
            "rotation 0 means no correction matrix, which is what stretches the sideways buffer",
            RotationTransform.forWindow(window, 0, 0),
        )
    }

    private fun rotatedWindow(displayRotation: Int) = CompositorWindow(
        windowId = 3,
        pkg = "com.example.video",
        activityClass = "",
        title = "Video",
        profileName = "RESPONSIVE",
        profileCode = BridgeProtocol.Profile.RESPONSIVE,
        state = BridgeProtocol.WinState.LIVE,
        presentation = BridgeProtocol.Presentation.FLOATING,
        frame = WindowRect(100, 100, 1380, 820),
        contentWidth = 1280,
        contentHeight = 720,
        contentDpi = 320,
        displayId = 12,
        taskId = 44,
        zOrder = 1,
        focused = true,
        snapshotVersion = 0L,
        hasSnapshot = false,
        orientationMode = BridgeProtocol.Orientation.FOLLOW_APP,
        displayRotation = displayRotation,
    )
}
