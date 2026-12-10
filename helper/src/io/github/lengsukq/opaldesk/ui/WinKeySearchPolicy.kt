package io.github.lengsukq.opaldesk.ui

import android.view.KeyEvent

/**
 * How long a Win (Meta) press may last and still count as a tap. Holding the key is a different
 * gesture everywhere else too (Super hold, IME switching), so it must stay silent.
 */
const val WIN_KEY_TAP_WINDOW_MS = 500L

/**
 * Two physical clocks can see one tap: the host dispatcher while an OpalDesk surface holds key focus
 * and the daemon evdev side-channel, which stays armed whenever a helper is connected. Toggling twice
 * would open and immediately close the search, so the first request inside this window wins.
 */
const val WIN_KEY_TOGGLE_DEDUPE_MS = 350L

/** Which Win key was seen, for the `win=left|right` log anchor. */
enum class WinKeySide(val anchor: String) {
    LEFT("left"),
    RIGHT("right"),
    ;

    companion object {
        fun of(keyCode: Int): WinKeySide? = when (keyCode) {
            KeyEvent.KEYCODE_META_LEFT -> LEFT
            KeyEvent.KEYCODE_META_RIGHT -> RIGHT
            else -> null
        }
    }
}

/** Why one Win press deliberately did not toggle the search (`reason=` log anchor). */
enum class WinKeyTapIgnore(val anchor: String) {
    /** Another key joined the press: Win+L / Win+E / Win+Q keep their system meaning. */
    CHORD("chord"),

    /** Held longer than [WIN_KEY_TAP_WINDOW_MS]. */
    LONG_PRESS("longpress"),

    /** The kernel/Android repeated the key, so this was a hold. */
    REPEAT("repeat"),

    /** The master switch or the [WorkstationShortcutId.WIN_KEY_SEARCH] toggle is off. */
    DISABLED("disabled"),
}

/** The only two things the host dispatcher does with one Win press. */
sealed interface WinKeyTapOutcome {
    val winKey: WinKeySide

    /** A bare tap completed: toggle the software search now (open when closed, close when open). */
    data class Toggle(override val winKey: WinKeySide) : WinKeyTapOutcome

    /** The press was seen but is not a tap; nothing happens and the key keeps its normal path. */
    data class Ignored(
        override val winKey: WinKeySide,
        val reason: WinKeyTapIgnore,
    ) : WinKeyTapOutcome
}

/**
 * Pure JVM-testable rule behind "press Win to look up software", the Windows-style single-key
 * shortcut.
 *
 * The gesture, not the key, is the shortcut: a **tap** is `down` then `up` on the same Meta key with
 * no other key in between, inside [WIN_KEY_TAP_WINDOW_MS]. Everything else is silent on purpose —
 * at most one [WinKeyTapOutcome] per press, so the caller logs one line per press:
 *
 * | sequence                                   | outcome                        |
 * |--------------------------------------------|--------------------------------|
 * | `Win` down, `Win` up (≤ window)             | `Toggle`                       |
 * | `Win` down, `L` down/up, `Win` up           | `Ignored(chord)`               |
 * | `Win` down, `L` down, `Win` up, `L` up      | `Ignored(chord)`               |
 * | `Win` down, `Win` up (> window)             | `Ignored(longpress)`           |
 * | `Win` down, `Win` down(repeat), `Win` up     | `Ignored(repeat)`              |
 * | `Ctrl` down, `Win` down/up, `Ctrl` up       | `Ignored(chord)`               |
 * | `Win` up without a `Win` down               | `null` (nothing to decide)     |
 * | any non-Meta key                            | `null` (cancels an armed press)|
 * | a real tap while disabled                   | `Ignored(disabled)`            |
 *
 * `down` itself never returns an outcome: the decision needs the release. The machine is fed every
 * key event the dispatcher sees (see `WorkstationKeyDispatcher.handleGlobalShortcut`), so a guest
 * app's own key handling cannot leave a Win press armed.
 *
 * Precedence with the other key layers, highest first: the region-screenshot marquee (owns the
 * keyboard while selecting) → explicit `inputBindings` rules → the catalog chords → this Win tap.
 * A rule bound to the bare Meta key therefore wins and the press degrades to a chord.
 */
