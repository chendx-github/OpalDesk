package io.github.lengsukq.opaldesk.ui

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the bare-Win ("Win key opens the search") gesture rule.
 *
 * The point of these tests is everything that must stay *silent*: a Win chord (Win+L / Win+E), a
 * hold, the kernel autorepeat, a press that started while another modifier was already down, and a
 * press taken while the switch is off. Each of those would otherwise steal a system-wide key from
 * every app running inside a managed window.
 */
class WinKeySearchPolicyTest {

    private val policy = WinKeySearchPolicy()

    private fun press(
        keyCode: Int,
        nowMs: Long,
        repeatCount: Int = 0,
        otherModifiers: Boolean = false,
        enabled: Boolean = true,
    ): WinKeyTapOutcome? = policy.onKey(
        keyCode = keyCode,
        action = KeyEvent.ACTION_DOWN,
        repeatCount = repeatCount,
        otherModifiersHeld = otherModifiers,
        nowMs = nowMs,
        enabled = enabled,
    )

    private fun release(keyCode: Int, nowMs: Long, enabled: Boolean = true): WinKeyTapOutcome? = policy.onKey(
        keyCode = keyCode,
        action = KeyEvent.ACTION_UP,
        repeatCount = 0,
        otherModifiersHeld = false,
        nowMs = nowMs,
        enabled = enabled,
    )

    @Test
    fun `pins the key codes the gesture is built on`() {
        // Android reports Meta as 117/118; the daemon's evdev path sees Linux KEY_LEFTMETA=125/126.
        assertEquals(117, KeyEvent.KEYCODE_META_LEFT)
        assertEquals(118, KeyEvent.KEYCODE_META_RIGHT)
        assertEquals(WinKeySide.LEFT, WinKeySide.of(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(WinKeySide.RIGHT, WinKeySide.of(KeyEvent.KEYCODE_META_RIGHT))
        assertNull(WinKeySide.of(KeyEvent.KEYCODE_K))
    }

    @Test
    fun `a bare meta tap toggles the search`() {
        assertNull("the press itself decides nothing yet", press(KeyEvent.KEYCODE_META_LEFT, 1_000L))
        assertEquals(
            WinKeyTapOutcome.Toggle(WinKeySide.LEFT),
            release(KeyEvent.KEYCODE_META_LEFT, 1_120L),
        )
        // Right-hand Meta is the same gesture, and consecutive taps keep toggling (open then close).
        assertNull(press(KeyEvent.KEYCODE_META_RIGHT, 2_000L))
        assertEquals(WinKeyTapOutcome.Toggle(WinKeySide.RIGHT), release(KeyEvent.KEYCODE_META_RIGHT, 2_090L))
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 3_000L))
        assertEquals(WinKeyTapOutcome.Toggle(WinKeySide.LEFT), release(KeyEvent.KEYCODE_META_LEFT, 3_060L))
    }

