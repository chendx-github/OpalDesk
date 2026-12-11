package io.github.lengsukq.opaldesk.prefs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the daemon evdev hotkey gate (issue #14): the side-channel must be armed only while
 * every existing condition for `Ctrl+Alt+Q` also holds, so turning anything off restores the exact
 * behaviour of the builds that never had it.
 */
class EvdevHotkeyWatchPolicyTest {

    @Test
    fun `arms when every switch allows the shortcut`() {
        assertTrue(EvdevHotkeyWatchPolicy.shouldWatch(true, true, emptySet()))
    }

    @Test
    fun `stays off when the user turned the side-channel off`() {
        assertFalse(EvdevHotkeyWatchPolicy.shouldWatch(true, false, emptySet()))
        // Even when the master switch and the shortcut are both on.
        assertFalse(EvdevHotkeyWatchPolicy.shouldWatch(true, false, setOf("open_spotlight")))
    }

    @Test
    fun `follows the master global-shortcut switch`() {
        assertFalse(EvdevHotkeyWatchPolicy.shouldWatch(false, true, emptySet()))
    }

    @Test
    fun `follows the per-shortcut toggles of both named hotkeys`() {
        // Meta search still needs the side-channel, so turning the snip off alone must not disarm it.
        assertTrue(EvdevHotkeyWatchPolicy.shouldWatch(true, true, setOf(EvdevHotkeyWatchPolicy.REGION_SCREENSHOT_PREF_KEY)))
        assertTrue(EvdevHotkeyWatchPolicy.shouldWatch(true, true, setOf(EvdevHotkeyWatchPolicy.WIN_KEY_SEARCH_PREF_KEY)))
        assertFalse(
            "with both named hotkeys off there is nothing left to read the keyboard for",
            EvdevHotkeyWatchPolicy.shouldWatch(
                true,
                true,
                setOf(
                    EvdevHotkeyWatchPolicy.REGION_SCREENSHOT_PREF_KEY,
                    EvdevHotkeyWatchPolicy.WIN_KEY_SEARCH_PREF_KEY,
                ),
            ),
        )
        // Disabling an unrelated shortcut must not disarm the side-channel.
        assertTrue(EvdevHotkeyWatchPolicy.shouldWatch(true, true, setOf("ctrl_w", "alt_tab")))
    }

    @Test
    fun `mapping the keyboard to the app disarms the side channel`() {
        // Otherwise the daemon would still fire Ctrl+Alt+Q or a bare Win tap from /dev/input while
        // the user asked for those keys to belong to the app.
        assertFalse("mapping on must beat every other switch", EvdevHotkeyWatchPolicy.shouldWatch(true, true, emptySet(), true))
        assertFalse(EvdevHotkeyWatchPolicy.shouldWatch(true, true, setOf("open_spotlight"), true))
        assertFalse(EvdevHotkeyWatchPolicy.shouldWatch(false, false, emptySet(), true))
        // The mapping argument is opt-in so existing callers/tests keep their exact meaning.
        assertTrue(EvdevHotkeyWatchPolicy.shouldWatch(true, true, emptySet(), false))
    }

    @Test
    fun `a recorded switcher chord arms the side channel on its own`() {
        // The recording is delivered only through this reader, so with both named hotkeys switched off
        // the watcher still has to be armed — otherwise the settings page would save a chord that
        // nothing delivers.
        val bothNamedHotkeysOff = setOf(
            EvdevHotkeyWatchPolicy.REGION_SCREENSHOT_PREF_KEY,
            EvdevHotkeyWatchPolicy.WIN_KEY_SEARCH_PREF_KEY,
        )
        assertFalse(
            "nothing to read for without a recording",
            EvdevHotkeyWatchPolicy.shouldWatch(true, true, bothNamedHotkeysOff),
        )
        assertTrue(
            EvdevHotkeyWatchPolicy.shouldWatch(true, true, bothNamedHotkeysOff, switcherChordConfigured = true),
        )
        // Recording a chord must not override the two switches that outrank it.
        assertFalse(
            EvdevHotkeyWatchPolicy.shouldWatch(false, true, emptySet(), switcherChordConfigured = true),
        )
        assertFalse(
            EvdevHotkeyWatchPolicy.shouldWatch(true, false, emptySet(), switcherChordConfigured = true),
        )
        assertFalse(
            "mapping the keyboard into an app still wins",
            EvdevHotkeyWatchPolicy.shouldWatch(
                true,
                true,
                bothNamedHotkeysOff,
                keyMappingToAppEnabled = true,
                switcherChordConfigured = true,
            ),
        )
        // The default parameter keeps every existing caller exactly as it was.
        assertFalse(EvdevHotkeyWatchPolicy.shouldWatch(true, true, bothNamedHotkeysOff, false))
    }

    @Test
    fun `uses the same pref keys as the workstation shortcut catalogue`() {
        // A rename on either side would silently disarm the side-channel.
        val catalogue = io.github.lengsukq.opaldesk.ui.WorkstationShortcutId.ALL_PREF_KEYS
        assertTrue(catalogue.contains(EvdevHotkeyWatchPolicy.REGION_SCREENSHOT_PREF_KEY))
        assertTrue(catalogue.contains(EvdevHotkeyWatchPolicy.WIN_KEY_SEARCH_PREF_KEY))
    }
}
