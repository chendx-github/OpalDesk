package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * JVM tests for the shell-side {@code Ctrl+Alt+Q} hotkey rules (issue #14): node discovery on both
 * documented sources, the keyboard-capability filter, {@code input_event} decoding on both word
 * sizes, and the single-device chord state machine including its negative samples.
 */
public class GlobalHotkeyPolicyTest {

    /** KEY bitmap with only Q (bit 16), LEFTCTRL (29) and LEFTALT (56) set: 0x0100000020010000. */
    private static final String CHORD_ONLY_BITMAP = "100000020010000";
    /** Same chord plus RIGHTCTRL (bit 65) and RIGHTALT (bit 100) in the second word. */
    private static final String BOTH_HANDS_BITMAP = "0 0 0 0 0 1200000000 100000020010000";

    // ---------------------------------------------------------------- /proc/bus/input/devices

    /**
     * Real-shaped {@code /proc/bus/input/devices}: KEY is a hex bitmap with the most significant word
     * printed left-most, so bit N lives in word {@code len-1-N/64} at bit {@code N%64}.
     */
    private static String procDump() {
        return "I: Bus=0003 Vendor=046d Product=c52b Version=0111\n"
                + "N: Name=\"USB Keyboard\"\n"
                + "P: Phys=usb-0000:00:14.0-1/input0\n"
                + "H: Handlers=sysrq kbd leds event4\n"
                + "B: PROP=0\n"
                + "B: EV=120013\n"
                // Least significant word on the right holds Q(bit 16), LEFTCTRL(29) and LEFTALT(56).
                + "B: KEY=0 0 0 0 0 " + CHORD_ONLY_BITMAP + "\n"
                + "\n"
                + "I: Bus=0003 Vendor=1b96 Product=0007 Version=0111\n"
                + "N: Name=\"touchpanel\"\n"
                + "H: Handlers=event6\n"
                + "B: KEY=400 0 0 0 0 0\n"
                + "\n"
                + "I: Bus=0001 Vendor=0000 Product=0000 Version=0000\n"
                + "N: Name=\"gpio-keys\"\n"
                + "H: Handlers=kbd event2\n"
                + "B: KEY=10000000000 0 0 0 0 0\n";
    }

    @Test
    public void parsesProcDevicesAndKeepsOnlyDevicesThatDeclareTheWholeChord() {
        List<GlobalHotkeyPolicy.DeviceNode> nodes = GlobalHotkeyPolicy.parseProcBusInputDevices(procDump());
        assertEquals(3, nodes.size());
        GlobalHotkeyPolicy.DeviceNode keyboard = nodes.get(0);
        assertEquals("/dev/input/event4", keyboard.path);
        assertEquals("USB Keyboard", keyboard.name);
        assertTrue(keyboard.hasQ);
        assertTrue(keyboard.hasCtrl);
        assertTrue(keyboard.hasAlt);
        assertTrue(keyboard.isEligible());
        // A touch panel and a GPIO key node cannot produce the chord and must not be opened.
        assertFalse(nodes.get(1).isEligible());
        assertFalse(nodes.get(2).isEligible());
    }

    @Test
    public void excludesOpalDeskOwnVirtualKeyboard() {
        String dump = "N: Name=\"OpalDesk Virtual Keyboard 4\"\n"
                + "H: Handlers=event9\n"
                + "B: KEY=0 0 0 0 0 " + CHORD_ONLY_BITMAP + "\n";
        List<GlobalHotkeyPolicy.DeviceNode> nodes = GlobalHotkeyPolicy.parseProcBusInputDevices(dump);
        assertEquals(1, nodes.size());
        assertTrue(nodes.get(0).hasQ && nodes.get(0).hasCtrl && nodes.get(0).hasAlt);
        assertTrue(nodes.get(0).isOwnDevice());
        assertFalse("reading our own injected keys back would re-trigger the hotkey", nodes.get(0).isEligible());
    }

    @Test
    public void keyBitmapLookupUsesMostSignificantWordFirst() {
        // 448-bit bitmap as printed by the kernel: most significant word left-most.
        String leftHandOnly = "0 0 0 0 0 " + CHORD_ONLY_BITMAP;
        assertTrue(GlobalHotkeyPolicy.hasKeyBitmapBit(leftHandOnly, GlobalHotkeyPolicy.KEY_Q));
        assertTrue(GlobalHotkeyPolicy.hasKeyBitmapBit(leftHandOnly, GlobalHotkeyPolicy.KEY_LEFTCTRL));
        assertTrue(GlobalHotkeyPolicy.hasKeyBitmapBit(leftHandOnly, GlobalHotkeyPolicy.KEY_LEFTALT));
        assertFalse(GlobalHotkeyPolicy.hasKeyBitmapBit(leftHandOnly, GlobalHotkeyPolicy.KEY_RIGHTCTRL));
        assertFalse(GlobalHotkeyPolicy.hasKeyBitmapBit(leftHandOnly, GlobalHotkeyPolicy.KEY_RIGHTALT));

        assertTrue(GlobalHotkeyPolicy.hasKeyBitmapBit(BOTH_HANDS_BITMAP, GlobalHotkeyPolicy.KEY_RIGHTCTRL));
        assertTrue(GlobalHotkeyPolicy.hasKeyBitmapBit(BOTH_HANDS_BITMAP, GlobalHotkeyPolicy.KEY_RIGHTALT));

        // Out-of-range lookups (bitmap shorter than the code) are simply false, never an exception.
        assertFalse(GlobalHotkeyPolicy.hasKeyBitmapBit("0", 500));
        assertFalse(GlobalHotkeyPolicy.hasKeyBitmapBit("", GlobalHotkeyPolicy.KEY_Q));
        assertFalse(GlobalHotkeyPolicy.hasKeyBitmapBit("zzz", GlobalHotkeyPolicy.KEY_Q));
    }

    // ---------------------------------------------------------------- getevent -pl fallback

    @Test
    public void parsesGeteventLabelFormAndWrappedCapabilityLines() {
        String dump = "add device 1: /dev/input/event4\n"
                + "  name:     \"USB Keyboard\"\n"
                + "  events:\n"
                + "    KEY (0001): KEY_ESC KEY_1 KEY_2 KEY_3 KEY_4 KEY_5 KEY_6 KEY_7\n"
                + "                KEY_8 KEY_9 KEY_0 KEY_MINUS KEY_EQUAL KEY_BACKSPACE\n"
                + "                KEY_LEFTCTRL KEY_LEFTALT KEY_Q\n"
                + "    ABS (0003): 0035  : value 0, min 0, max 32767\n"
                + "add device 2: /dev/input/event6\n"
                + "  name:     \"touchpanel\"\n"
                + "  events:\n"
                + "    KEY (0001): KEY_VOLUMEUP KEY_VOLUMEDOWN\n";
        List<GlobalHotkeyPolicy.DeviceNode> nodes = GlobalHotkeyPolicy.parseGeteventProbe(dump);
        assertEquals(2, nodes.size());
        assertTrue(nodes.get(0).isEligible());
        assertEquals("/dev/input/event4", nodes.get(0).path);
        assertFalse(nodes.get(1).isEligible());
    }

    @Test
    public void parsesGeteventNumericForm() {
        // `getevent -p` prints numbers instead of KEY_* labels.
        String dump = "add device 1: /dev/input/event4\n"
                + "  name:     \"USB Keyboard\"\n"
                + "  events:\n"
                + "    KEY (0001): 0001 0002 0010 001d 0038\n";
        List<GlobalHotkeyPolicy.DeviceNode> nodes = GlobalHotkeyPolicy.parseGeteventProbe(dump);
        assertEquals(1, nodes.size());
        assertTrue(nodes.get(0).isEligible());
    }

    @Test
    public void toleratesEmptyAndGarbageDumps() {
        assertTrue(GlobalHotkeyPolicy.parseProcBusInputDevices(null).isEmpty());
        assertTrue(GlobalHotkeyPolicy.parseProcBusInputDevices("").isEmpty());
        assertTrue(GlobalHotkeyPolicy.parseGeteventProbe(null).isEmpty());
        assertTrue(GlobalHotkeyPolicy.parseGeteventProbe("garbage without devices\n").isEmpty());
    }

    // ---------------------------------------------------------------- input_event decoding

    private static byte[] record(int type, int code, int value, int recordBytes) {
        ByteBuffer bb = ByteBuffer.allocate(recordBytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < recordBytes - 8; i++) bb.put((byte) i); // fake timeval
        bb.putShort((short) type);
        bb.putShort((short) code);
        bb.putInt(value);
        return bb.array();
    }

    @Test
    public void decodesKeyRecordsOn64And32BitLayouts() {
        GlobalHotkeyPolicy.Record record = new GlobalHotkeyPolicy.Record();
        assertTrue(GlobalHotkeyPolicy.decodeRecord(
                record(GlobalHotkeyPolicy.EV_KEY, GlobalHotkeyPolicy.KEY_Q, 1, 24), 0, 24, record));
        assertEquals(GlobalHotkeyPolicy.EV_KEY, record.type);
        assertEquals(GlobalHotkeyPolicy.KEY_Q, record.code);
        assertEquals(1, record.value);

        assertTrue(GlobalHotkeyPolicy.decodeRecord(
                record(GlobalHotkeyPolicy.EV_KEY, GlobalHotkeyPolicy.KEY_LEFTCTRL, 0, 16), 0, 16, record));
        assertEquals(GlobalHotkeyPolicy.KEY_LEFTCTRL, record.code);
        assertEquals(0, record.value);
    }

    @Test
    public void rejectsShortBuffersAndZeroWidthRecords() {
        GlobalHotkeyPolicy.Record record = new GlobalHotkeyPolicy.Record();
        assertFalse(GlobalHotkeyPolicy.decodeRecord(new byte[8], 0, 24, record));
        assertFalse(GlobalHotkeyPolicy.decodeRecord(record(1, 16, 1, 24), 0, 0, record));
        assertFalse(GlobalHotkeyPolicy.decodeRecord(null, 0, 24, record));
    }

    // ---------------------------------------------------------------- chord state machine

    @Test
    public void firesOnlyOnTheRisingEdgeOfQWithBothModifiersOnTheSameDevice() {
        GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
        long t = 1_000L;
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 20));
        assertTrue(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 40));
        // Holding the chord must not repeat, and the kernel autorepeat (value=2) is dropped.
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 2, t + 200));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 300));
        // Release everything, then the chord is armed again.
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 0, t + 400));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 0, t + 420));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 0, t + 440));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t + 1_000));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 1_010));
        assertTrue(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 1_020));
    }

    @Test
    public void ignoresBareKeysAndIncompleteChords() {
        long t = 5_000L;
        GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 0, t + 10));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t + 20));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 30)); // CTRL+Q only
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 0, t + 40));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 0, t + 50));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 60));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 70)); // ALT+Q only
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 0, t + 80));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 0, t + 90));
        // Not part of the chord at all.
        assertFalse(chord.onKey(0x1E /* KEY_A */, 1, t + 100));
    }

    @Test
    public void ignoresChordThatStartedLongBeforeQ() {
        GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
        long t = 9_000L;
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 10));
        assertFalse(chord.onKey(
                GlobalHotkeyPolicy.KEY_Q, 1, t + GlobalHotkeyPolicy.CHORD_WINDOW_MS + 1L));
    }

    @Test
    public void debouncesASecondCompleteChordInsideTheDebounceWindow() {
        GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
        long t = 20_000L;
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 5));
        assertTrue(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 10));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 0, t + 20));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 0, t + 25));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 0, t + 30));
        // Second chord starting 200ms later: inside DEBOUNCE_MS, so it must not fire again.
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t + 200));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 205));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 210));
        // Past the debounce window the next chord fires again.
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 0, t + 220));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 0, t + 225));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 0, t + 230));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1, t + 600));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_LEFTALT, 1, t + 605));
        assertTrue(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 610));
    }

    @Test
    public void rightHandModifiersProduceTheSameChord() {
        GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
        long t = 40_000L;
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_RIGHTCTRL, 1, t));
        assertFalse(chord.onKey(GlobalHotkeyPolicy.KEY_RIGHTALT, 1, t + 10));
        assertTrue(chord.onKey(GlobalHotkeyPolicy.KEY_Q, 1, t + 20));
    }
}
