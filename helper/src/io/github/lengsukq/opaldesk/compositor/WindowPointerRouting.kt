package io.github.lengsukq.opaldesk.compositor

/**
 * Host-side pointer routing rules shared by every window surface.
 *
 * <p>Where the per-pointer ownership table already lives: Compose hit-tests each pointer
 * independently, so a finger landing on window A is delivered only to A's `TextureView` while a
 * finger landing on window B is delivered only to B's, and the daemon keeps one injected gesture
 * per `displayId` (`PerDisplayInputRouter.activeMotions`). Two windows therefore zoom
 * concurrently without any host-side id bookkeeping, and an `ACTION_POINTER_DOWN` on one window
 * never reshuffles the other window's pointers.
 *
 * <p>What is left for this policy is the shape of the injected frame itself:
 * <ul>
 *   <li>Android compresses a multi-pointer `ACTION_DOWN`/`ACTION_UP` into a single pointer, so an
 *       event carrying more pointers than its action allows must be split into
 *       `DOWN` → `POINTER_DOWN(i)` … and `POINTER_UP(i)` … → `UP` before injection. Otherwise two
 *       fingers landing in the same frame look like one finger to the app and pinch never starts.</li>
 *   <li>`ACTION_POINTER_DOWN`/`ACTION_POINTER_UP` must carry the index of the pointer that
 *       changed in the action's high bits, and that index must exist in the forwarded pointer
 *       array. A stale/out-of-range index is silently dropped by the platform, which surfaces as
 *       "two fingers move but the app never pinches".</li>
 *   <li>Pointer ids are forwarded verbatim from the host event, so they stay stable for the whole
 *       gesture and the app can keep tracking each finger by id.</li>
 * </ul>
 */
internal object WindowPointerRouting {
    const val ACTION_MASK = 0xff
    const val ACTION_POINTER_INDEX_SHIFT = 8
    const val ACTION_DOWN = 0
    const val ACTION_UP = 1
    const val ACTION_MOVE = 2
    const val ACTION_CANCEL = 3
    const val ACTION_POINTER_DOWN = 5
    const val ACTION_POINTER_UP = 6
    const val ACTION_SCROLL = 8
    const val MAX_POINTERS = 10

    /**
     * One injected `MotionEvent`: [action] with index bits already resolved, plus the indices of
     * the host event's pointer slots that the frame must carry.
     */
    data class InjectionFrame(val action: Int, val activeIndices: List<Int>)

    fun maskAction(action: Int): Int = action and ACTION_MASK

    fun actionIndex(action: Int): Int = (action shr ACTION_POINTER_INDEX_SHIFT) and 0xff

    fun withActionIndex(maskedAction: Int, index: Int): Int =
        maskedAction or (index shl ACTION_POINTER_INDEX_SHIFT)

    /**
     * Splits one host `MotionEvent` into the frames that must be injected for it.
     *
     * <p>Single-pointer events come back as a single unchanged frame, so the common tap / drag /
     * scroll path keeps its current one-event-per-event behavior; only structurally invalid
     * multi-pointer `DOWN`/`UP` events gain extra frames.
     */
    fun resolveInjectionFrames(action: Int, pointerCount: Int): List<InjectionFrame> {
        if (pointerCount <= 0) return emptyList()
        val count = pointerCount.coerceAtMost(MAX_POINTERS)
        val all = (0 until count).toList()
        return when (val masked = maskAction(action)) {
            ACTION_DOWN -> if (count == 1) {
                listOf(InjectionFrame(ACTION_DOWN, all))
            } else {
                buildList {
                    add(InjectionFrame(ACTION_DOWN, listOf(0)))
                    for (i in 1 until count) {
                        add(InjectionFrame(withActionIndex(ACTION_POINTER_DOWN, i), (0..i).toList()))
                    }
                }
            }
            ACTION_POINTER_DOWN -> if (count == 1) {
                listOf(InjectionFrame(ACTION_DOWN, all))
            } else {
                listOf(
                    InjectionFrame(
                        withActionIndex(ACTION_POINTER_DOWN, actionIndex(action).coerceIn(1, count - 1)),
                        all,
                    ),
                )
            }
            ACTION_POINTER_UP -> if (count == 1) {
                listOf(InjectionFrame(ACTION_UP, all))
            } else {
                listOf(
                    InjectionFrame(
                        withActionIndex(ACTION_POINTER_UP, actionIndex(action).coerceIn(1, count - 1)),
                        all,
                    ),
                )
            }
            ACTION_UP -> if (count == 1) {
                listOf(InjectionFrame(ACTION_UP, all))
            } else {
                buildList {
                    for (i in count - 1 downTo 1) {
                        add(InjectionFrame(withActionIndex(ACTION_POINTER_UP, i), (0..i).toList()))
                    }
                    add(InjectionFrame(ACTION_UP, listOf(0)))
                }
            }
            ACTION_CANCEL -> listOf(InjectionFrame(ACTION_CANCEL, all))
            else -> listOf(InjectionFrame(masked, all))
        }
    }
}

/**
 * Rate limiter for the diagnostics that explain why a pointer never reached an app (second finger
 * on the title bar, letterbox band, hibernated window, or a window covered by a higher-Z one).
 * Without it a "double-tap zoom only sometimes works" report has nothing to correlate against.
 */
internal class PointerDropLogger(private val minIntervalMs: Long = 1000L) {
    private var lastLogMs = 0L

    fun shouldLog(nowMs: Long): Boolean {
        if (lastLogMs != 0L && nowMs >= lastLogMs && nowMs - lastLogMs < minIntervalMs) return false
        lastLogMs = nowMs
        return true
    }
}
