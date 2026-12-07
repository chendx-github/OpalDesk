package io.github.lengsukq.opaldesk.external

import org.junit.Assert.*
import org.junit.Test

class TrackpadGesturePolicyTest {
    @Test fun secondTapRequiresRealPreviousTap() {
        assertFalse(TrackpadGesturePolicy.isSecondTap(0, 100, 300))
        assertTrue(TrackpadGesturePolicy.isSecondTap(1000, 1200, 300))
        assertFalse(TrackpadGesturePolicy.isSecondTap(1000, 1400, 300))
        assertFalse(TrackpadGesturePolicy.isSecondTap(1000, 999, 300))
    }
    @Test fun tapRespectsDistanceAndTime() {
        assertTrue(TrackpadGesturePolicy.isTap(150, 5f, 300, 8f))
        assertFalse(TrackpadGesturePolicy.isTap(150, 9f, 300, 8f))
        assertFalse(TrackpadGesturePolicy.isTap(400, 0f, 300, 8f))
    }
    @Test fun optionalEdgeDoesNotStealNarrowOrDisabledTouchpad() {
        assertTrue(TrackpadGesturePolicy.edgeScroll(370f, 400, 40f, true))
        assertFalse(TrackpadGesturePolicy.edgeScroll(370f, 400, 40f, false))
        assertFalse(TrackpadGesturePolicy.edgeScroll(100f, 110, 40f, true))
        assertFalse(TrackpadGesturePolicy.edgeScroll(300f, 400, 40f, true))
    }
    @Test fun touchSwipeCannotRestartAfterFingerLiftOrStealEdgeWheel() {
        assertTrue(TrackpadGesturePolicy.shouldBeginTouchSwipe(false, 2, 2, false))
        assertFalse(TrackpadGesturePolicy.shouldBeginTouchSwipe(true, 2, 2, false))
        assertFalse(TrackpadGesturePolicy.shouldBeginTouchSwipe(false, 2, 3, false))
        assertFalse(TrackpadGesturePolicy.shouldBeginTouchSwipe(false, 1, 2, false))
        assertFalse(TrackpadGesturePolicy.shouldBeginTouchSwipe(false, 2, 2, true))
    }
}
