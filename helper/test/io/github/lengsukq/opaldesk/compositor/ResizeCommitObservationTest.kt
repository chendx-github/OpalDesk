package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The numbers behind `OPALDESK_VIS resize … blackframes=…`.
 *
 * A resize commit must never show an empty surface: the pre-resize frame is held until the new buffer
 * delivered a settled frame. This observation is what turns that claim into a measured reading on a
 * real device, so its bookkeeping has to be right on its own.
 */
class ResizeCommitObservationTest {

    @Test
    fun firstFrameIsMeasuredFromTheCommitNotFromTheSettle() {
        val obs = ResizeCommitObservation()
        assertFalse(obs.armed())

        // Armed synchronously, before the daemon dispatches VirtualDisplay.resize().
        obs.arm(nowMs = 1_000L, framesNow = 40L)
        assertTrue(obs.armed())

        obs.noteFrame(nowMs = 1_080L, framesNow = 41L)
        obs.noteFrame(nowMs = 1_096L, framesNow = 42L)
        assertEquals(80L, obs.firstFrameElapsedMs())
        assertEquals(0, obs.teardownCount())
        assertEquals("a covered commit with a settled new buffer shows no empty frame",
            0, obs.blackFrameCount(bridgeShown = true))
    }

    @Test
    fun reArmingWhileACommitIsInFlightKeepsTheOriginalCommitStamp() {
        val obs = ResizeCommitObservation()
        obs.arm(nowMs = 2_000L, framesNow = 10L)
        // The scene push for the same commit re-arms the bridge; frames that already arrived must not
        // be forgotten, or `firstframe` would be reported as the gap to the *second* signal.
        obs.arm(nowMs = 3_000L, framesNow = 20L)
        obs.noteFrame(nowMs = 2_050L, framesNow = 11L)
        assertEquals(50L, obs.firstFrameElapsedMs())
    }

    @Test
    fun aSurfaceTeardownDuringTheCommitCountsAsAnEmptyFrame() {
        val obs = ResizeCommitObservation()
        obs.arm(nowMs = 500L, framesNow = 7L)
        obs.noteFrame(nowMs = 560L, framesNow = 8L)
        obs.noteTeardown()
        assertEquals(1, obs.teardownCount())
        assertEquals(1, obs.blackFrameCount(bridgeShown = true))
        assertEquals("an uncovered commit is one more frame the user could have seen empty",
            2, obs.blackFrameCount(bridgeShown = false))
    }

    @Test
    fun releasedCommitReportsNoArrivalAsMinusOneAndAcceptsTheNextCommit() {
        val obs = ResizeCommitObservation()
        obs.arm(nowMs = 100L, framesNow = 3L)
        assertEquals(-1L, obs.firstFrameElapsedMs())

        obs.clear()
        assertFalse(obs.armed())
        obs.arm(nowMs = 900L, framesNow = 9L)
        obs.noteFrame(nowMs = 1_000L, framesNow = 10L)
        assertEquals(100L, obs.firstFrameElapsedMs())
        assertEquals(0, obs.teardownCount())
    }
}
