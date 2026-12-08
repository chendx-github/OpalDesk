package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinchGestureSynthesizerTest {
    private val width = 1000f
    private val height = 1000f
    private val centerX = 500f
    private val centerY = 500f

    private fun spacingOf(frame: PinchGestureSynthesizer.Frame): Float {
        assertEquals(2, frame.xs.size)
        return kotlin.math.hypot(frame.xs[1] - frame.xs[0], frame.ys[1] - frame.ys[0])
    }

    @Test
    fun firstNotchStartsAGestureWithSinglePointerDownThenTwoFingerMove() {
        val synth = PinchGestureSynthesizer()
        val frames = synth.step(1, centerX, centerY, width, height, nowMs = 1_000L)

        assertEquals(3, frames.size)
        assertEquals(PinchGesturePolicy.ACTION_DOWN, frames[0].action)
        assertEquals(1, frames[0].xs.size)
        assertEquals(
            PinchGesturePolicy.ACTION_POINTER_DOWN or
                (PinchGesturePolicy.SECOND_POINTER_INDEX shl PinchGesturePolicy.ACTION_POINTER_INDEX_SHIFT),
            frames[1].action,
        )
        assertEquals(2, frames[1].xs.size)
        assertEquals(PinchGesturePolicy.ACTION_MOVE, frames[2].action)
        assertTrue(spacingOf(frames[2]) > spacingOf(frames[1]))
        assertTrue(synth.active)
    }

    @Test
    fun everyStepStaysInsideTheSixPercentBudgetAndNeverGoesBackwards() {
        val synth = PinchGestureSynthesizer()
        var now = 1_000L
        var previousSpacing = 0f
        repeat(12) {
            val frames = synth.step(1, centerX, centerY, width, height, now)
            now += 16L
            val move = frames.last()
            val spacing = spacingOf(move)
            if (previousSpacing > 0f) {
                val ratio = spacing / previousSpacing
                assertTrue("ratio $ratio exceeded the 6% budget", ratio in 1.0f..1.06f)
            }
            previousSpacing = spacing
        }
        assertTrue(synth.currentSpacingPx <= PinchGesturePolicy.MAX_SPACING_PX)
    }

    @Test
    fun zoomOutAlsoStaysMonotonicAndWithinBudget() {
        val synth = PinchGestureSynthesizer()
        var now = 2_000L
        var previousSpacing = 0f
        repeat(6) {
            val frames = synth.step(-1, centerX, centerY, width, height, now)
            now += 16L
            val spacing = spacingOf(frames.last())
            if (previousSpacing > 0f) {
                val ratio = previousSpacing / spacing
                assertTrue("ratio $ratio exceeded the 6% budget", ratio in 1.0f..1.06f)
            }
            previousSpacing = spacing
        }
    }

    @Test
    fun wholeGestureSharesOneDownTimeAndTheFingersAreLiftedAfterwards() {
        val synth = PinchGestureSynthesizer()
        val first = synth.step(1, centerX, centerY, width, height, nowMs = 3_000L)
        val second = synth.step(1, centerX, centerY, width, height, nowMs = 3_030L)
        val finished = synth.finish(3_100L)

        (first + second + finished).forEach { assertEquals(3_000L, it.downTime) }
        assertEquals(
            PinchGesturePolicy.ACTION_POINTER_UP or
                (PinchGesturePolicy.SECOND_POINTER_INDEX shl PinchGesturePolicy.ACTION_POINTER_INDEX_SHIFT),
            finished[0].action,
        )
        assertEquals(2, finished[0].xs.size)
        assertEquals(0f, finished[0].pressures[1], 0f)
        assertEquals(PinchGesturePolicy.ACTION_UP, finished[1].action)
        assertEquals(1, finished[1].xs.size)
        assertTrue(!synth.active)
        assertTrue(synth.finish(3_200L).isEmpty())
    }

    @Test
    fun reversedNotchFinishesTheOldGestureBeforeStartingANewOne() {
        val synth = PinchGestureSynthesizer()
        synth.step(1, centerX, centerY, width, height, nowMs = 4_000L)
        val frames = synth.step(-1, centerX, centerY, width, height, nowMs = 4_050L)

        assertEquals(PinchGesturePolicy.ACTION_POINTER_UP, WindowPointerRouting.maskAction(frames[0].action))
        assertEquals(PinchGesturePolicy.ACTION_UP, frames[1].action)
        assertEquals(PinchGesturePolicy.ACTION_DOWN, frames[2].action)
        assertEquals(PinchGesturePolicy.ACTION_MOVE, frames.last().action)
        // The new gesture gets a new downTime; the frames of the old one keep the original.
        assertEquals(4_000L, frames[0].downTime)
        assertEquals(4_050L, frames[2].downTime)
        assertNotEquals(frames[0].downTime, frames[2].downTime)
    }

    @Test
    fun axisIsPickedFromTheRoomAroundThePointerAndNeverRotates() {
        val synth = PinchGestureSynthesizer()
        // Hugging the left edge: only vertical room, so both fingers must share the pointer's x.
        val frames = synth.step(1, 4f, 500f, width, height, nowMs = 5_000L)
        val move = frames.last()
        assertEquals(move.xs[0], 4f, 0.01f)
        assertEquals(move.xs[1], 4f, 0.01f)
        assertTrue(move.ys[0] < move.ys[1])
        (frames.flatMap { it.xs.toList() }).forEach { assertTrue(it in 0f..width) }
        (frames.flatMap { it.ys.toList() }).forEach { assertTrue(it in 0f..height) }
    }

    @Test
    fun spacingCannotBeSqueezedBelowTheMinimumByATightCorner() {
        val synth = PinchGestureSynthesizer()
        val first = synth.step(-1, 6f, 6f, width, height, nowMs = 6_000L)
        assertEquals(PinchGesturePolicy.MIN_SPACING_PX, synth.currentSpacingPx, 0.01f)
        // Clamping into the window may shorten the visible gap, but nothing leaves the surface.
        assertTrue(spacingOf(first[1]) in 0f..PinchGesturePolicy.MIN_SPACING_PX)
        (first.flatMap { it.xs.toList() }).forEach { assertTrue(it in 0f..width) }
        (first.flatMap { it.ys.toList() }).forEach { assertTrue(it in 0f..height) }
        val second = synth.step(-1, 6f, 6f, width, height, nowMs = 6_050L)
        // Already at the floor: no further step is emitted so the distance never moves backwards.
        assertTrue(second.none { it.action == PinchGesturePolicy.ACTION_MOVE })
        assertEquals(PinchGesturePolicy.MIN_SPACING_PX, synth.currentSpacingPx, 0.01f)
    }
}