class WinKeySearchPolicy(
    private val tapWindowMs: Long = WIN_KEY_TAP_WINDOW_MS,
) {
    private var armedSide: WinKeySide? = null
    private var armedAtMs = 0L
    private var armedEnabled = false
    private var invalidReason: WinKeyTapIgnore? = null

    /**
     * Feeds one key event.
     *
     * @param otherModifiersHeld another modifier (Ctrl/Alt/Shift/Sym/Function) was already down, so
     *        this press belongs to a chord rather than to the start menu.
     * @param enabled the master switch plus [WorkstationShortcutId.WIN_KEY_SEARCH]. Sampling it on
     *        both edges keeps the state machine fed while the feature is off, so switching it back on
     *        can never release a press that started while it was off.
     */
    fun onKey(
        keyCode: Int,
        action: Int,
        repeatCount: Int,
        otherModifiersHeld: Boolean,
        nowMs: Long,
        enabled: Boolean,
    ): WinKeyTapOutcome? {
        val side = WinKeySide.of(keyCode)
        if (side == null) {
            // Any other key inside the press turns it into a chord (Win+letter) …
            if (armedSide != null) invalidReason = invalidReason ?: WinKeyTapIgnore.CHORD
            return null
        }
        if (action == KeyEvent.ACTION_UP) return release(side, nowMs, enabled)
        // ACTION_MULTIPLE and anything else carry no press edge and must not disturb an armed press.
        if (action != KeyEvent.ACTION_DOWN) return null
        if (repeatCount > 0) {
            if (armedSide != null) invalidReason = invalidReason ?: WinKeyTapIgnore.REPEAT
            return null
        }
        if (armedSide != null) {
            // A second Meta key pressed inside one press is a chord, not a second tap.
            invalidReason = WinKeyTapIgnore.CHORD
            return null
        }
        armedSide = side
        armedAtMs = nowMs
        armedEnabled = enabled
        invalidReason = if (otherModifiersHeld) WinKeyTapIgnore.CHORD else null
        return null
    }

    /** Drops an armed press, e.g. because a custom `inputBindings` rule consumed this key. */
    fun cancelPending() {
        armedSide = null
        invalidReason = null
    }

    private fun release(side: WinKeySide, nowMs: Long, enabled: Boolean): WinKeyTapOutcome? {
        if (armedSide == null) return null
        val pendingReason = invalidReason
        val gesture = if (pendingReason != null) {
            pendingReason
        } else if (nowMs - armedAtMs > tapWindowMs) {
            WinKeyTapIgnore.LONG_PRESS
        } else {
            null
        }
        armedSide = null
        invalidReason = null
        return when {
            gesture != null -> WinKeyTapOutcome.Ignored(side, gesture)
            // Both the press and the release must see the switch on: toggling the setting while a
            // key is held must never turn the release into a search.
            armedEnabled && enabled -> WinKeyTapOutcome.Toggle(side)
            else -> WinKeyTapOutcome.Ignored(side, WinKeyTapIgnore.DISABLED)
        }
    }

    companion object {
        /**
         * True when the event carries a modifier other than Meta itself. Lock flags (Caps/Num) are
         * deliberately ignored: they are toggles, not held modifiers.
         */
        fun hasOtherModifierPressed(metaState: Int): Boolean {
            val otherModifiers = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or
                KeyEvent.META_SHIFT_ON or KeyEvent.META_SYM_ON or KeyEvent.META_FUNCTION_ON
            return (metaState and otherModifiers) != 0
        }
    }
}

/**
 * Accepts one Win-key toggle per physical tap even though the host dispatcher and the daemon evdev
 * side-channel can both report it. Callers run on the main thread (the daemon path posts there), so
 * the caller's `lastToggleMs` needs no synchronization.
 */
object WinKeyTapDeduper {
    fun shouldToggle(lastToggleMs: Long, nowMs: Long): Boolean =
        lastToggleMs == 0L || nowMs < lastToggleMs || nowMs - lastToggleMs >= WIN_KEY_TOGGLE_DEDUPE_MS
}
