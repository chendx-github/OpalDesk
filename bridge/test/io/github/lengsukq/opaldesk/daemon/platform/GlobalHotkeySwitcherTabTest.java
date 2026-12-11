package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * Table-driven tests for the {@code modifier}+{@code Tab} window-switcher machine
 * ({@link GlobalHotkeyPolicy.SwitcherTab}) and for its two neighbours, which are fed the same events
 * by {@code GlobalHotkeyWatcher}.
 *
 * <p>Why the gesture exists at all: {@code PhoneWindowManager} turns {@code Alt+Tab} into
 * {@code APP_SWITCH} before any Activity sees the {@code Tab}, so the emulator acceptance run only
 * ever received {@code 57}/{@code ALT_LEFT} and the system Recents opened instead. {@code Win+Tab} is
 * answered the same way (verified on the emulator with injected kernel events: the Recents opens over
 * our switcher). {@code Win}+grave is the chord with no system meaning at all, evdev sits upstream of
 * that decision, and it is the one channel that works while a guest window owns the keyboard.
 *
 * <p>Every row is one device stream, fed to the three machines in the order the reader uses, and the
 * expectation is the exact list of helper-visible names — which is what makes "a gesture fires
 * exactly once", "{@code Win+Tab} never also fires the bare-{@code Win} tap" and "{@code Ctrl+Alt+Q}
 * is unchanged" one kind of assertion instead of three.
 */
public class GlobalHotkeySwitcherTabTest {

    private static final int DOWN = 1;
    private static final int UP = 0;
    private static final int REPEAT = 2;

    // ---------------------------------------------------------------- switcher gesture

    @Test
    public void everyTabPressWhileWinIsHeldFiresExactlyOneWinTab() {
        assertEvents("one press", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);

        assertEvents("hold and tap again without releasing Win", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);
    }

    @Test
    public void aHeldTabNeverRepeats() {
        assertEvents("kernel autorepeat is one press", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, REPEAT},
                {GlobalHotkeyPolicy.KEY_TAB, REPEAT},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);
    }

    /** {@code Win}+grave: the chord the platform does not answer, so the only one without a conflict. */
    @Test
    public void everyGravePressWhileWinIsHeldFiresExactlyOneWinGrave() {
        assertEvents("one press", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE);

        assertEvents("hold Win and tap grave twice", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE);

        assertEvents("kernel autorepeat is one press", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, REPEAT},
                {GlobalHotkeyPolicy.KEY_GRAVE, REPEAT},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE);

        // Grave is Win-only: no `alt_grave` binding was asked for, so a held Alt must stay silent.
        assertEvents("Alt+grave is not a switcher chord", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
        });
        assertEvents("bare grave and grave-before-Win", new Object[][]{
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        });
    }

    @Test
    public void tabWithoutAHeldModifierIsSilent() {
        assertEvents("bare Tab", new Object[][]{
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
        });
        assertEvents("Tab pressed before Win: no rising edge left to catch", new Object[][]{
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        });
        assertEvents("bare Alt and bare Ctrl", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        });
    }

    @Test
    public void altTabStillFiresTheSwitcherWithTheOtherModifier() {
        assertEvents("Alt+Tab", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
        }, GlobalHotkeyPolicy.HOTKEY_ALT_TAB);

        // Ctrl is not a third binding: Ctrl+Alt+Tab is the same physical Alt+Tab and stays alt_tab.
        assertEvents("Ctrl+Alt+Tab is alt_tab", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, GlobalHotkeyPolicy.HOTKEY_ALT_TAB);

        // Win+Alt+Tab is the primary binding taking precedence, never both names at once.
        assertEvents("Win outranks Alt", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);
    }

    // ---------------------------------------------------------------- mutual exclusion with the Win tap

    /**
     * The {@code Win+Tab} / bare-{@code Win} tap arbitration, which is the one order-sensitive pair:
     * the tap machine must never fire for a gesture whose {@code Win} was used as a modifier.
     */
    @Test
    public void winTabAndBareWinTapAreMutuallyExclusive() {
        assertEvents("bare Win tap stays meta_search", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_META_SEARCH);

        assertEvents("Win down, Tab down, Win up: no tap on that release", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);

        assertEvents("Win down, Tab down, Tab up, Win up", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB);

        assertEvents("the next bare tap is a tap again", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB, GlobalHotkeyPolicy.HOTKEY_META_SEARCH);

        assertEvents("Win down, grave down, Win up: no tap on that release", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE);

        assertEvents("Win+Tab then Win+grave in one hold are two named chords", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_GRAVE, DOWN},
                {GlobalHotkeyPolicy.KEY_GRAVE, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, GlobalHotkeyPolicy.HOTKEY_WIN_TAB, GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE);

        assertEvents("Win+L is neither a tap nor a switcher gesture", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {0x26 /* KEY_L */, DOWN},
                {0x26, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        });
    }

    // ---------------------------------------------------------------- regressions that must not move

    /** {@code Ctrl+Alt+Q} is the pre-existing screenshot chord: one fire per press, no re-fire. */
    @Test
    public void ctrlAltQKeepsItsExactBehaviour() {
        assertEvents("one chord", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, "screenshot");

        assertEvents("a re-press while the chord is held stays silent", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, UP},
                {GlobalHotkeyPolicy.KEY_Q, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
        }, "screenshot");

        assertEvents("Ctrl+Alt+Q never fires a switcher name", new Object[][]{
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, DOWN},
                {GlobalHotkeyPolicy.KEY_LEFTALT, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, DOWN},
                {GlobalHotkeyPolicy.KEY_Q, UP},
                {GlobalHotkeyPolicy.KEY_LEFTALT, UP},
                {GlobalHotkeyPolicy.KEY_LEFTCTRL, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, DOWN},
                {GlobalHotkeyPolicy.KEY_TAB, UP},
                {GlobalHotkeyPolicy.KEY_LEFTMETA, UP},
        }, "screenshot", GlobalHotkeyPolicy.HOTKEY_WIN_TAB);
    }

    // ---------------------------------------------------------------- harness

    /** Pushes {@code expected} as the exact delivery order for the given device stream. */
    private static void assertEvents(String label, Object[][] events, String... expected) {
        assertEquals(label, Arrays.asList(expected), feed(events));
    }

    /**
     * Feeds one device stream to the three machines in {@code GlobalHotkeyWatcher}'s order and
     * collects the names a helper would receive.
     */
    private static List<String> feed(Object[][] events) {
        GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
        GlobalHotkeyPolicy.SwitcherTab switcher = new GlobalHotkeyPolicy.SwitcherTab();
        GlobalHotkeyPolicy.MetaTap metaTap = new GlobalHotkeyPolicy.MetaTap();
        List<String> delivered = new ArrayList<>();
        long nowMs = 10_000L;
        for (Object[] event : events) {
            int code = (Integer) event[0];
            int value = (Integer) event[1];
            nowMs += 40L;
            if (chord.onKey(code, value, nowMs)) delivered.add("screenshot");
            String switcherName = switcher.onKey(code, value, nowMs);
            if (switcherName != null) delivered.add(switcherName);
            if (metaTap.onKey(code, value, nowMs)) delivered.add(GlobalHotkeyPolicy.HOTKEY_META_SEARCH);
        }
        return delivered;
    }
}