    @Test
    fun `the tap window is inclusive and a hold is not a tap`() {
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_000L))
        assertEquals(
            WinKeyTapOutcome.Toggle(WinKeySide.LEFT),
            release(KeyEvent.KEYCODE_META_LEFT, 1_000L + WIN_KEY_TAP_WINDOW_MS),
        )
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 2_000L))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.LONG_PRESS),
            release(KeyEvent.KEYCODE_META_LEFT, 2_000L + WIN_KEY_TAP_WINDOW_MS + 1L),
        )
    }

    @Test
    fun `win chords keep their system meaning`() {
        // Win+L with L released before Win: the classic lock shortcut.
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_000L))
        assertNull(press(KeyEvent.KEYCODE_L, 1_030L))
        assertNull(release(KeyEvent.KEYCODE_L, 1_090L))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.CHORD),
            release(KeyEvent.KEYCODE_META_LEFT, 1_120L),
        )
        // Win+E with E still held when Win goes up: Explorer.
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 2_000L))
        assertNull(press(KeyEvent.KEYCODE_E, 2_020L))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.CHORD),
            release(KeyEvent.KEYCODE_META_LEFT, 2_060L),
        )
        assertNull(release(KeyEvent.KEYCODE_E, 2_100L))
        // A key typed before the Win press does not leak into the next one.
        assertNull(press(KeyEvent.KEYCODE_L, 3_000L))
        assertNull(release(KeyEvent.KEYCODE_L, 3_020L))
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 3_100L))
        assertEquals(WinKeyTapOutcome.Toggle(WinKeySide.LEFT), release(KeyEvent.KEYCODE_META_LEFT, 3_180L))
    }

    @Test
    fun `another modifier already held turns the press into a chord`() {
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_000L, otherModifiers = true))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.CHORD),
            release(KeyEvent.KEYCODE_META_LEFT, 1_080L),
        )
        // Two Meta keys inside one press are also not a tap.
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 2_000L))
        assertNull(press(KeyEvent.KEYCODE_META_RIGHT, 2_040L))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.RIGHT, WinKeyTapIgnore.CHORD),
            release(KeyEvent.KEYCODE_META_RIGHT, 2_060L),
        )
        assertNull("the first Meta key no longer arms anything", release(KeyEvent.KEYCODE_META_LEFT, 2_080L))
    }

    @Test
    fun `kernel autorepeat is never a tap`() {
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_000L))
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_400L, repeatCount = 3))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.REPEAT),
            release(KeyEvent.KEYCODE_META_LEFT, 1_450L),
        )
    }

    @Test
    fun `the master switch and the per-shortcut toggle suppress the tap`() {
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_000L, enabled = false))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.DISABLED),
            release(KeyEvent.KEYCODE_META_LEFT, 1_080L, enabled = false),
        )
        // Toggling the switch while a key is held must never turn the release into a search.
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 2_000L, enabled = false))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.DISABLED),
            release(KeyEvent.KEYCODE_META_LEFT, 2_080L, enabled = true),
        )
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 3_000L, enabled = true))
        assertEquals(
            WinKeyTapOutcome.Ignored(WinKeySide.LEFT, WinKeyTapIgnore.DISABLED),
            release(KeyEvent.KEYCODE_META_LEFT, 3_080L, enabled = false),
        )
        // With both edges enabled the tap works again.
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 4_000L))
        assertEquals(WinKeyTapOutcome.Toggle(WinKeySide.LEFT), release(KeyEvent.KEYCODE_META_LEFT, 4_070L))
    }

    @Test
    fun `unrelated keys and unmatched releases decide nothing`() {
        assertNull(press(KeyEvent.KEYCODE_K, 1_000L))
        assertNull(release(KeyEvent.KEYCODE_K, 1_020L))
        assertNull("a Meta release the dispatcher never saw must stay silent", release(KeyEvent.KEYCODE_META_LEFT, 1_040L))
        assertNull(
            "ACTION_MULTIPLE carries no press edge",
            policy.onKey(KeyEvent.KEYCODE_META_LEFT, 2 /* ACTION_MULTIPLE */, 0, false, 1_060L, true),
        )
    }

    @Test
    fun `cancelPending drops an armed press`() {
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 1_000L))
        policy.cancelPending()
        assertNull(release(KeyEvent.KEYCODE_META_LEFT, 1_080L))
        // The machine is healthy afterwards.
        assertNull(press(KeyEvent.KEYCODE_META_LEFT, 2_000L))
        assertEquals(WinKeyTapOutcome.Toggle(WinKeySide.LEFT), release(KeyEvent.KEYCODE_META_LEFT, 2_060L))
    }

    @Test
    fun `only held modifiers count as a chord`() {
        assertFalse(WinKeySearchPolicy.hasOtherModifierPressed(0))
        assertFalse(WinKeySearchPolicy.hasOtherModifierPressed(KeyEvent.META_META_LEFT_ON or KeyEvent.META_META_ON))
        assertFalse("caps lock is a toggle, not a held modifier", WinKeySearchPolicy.hasOtherModifierPressed(KeyEvent.META_CAPS_LOCK_ON))
        assertTrue(WinKeySearchPolicy.hasOtherModifierPressed(KeyEvent.META_META_LEFT_ON or KeyEvent.META_CTRL_ON))
        assertTrue(WinKeySearchPolicy.hasOtherModifierPressed(KeyEvent.META_ALT_ON))
        assertTrue(WinKeySearchPolicy.hasOtherModifierPressed(KeyEvent.META_SHIFT_ON))
    }

    @Test
    fun `the dedupe window accepts one toggle per physical tap`() {
        assertTrue("the first tap is always accepted", WinKeyTapDeduper.shouldToggle(0L, 1_000L))
        assertFalse(
            "the daemon copy of the same tap must not close the search again",
            WinKeyTapDeduper.shouldToggle(1_000L, 1_000L + WIN_KEY_TOGGLE_DEDUPE_MS - 1L),
        )
        assertTrue(
            "a real second tap is accepted",
            WinKeyTapDeduper.shouldToggle(1_000L, 1_000L + WIN_KEY_TOGGLE_DEDUPE_MS),
        )
        assertTrue("a clock that went backwards must not wedge the switch", WinKeyTapDeduper.shouldToggle(9_000L, 10L))
    }
}
