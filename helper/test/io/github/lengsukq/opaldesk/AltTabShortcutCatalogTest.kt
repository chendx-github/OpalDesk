package io.github.lengsukq.opaldesk

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.ui.GlobalShortcutAction
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T4: the Alt+Tab entry is a first-class catalogue item (master switch + per-shortcut disable +
 * cheatsheet row) and its arrival must not disturb Meta+K, bare Meta search, Ctrl+Alt+Q, tiling or
 * window-control chords.
 */
class AltTabShortcutCatalogTest {
    private fun resolve(
        keyCode: Int,
        metaState: Int,
        disabledIds: Set<String> = emptySet(),
        globalEnabled: Boolean = true,
        hasFocusedWindow: Boolean = true,
        focusedIsFullscreen: Boolean = false,
    ) = WorkstationShortcutCatalog.resolveGlobalShortcutAction(
        keyCode = keyCode,
        metaState = metaState,
        hasFocusedWindow = hasFocusedWindow,
        focusedIsFullscreen = focusedIsFullscreen,
        globalEnabled = globalEnabled,
        disabledIds = disabledIds,
    )

    @Test
    fun `window switcher is a registered toggleable catalogue entry`() {
        assertEquals("alt_tab", WorkstationShortcutId.WINDOW_SWITCHER.prefKey)
        assertTrue(
            WorkstationShortcutId.ALL_PREF_KEYS.contains(WorkstationShortcutId.WINDOW_SWITCHER.prefKey),
        )
        assertEquals(
            "the pref key keeps old disable settings after the SWITCH_WINDOW rename",
            WorkstationShortcutId.entries.size,
            WorkstationShortcutId.entries.map { it.prefKey }.toSet().size,
        )
        val item = WorkstationShortcutCatalog.windowShortcuts
            .firstOrNull { it.toggleId == WorkstationShortcutId.WINDOW_SWITCHER }
        assertNotNull("Alt+Tab must appear in the shortcut cheatsheet", item)
        assertEquals(listOf("Alt", "Tab"), item!!.keys)
        assertNotNull("the row needs an English title resource", item.titleRes)
        assertNotNull("the row needs a localized subtitle resource", item.subtitleRes)
    }

    @Test
    fun `the master switch and the per-shortcut toggle both gate the switcher`() {
        assertTrue(WorkstationShortcutCatalog.isWindowSwitcherEnabled(true, emptySet()))
        assertFalse(WorkstationShortcutCatalog.isWindowSwitcherEnabled(false, emptySet()))
        assertFalse(
            WorkstationShortcutCatalog.isWindowSwitcherEnabled(
                true,
                setOf(WorkstationShortcutId.WINDOW_SWITCHER.prefKey),
            ),
        )
        assertTrue(
            "an unrelated disable must not disarm Alt+Tab",
            WorkstationShortcutCatalog.isWindowSwitcherEnabled(
                true,
                setOf(WorkstationShortcutId.CLOSE_WINDOW.prefKey),
            ),
        )

        assertEquals(
            GlobalShortcutAction.SwitchNextWindow,
            resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON),
        )
        assertNull(
            resolve(
                KeyEvent.KEYCODE_TAB,
                KeyEvent.META_ALT_ON,
                disabledIds = setOf(WorkstationShortcutId.WINDOW_SWITCHER.prefKey),
            ),
        )
        assertNull(resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON, globalEnabled = false))
    }

    @Test
    fun `plain tab is never a desktop shortcut`() {
        assertNull(resolve(KeyEvent.KEYCODE_TAB, 0))
        assertNull(resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON))
        assertNull(resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_CTRL_ON))
    }

    @Test
    fun `existing chords resolve exactly as before`() {
        assertEquals(GlobalShortcutAction.OpenSpotlight, resolve(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON))
        assertEquals(GlobalShortcutAction.OpenSpotlight, resolve(KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
        assertEquals(
            GlobalShortcutAction.CaptureRegion,
            resolve(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON),
        )
        assertEquals(
            GlobalShortcutAction.ToggleFullscreen,
            resolve(KeyEvent.KEYCODE_ENTER, KeyEvent.META_ALT_ON),
        )
        assertEquals(
            GlobalShortcutAction.CloseFocusedWindow,
            resolve(KeyEvent.KEYCODE_W, KeyEvent.META_CTRL_ON),
        )
        assertEquals(
            GlobalShortcutAction.ExitFullscreen,
            resolve(KeyEvent.KEYCODE_ESCAPE, 0, focusedIsFullscreen = true),
        )
        assertEquals(
            GlobalShortcutAction.ApplyTiling(WindowTilingLayout.SPLIT_3_COLS),
            resolve(KeyEvent.KEYCODE_3, KeyEvent.META_ALT_ON),
        )
        assertEquals(
            GlobalShortcutAction.ApplyTiling(WindowTilingLayout.SPLIT_4_GRID),
            resolve(KeyEvent.KEYCODE_G, KeyEvent.META_ALT_ON),
        )
    }

    @Test
    fun `disabling alt tab leaves every other chord armed`() {
        val disabled = setOf(WorkstationShortcutId.WINDOW_SWITCHER.prefKey)
        assertEquals(
            GlobalShortcutAction.OpenSpotlight,
            resolve(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON, disabledIds = disabled),
        )
        assertEquals(
            GlobalShortcutAction.CaptureRegion,
            resolve(
                KeyEvent.KEYCODE_Q,
                KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON,
                disabledIds = disabled,
            ),
        )
        assertNull(resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON, disabledIds = disabled))
    }
}
