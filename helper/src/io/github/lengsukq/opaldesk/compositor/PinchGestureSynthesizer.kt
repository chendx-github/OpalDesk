package io.github.lengsukq.opaldesk.compositor

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import io.github.lengsukq.opaldesk.BridgeClient
import java.util.concurrent.ConcurrentHashMap

/**
 * Ctrl + wheel is translated into a synthesized two-finger pinch injected into the target app
 * instead of changing the window's resolution/DPI: a wheel detent only ever reaches an app as
 * `AXIS_VSCROLL` (list scroll), while "zoom the content under the pointer" is a gesture the app
 * only recognizes as two moving fingers.
 */
internal object PinchGesturePolicy {
    const val ACTION_DOWN = WindowPointerRouting.ACTION_DOWN
    const val ACTION_UP = WindowPointerRouting.ACTION_UP
    const val ACTION_MOVE = WindowPointerRouting.ACTION_MOVE
    const val ACTION_POINTER_DOWN = WindowPointerRouting.ACTION_POINTER_DOWN
    const val ACTION_POINTER_UP = WindowPointerRouting.ACTION_POINTER_UP
    const val ACTION_POINTER_INDEX_SHIFT = WindowPointerRouting.ACTION_POINTER_INDEX_SHIFT
    const val TOOL_TYPE_FINGER = 1

    /** Max distance change per notch; larger jumps read as a flick/rotation and abort the pinch. */
    const val STEP_RATIO = 1.055f

    /** Second pointer index inside the two-finger gesture. */
    const val SECOND_POINTER_INDEX = 1

    const val MIN_SPACING_PX = 24f
    const val MAX_SPACING_PX = 900f
    const val BASE_SPACING_PX = 160f

    /** A wheel gesture has no "up" event, so the synthesized fingers are lifted after this idle gap. */
    const val IDLE_FINISH_MS = 280L
}

/**
 * Pure planner for the stepped pinch frames: distance changes monotonically by at most
 * [PinchGesturePolicy.STEP_RATIO] per notch, the two-finger axis never rotates, and the whole
 * gesture shares one `downTime` (a fresh `downTime` per frame turns every step into a new gesture,
 * which kills the app's pinch detector).
 *
 * <p>`ACTION_DOWN`/`ACTION_UP` carry a single pointer on purpose — carrying two makes the platform
 * compress the event into one pointer, after which the app can never pinch.
 */
internal class PinchGestureSynthesizer(
    private val baseSpacingPx: Float = PinchGesturePolicy.BASE_SPACING_PX,
    private val stepRatio: Float = PinchGesturePolicy.STEP_RATIO,
) {
    /** One `MotionEvent` to inject: positions are already in display pixels. */
    data class Frame(
        val action: Int,
        val downTime: Long,
        val eventTime: Long,
        val pointerIds: IntArray,
        val xs: FloatArray,
        val ys: FloatArray,
        val pressures: FloatArray,
    )

    var active: Boolean = false
        private set
    var currentSpacingPx: Float = 0f
        private set

    private var downTime = 0L
    private var centerX = 0f
    private var centerY = 0f
    private var contentW = 0f
    private var contentH = 0f
    private var horizontal = true
    private var maxSpacing = PinchGesturePolicy.MIN_SPACING_PX
    private var spacing = 0f
    private var direction = 0
    private var lastStepMs = 0L

    /**
     * Feeds one wheel detent: `notches > 0` spreads the fingers (zoom in), `notches < 0` closes
     * them (zoom out). Returns the frames that must be injected, in order.
     */
    fun step(
        notches: Int,
        centerX: Float,
        centerY: Float,
        widthPx: Float,
        heightPx: Float,
        nowMs: Long,
    ): List<Frame> {
        if (notches == 0 || widthPx <= 0f || heightPx <= 0f) return emptyList()
        if (!centerX.isFinite() || !centerY.isFinite()) return emptyList()
        val dir = if (notches > 0) 1 else -1
        val frames = ArrayList<Frame>(4)
        // A reversed notch, or a notch arriving after the fingers were already lifted, starts a new
        // gesture so the distance inside one gesture never moves backwards.
        if (active && (dir != direction || nowMs - lastStepMs > PinchGesturePolicy.IDLE_FINISH_MS)) {
            frames += finishFrames(nowMs)
        }
        if (!active) {
            begin(centerX, centerY, widthPx, heightPx, nowMs)
            frames += onePointer(PinchGesturePolicy.ACTION_DOWN, nowMs, 0, 1f)
            frames += twoPointers(
                PinchGesturePolicy.ACTION_POINTER_DOWN or
                    (PinchGesturePolicy.SECOND_POINTER_INDEX shl PinchGesturePolicy.ACTION_POINTER_INDEX_SHIFT),
                nowMs,
            )
        }
        direction = dir
        lastStepMs = nowMs
        val next = (spacing * (if (dir > 0) stepRatio else 1f / stepRatio))
            .coerceIn(PinchGesturePolicy.MIN_SPACING_PX, maxSpacing)
        if (next != spacing) {
            spacing = next
            currentSpacingPx = spacing
            frames += twoPointers(PinchGesturePolicy.ACTION_MOVE, nowMs)
        }
        return frames
    }

    /** Lifts the synthesized fingers. Safe to call when no gesture is active. */
    fun finish(nowMs: Long): List<Frame> = if (active) finishFrames(nowMs) else emptyList()

    private fun begin(cx: Float, cy: Float, widthPx: Float, heightPx: Float, nowMs: Long) {
        downTime = nowMs
        contentW = widthPx
        contentH = heightPx
        centerX = cx.coerceIn(0f, widthPx)
        centerY = cy.coerceIn(0f, heightPx)
        // Spread along whichever axis has the most room around the pointer so a finger is never
        // clamped against an edge (a clamped finger reports a frozen distance and no pinch).
        val roomX = 2f * minOf(centerX, widthPx - centerX)
        val roomY = 2f * minOf(centerY, heightPx - centerY)
        horizontal = roomX >= roomY
        maxSpacing = minOf(
            PinchGesturePolicy.MAX_SPACING_PX,
            maxOf(PinchGesturePolicy.MIN_SPACING_PX, if (horizontal) roomX else roomY),
        )
        spacing = baseSpacingPx.coerceIn(PinchGesturePolicy.MIN_SPACING_PX, maxSpacing)
        active = true
        direction = 0
        lastStepMs = nowMs
        currentSpacingPx = spacing
    }

    private fun finishFrames(nowMs: Long): List<Frame> {
        val pointerUp = twoPointers(
            PinchGesturePolicy.ACTION_POINTER_UP or
                (PinchGesturePolicy.SECOND_POINTER_INDEX shl PinchGesturePolicy.ACTION_POINTER_INDEX_SHIFT),
            nowMs,
        ).let { it.copy(pressures = floatArrayOf(1f, 0f)) }
        val up = onePointer(PinchGesturePolicy.ACTION_UP, nowMs, 0, 0f)
        active = false
        direction = 0
        return listOf(pointerUp, up)
    }

    private fun twoPointers(action: Int, nowMs: Long): Frame {
        val first = pointerPosition(0)
        val second = pointerPosition(1)
        return Frame(
            action = action,
            downTime = downTime,
            eventTime = nowMs,
            pointerIds = intArrayOf(0, 1),
            xs = floatArrayOf(first[0], second[0]),
            ys = floatArrayOf(first[1], second[1]),
            pressures = floatArrayOf(1f, 1f),
        )
    }

    private fun onePointer(action: Int, nowMs: Long, index: Int, pressure: Float): Frame {
        val pos = pointerPosition(index)
        return Frame(
            action = action,
            downTime = downTime,
            eventTime = nowMs,
            pointerIds = intArrayOf(index),
            xs = floatArrayOf(pos[0]),
            ys = floatArrayOf(pos[1]),
            pressures = floatArrayOf(pressure),
        )
    }

    private fun pointerPosition(index: Int): FloatArray {
        val offset = if (index == 0) -spacing / 2f else spacing / 2f
        return if (horizontal) {
            floatArrayOf((centerX + offset).coerceIn(0f, contentW), centerY.coerceIn(0f, contentH))
        } else {
            floatArrayOf(centerX.coerceIn(0f, contentW), (centerY + offset).coerceIn(0f, contentH))
        }
    }
}

