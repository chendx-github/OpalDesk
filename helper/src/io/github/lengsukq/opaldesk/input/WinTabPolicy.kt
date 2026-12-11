package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.HOTKEY_NAME_ALT_TAB
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_GRAVE
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_TAB

/**
 * The one definition of the window-switcher chord set.
 *
 * Why a set: `PhoneWindowManager` answers `Alt+Tab` **and** (measured on the emulator with injected
 * kernel events) `Win+Tab` itself — both become an `APP_SWITCH`, the system Recents opens over our
 * window and the host `dispatchKeyEvent` never sees the `Tab`. `Win`+grave (`` ` ``) has no system
 * binding at all, so it is the chord that owns the switcher exclusively:
 *
 * | chord | daemon name | system Recents? |
 * |---|---|---|
 * | `Win` + grave | [HOTKEY_NAME_WIN_GRAVE] | no |
 * | `Win` + `Tab` | [HOTKEY_NAME_WIN_TAB] | yes (alias, user's first ask) |
 * | `Alt` + `Tab` | [HOTKEY_NAME_ALT_TAB] | yes (alias, habit) |
 *
 * Two channels deliver them, and both ask this object so they can never disagree:
 * - the **host** channel, where a surface of ours owns focus and the real `KeyEvent` stream arrives
 *   (`isSwitcherChord` / `isWinModifierRelease`) — `Win+Tab` and `Win`+grave both work here because
 *   neither reaches the guest first;
 * - the **evdev** channel, where a guest window owns focus and the only witness is the daemon's
 *   focus-independent `/dev/input` reader pushing one of the names above
 *   ([isSwitcherHotkey]).
 *
 * All three end in the same `AltTabSwitcherController` entry, and one open timestamp is shared by
 * all three ([shouldOpen]) so a second chord inside the dedupe window cannot open the row twice.
 */
object WinTabPolicy {
    /** `META_META_ON` plus the handed bits the platform sets while `Win` is physically held. */
    const val WIN_MASK = KeyEvent.META_META_ON or
        KeyEvent.META_META_LEFT_ON or KeyEvent.META_META_RIGHT_ON

    /**
     * Both channels can witness one physical press (an OpalDesk surface has focus *and* the daemon
     * reads the same device). A second open report inside this window is the same press, so the row
     * must neither re-open nor step twice.
     */
    const val OPEN_DEDUPE_MS = 400L

    /**
     * Host channel: is this event edge the chord-key half of a held `Win`?
     *
     * Chord keys are `Tab` and grave (`` ` ``); `Alt`+`Tab` is not part of this set because the host
     * channel already owns it through `AltTabPolicy`'s own `Alt` latch.
     *
     * `ACTION_DOWN` opens or steps the row; `ACTION_UP` belongs to the same gesture and is consumed
     * with it, so the chord key can never be injected into the guest as a plain key.
     */
    fun isSwitcherChord(metaState: Int, keyCode: Int, action: Int): Boolean =
        (keyCode == KeyEvent.KEYCODE_TAB || keyCode == KeyEvent.KEYCODE_GRAVE) &&
            (metaState and WIN_MASK) != 0 &&
            (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP)

    /**
     * Host channel: the `Win` key going up ends the gesture.
     *
     * The row is committed on the modifier release (`AltTabPolicy`'s `Committed`), and the daemon
     * channel has no release to offer, so the host has to recognise the `Win` release itself.
     */
    fun isWinModifierRelease(keyCode: Int, action: Int): Boolean =
        action == KeyEvent.ACTION_UP &&
            (keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT)

    /**
     * evdev channel: the daemon pushes one of these names when its own state machine saw a
     * modifier-then-chord-key on the physical device — [HOTKEY_NAME_WIN_GRAVE] for the chord with no
     * system conflict, [HOTKEY_NAME_WIN_TAB] / [HOTKEY_NAME_ALT_TAB] for the aliases.
     */
    fun isSwitcherHotkey(name: String?): Boolean =
        when (name?.trim()) {
            HOTKEY_NAME_WIN_GRAVE, HOTKEY_NAME_WIN_TAB, HOTKEY_NAME_ALT_TAB -> true
            else -> false
        }

    /**
     * @return true when this report may open the row. The timestamp is shared by every chord, so this
     *         also answers "not twice for one press, and not a second chord inside the window". A
     *         second report of one physical press (the other channel, or a duplicated delivery)
     *         returns false; so does a clock that went backwards.
     */
    fun shouldOpen(lastOpenAtMs: Long, nowMs: Long): Boolean =
        lastOpenAtMs == 0L || nowMs < lastOpenAtMs || nowMs - lastOpenAtMs >= OPEN_DEDUPE_MS
}
