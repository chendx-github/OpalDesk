package io.github.lengsukq.opaldesk.prefs

/**
 * Gate for the daemon-side evdev hotkey side-channel (issue #14).
 *
 * Reading `/dev/input/event*` from the daemon is the only way `Ctrl+Alt+Q` can work while a guest
 * window owns keyboard focus, so the side-channel stays armed only while every existing condition
 * for the shortcut still holds: the master switch, the per-shortcut toggle for the region
 * screenshot, and its own switch. When any of them says no the daemon stops its reader threads, so
 * the keyboard behaves exactly as it does without this feature.
 */
object EvdevHotkeyWatchPolicy {

    /** Must stay in sync with [io.github.lengsukq.opaldesk.ui.WorkstationShortcutId.REGION_SCREENSHOT]. */
    const val REGION_SCREENSHOT_PREF_KEY = "region_screenshot"

    fun shouldWatch(
        globalShortcutsEnabled: Boolean,
        evdevHotkeyEnabled: Boolean,
        disabledShortcutIds: Set<String>,
    ): Boolean = evdevHotkeyEnabled &&
        globalShortcutsEnabled &&
        REGION_SCREENSHOT_PREF_KEY !in disabledShortcutIds
}
