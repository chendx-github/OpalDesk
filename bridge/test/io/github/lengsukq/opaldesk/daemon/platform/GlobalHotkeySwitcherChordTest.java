package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests for the user-recorded window-switcher chord ({@code TX_SET_SWITCHER_CHORD}) inside the one
 * {@link GlobalHotkeyPolicy.SwitcherTab} machine.
 *
 * <p>The recording is an addition, never a replacement: the requirement this file exists for is that
 * an installation which never touched the setting keeps delivering exactly {@code win_grave},
 * {@code win_tab} and {@code alt_tab} for the same physical gestures, while a recorded chord is one
 * more branch that can never steal {@code meta_search}.
 */
public class GlobalHotkeySwitcherChordTest {

    private static final int DOWN = 1;
    private static final int UP = 0;
    private static final int REPEAT = 2;

    /** Ctrl+Shift+X: a chord nothing else in OpalDesk or the platform answers. */
    private static final int REC_X = 45;
    private static final int REC_MODS =
            GlobalHotkeyPolicy.MOD_CTRL | GlobalHotkeyPolicy.MOD_SHIFT;

    // ---------------------------------------------------------------- the default must not move

    /**
     * Regression: with the shipped recording (`Win`+grave, which is what the helper pushes when the
     * user never recorded anything) the delivery list is byte-identical to the pre-recording one.
     */
    @Test
    public void theShippedRecordingDeliversExactlyTheOldNames() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord = new AtomicReference<>(
                GlobalHotkeyPolicy.SwitcherChord.normalize(GlobalHotkeyPolicy.MOD_META, GlobalHotkeyPolicy.KEY_GRAVE));

        assertDelivered(chord, "Win+grave stays win_grave", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE);

        assertDelivered(chord, "Win+Tab stays win_tab", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);

