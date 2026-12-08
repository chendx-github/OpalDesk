package io.github.lengsukq.opaldesk

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.ui.GlobalShortcutAction
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the Ctrl+Alt+Q region-screenshot hotkey wiring (issue #14): the chord must
 * resolve through [WorkstationShortcutCatalog] — the single source of truth for workstation
 * shortcuts — honour both the master switch and the per-shortcut disable list, and stay listed in
 * the cheatsheet so users can find and turn it off.
 */
class RegionScreenshotHotkeyTest {

    private fun resolve(metaState: Int, keyCode: Int, disabledIds: Set<String> = emptySet(), globalEnabled: Boolean = true) =
        WorkstationShortcutCatalog.resolveGlobalShortcutAction(
            keyCode = keyCode,
            metaState = metaState,
            hasFocusedWindow = true,
            focusedIsFullscreen = false,
            globalEnabled = globalEnabled,
            disabledIds = disabledIds,
        )

    @Test
    fun `ctrl alt q resolves to the region screenshot action`() {
        val ctrlAlt = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON
        assertEquals(GlobalShortcutAction.CaptureRegion, resolve(ctrlAlt, KeyEvent.KEYCODE_Q))
        // Left-hand physical variants must behave identically.
        assertEquals(
            GlobalShortcutAction.CaptureRegion,
            resolve(
                KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_ALT_LEFT_ON or
                    KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON,
                KeyEvent.KEYCODE_Q,
            ),
        )
    }

    @Test
    fun `partial chords and neighbouring keys never trigger the snip`() {
        assertNull(resolve(KeyEvent.META_ALT_ON, KeyEvent.KEYCODE_Q))
        assertNull(resolve(KeyEvent.META_CTRL_ON, KeyEvent.KEYCODE_Q))
        assertNull(resolve(KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON, KeyEvent.KEYCODE_Y))
        assertNull(resolve(KeyEvent.META_SHIFT_ON or KeyEvent.META_ALT_ON, KeyEvent.KEYCODE_Q))
    }

    @Test
    fun `master switch and per-shortcut disable both suppress the snip`() {
        val ctrlAlt = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON
        assertNull(resolve(ctrlAlt, KeyEvent.KEYCODE_Q, globalEnabled = false))
        assertNull(
            resolve(
                ctrlAlt,
                KeyEvent.KEYCODE_Q,
                disabledIds = setOf(WorkstationShortcutId.REGION_SCREENSHOT.prefKey),
            ),
        )
        // Disabling the snip must leave the other chords untouched.
        assertEquals(GlobalShortcutAction.CloseFocusedWindow, resolve(ctrlAlt, KeyEvent.KEYCODE_W))
    }

    @Test
    fun `cheatsheet entry and pref key round trip stay registered`() {
        val item = WorkstationShortcutCatalog.windowShortcuts.firstOrNull { it.toggleId == WorkstationShortcutId.REGION_SCREENSHOT }
        assertTrue("Ctrl+Alt+Q must be listed in the shortcuts cheatsheet", item != null)
        assertEquals(listOf("Ctrl", "Alt", "Q"), item!!.keys)
        assertTrue(WorkstationShortcutId.ALL_PREF_KEYS.contains(WorkstationShortcutId.REGION_SCREENSHOT.prefKey))
        val disabled = setOf(WorkstationShortcutId.REGION_SCREENSHOT.prefKey)
        assertEquals(
            disabled,
            WorkstationShortcutCatalog.parseDisabledIds(WorkstationShortcutCatalog.serializeDisabledIds(disabled)),
        )
    }
}
