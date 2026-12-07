package io.github.lengsukq.opaldesk.external

internal object TrackpadGesturePolicy {
    fun isSecondTap(lastUp: Long, now: Long, timeout: Long): Boolean =
        lastUp > 0 && now >= lastUp && now - lastUp <= timeout

    fun isTap(duration: Long, distance: Float, timeout: Long, slop: Float): Boolean =
        duration in 0..timeout && distance <= slop

    fun edgeScroll(x: Float, width: Int, edgeWidth: Float, enabled: Boolean): Boolean =
        enabled && width > edgeWidth * 3 && x >= width - edgeWidth

    fun shouldBeginTouchSwipe(attempted: Boolean, pointerCount: Int, maxPointers: Int, edge: Boolean): Boolean =
        !attempted && pointerCount == 2 && maxPointers == 2 && !edge
}
