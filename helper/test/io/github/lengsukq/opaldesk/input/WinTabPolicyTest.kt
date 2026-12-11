package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.HOTKEY_NAME_ALT_TAB
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_TAB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Table-driven tests for the one definition of the `Win`(`Meta`) + `Tab` gesture ([WinTabPolicy]).
 *
 * Why this gesture and not `Alt+Tab`: `PhoneWindowManager` turns `Alt+Tab` into an `APP_SWITCH` before
 * any Activity sees the `Tab` (the emulator acceptance run only ever received `57`/`ALT_LEFT` and the
 * system Recents opened instead), while `Win+Tab` has no system default. Two channels deliver it —
 * the host key stream while one of our surfaces has focus, and the daemon's focus-independent evdev
 * push while a guest does — and both must agree on what counts, which is why the verdict lives here
 * and not in either caller.
 */
class WinTabPolicyTest {

    private val win = KeyEvent.META_META_LEFT_ON
    private val alt = KeyEvent.META_ALT_LEFT_ON
    private val ctrl = KeyEvent.META_CTRL_LEFT_ON

    @Test
    fun classifiesTheTabEdgesOfAHeldWinAndNothingElse() {
        val cases = listOf(
            // metaState, keyCode, action, expected
            Triple(win, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to true,
            Triple(win or ctrl, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to true,
            Triple(win, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_UP) to true,
            // Without Win it is a plain Tab / Alt+Tab / Ctrl+Tab, all of which have other owners.
            Triple(0, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to false,
            Triple(alt, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to false,
            Triple(ctrl, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to false,
            Triple(win or alt, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to true,
            // Win with any other key is not our gesture (and must not steal the Win key itself).
            Triple(win, KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN) to false,
            Triple(win, KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_DOWN) to false,
            Triple(win, KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_UP) to false,
            // A multiple action (2) is neither a press nor a release.
            Triple(win, KeyEvent.KEYCODE_TAB, 2) to false,
        )
        for ((input, expected) in cases) {
            val (metaState, keyCode, action) = input
            assertEquals(
                "metaState=$metaState keyCode=$keyCode action=$action",
                expected,
                WinTabPolicy.isWinTab(metaState, keyCode, action),
            )
        }
    }

    @Test
    fun recognisesOnlyTheWinReleasesAsTheEndOfTheGesture() {
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_UP))
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_META_RIGHT, KeyEvent.ACTION_UP))
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_DOWN))
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.ACTION_UP))
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_UP))
    }

    /** The evdev channel's names and the host channel's predicate describe one gesture. */
    @Test
    fun mapsTheDaemonPushNamesToTheSameGesture() {
        // Lockstep with the daemon's `GlobalHotkeyPolicy.HOTKEY_WIN_TAB` / `HOTKEY_ALT_TAB` (asserted
        // literally so a rename on either side fails here instead of silently disabling the channel).
        assertEquals("win_tab", HOTKEY_NAME_WIN_TAB)
        assertEquals("alt_tab", HOTKEY_NAME_ALT_TAB)
        assertTrue(WinTabPolicy.isSwitcherHotkey("win_tab"))
        assertTrue(WinTabPolicy.isSwitcherHotkey(" win_tab "))
        assertTrue(WinTabPolicy.isSwitcherHotkey("alt_tab"))
        assertFalse(WinTabPolicy.isSwitcherHotkey("meta_search"))
        assertFalse(WinTabPolicy.isSwitcherHotkey("screenshot"))
        assertFalse(WinTabPolicy.isSwitcherHotkey(null))
        assertFalse(WinTabPolicy.isSwitcherHotkey(""))
    }

    /** Both channels can witness one physical press; only the first report may open the row. */
    @Test
    fun suppressesTheSecondReportOfOnePress() {
        assertTrue("first report ever", WinTabPolicy.shouldOpen(0L, 5_000L))
        assertFalse("the other channel reported the same press", WinTabPolicy.shouldOpen(5_000L, 5_120L))
        assertTrue("a new gesture after the window", WinTabPolicy.shouldOpen(5_000L, 5_400L))
        assertTrue("a clock that went backwards must not wedge the row", WinTabPolicy.shouldOpen(5_000L, 4_000L))
        assertEquals(400L, WinTabPolicy.OPEN_DEDUPE_MS)
    }
}
