package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.HOTKEY_NAME_ALT_TAB
import io.github.lengsukq.opaldesk.HOTKEY_NAME_SWITCHER_CHORD
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_GRAVE
import io.github.lengsukq.opaldesk.HOTKEY_NAME_WIN_TAB
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Table-driven tests for the one definition of the window-switcher chord set ([WinTabPolicy]).
 *
 * Why a set: `PhoneWindowManager` answers `Alt+Tab` **and** (measured on the emulator with injected
 * kernel events) `Win+Tab` itself — both become an `APP_SWITCH`, the system Recents opens over our
 * switcher and the host `dispatchKeyEvent` never sees the `Tab`. `Win`+grave (`` ` ``) has no system
 * binding, so it is the chord that owns the switcher exclusively; the other two stay as aliases.
 *
 * Two channels deliver these chords — the host key stream while one of our surfaces has focus, and
 * the daemon's focus-independent evdev push while a guest does — and both must agree on what counts,
 * which is why the verdict lives here and not in either caller.
 */
class WinTabPolicyTest {

    private val win = KeyEvent.META_META_LEFT_ON
    private val alt = KeyEvent.META_ALT_LEFT_ON
    private val ctrl = KeyEvent.META_CTRL_LEFT_ON

    @Test
    fun classifiesTheChordKeysOfAHeldWinAndNothingElse() {
        val cases = listOf(
            // metaState, keyCode, action, expected
            Triple(win, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to true,
            Triple(win or ctrl, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to true,
            Triple(win, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_UP) to true,
            Triple(win, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN) to true,
            Triple(win, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_UP) to true,
            // Without Win it is a plain Tab / Alt+Tab / Ctrl+Tab / plain grave, all with other owners.
            Triple(0, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to false,
            Triple(alt, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to false,
            Triple(ctrl, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to false,
            Triple(0, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN) to false,
            Triple(alt, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN) to false,
            Triple(ctrl, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN) to false,
            Triple(win or alt, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN) to true,
            Triple(win or alt, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN) to true,
            // Win with any other key is not our gesture (and must not steal the Win key itself).
            Triple(win, KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN) to false,
            Triple(win, KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_DOWN) to false,
            Triple(win, KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_UP) to false,
            // A multiple action (2) is neither a press nor a release.
            Triple(win, KeyEvent.KEYCODE_TAB, 2) to false,
            Triple(win, KeyEvent.KEYCODE_GRAVE, 2) to false,
        )
        for ((input, expected) in cases) {
            val (metaState, keyCode, action) = input
            assertEquals(
                "metaState=$metaState keyCode=$keyCode action=$action",
                expected,
                WinTabPolicy.isSwitcherChord(metaState, keyCode, action),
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
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_UP))
    }

    /** The evdev channel's names and the host channel's predicate describe one chord set. */
    @Test
    fun mapsTheDaemonPushNamesToTheSameChordSet() {
        // Lockstep with the daemon's `GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE` / `HOTKEY_WIN_TAB` /
        // `HOTKEY_ALT_TAB` / `HOTKEY_SWITCHER_CHORD` (asserted literally so a rename on either side
        // fails here instead of silently disabling the side channel).
        assertEquals("win_grave", HOTKEY_NAME_WIN_GRAVE)
        assertEquals("win_tab", HOTKEY_NAME_WIN_TAB)
        assertEquals("alt_tab", HOTKEY_NAME_ALT_TAB)
        assertEquals("switcher_chord", HOTKEY_NAME_SWITCHER_CHORD)
        assertTrue(WinTabPolicy.isSwitcherHotkey("win_grave"))
        assertTrue(WinTabPolicy.isSwitcherHotkey(" win_grave "))
        assertTrue(WinTabPolicy.isSwitcherHotkey("win_tab"))
        assertTrue(WinTabPolicy.isSwitcherHotkey(" win_tab "))
        assertTrue(WinTabPolicy.isSwitcherHotkey("alt_tab"))
        assertTrue(WinTabPolicy.isSwitcherHotkey("switcher_chord"))
        assertTrue(WinTabPolicy.isSwitcherHotkey(" switcher_chord "))
        assertFalse(WinTabPolicy.isSwitcherHotkey("meta_search"))
        assertFalse(WinTabPolicy.isSwitcherHotkey("screenshot"))
        assertFalse(WinTabPolicy.isSwitcherHotkey("win_shift_e"))
        assertFalse(WinTabPolicy.isSwitcherHotkey(null))
        assertFalse(WinTabPolicy.isSwitcherHotkey(""))
    }

    /**
     * The host channel answers the configured chord as well, and the built-in aliases keep their exact
     * verdicts next to it. `chord` is passed explicitly so the test drives the pure predicate instead
     * of whatever the process happens to have stored.
     */
    @Test
    fun theHostChannelAlsoAnswersTheRecordedChord() {
        val ctrlShiftX = SwitcherChord(SwitcherChordMods.CTRL or SwitcherChordMods.SHIFT, 45)

        assertTrue(WinTabPolicy.isSwitcherChord(ctrl or KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.KEYCODE_X, KeyEvent.ACTION_DOWN, ctrlShiftX))
        assertTrue(
            "the release belongs to the same gesture and must be consumed with it",
            WinTabPolicy.isSwitcherChord(ctrl or KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.KEYCODE_X, KeyEvent.ACTION_UP, ctrlShiftX),
        )
        // Exactly the recorded modifiers: one missing or one extra is a different chord.
        assertFalse(WinTabPolicy.isSwitcherChord(ctrl, KeyEvent.KEYCODE_X, KeyEvent.ACTION_DOWN, ctrlShiftX))
        assertFalse(WinTabPolicy.isSwitcherChord(ctrlShiftXKeyMeta(), KeyEvent.KEYCODE_X, KeyEvent.ACTION_DOWN, ctrlShiftX))
        assertFalse(WinTabPolicy.isSwitcherChord(ctrl or KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.KEYCODE_Y, KeyEvent.ACTION_DOWN, ctrlShiftX))
        assertFalse(WinTabPolicy.isSwitcherChord(ctrl or KeyEvent.META_SHIFT_LEFT_ON, KeyEvent.KEYCODE_X, 2, ctrlShiftX))

        // The union, not a replacement: every built-in alias is still recognised alongside it.
        assertTrue(WinTabPolicy.isSwitcherChord(win, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN, ctrlShiftX))
        assertTrue(WinTabPolicy.isSwitcherChord(win, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN, ctrlShiftX))
        assertFalse("Alt+Tab keeps its own owner", WinTabPolicy.isSwitcherChord(alt, KeyEvent.KEYCODE_TAB, KeyEvent.ACTION_DOWN, ctrlShiftX))

        // The shipped default (Win+grave) adds nothing the aliases did not already cover.
        val default: SwitcherChord = SwitcherChord.DEFAULT
        assertTrue(WinTabPolicy.isSwitcherChord(win, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN, default))
        assertFalse(WinTabPolicy.isSwitcherChord(0, KeyEvent.KEYCODE_GRAVE, KeyEvent.ACTION_DOWN, default))
        assertFalse(WinTabPolicy.isSwitcherChord(win, KeyEvent.KEYCODE_X, KeyEvent.ACTION_DOWN, default))
        // A cleared / unrunnable chord resolves nothing on its own.
        assertFalse(WinTabPolicy.isSwitcherChord(ctrl, KeyEvent.KEYCODE_X, KeyEvent.ACTION_DOWN, SwitcherChord.NONE))
    }

    /**
     * The gesture must also *end* for a recorded chord that has no `Win` in it: a `Ctrl+X` recording
     * commits on the `Ctrl` release instead of waiting for a `Win` the user never pressed.
     */
    @Test
    fun aRecordedChordCommitsOnItsOwnModifierRelease() {
        val ctrlX = SwitcherChord(SwitcherChordMods.CTRL, 45)
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_UP, ctrlX))
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_CTRL_RIGHT, KeyEvent.ACTION_UP, ctrlX))
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.ACTION_UP, ctrlX))
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_UP, ctrlX))
        assertFalse(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.ACTION_DOWN, ctrlX))

        val altGrave = SwitcherChord(SwitcherChordMods.ALT, 41)
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.ACTION_UP, altGrave))

        // `Win` is always the end of a Win gesture, recorded or not.
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_UP, ctrlX))
        assertTrue(WinTabPolicy.isWinModifierRelease(KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_UP, SwitcherChord.NONE))
    }

    private fun ctrlShiftXKeyMeta(): Int = ctrl or KeyEvent.META_SHIFT_LEFT_ON or KeyEvent.META_ALT_LEFT_ON

    /**
     * Both channels can witness one physical press; only the first report may open the row. The one
     * timestamp is shared by every chord, so a *different* chord inside the window is one opening too.
     */
    @Test
    fun sharesOneDedupeWindowAcrossAllSwitcherChords() {
        val winGraveOpenedAtMs = 5_000L
        assertTrue("first report ever", WinTabPolicy.shouldOpen(0L, 5_000L))
        assertFalse(
            "the other channel reported the same press",
            WinTabPolicy.shouldOpen(winGraveOpenedAtMs, 5_120L),
        )
        assertFalse(
            "a second chord inside the window (host win_tab right after evdev win_grave) must not open again",
            WinTabPolicy.shouldOpen(winGraveOpenedAtMs, 5_300L),
        )
        assertTrue("a new gesture after the window", WinTabPolicy.shouldOpen(winGraveOpenedAtMs, 5_400L))
        assertTrue("a clock that went backwards must not wedge the row", WinTabPolicy.shouldOpen(5_000L, 4_000L))
        assertEquals(400L, WinTabPolicy.OPEN_DEDUPE_MS)

        // The recorded chord is one more member of the same set, so it shares that one timestamp: the
        // daemon's `switcher_chord` push right after a host-side alias must not open a second row.
        assertTrue("the first recorded-chord report", WinTabPolicy.shouldOpen(0L, 9_000L))
        assertFalse(
            "an alias reported by the other channel inside the window is the same press",
            WinTabPolicy.shouldOpen(9_000L, 9_150L),
        )
        assertTrue("a new recorded-chord gesture after the window", WinTabPolicy.shouldOpen(9_000L, 9_400L))
    }
}
