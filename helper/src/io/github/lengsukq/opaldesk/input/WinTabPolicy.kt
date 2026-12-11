package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.HOTKEY_NAME_ALT_TAB
import io.github.lengsukq.opaldesk.HOTKEY_NAME_SWITCHER_CHORD
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_GRAVE
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_TAB
import io.github.lengsukq.opaldesk.prefs.AppPrefs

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
 * | recorded | [HOTKEY_NAME_SWITCHER_CHORD] | depends on the chord |
 *
 * The fourth row is the chord the user recorded in the settings page
 * ([io.github.lengsukq.opaldesk.input.SwitcherChord]). It is *added* to the set, never a replacement:
 * the three aliases above keep working, and the shipped default recording (`Win`+grave) is literally
 * the same chord as the first row, so an untouched installation behaves exactly as it did before the
 * recording existed.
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
     * Host channel: is this event edge the chord-key half of a held modifier?
     *
     * Chord keys are `Tab` and grave (`` ` ``) under `Win`, plus the main key of the recorded chord
     * with exactly its recorded modifiers ([chord]). `Alt`+`Tab` is not part of this set because the
     * host channel already owns it through `AltTabPolicy`'s own `Alt` latch.
     *
     * `ACTION_DOWN` opens or steps the row; `ACTION_UP` belongs to the same gesture and is consumed
     * with it, so the chord key can never be injected into the guest as a plain key.
     *
     * [chord] defaults to the user's recording (read through [AppPrefs], which answers
     * [SwitcherChord.DEFAULT] when nothing is stored), so both call sites keep asking one predicate.
     */
    fun isSwitcherChord(
        metaState: Int,
        keyCode: Int,
        action: Int,
        chord: SwitcherChord = AppPrefs.getSwitcherChord(null),
    ): Boolean {
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        if ((metaState and WIN_MASK) != 0 && (keyCode == KeyEvent.KEYCODE_TAB || keyCode == KeyEvent.KEYCODE_GRAVE)) {
            return true
        }
        if (!chord.isRunnable) return false
        // The recorded chord is an evdev code and the host channel speaks Android key codes, so the
        // one conversion in [SwitcherChordKeys] is asked here as well; an unrecorded key answers 0.
        return keyCode == SwitcherChordKeys.androidKeyCodeFor(chord.evdevKeyCode) &&
            SwitcherChordMods.of(metaState) == chord.modsMask
    }

    /**
     * Host channel: the modifier release that ends the gesture.
     *
     * The row is committed on the modifier release (`AltTabPolicy`'s `Committed`), and the daemon
     * channel has no release to offer, so the host has to recognise it itself. `Win` is the modifier
     * of the built-in chords; a recorded chord commits on *its own* modifiers instead (a `Ctrl+X`
     * recording must close on the `Ctrl` release, not wait for a `Win` that is not part of the
     * gesture).
     */
    fun isWinModifierRelease(
        keyCode: Int,
        action: Int,
        chord: SwitcherChord = AppPrefs.getSwitcherChord(null),
    ): Boolean {
        if (action != KeyEvent.ACTION_UP) return false
        if (keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT) return true
        if (!chord.isRunnable || (chord.modsMask and SwitcherChordMods.META) != 0) return false
        if ((chord.modsMask and SwitcherChordMods.ALT) != 0 &&
            (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT)
        ) {
            return true
        }
        if ((chord.modsMask and SwitcherChordMods.CTRL) != 0 &&
            (keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT)
        ) {
            return true
        }
        return (chord.modsMask and SwitcherChordMods.SHIFT) != 0 &&
            (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT)
    }

    /**
     * evdev channel: the daemon pushes one of these names when its own state machine saw a
     * modifier-then-chord-key on the physical device — [HOTKEY_NAME_WIN_GRAVE] for the chord with no
     * system conflict, [HOTKEY_NAME_WIN_TAB] / [HOTKEY_NAME_ALT_TAB] for the aliases, and
     * [HOTKEY_NAME_SWITCHER_CHORD] for the chord the user recorded.
     */
    fun isSwitcherHotkey(name: String?): Boolean =
        when (name?.trim()) {
            HOTKEY_NAME_WIN_GRAVE,
            HOTKEY_NAME_WIN_TAB,
            HOTKEY_NAME_ALT_TAB,
            HOTKEY_NAME_SWITCHER_CHORD,
            -> true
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
