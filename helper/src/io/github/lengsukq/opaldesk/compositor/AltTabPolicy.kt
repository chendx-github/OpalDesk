package io.github.lengsukq.opaldesk.compositor

import android.view.KeyEvent

/** Throttle for "hold Tab and keep switching": the OS repeat rate is far faster than a human scan. */
const val ALT_TAB_REPEAT_STEP_MS = 110L

/**
 * What the host dispatcher should do with one key event while the Alt+Tab gesture is being decided.
 *
 * [PassThrough] is the only outcome that lets the event keep its normal path (guest forwarding,
 * Spotlight, other catalogue chords). Every other outcome owns the key for the switcher.
 */
sealed interface AltTabDecision {
    /** First Tab press: open the switcher with this selection index. */
    data class Opened(val selectedIndex: Int) : AltTabDecision

    /** A repeated Tab press moved the highlight inside the MRU row. */
    data class Moved(val selectedIndex: Int) : AltTabDecision

    /** Alt was released: focus [selectedIndex] and close. */
    data class Committed(val selectedIndex: Int) : AltTabDecision

    /** Esc closed the switcher without changing focus. */
    data object Cancelled : AltTabDecision

    /** The switcher is open and this key is swallowed (never forwarded to the guest). */
    data object Consumed : AltTabDecision

    /** Not an Alt+Tab gesture; the event keeps its normal meaning. */
    data object PassThrough : AltTabDecision
}

/**
 * Pure JVM-testable Windows-style Alt+Tab gesture.
 *
 * | sequence                                        | decision                    |
 * |-------------------------------------------------|-----------------------------|
 * | Alt down (no Tab yet)                            | `PassThrough` (normal Alt)  |
 * | Alt held, first Tab down                         | `Opened` (second MRU item)  |
 * | Alt+Ctrl/Shift held, first Tab down              | `Opened` (oldest item)      |
 * | Alt held, later Tab downs                        | `Moved` (wraps both ways)   |
 * | Alt+Ctrl+Tab / Alt+Shift+Tab                     | `Moved` backward            |
 * | Alt up while open                                | `Committed`                 |
 * | Esc down while open                              | `Cancelled`                 |
 * | any other key while open                         | `Consumed`                  |
 * | Tab while Alt is not held / feature disabled     | `PassThrough`               |
 *
 * Windows highlights the *previous* window on the first Tab, while the current window stays first
 * in the row, hence [initialSelection] returns `1`. [stepSelection] wraps modulo the live window
 * count so opening or closing a window while the keys are held cannot leave an invalid index.
 */
class AltTabPolicy(
    private val repeatStepMs: Long = ALT_TAB_REPEAT_STEP_MS,
) {
    var isOpen: Boolean = false
        private set
    var selectedIndex: Int = 0
        private set

    /** True from an Alt key-down until its release; the Tab edge needs this on quirky keyboards. */
    var isAltHeld: Boolean = false
        private set

    private var lastStepAtMs = 0L

    fun reset() {
        isOpen = false
        selectedIndex = 0
        isAltHeld = false
        lastStepAtMs = 0L
    }

    /**
     * Feeds one dispatcher key event.
     *
     * @param windowCount visible, de-duplicated windows in MRU order. Fewer than two windows cannot
     *        form a switcher (Alt+Tab keeps the legacy no-op cycle and is not hijacked).
     * @param enabled the global-shortcut master switch plus the `WINDOW_SWITCHER` toggle.
     */
    fun onKey(
        keyCode: Int,
        action: Int,
        metaState: Int,
        repeatCount: Int,
        windowCount: Int,
        nowMs: Long,
        enabled: Boolean,
    ): AltTabDecision {
        if (!enabled) {
            // Changing the setting while a key is held must not leave an orphan overlay behind,
            // and a disabled shortcut must fall through to the guest unchanged.
            if (isOpen) {
                reset()
                return AltTabDecision.Cancelled
            }
            isAltHeld = false
            return AltTabDecision.PassThrough
        }
        if (isOpen && windowCount <= 0) {
            reset()
            return AltTabDecision.Cancelled
        }
        val altKey = isAltKey(keyCode)
        if (altKey) {
            if (action == KeyEvent.ACTION_DOWN) {
                isAltHeld = true
                return if (isOpen) AltTabDecision.Consumed else AltTabDecision.PassThrough
            }
            if (action == KeyEvent.ACTION_UP) {
                isAltHeld = false
                return if (isOpen) {
                    val index = selectedIndex.coerceIn(0, (windowCount - 1).coerceAtLeast(0))
                    reset()
                    AltTabDecision.Committed(index)
                } else {
                    AltTabDecision.PassThrough
                }
            }
            return if (isOpen) AltTabDecision.Consumed else AltTabDecision.PassThrough
        }
        if (isOpen) {
            if (action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_ESCAPE) {
                reset()
                return AltTabDecision.Cancelled
            }
            if (action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_TAB) {
                if (repeatCount > 0 && nowMs - lastStepAtMs < repeatStepMs) {
                    return AltTabDecision.Consumed
                }
                val next = stepSelection(selectedIndex, windowCount, isBackward(metaState))
                selectedIndex = next
                lastStepAtMs = nowMs
                return AltTabDecision.Moved(next)
            }
            // Modifier releases and every unrelated key stay on the host while the row is visible.
            return AltTabDecision.Consumed
        }
        if (action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_TAB &&
            (isAltHeld || isAltDown(metaState)) && windowCount >= 2
        ) {
            isOpen = true
            // Shift/Ctrl on the first press opens the row at the other end, like Windows.
            selectedIndex = if (isBackward(metaState)) {
                stepSelection(0, windowCount, backward = true)
            } else {
                initialSelection(windowCount)
            }
            lastStepAtMs = nowMs
            return AltTabDecision.Opened(selectedIndex)
        }
        return AltTabDecision.PassThrough
    }

    companion object {
        const val ALT_MASK = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_RIGHT_ON

        private const val BACKWARD_MASK = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
            KeyEvent.META_CTRL_RIGHT_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or
            KeyEvent.META_SHIFT_RIGHT_ON

        fun isAltKey(keyCode: Int): Boolean =
            keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT

        fun isAltDown(metaState: Int): Boolean = (metaState and ALT_MASK) != 0

        /** Ctrl+Tab and Shift+Tab both walk the MRU row backwards, like Windows' Shift+Tab. */
        fun isBackward(metaState: Int): Boolean = (metaState and BACKWARD_MASK) != 0

        fun initialSelection(windowCount: Int): Int = if (windowCount <= 1) 0 else 1

        fun stepSelection(index: Int, windowCount: Int, backward: Boolean): Int {
            if (windowCount <= 1) return 0
            val from = index.coerceIn(0, windowCount - 1)
            val delta = if (backward) -1 else 1
            return (from + delta + windowCount) % windowCount
        }
    }
}
