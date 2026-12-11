package io.github.lengsukq.opaldesk.daemon.platform;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Pure JVM-testable rules behind {@link GlobalHotkeyWatcher}: evdev node discovery parsing,
 * keyboard-capability filtering, {@code input_event} decoding and the two single-device state
 * machines for the focus-independent named hotkeys ({@code screenshot} = {@code Ctrl+Alt+Q},
 * {@code meta_search} = a bare {@code Win}/{@code Meta} tap, issue #14).
 *
 * <p>Nothing here touches {@code /dev}, {@code /proc} or a thread: the watcher owns all I/O so
 * these rules can be unit tested on the JVM exactly like {@code HostScreenWakeMonitor}'s dump
 * parser and {@code DoubleTapWakeDetector}'s record decoder.
 */
public final class GlobalHotkeyPolicy {

    public static final int EV_KEY = 0x01;

    /** Linux {@code KEY_*} codes (identical on 32/64-bit kernels; only the record width differs). */
    public static final int KEY_Q = 16;
    public static final int KEY_TAB = 15;
    public static final int KEY_GRAVE = 41;
    public static final int KEY_LEFTCTRL = 29;
    public static final int KEY_RIGHTCTRL = 97;
    public static final int KEY_LEFTALT = 56;
    public static final int KEY_RIGHTALT = 100;
    public static final int KEY_LEFTMETA = 125;
    public static final int KEY_RIGHTMETA = 126;
    public static final int KEY_LEFTSHIFT = 42;
    public static final int KEY_RIGHTSHIFT = 54;

    /**
     * Name of the focus-independent named hotkeys delivered to the helper. {@code screenshot}
     * mirrors {@code BridgeProtocol.HOTKEY_SCREENSHOT}; {@code meta_search} must stay in sync with
     * the helper's {@code BridgeClientGlobalHotkey.HOTKEY_NAME_META_SEARCH}.
     */
    public static final String HOTKEY_META_SEARCH = "meta_search";

    /**
     * Name of the switcher gestures delivered to the helper: {@code Win+Tab} and {@code Alt+Tab}.
     * They must stay in sync with the helper's {@code HOTKEY_NAME_WIN_TAB} / {@code HOTKEY_NAME_ALT_TAB}.
     *
     * <p>{@code Win+Tab} is the primary binding because {@code PhoneWindowManager} has no default for
     * it. {@code Alt+Tab} is kept because people reach for it out of habit, but the platform also
     * turns that chord into {@code APP_SWITCH} and opens the system Recents: this reader is a passive
     * evdev listener and cannot consume the keys, so both switchers may appear at once.
     */
    public static final String HOTKEY_WIN_TAB = "win_tab";
    public static final String HOTKEY_ALT_TAB = "alt_tab";
    /**
     * {@code Win}+{@code `} — the only switcher chord the platform does not answer itself.
     *
     * <p>Measured on the emulator with injected kernel events: {@code Win+Tab} opens the system
     * Recents exactly like {@code Alt+Tab} (the Recents cards even show our own windows), while
     * {@code Win}+grave produces no system reaction at all. So {@code win_tab} and {@code alt_tab}
     * stay as aliases for the users who asked for them, and {@code win_grave} is the chord that
     * owns the switcher exclusively.
     */
    public static final String HOTKEY_WIN_GRAVE = "win_grave";
    /**
     * The chord the user recorded in the settings page ({@code TX_SET_SWITCHER_CHORD}). It is a fourth
     * way into the same {@link SwitcherTab} machine, not a fourth gesture: the built-in three keep
     * working, and the helper cannot tell the names apart.
     *
     * <p>Must stay in sync with the helper's
     * {@code BridgeClientGlobalHotkey.HOTKEY_NAME_SWITCHER_CHORD}.
     */
    public static final String HOTKEY_SWITCHER_CHORD = "switcher_chord";

    // ---- Recorded-chord modifier mask (TX_SET_SWITCHER_CHORD) ----
    // Bit values travel on the wire, so they must stay byte-identical to the helper's
    // SwitcherChordMods, which in turn reuses the fork's existing InputBindingRule.META_* bits rather
    // than inventing a second modifier convention (asserted literally on both sides).
    public static final int MOD_ALT = 1;
    public static final int MOD_CTRL = 2;
    public static final int MOD_SHIFT = 4;
    public static final int MOD_META = 8;
    public static final int MOD_ALL = MOD_ALT | MOD_CTRL | MOD_SHIFT | MOD_META;

    /**
     * A bare {@code Meta} press only toggles the software search when it is a tap: holding the key
     * (system-wide Super behaviour, IME switching) must stay silent.
     */
    public static final long META_TAP_WINDOW_MS = 500L;

    /** Linux {@code struct input_event} size: {@code timeval}(16/8) + type(2) + code(2) + value(4). */
    public static final int RECORD_BYTES_64 = 24;
    public static final int RECORD_BYTES_32 = 16;

    /**
     * The chord must complete inside this window: holding CTRL for a while and then pressing Q (or
     * a partially-delivered chord) must not fire a marquee.
     */
    public static final long CHORD_WINDOW_MS = 800L;
    /** Repeat holds and any duplicated delivery must not fire twice for one physical press. */
    public static final long DEBOUNCE_MS = 300L;

    /**
     * The daemon's own {@code /dev/uhid} keyboards are named {@code OpalDesk Virtual Keyboard <id>}.
     * Reading their injected keys back would make the hotkey re-trigger itself.
     */
    private static final String OWN_DEVICE_NAME_MARKER = "opaldesk";

    private GlobalHotkeyPolicy() {}

    /** One evdev node plus the KEY capabilities that decide whether it can produce the chord. */
    public static final class DeviceNode {
        public final String path;
        public final String name;
        public final boolean hasQ;
        public final boolean hasCtrl;
        public final boolean hasAlt;
        public final boolean hasMeta;

        public DeviceNode(
                String path, String name, boolean hasQ, boolean hasCtrl, boolean hasAlt, boolean hasMeta) {
            this.path = (path != null) ? path.trim() : "";
            this.name = (name != null) ? name.trim() : "";
            this.hasQ = hasQ;
            this.hasCtrl = hasCtrl;
            this.hasAlt = hasAlt;
            this.hasMeta = hasMeta;
        }

        /** True when this node can produce the whole {@code Ctrl+Alt+Q} chord. */
        public boolean supportsScreenshotChord() {
            return hasQ && hasCtrl && hasAlt;
        }

        /** True when this node can produce a bare {@code Win} tap. */
        public boolean supportsMetaTap() {
            return hasMeta;
        }

        /**
         * True when this node can produce at least one named hotkey and is not one of our own UHID
         * devices: a node that only lacks {@code META} still serves the screenshot chord.
         */
        public boolean isEligible() {
            return (supportsScreenshotChord() || supportsMetaTap()) && !isOwnDeviceName(name);
        }

        public boolean isOwnDevice() {
            return isOwnDeviceName(name);
        }

        @Override
        public String toString() {
            return path + "=" + name;
        }
    }

    /**
     * The switcher chord the user recorded: a modifier mask ({@link #MOD_SHIFT}..{@link #MOD_META}) plus
     * an <b>evdev</b> {@code KEY_*} code, because this machine is fed by {@code /dev/input} records.
     *
     * <p>{@link #normalize(int, int)} is the only constructor the wire path uses, so a config that can
     * never fire (a bare modifier as the main key, an out-of-range mask) degrades to "no recording"
     * instead of arming a machine that can only misfire.
     */
    public static final class SwitcherChord {
        /** No recording: only the built-in {@code win_grave} / {@code win_tab} / {@code alt_tab}. */
        public static final SwitcherChord NONE = new SwitcherChord(0, 0);

        public final int modsMask;
        public final int keyCode;

        private SwitcherChord(int modsMask, int keyCode) {
            this.modsMask = modsMask;
            this.keyCode = keyCode;
        }

        /**
         * @return the chord to arm, or {@link #NONE} for "clear" ({@code keyCode <= 0}) and for every
         *         config a rising edge can never turn into a switcher chord: an unknown modifier bit, or
         *         a main key that is itself a modifier (its own press is the modifier edge).
         */
        public static SwitcherChord normalize(int modsMask, int keyCode) {
            if (keyCode <= 0) return NONE;
            if ((modsMask & ~MOD_ALL) != 0) return NONE;
            if (isModifierKeyCode(keyCode)) return NONE;
            return new SwitcherChord(modsMask, keyCode);
        }

        public boolean isNone() {
            return keyCode <= 0;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof SwitcherChord)) return false;
            SwitcherChord chord = (SwitcherChord) other;
            return modsMask == chord.modsMask && keyCode == chord.keyCode;
        }

        @Override
        public int hashCode() {
            return modsMask * 100_003 + keyCode;
        }

        @Override
        public String toString() {
            return isNone() ? "none" : ("mods=" + modsMask + "+key=" + keyCode);
        }
    }

    public static boolean isModifierKeyCode(int code) {
        return code == KEY_LEFTCTRL || code == KEY_RIGHTCTRL
                || code == KEY_LEFTALT || code == KEY_RIGHTALT
                || code == KEY_LEFTMETA || code == KEY_RIGHTMETA
                || code == KEY_LEFTSHIFT || code == KEY_RIGHTSHIFT;
    }

    /** One mutable {@code input_event} decode target; reused per read chunk to stay allocation-free. */
    public static final class Record {
        public int type;
        public int code;
        public int value;
    }

    public static boolean isOwnDeviceName(String name) {
        return name != null && name.toLowerCase(Locale.US).contains(OWN_DEVICE_NAME_MARKER);
    }

    /**
     * Decodes one Linux {@code struct input_event}. {@code type}/{@code code} live at the fixed
     * distance from the end of the record on both word sizes ({@code type} at -8/-6, {@code code} at
     * -6/-4, {@code value} at -4), which is why the same code works for 32-bit and 64-bit kernels.
     */
    public static boolean decodeRecord(byte[] buf, int offset, int recordBytes, Record out) {
        if (buf == null || out == null || recordBytes <= 8) return false;
        if (offset < 0 || offset + recordBytes > buf.length) return false;
        ByteBuffer bb = ByteBuffer.wrap(buf, offset + recordBytes - 8, 8).order(ByteOrder.LITTLE_ENDIAN);
        // Relative reads: the buffer already starts at the record tail for both word sizes.
        out.type = bb.getShort() & 0xFFFF;
        out.code = bb.getShort() & 0xFFFF;
        out.value = bb.getInt();
        return true;
    }

    // ---------------------------------------------------------------- node discovery

    /**
     * Parses {@code /proc/bus/input/devices}. Every block carries {@code N: Name=},
     * {@code H: Handlers=} (event node) and {@code B: KEY=} (a hex capability bitmap whose most
     * significant word is printed left-most).
     *
     * @return every block that has an event node; capability filtering is left to
     *         {@link DeviceNode#isEligible()} so skip reasons stay loggable.
     */
    public static List<DeviceNode> parseProcBusInputDevices(String text) {
        List<DeviceNode> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        String name = null;
        String handlers = null;
        String keyBits = null;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                addProcBlock(out, name, handlers, keyBits);
                name = null;
                handlers = null;
                keyBits = null;
            } else if (line.startsWith("N: Name=")) {
                name = unquote(line.substring("N: Name=".length()).trim());
            } else if (line.startsWith("H: Handlers=")) {
                handlers = line.substring("H: Handlers=".length()).trim();
            } else if (line.startsWith("B: KEY=")) {
                keyBits = line.substring("B: KEY=".length()).trim();
            }
        }
        addProcBlock(out, name, handlers, keyBits);
        return out;
    }

    private static void addProcBlock(List<DeviceNode> out, String name, String handlers, String keyBits) {
        if (name == null || handlers == null) return;
        int start = handlers.indexOf("event");
        if (start < 0) return;
        int end = start + "event".length();
        while (end < handlers.length() && Character.isDigit(handlers.charAt(end))) end++;
        if (end == start + "event".length()) return;
        out.add(new DeviceNode(
                "/dev/input/" + handlers.substring(start, end),
                name,
                hasKeyBitmapBit(keyBits, KEY_Q),
                hasKeyBitmapBit(keyBits, KEY_LEFTCTRL) || hasKeyBitmapBit(keyBits, KEY_RIGHTCTRL),
                hasKeyBitmapBit(keyBits, KEY_LEFTALT) || hasKeyBitmapBit(keyBits, KEY_RIGHTALT),
                hasKeyBitmapBit(keyBits, KEY_LEFTMETA) || hasKeyBitmapBit(keyBits, KEY_RIGHTMETA)));
    }

    /**
     * {@code B: KEY=} bitmap lookup: words are hex, space separated, most significant word left-most,
     * 64 bits per word.
     */
    public static boolean hasKeyBitmapBit(String keyBits, int code) {
        if (keyBits == null || keyBits.isEmpty() || code < 0) return false;
        String[] words = keyBits.trim().split("\\s+");
        int index = words.length - 1 - (code / 64);
        if (index < 0 || index >= words.length) return false;
        try {
            long word = Long.parseUnsignedLong(words[index], 16);
            return (word & (1L << (code % 64))) != 0L;
        } catch (NumberFormatException malformed) {
            return false;
        }
    }

    /**
     * Parses {@code getevent -p}/{@code -pl} output (fallback when the shell domain cannot read
     * {@code /proc/bus/input/devices}). Accepts both the label form ({@code KEY_Q}) and the numeric
     * form ({@code 0010}) since the tool swaps them depending on {@code -l}.
     */
    public static List<DeviceNode> parseGeteventProbe(String text) {
        List<DeviceNode> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        String device = null;
        String name = "";
        boolean hasQ = false;
        boolean hasCtrl = false;
        boolean hasAlt = false;
        boolean hasMeta = false;
        boolean inKeySection = false;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("add device")) {
                addGeteventBlock(out, device, name, hasQ, hasCtrl, hasAlt, hasMeta);
                int slash = line.indexOf("/dev/input/");
                device = (slash >= 0) ? line.substring(slash).trim() : null;
                name = "";
                hasQ = false;
                hasCtrl = false;
                hasAlt = false;
                hasMeta = false;
                inKeySection = false;
                continue;
            }
            if (device == null) continue;
            if (line.startsWith("name:")) {
                name = unquote(line.substring("name:".length()).trim());
                inKeySection = false;
            } else if (line.startsWith("KEY")) {
                inKeySection = true;
                hasQ |= hasToken(line, "KEY_Q", "0010");
                hasCtrl |= hasToken(line, "KEY_LEFTCTRL", "001d") || hasToken(line, "KEY_RIGHTCTRL", "0061");
                hasAlt |= hasToken(line, "KEY_LEFTALT", "0038") || hasToken(line, "KEY_RIGHTALT", "0064");
                hasMeta |= hasToken(line, "KEY_LEFTMETA", "007d") || hasToken(line, "KEY_RIGHTMETA", "007e");
            } else if (inKeySection && !line.isEmpty() && !line.contains(":")) {
                // Long capability tables wrap onto continuation lines that only carry key names.
                hasQ |= hasToken(line, "KEY_Q", "0010");
                hasCtrl |= hasToken(line, "KEY_LEFTCTRL", "001d") || hasToken(line, "KEY_RIGHTCTRL", "0061");
                hasAlt |= hasToken(line, "KEY_LEFTALT", "0038") || hasToken(line, "KEY_RIGHTALT", "0064");
                hasMeta |= hasToken(line, "KEY_LEFTMETA", "007d") || hasToken(line, "KEY_RIGHTMETA", "007e");
            } else if (!line.isEmpty()) {
                inKeySection = false;
            }
        }
        addGeteventBlock(out, device, name, hasQ, hasCtrl, hasAlt, hasMeta);
        return out;
    }

    private static void addGeteventBlock(
            List<DeviceNode> out,
            String device,
            String name,
            boolean hasQ,
            boolean hasCtrl,
            boolean hasAlt,
            boolean hasMeta) {
        if (device == null || !device.startsWith("/dev/input/event")) return;
        out.add(new DeviceNode(device, name, hasQ, hasCtrl, hasAlt, hasMeta));
    }

    private static boolean hasToken(String line, String... candidates) {
        if (line == null || line.isEmpty()) return false;
        String[] tokens = line.split("[\\s:]+");
        for (String raw : tokens) {
            String token = raw.replace("*", "").replace(",", "").trim();
            if (token.isEmpty()) continue;
            for (String candidate : candidates) {
                if (candidate.equalsIgnoreCase(token)) return true;
            }
        }
        return false;
    }

    private static String unquote(String text) {
        if (text == null) return "";
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            return text.substring(1, text.length() - 1);
        }
        return text;
    }

    // ---------------------------------------------------------------- chord state machine

    /**
     * Per-device {@code Ctrl+Alt+Q} chord state machine.
     *
     * <p>Negative samples that must stay silent: bare Q, bare CTRL, bare ALT, CTRL+Q, ALT+Q, the
     * same chord split across two devices, an autorepeat ({@code value=2}), a chord that starts more
     * than {@link #CHORD_WINDOW_MS} before Q, and a re-press of Q while the chord is still held.
     * The machine re-arms only after every key of the chord is released.
     */
    public static final class Chord {
        private boolean ctrlLeft;
        private boolean ctrlRight;
        private boolean altLeft;
        private boolean altRight;
        private boolean q;
        private long modifiersDownAtMs;
        private long lastFireMs;
        private boolean armed = true;

        /**
         * Feeds one {@code EV_KEY} event.
         *
         * @return true only on the rising edge of Q with CTRL+ALT held on this same device.
         */
        public boolean onKey(int code, int value, long nowMs) {
            if (value != 0 && value != 1) return false; // 2 = kernel autorepeat: never re-fires
            boolean down = value == 1;
            boolean isCtrl = code == KEY_LEFTCTRL || code == KEY_RIGHTCTRL;
            boolean isAlt = code == KEY_LEFTALT || code == KEY_RIGHTALT;
            boolean isQ = code == KEY_Q;
            if (!isCtrl && !isAlt && !isQ) return false;

            boolean hadModifier = ctrl() || alt();
            if (code == KEY_LEFTCTRL) ctrlLeft = down;
            else if (code == KEY_RIGHTCTRL) ctrlRight = down;
            else if (code == KEY_LEFTALT) altLeft = down;
            else if (code == KEY_RIGHTALT) altRight = down;
            else q = down;
            // The chord window starts on the first modifier press; no SYN dependency because some
            // nodes drop SYN_REPORT.
            if (!hadModifier && (ctrl() || alt())) modifiersDownAtMs = nowMs;

            boolean fire = false;
            if (isQ && down && armed && ctrl() && alt()) {
                long sinceModifiers = nowMs - modifiersDownAtMs;
                long sinceFire = nowMs - lastFireMs;
                if (sinceModifiers <= CHORD_WINDOW_MS && sinceFire >= DEBOUNCE_MS) {
                    lastFireMs = nowMs;
                    armed = false;
                    fire = true;
                }
            }
            if (!armed && !ctrl() && !alt() && !q) armed = true;
            return fire;
        }

        private boolean ctrl() {
            return ctrlLeft || ctrlRight;
        }

        private boolean alt() {
            return altLeft || altRight;
        }
    }

    /**
     * Per-device modifier + chord-key machine for the window switcher.
     *
     * <p>Fires on the <b>rising edge of the chord key while a modifier is already down</b> on the same
     * device:
     * <ul>
     *   <li>{@code Win+Tab} → {@link #HOTKEY_WIN_TAB}, {@code Alt+Tab} → {@link #HOTKEY_ALT_TAB}
     *       ({@code Win} outranks {@code Alt} when both are held);</li>
     *   <li>{@code Win}+{@code `} → {@link #HOTKEY_WIN_GRAVE}. Grave is <b>Win-only</b>: it exists
     *       because it is the one chord the platform does not consume, so inventing an
     *       {@code Alt}+grave binding would only add a key nobody asked for.</li>
     * </ul>
     *
     * <p>Negative samples that must stay silent: a bare chord key, a bare modifier, the chord key
     * pressed <em>before</em> the modifier (no rising edge left to catch), the kernel autorepeat
     * ({@code value=2}), and a second press while the first one is still held. It re-arms on the
     * chord key's release, so holding the modifier and tapping the key walks the switcher like
     * Windows.
     *
     * <p>Every chord here is mutually exclusive with the bare-{@code Win} tap ({@code meta_search})
     * and the exclusion lives in {@link MetaTap}: it marks any other key pressed while {@code Meta}
     * is held as a chord, so the {@code Meta} release of a {@code Win+...} chord can never also fire
     * a tap.
     *
     * <p><b>Recorded chord.</b> The same machine also answers the chord the user recorded in the
     * settings page ({@link SwitcherChord}, supplied through {@code recordedChord} so a settings change
     * applies to the readers already running). It is one more branch, not a second gesture:
     * <ul>
     *   <li>the built-in chords above are evaluated <em>first</em> and keep their names, so recording
     *       {@code Win}+{@code `} or {@code Win+Tab} can never change what those keys already did;</li>
     *   <li>a recorded chord fires only when the modifier set matches <em>exactly</em> — an extra
     *       {@code Shift} is a different chord and belongs to the guest, which is the one rule that
     *       keeps a recording from swallowing keys the user never asked for;</li>
     *   <li>the {@code MetaTap} exclusion above holds for it unchanged: any recorded chord with
     *       {@code Win} in it stamps {@code otherKeySeen} on the tap machine, so it can never also fire
     *       {@code meta_search}.</li>
     * </ul>
     */
    public static final class SwitcherTab {
        private final Supplier<SwitcherChord> recordedChord;
        private boolean altLeft;
        private boolean altRight;
        private boolean metaLeft;
        private boolean metaRight;
        private boolean ctrlLeft;
        private boolean ctrlRight;
        private boolean shiftLeft;
        private boolean shiftRight;
        private boolean tab;
        private boolean grave;
        /** Edge state of the recorded chord's main key; the key code may change between events. */
        private int recordedCode = -1;
        private boolean recordedDown;

        /** No recorded chord: exactly the three built-in aliases. */
        public SwitcherTab() {
            this(null);
        }

        /**
         * @param recordedChord re-read on every event, so {@code TX_SET_SWITCHER_CHORD} takes effect on
         *                       the reader threads that are already blocked in {@code read()}. May be
         *                       {@code null} or return {@link SwitcherChord#NONE}.
         */
        public SwitcherTab(Supplier<SwitcherChord> recordedChord) {
            this.recordedChord = recordedChord;
        }

        /**
         * Feeds one {@code EV_KEY} event.
         *
         * <p>No time window applies (unlike {@link Chord}): the chord-key edge together with the
         * already held modifier <em>is</em> the whole gesture, and a switcher modifier is legitimately
         * held for minutes while the row is walked. {@code nowMs} keeps the signature of the other
         * machines for the reader loop.
         *
         * @return the hotkey name this event completed, or {@code null} for every other event
         */
        public String onKey(int code, int value, long nowMs) {
            if (value != 0 && value != 1) return null; // 2 = kernel autorepeat: a held key is one step
            boolean down = value == 1;
            if (code == KEY_TAB) {
                boolean wasDown = tab;
                tab = down;
                if (down && !wasDown) {
                    if (meta()) return HOTKEY_WIN_TAB;
                    if (alt()) return HOTKEY_ALT_TAB;
                }
                // A recorded Ctrl+Tab (or any Tab chord the two aliases do not own) still belongs to
                // the same machine; the aliases above simply win whenever they apply.
                return recordedChordKey(code, down);
            }
            if (code == KEY_GRAVE) {
                boolean wasDown = grave;
                grave = down;
                if (down && !wasDown && meta()) return HOTKEY_WIN_GRAVE;
                return recordedChordKey(code, down);
            }
            if (code == KEY_LEFTALT) altLeft = down;
            else if (code == KEY_RIGHTALT) altRight = down;
            else if (code == KEY_LEFTMETA) metaLeft = down;
            else if (code == KEY_RIGHTMETA) metaRight = down;
            else if (code == KEY_LEFTCTRL) ctrlLeft = down;
            else if (code == KEY_RIGHTCTRL) ctrlRight = down;
            else if (code == KEY_LEFTSHIFT) shiftLeft = down;
            else if (code == KEY_RIGHTSHIFT) shiftRight = down;
            return recordedChordKey(code, down);
        }

        /**
         * The recorded chord, as one branch of the same machine.
         *
         * @return {@link GlobalHotkeyPolicy#HOTKEY_SWITCHER_CHORD} on the main key's rising edge while
         *         exactly the recorded modifiers are held, {@code null} for everything else
         */
        private String recordedChordKey(int code, boolean down) {
            SwitcherChord chord = (recordedChord != null) ? recordedChord.get() : null;
            if (chord == null || chord.isNone() || chord.keyCode != code) return null;
            boolean wasDown = recordedCode == code && recordedDown;
            recordedCode = code;
            recordedDown = down;
            if (!down || wasDown) return null;
            return (mods() == chord.modsMask) ? HOTKEY_SWITCHER_CHORD : null;
        }

        /** Modifier mask of the keys currently held on this device, in {@link SwitcherChord} bits. */
        private int mods() {
            int mask = 0;
            if (shiftLeft || shiftRight) mask |= MOD_SHIFT;
            if (ctrlLeft || ctrlRight) mask |= MOD_CTRL;
            if (altLeft || altRight) mask |= MOD_ALT;
            if (metaLeft || metaRight) mask |= MOD_META;
            return mask;
        }

        private boolean alt() {
            return altLeft || altRight;
        }

        private boolean meta() {
            return metaLeft || metaRight;
        }
    }

    /**
     * Per-device bare-{@code Win} ({@code Meta}) tap machine for the {@code meta_search} hotkey.
     *
     * <p>The tap is the whole gesture: {@code down} then {@code up} on the same key with no other key
     * in between. Negative samples that must stay silent: {@code Win+L} / {@code Win+E} (any other
     * key touched while {@code Meta} is held, whether it was pressed before or released after our
     * own edges), a hold longer than {@link #META_TAP_WINDOW_MS}, the kernel autorepeat
     * ({@code value=2}), a duplicated {@code down}, and an {@code up} with no matching {@code down}.
     * Like {@link Chord} it owns no threads and no clock: {@code nowMs} is supplied by the reader.
     */
    public static final class MetaTap {
        private boolean armed;
        private long armedAtMs;
        private boolean otherKeySeen;
        private boolean repeatSeen;

        /** Feeds one {@code EV_KEY} event; returns true only when a bare tap completes. */
        public boolean onKey(int code, int value, long nowMs) {
            boolean isMeta = code == KEY_LEFTMETA || code == KEY_RIGHTMETA;
            if (value == 2) { // kernel autorepeat: a held key is never a tap
                if (armed && isMeta) repeatSeen = true;
                return false;
            }
            if (value != 0 && value != 1) return false;
            boolean down = value == 1;
            // Any other key touched inside the press is a chord — pressed or released, it means the
            // user was not tapping Win alone.
            if (!isMeta) {
                if (armed) otherKeySeen = true;
                return false;
            }
            if (!down) {
                if (!armed) return false;
                armed = false;
                boolean tap = !otherKeySeen && !repeatSeen && (nowMs - armedAtMs) <= META_TAP_WINDOW_MS;
                otherKeySeen = false;
                repeatSeen = false;
                return tap;
            }
            if (armed) {
                // A second Meta key (or a duplicated down) means a chord was in progress.
                otherKeySeen = true;
                return false;
            }
            armed = true;
            armedAtMs = nowMs;
            otherKeySeen = false;
            repeatSeen = false;
            return false;
        }
    }
}