        assertDelivered(chord, "Alt+Tab stays alt_tab", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
        }, GlobalHotkeyPolicy.HOTKEY_ALT_TAB);

        assertDelivered(chord, "bare Win tap stays meta_search", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_META_SEARCH);

        assertDelivered(
                new AtomicReference<>(GlobalHotkeyPolicy.SwitcherChord.NONE),
                "a cleared recording delivers the same list",
                new Object[][]{
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                        {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                        {GlobalHotkeyPolicy.KEY_TAB, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                },
                GlobalHotkeyPolicy.HOTKEY_WIN_TAB);
    }

    // ---------------------------------------------------------------- the recorded chord

    @Test
    public void aRecordedChordFiresOncePerPressAndNeverOnRepeat() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord = chord(REC_MODS, REC_X);

        assertDelivered(chord, "one press", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD);

        assertDelivered(chord, "kernel autorepeat is one step", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {REC_X, DOWN},
                {REC_X, REPEAT},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD);

        assertDelivered(chord, "holding the modifiers and tapping again walks the row", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD);
    }

    @Test
    public void theRecordedChordNeedsExactlyItsModifiers() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord = chord(REC_MODS, REC_X);

        assertDelivered(chord, "no modifier at all", new Object[][]{
                {REC_X, DOWN},
                {REC_X, UP},
        });
        assertDelivered(chord, "only one of the two", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        });
        assertDelivered(chord, "an extra modifier belongs to the guest", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        });
        assertDelivered(chord, "the key before the modifier has no rising edge", new Object[][]{
                {REC_X, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        });
    }

    /** A recording is one more branch: every built-in alias keeps its own name and timing. */
    @Test
    public void theBuiltInAliasesSurviveARecording() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord = chord(REC_MODS, REC_X);

        assertDelivered(chord, "Win+grave, Win+Tab, Alt+Tab, the recording, then a bare tap",
                new Object[][]{
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                        {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                        {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                        {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                        {GlobalHotkeyPolicy.KEY_TAB, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                        {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                        {GlobalHotkeyPolicy.KEY_TAB, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                        {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                        {REC_X, DOWN},
                        {REC_X, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                },
                GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE,
                GlobalHotkeyPolicy.HOTKEY_WIN_TAB,
                GlobalHotkeyPolicy.HOTKEY_ALT_TAB,
                GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD,
                GlobalHotkeyPolicy.HOTKEY_META_SEARCH);
    }

    /** `Ctrl+Tab` is a legal recording: the two Tab aliases simply win whenever they apply. */
    @Test
    public void aRecordedTabChordTheAliasesDoNotOwnStillFires() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord =
                chord(GlobalHotkeyPolicy.MOD_CTRL, GlobalHotkeyPolicy.KEY_TAB);

        assertDelivered(chord, "Ctrl+Tab is the recording", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD);

        assertDelivered(chord, "Win+Tab is still win_tab, not the recording", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);
    }

    // ---------------------------------------------------------------- exclusion from the Win tap

    /**
     * The one order-sensitive pair, now with a recorded `Win` chord: any key pressed while `Win` is
     * held belongs to the chord, so its release can never also toggle the search.
     */
    @Test
    public void aRecordedWinChordIsMutuallyExclusiveWithTheBareWinTap() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord =
                chord(GlobalHotkeyPolicy.MOD_META, REC_X);

        assertDelivered(chord, "Win down, X down, Win up: no tap on that release", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {REC_X, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                {REC_X, UP},
        }, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD);

        assertDelivered(chord, "the next bare tap is a tap again", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD, GlobalHotkeyPolicy.HOTKEY_META_SEARCH);

        assertDelivered(chord, "a Win chord that is not the recording is neither a tap nor the switcher",
                new Object[][]{
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                        {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                        {REC_X, DOWN},
                        {REC_X, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
                        {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                });
    }

    // ---------------------------------------------------------------- the wire value itself

    @Test
    public void theWireChordIsNormalizedBeforeItCanArmAnything() {
        // (0, 0) is the documented "clear": only the built-in aliases remain.
        assertTrue(GlobalHotkeyPolicy.SwitcherChord.normalize(0, 0).isNone());
        // A negative key can never be a rising edge.
        assertTrue(GlobalHotkeyPolicy.SwitcherChord.normalize(GlobalHotkeyPolicy.MOD_META, -1).isNone());
        // An unknown modifier bit would make "exact match" unsatisfiable.
        assertTrue(GlobalHotkeyPolicy.SwitcherChord.normalize(0x10, GlobalHotkeyPolicy.KEY_Q).isNone());
        // The main key may not be a modifier: its own press is the modifier edge.
        assertTrue(GlobalHotkeyPolicy.SwitcherChord.normalize(
                GlobalHotkeyPolicy.MOD_META, GlobalHotkeyPolicy.KEY_LEFTMETA).isNone());
        assertTrue(GlobalHotkeyPolicy.SwitcherChord.normalize(
                GlobalHotkeyPolicy.MOD_CTRL, GlobalHotkeyPolicy.KEY_LEFTSHIFT).isNone());

        GlobalHotkeyPolicy.SwitcherChord ctrlX =
                GlobalHotkeyPolicy.SwitcherChord.normalize(GlobalHotkeyPolicy.MOD_CTRL, REC_X);
        assertFalse(ctrlX.isNone());
        assertEquals(GlobalHotkeyPolicy.MOD_CTRL, ctrlX.modsMask);
        assertEquals(REC_X, ctrlX.keyCode);
        assertEquals("mods=2+key=45", ctrlX.toString());
        assertSame(
                "a cleared recording is the shared NONE instance",
                GlobalHotkeyPolicy.SwitcherChord.NONE,
                GlobalHotkeyPolicy.SwitcherChord.normalize(GlobalHotkeyPolicy.MOD_META, 0));
    }

    /** A machine armed with an unrunnable recording stays silent for that key. */
    @Test
    public void anUnrunnableRecordingNeverFires() {
        AtomicReference<GlobalHotkeyPolicy.SwitcherChord> cleared =
                new AtomicReference<>(GlobalHotkeyPolicy.SwitcherChord.NONE);
        assertDelivered(cleared, "cleared recording, Ctrl+Shift+X", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        });
        assertDelivered(new AtomicReference<>(null), "no supplier value at all", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, DOWN},
                {REC_X, DOWN},
                {REC_X, UP},
                {GlobalHotkeyPolicy.KEY_LEFTSHIFT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        });
    }

    // ---------------------------------------------------------------- harness

    private static AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord(int modsMask, int keyCode) {
        return new AtomicReference<>(
                GlobalHotkeyPolicy.SwitcherChord.normalize(modsMask, keyCode));
    }

    private static void assertDelivered(
            AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord,
            String label,
            Object[][] events,
            String... expected) {
        assertEquals(label, Arrays.asList(expected), feed(chord, events));
    }

    /** Feeds one device stream to the three machines in {@code GlobalHotkeyWatcher}'s order. */
    private static List<String> feed(
            AtomicReference<GlobalHotkeyPolicy.SwitcherChord> chord,
            Object[][] events) {
        GlobalHotkeyPolicy.Chord screenshot = new GlobalHotkeyPolicy.Chord();
        GlobalHotkeyPolicy.SwitcherTab switcher = new GlobalHotkeyPolicy.SwitcherTab(chord::get);
        GlobalHotkeyPolicy.MetaTap metaTap = new GlobalHotkeyPolicy.MetaTap();
        List<String> delivered = new ArrayList<>();
        long nowMs = 10_000L;
        for (Object[] event : events) {
            int code = (Integer) event[0];
            int value = (Integer) event[1];
            nowMs += 40L;
            if (screenshot.onKey(code, value, nowMs)) delivered.add("screenshot");
            String switcherName = switcher.onKey(code, value, nowMs);
            if (switcherName != null) delivered.add(switcherName);
            if (metaTap.onKey(code, value, nowMs)) delivered.add(GlobalHotkeyPolicy.HOTKEY_META_SEARCH);
        }
        return delivered;
    }
}
