package io.github.lengsukq.opaldesk.prefs

/**
 * Gate for the daemon-side evdev hotkey side-channel (issue #14).
 *
 * Reading `/dev/input/event*` from the daemon is the only way the named hotkeys can work while a
 * guest window owns keyboard focus, so the side-channel stays armed only while every existing
 * condition still holds: the master switch, its own switch, and at least one of the names it
 * delivers — `screenshot` (`Ctrl+Alt+Q`), `meta_search` (bare Win tap) or the switcher chord the user
 * recorded — and the user has not mapped the whole keyboard into an app. When any of them says no
 * the daemon stops its reader threads, so the keyboard behaves exactly as it does without this
 * feature. Which names actually open anything is still decided per delivery in
 * `BridgeClient.onPushedGlobalHotkeyImpl`, so switching one name off never disarms the other.
 */
object EvdevHotkeyWatchPolicy {

    /** Must stay in sync with [io.github.lengsukq.opaldesk.ui.WorkstationShortcutId.REGION_SCREENSHOT]. */
    const val REGION_SCREENSHOT_PREF_KEY = "region_screenshot"

    /** Must stay in sync with [io.github.lengsukq.opaldesk.ui.WorkstationShortcutId.WIN_KEY_SEARCH]. */
    const val WIN_KEY_SEARCH_PREF_KEY = "win_key_search"

    /**
     * @param switcherChordConfigured true when the user recorded a window-switcher chord that differs
     *        from the shipped `Win+`` ` ` (see `BridgeClient.isSwitcherChordConfigured`). A recording is
     *        delivered *only* through this reader, so it is a reason to arm it on its own; the shipped
     *        default is deliberately not, because that chord is the built-in `win_grave` alias and the
     *        arming rules of an untouched installation must not move.
     */
    fun shouldWatch(
        globalShortcutsEnabled: Boolean,
        evdevHotkeyEnabled: Boolean,
        disabledShortcutIds: Set<String>,
        keyMappingToAppEnabled: Boolean = false,
        switcherChordConfigured: Boolean = false,
    ): Boolean = !keyMappingToAppEnabled &&
        evdevHotkeyEnabled &&
        globalShortcutsEnabled &&
        (
            REGION_SCREENSHOT_PREF_KEY !in disabledShortcutIds ||
                WIN_KEY_SEARCH_PREF_KEY !in disabledShortcutIds ||
                switcherChordConfigured
            )
}
