package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for the recorded window-switcher chord ([SwitcherChord]) and its one conversion boundary
 * ([SwitcherChordKeys]).
 *
 * The persisted and wire form is `"<modsMask>|<evdevKeyCode>"` because the daemon reads
 * `/dev/input` and never sees Android key codes; the helper records Android key codes. That single
 * table is therefore the contract between the two sides, and these tests pin it in both directions —
 * a wrong row here would be a chord that saves fine and then never fires on device.
 */
class SwitcherChordTest {

    @Test
    fun `the shipped default is win plus grave`() {
        assertEquals(SwitcherChordMods.META, SwitcherChord.DEFAULT.modsMask)
        assertEquals(41, SwitcherChord.DEFAULT.evdevKeyCode)
        assertEquals("Win + `", SwitcherChord.DEFAULT.describe())
        assertTrue(SwitcherChord.DEFAULT.isRunnable)
        // Must stay in lockstep with the daemon's `GlobalHotkeyPolicy.KEY_GRAVE` / `MOD_META`.
        assertEquals(8, SwitcherChordMods.META)
        assertEquals(41, SwitcherChordKeys.evdevKeyCodeFor(KeyEvent.KEYCODE_GRAVE))
        assertEquals(15, SwitcherChordKeys.evdevKeyCodeFor(KeyEvent.KEYCODE_TAB))
    }

    @Test
    fun `the modifier mask bits are the existing input-binding ones`() {
        // Reusing InputBindingRule.META_* keeps one mask vocabulary in the helper; these literals are
        // the wire contract with the daemon's GlobalHotkeyPolicy.MOD_* (Alt=1, Ctrl=2, Shift=4, Win=8).
        assertEquals(InputBindingRule.META_ALT, SwitcherChordMods.ALT)
        assertEquals(InputBindingRule.META_CTRL, SwitcherChordMods.CTRL)
        assertEquals(InputBindingRule.META_SHIFT, SwitcherChordMods.SHIFT)
        assertEquals(InputBindingRule.META_SUPER, SwitcherChordMods.META)
        assertEquals(1, SwitcherChordMods.ALT)
        assertEquals(2, SwitcherChordMods.CTRL)
        assertEquals(4, SwitcherChordMods.SHIFT)
        assertEquals(8, SwitcherChordMods.META)
    }

    @Test
    fun `every table row round-trips in both directions and nothing collides`() {
        val rows = SwitcherChordKeys.rows()
        assertTrue("the key table must not be empty", rows.size > 60)
        val evdevSeen = mutableSetOf<Int>()
        val androidSeen = mutableSetOf<Int>()
        for ((androidKeyCode, evdevKeyCode, label) in rows) {
            assertEquals(evdevKeyCode, SwitcherChordKeys.evdevKeyCodeFor(androidKeyCode))
            assertEquals(androidKeyCode, SwitcherChordKeys.androidKeyCodeFor(evdevKeyCode))
            assertEquals(label, SwitcherChordKeys.labelFor(evdevKeyCode))
            assertTrue("duplicate evdev code $evdevKeyCode ($label)", evdevSeen.add(evdevKeyCode))
            assertTrue("duplicate android code $androidKeyCode ($label)", androidSeen.add(androidKeyCode))
        }
        assertEquals(0, SwitcherChordKeys.evdevKeyCodeFor(KeyEvent.KEYCODE_UNKNOWN))
        assertEquals(0, SwitcherChordKeys.androidKeyCodeFor(9999))
    }

    @Test
    fun `encode and decode round-trip`() {
        val ctrlShiftX = SwitcherChord(SwitcherChordMods.CTRL or SwitcherChordMods.SHIFT, 45)
        assertEquals("6|45", SwitcherChordCodec.format(ctrlShiftX))
        assertEquals(ctrlShiftX, SwitcherChordCodec.parse("6|45"))
        assertEquals(ctrlShiftX, SwitcherChordCodec.parse("  6 | 45  "))
        assertEquals(SwitcherChord.DEFAULT, SwitcherChordCodec.parse(SwitcherChordCodec.format(SwitcherChord.DEFAULT)))
        assertEquals("Ctrl + Shift + X", ctrlShiftX.describe())
        assertEquals(listOf("Ctrl", "Shift", "X"), ctrlShiftX.labels)
    }