/**
 * Per-window Ctrl+wheel pinch dispatcher. Runs on the main thread next to
 * [WindowSmoothScrollDispatcher] and injects through the same one-way window motion channel.
 */
internal object WindowPinchDispatcher {
    private class Session(val windowId: Int) {
        val synthesizer = PinchGestureSynthesizer()
        var finishRunnable: Runnable? = null
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val sessions = ConcurrentHashMap<Int, Session>()

    /**
     * Translates one wheel detent inside [windowId] into pinch frames around
     * `(mappedX, mappedY)` in display coordinates.
     */
    fun onWheel(
        windowId: Int,
        mappedX: Float,
        mappedY: Float,
        contentWidthPx: Float,
        contentHeightPx: Float,
        notches: Int,
    ) {
        if (notches == 0) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { onWheel(windowId, mappedX, mappedY, contentWidthPx, contentHeightPx, notches) }
            return
        }
        val session = sessions.computeIfAbsent(windowId) { Session(it) }
        val frames = session.synthesizer.step(
            notches = notches,
            centerX = mappedX,
            centerY = mappedY,
            widthPx = contentWidthPx,
            heightPx = contentHeightPx,
            nowMs = SystemClock.uptimeMillis(),
        )
        frames.forEach { inject(windowId, it) }
        scheduleIdleFinish(session)
    }

    /** Lifts any synthesized finger still held for [windowId] (window closed, gesture stolen...). */
    fun cancelWindow(windowId: Int) {
        val session = sessions[windowId] ?: return
        session.finishRunnable?.let { mainHandler.removeCallbacks(it) }
        session.finishRunnable = null
        session.synthesizer.finish(SystemClock.uptimeMillis()).forEach { inject(windowId, it) }
    }

    private fun scheduleIdleFinish(session: Session) {
        session.finishRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            session.finishRunnable = null
            session.synthesizer.finish(SystemClock.uptimeMillis()).forEach { inject(session.windowId, it) }
        }
        session.finishRunnable = runnable
        mainHandler.postDelayed(runnable, PinchGesturePolicy.IDLE_FINISH_MS)
    }

    private fun inject(windowId: Int, frame: PinchGestureSynthesizer.Frame) {
        val count = frame.pointerIds.size
        BridgeClient.injectWindowMotionOneway(
            windowId = windowId,
            action = frame.action,
            downTime = frame.downTime,
            eventTime = frame.eventTime,
            source = InputDevice.SOURCE_TOUCHSCREEN,
            buttonState = 0,
            actionButton = 0,
            hScroll = 0f,
            vScroll = 0f,
            pointerIds = frame.pointerIds,
            toolTypes = IntArray(count) { PinchGesturePolicy.TOOL_TYPE_FINGER },
            xs = frame.xs,
            ys = frame.ys,
            pressures = frame.pressures,
        )
    }
}
