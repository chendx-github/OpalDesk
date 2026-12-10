package io.github.lengsukq.opaldesk

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.prefs.EvdevHotkeyWatchPolicy
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout
import io.github.lengsukq.opaldesk.ui.GlobalShortcutAction
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the `WIN_KEY_SEARCH` catalogue entry (bare Win tap → software search).
 *
 * Two things are pinned here: the new entry is reachable and switchable like every other shortcut,
 * and — the risky half — adding it changes **nothing** about the existing chords. A bare Meta
 * `ACTION_DOWN` must stay unresolved in [WorkstationShortcutCatalog.resolveGlobalShortcutAction],
 * because the tap decision needs the release and lives in `WinKeySearchPolicy`.
 */
class WinKeySearchHotkeyTest {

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

    private fun winTap(disabledIds: Set<String> = emptySet(), globalEnabled: Boolean = true) =
        WorkstationShortcutCatalog.resolveWinKeyTapAction(
            globalEnabled = globalEnabled,
            disabledIds = disabledIds,
        )

    @Test
    fun `the win tap resolves to the existing spotlight toggle under both switches`() {
        assertEquals(GlobalShortcutAction.OpenSpotlight, winTap())
        assertNull("the master switch owns it", winTap(globalEnabled = false))
        assertNull(
            "it can be disabled on its own",
            winTap(disabledIds = setOf(WorkstationShortcutId.WIN_KEY_SEARCH.prefKey)),
        )
        assertEquals(
            "disabling an unrelated shortcut must not disarm the win key",
            GlobalShortcutAction.OpenSpotlight,
            winTap(disabledIds = setOf(WorkstationShortcutId.CLOSE_WINDOW.prefKey)),
        )
    }

    @Test
    fun `a bare meta press stays unresolved in the chord resolver`() {
        for (metaState in listOf(0, KeyEvent.META_META_ON, KeyEvent.META_META_LEFT_ON or KeyEvent.META_META_ON)) {
            assertNull(resolve(KeyEvent.KEYCODE_META_LEFT, metaState))
            assertNull(resolve(KeyEvent.KEYCODE_META_RIGHT, metaState))
        }
        // Meta chords that are *not* catalogue chords keep their previous (unresolved) meaning too.
        assertNull(resolve(KeyEvent.KEYCODE_L, KeyEvent.META_META_ON))
        assertNull(resolve(KeyEvent.KEYCODE_E, KeyEvent.META_META_ON))
    }

    @Test
    fun `the cheatsheet entry and its pref key are registered`() {
        val item = WorkstationShortcutCatalog.windowShortcuts
            .firstOrNull { it.toggleId == WorkstationShortcutId.WIN_KEY_SEARCH }
        assertNotNull("the win key tap must be listed in the shortcuts cheatsheet", item)
        assertEquals(listOf("Win"), item!!.keys)
        assertEquals("win_key_search", WorkstationShortcutId.WIN_KEY_SEARCH.prefKey)
        assertNotNull("the row needs an English title resource", item.titleRes)
        assertNotNull("the row needs an English subtitle resource", item.subtitleRes)
        assertTrue(WorkstationShortcutId.ALL_PREF_KEYS.contains(WorkstationShortcutId.WIN_KEY_SEARCH.prefKey))
        assertEquals(
            "pref keys must stay unique",
            WorkstationShortcutId.entries.size,
            WorkstationShortcutId.entries.map { it.prefKey }.toSet().size,
        )
        val disabled = setOf(WorkstationShortcutId.WIN_KEY_SEARCH.prefKey)
        assertEquals(
            disabled,
            WorkstationShortcutCatalog.parseDisabledIds(WorkstationShortcutCatalog.serializeDisabledIds(disabled)),
        )
    }

    @Test
    fun `the daemon side channel stays armed while either named hotkey is on`() {
        // Kept next to the catalogue entry so a pref-key rename on either side fails here.
        assertEquals(WorkstationShortcutId.WIN_KEY_SEARCH.prefKey, EvdevHotkeyWatchPolicy.WIN_KEY_SEARCH_PREF_KEY)
        assertEquals(WorkstationShortcutId.REGION_SCREENSHOT.prefKey, EvdevHotkeyWatchPolicy.REGION_SCREENSHOT_PREF_KEY)
    }

    @Test
    fun `every existing chord still resolves exactly as before`() {
        assertEquals(GlobalShortcutAction.OpenSpotlight, resolve(KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
        assertEquals(GlobalShortcutAction.OpenSpotlight, resolve(KeyEvent.KEYCODE_K, KeyEvent.META_CTRL_ON))
        assertEquals(
            GlobalShortcutAction.CaptureRegion,
            resolve(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON),
        )
        assertEquals(GlobalShortcutAction.SwitchNextWindow, resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON))
        assertEquals(GlobalShortcutAction.ToggleFullscreen, resolve(KeyEvent.KEYCODE_ENTER, KeyEvent.META_ALT_ON))
        assertEquals(GlobalShortcutAction.CloseFocusedWindow, resolve(KeyEvent.KEYCODE_W, KeyEvent.META_CTRL_ON))
        assertEquals(
            GlobalShortcutAction.ExitFullscreen,
            resolve(KeyEvent.KEYCODE_ESCAPE, 0, focusedIsFullscreen = true),
        )
        val tiling = mapOf(
            KeyEvent.KEYCODE_2 to WindowTilingLayout.SPLIT_2_COLS,
            KeyEvent.KEYCODE_3 to WindowTilingLayout.SPLIT_3_COLS,
            KeyEvent.KEYCODE_4 to WindowTilingLayout.SPLIT_4_COLS,
            KeyEvent.KEYCODE_5 to WindowTilingLayout.SPLIT_5_COLS,
            KeyEvent.KEYCODE_6 to WindowTilingLayout.SPLIT_6_GRID,
            KeyEvent.KEYCODE_8 to WindowTilingLayout.SPLIT_8_GRID,
            KeyEvent.KEYCODE_G to WindowTilingLayout.SPLIT_4_GRID,
        )
        for ((keyCode, layout) in tiling) {
            assertEquals(GlobalShortcutAction.ApplyTiling(layout), resolve(keyCode, KeyEvent.META_ALT_ON))
        }
    }

    @Test
    fun `disabling the win key leaves every chord untouched, and the master switch still owns all`() {
        val disabled = setOf(WorkstationShortcutId.WIN_KEY_SEARCH.prefKey)
        assertEquals(
            GlobalShortcutAction.OpenSpotlight,
            resolve(KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON, disabledIds = disabled),
        )
        assertEquals(
            GlobalShortcutAction.CaptureRegion,
            resolve(KeyEvent.KEYCODE_Q, KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON, disabledIds = disabled),
        )
        assertNull("the master switch still turns every chord off", resolve(KeyEvent.KEYCODE_TAB, KeyEvent.META_ALT_ON, globalEnabled = false))
        assertNull(winTap(disabledIds = disabled))
    }
}