    @Test
    fun `empty or malformed input falls back to the shipped default`() {
        // A bad value must degrade to the shipped chord, never to "switcher disabled".
        for (raw in listOf(null, "", "   ", "abc", "6", "6|", "|45", "6|45|0", "x|y")) {
            assertEquals("raw=$raw", SwitcherChord.DEFAULT, SwitcherChordCodec.parse(raw))
        }
        // Unrunnable stored values fall back too: a negative key, unknown modifier bits, and an evdev
        // code with no Android counterpart (the host channel could never consume it).
        assertEquals(SwitcherChord.DEFAULT, SwitcherChordCodec.parse("-1|45"))
        assertEquals(SwitcherChord.DEFAULT, SwitcherChordCodec.parse("16|45"))
        assertEquals(SwitcherChord.DEFAULT, SwitcherChordCodec.parse("8|9999"))
        assertEquals(SwitcherChord.DEFAULT, SwitcherChordCodec.parse("8|0"))
        assertFalse(SwitcherChord.NONE.isRunnable)
        assertTrue(SwitcherChord.NONE.labels.isEmpty())
    }

    @Test
    fun `recording accepts a modifier plus a main key`() {
        val win = KeyEvent.META_META_LEFT_ON
        val ctrl = KeyEvent.META_CTRL_LEFT_ON
        val shift = KeyEvent.META_SHIFT_LEFT_ON

        assertEquals(
            SwitcherChordCapture.Accepted(SwitcherChord(SwitcherChordMods.META, 41)),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_GRAVE, win),
        )
        assertEquals(
            SwitcherChordCapture.Accepted(
                SwitcherChord(SwitcherChordMods.CTRL or SwitcherChordMods.SHIFT, 45),
            ),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_X, ctrl or shift),
        )
        // Ctrl+Tab is legal: the two Tab aliases own Win+Tab / Alt+Tab, nothing else.
        assertEquals(
            SwitcherChordCapture.Accepted(SwitcherChord(SwitcherChordMods.CTRL, 15)),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_TAB, ctrl),
        )
        // Alt+grave and a bare function key are not claimed by anyone else.
        assertEquals(
            SwitcherChordCapture.Accepted(SwitcherChord(SwitcherChordMods.ALT, 41)),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_GRAVE, KeyEvent.META_ALT_LEFT_ON),
        )
        assertEquals(
            SwitcherChordCapture.Accepted(SwitcherChord(SwitcherChordMods.NONE, 67)),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_F9, 0),
        )
    }

    @Test
    fun `recording refuses the inputs the user cannot rely on`() {
        val win = KeyEvent.META_META_LEFT_ON
        val alt = KeyEvent.META_ALT_LEFT_ON
        val ctrl = KeyEvent.META_CTRL_LEFT_ON

        // Pure modifiers.
        for (keyCode in listOf(
            KeyEvent.KEYCODE_META_LEFT,
            KeyEvent.KEYCODE_META_RIGHT,
            KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_SHIFT_LEFT,
        )) {
            assertEquals(
                "keyCode=$keyCode",
                SwitcherChordCapture.Rejected(SwitcherChordRejection.MODIFIER_ONLY),
                SwitcherChordCodec.capture(keyCode, win),
            )
        }
        // Keys the daemon's evdev table cannot witness.
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.UNSUPPORTED_KEY),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_CAMERA, ctrl),
        )
        // Plain Tab belongs to the app.
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.NEEDS_MODIFIER),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_TAB, 0),
        )
        // The built-in aliases (the platform answers Win+Tab / Alt+Tab itself) and the chords the
        // workstation catalogue already owns.
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_TAB, win),
        )
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_TAB, alt),
        )
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_L, win),
        )
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_FORWARD_DEL, ctrl or alt),
        )
        assertEquals(
            SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
            SwitcherChordCodec.capture(KeyEvent.KEYCODE_Q, ctrl or alt),
        )
        for (keyCode in listOf(KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_G)) {
            assertEquals(
                "Alt+$keyCode is a catalogue chord",
                SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
                SwitcherChordCodec.capture(keyCode, alt),
            )
        }
        for (keyCode in listOf(KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_K)) {
            assertEquals(
                "Ctrl+$keyCode is a catalogue chord",
                SwitcherChordCapture.Rejected(SwitcherChordRejection.RESERVED),
                SwitcherChordCodec.capture(keyCode, ctrl),
            )
        }
    }

    @Test
    fun `a recorded chord survives the trip the daemon takes`() {
        // Record with Android key codes, persist as evdev, read back, and check the host channel's
        // own comparison — the two channels must agree about the same physical chord.
        val capture = SwitcherChordCodec.capture(
            KeyEvent.KEYCODE_X,
            KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_SHIFT_LEFT_ON,
        )
        val chord = (capture as SwitcherChordCapture.Accepted).chord
        val stored = SwitcherChordCodec.format(chord)
        val reloaded = SwitcherChordCodec.parse(stored)
        assertEquals(chord, reloaded)
        assertEquals(45, reloaded.evdevKeyCode)
        assertEquals(KeyEvent.KEYCODE_X, SwitcherChordKeys.androidKeyCodeFor(reloaded.evdevKeyCode))
    }
}
