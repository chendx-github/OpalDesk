package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.HOTKEY_NAME_ALT_TAB
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_TAB

/**
 * The one definition of the `Win`(`Meta`) + `Tab` window-switcher gesture.
 *
 * `Alt+Tab` cannot be used as the primary binding on Android: `PhoneWindowManager` turns it into an
 * `APP_SWITCH` before any app sees the `Tab`, so the Activity only ever receives the `Alt` press.
 * `Win+Tab` has no system binding, which leaves two working channels that this object describes:
 *
 * - the **host** channel, where a surface of ours owns focus and the real `KeyEvent` stream arrives
 *   (`isWinTab` / `isWinModifierRelease`);
 * - the **evdev** channel, where a guest window owns focus and the only witness is the daemon's
 *   focus-independent `/dev/input` reader pushing [HOTKEY_NAME_WIN_TAB].
 *
 * Both channels ask this object and then call the same switcher entry, so a key that one channel
 * classifies as `Win+Tab` can never be classified differently by the other. The daemon side of the
 * evdev channel is `GlobalHotkeyPolicy`'s `win_tab` state machine; [HOTKEY_NAME_WIN_TAB] is the wire
 * name the two sides share.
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
     * Host channel: is this event edge the `Tab` half of a held `Win`?
     *
     * `ACTION_DOWN` opens or steps the row; `ACTION_UP` belongs to the same gesture and is consumed
     * with it, so a `Tab` can never be injected into the guest as a plain key.
     */
    fun isWinTab(metaState: Int, keyCode: Int, action: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_TAB && (metaState and WIN_MASK) != 0 &&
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
     * modifier-then-`Tab` on the physical device — [HOTKEY_NAME_WIN_TAB] for the primary binding,
     * [HOTKEY_NAME_ALT_TAB] for the habit binding the platform also answers with its Recents.
     */
    fun isSwitcherHotkey(name: String?): Boolean {
        val trimmed = name?.trim()
        return trimmed == HOTKEY_NAME_WIN_TAB || trimmed == HOTKEY_NAME_ALT_TAB
    }

    /**
     * @return true when this report may open the row. A second report of one physical press (the
     *         other channel, or a duplicated delivery) returns false; so does a clock that went
     *         backwards.
     */
    fun shouldOpen(lastOpenAtMs: Long, nowMs: Long): Boolean =
        lastOpenAtMs == 0L || nowMs < lastOpenAtMs || nowMs - lastOpenAtMs >= OPEN_DEDUPE_MS
}
