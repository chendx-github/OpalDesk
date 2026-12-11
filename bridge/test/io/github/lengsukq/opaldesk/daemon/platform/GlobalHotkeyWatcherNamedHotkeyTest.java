package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Delivery of the named hotkeys through the real reader thread: one evdev node, one event stream, and
 * the helper-visible names plus their {@code hotkey: chord=…} log anchors.
 *
 * <p>{@link GlobalHotkeyPolicyTest} and {@link GlobalHotkeySwitcherTabTest} pin the state machines
 * arithmetically; this test pins the wiring a device actually exercises — {@code meta_search},
 * {@code screenshot}, {@code win_tab} and {@code alt_tab} must all come out of the same reader and
 * must never fire for each other's gestures.
 */
public class GlobalHotkeyWatcherNamedHotkeyTest {

    private static final String NODE = "/dev/input/event4";
    /** Q (16), LEFTCTRL (29), LEFTALT (56) and LEFTMETA (125), as {@code /proc} prints the bitmap. */
    private static final String KEYBOARD_DUMP = "I: Bus=0003 Vendor=046d Product=c52b Version=0111\n"
            + "N: Name=\"USB Keyboard\"\n"
            + "H: Handlers=sysrq kbd leds event4\n"
            + "B: EV=120013\n"
            + "B: KEY=2000000000000000 100000020010000\n";
    private static final long WAIT_MS = 8_000L;
    private static final int KEY_L = 0x26;

    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private PrintStream previousOut;
    private GlobalHotkeyWatcher watcher;
    private ScriptedIo io;

    @Before
    public void captureLogAnchors() {
        previousOut = System.out;
        System.setOut(new PrintStream(stdout, true));
    }

    @After
    public void stopWatcher() {
        GlobalHotkeyWatcher active = watcher;
        watcher = null;
        if (active != null) active.shutdown();
        System.setOut(previousOut);
    }

    @Test
    public void deliversMetaSearchAndScreenshotFromTheSameReader() throws Exception {
        List<String> delivered = new ArrayList<>();
        startWatching(delivered);

        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 1);
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTCTRL, 1);
        key(GlobalHotkeyPolicy.KEY_LEFTALT, 1);
        key(GlobalHotkeyPolicy.KEY_Q, 1);
        key(GlobalHotkeyPolicy.KEY_Q, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTALT, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTCTRL, 0);

        awaitDelivered(delivered, 2);
        assertEquals(Arrays.asList("meta_search", "screenshot"), new ArrayList<>(delivered));
        String log = stdout.toString(StandardCharsets.UTF_8.name());
        assertTrue("missing meta_search anchor in: " + log, log.contains("hotkey: chord=meta_search"));
        assertTrue("missing screenshot anchor in: " + log, log.contains("hotkey: chord=screenshot"));
    }

    @Test
    public void metaChordOnTheDeviceStreamStaysSilentUntilABareTap() throws Exception {        List<String> delivered = new ArrayList<>();
        startWatching(delivered);

        // Win+L: the daemon must not steal the system-wide meaning of Meta+letter.
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 1);
        key(KEY_L, 1);
        key(KEY_L, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 0);
        // Win+E with E still held when Win goes up.
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 1);
        key(0x12 /* KEY_E */, 1);
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 0);
        key(0x12, 0);
        Thread.sleep(300L);
        assertTrue("a Meta chord must not deliver any hotkey: " + delivered, delivered.isEmpty());

        // A bare tap still works afterwards.
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 1);
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 0);
        awaitDelivered(delivered, 1);
        assertEquals(Collections.singletonList("meta_search"), new ArrayList<>(delivered));
    }

    /**
     * `Win+Tab` through the real reader thread: the gesture the platform does not answer itself
     * (`PhoneWindowManager` turns `Alt+Tab` into `APP_SWITCH`, and the host never sees the `Tab`).
     * `Win+Tab` must come out of the same reader without a bare-`Win` tap on the `Win` release.
     */
    @Test
    public void deliversWinTabWithoutAlsoFiringTheWinTap() throws Exception {
        List<String> delivered = new ArrayList<>();
        startWatching(delivered);

        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 1);
        key(GlobalHotkeyPolicy.KEY_TAB, 1);
        key(GlobalHotkeyPolicy.KEY_TAB, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 0);

        awaitDelivered(delivered, 1);
        assertEquals(Collections.singletonList("win_tab"), new ArrayList<>(delivered));
        String log = stdout.toString(StandardCharsets.UTF_8.name());
        assertTrue("missing win_tab anchor in: " + log, log.contains("hotkey: win_tab"));
        assertTrue("missing chord anchor in: " + log, log.contains("hotkey: chord=win_tab keys=win+tab"));
        assertTrue("a Win+Tab must not log a Win tap: " + log, !log.contains("hotkey: chord=meta_search"));
    }

    /**
     * `Win`+grave: the chord the platform does not answer, so it is the one that owns the switcher
     * without a conflict. Delivered through the same reader, and logged without the Recents caveat
     * because that caveat does not apply.
     */
    @Test
    public void deliversWinGraveWithoutTheRecentsCaveat() throws Exception {
        List<String> delivered = new ArrayList<>();
        startWatching(delivered);

        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 1);
        key(GlobalHotkeyPolicy.KEY_GRAVE, 1);
        key(GlobalHotkeyPolicy.KEY_GRAVE, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTMETA, 0);

        awaitDelivered(delivered, 1);
        assertEquals(Collections.singletonList("win_grave"), new ArrayList<>(delivered));
        String log = stdout.toString(StandardCharsets.UTF_8.name());
        assertTrue("missing win_grave anchor in: " + log, log.contains("hotkey: win_grave"));
        assertTrue("missing chord anchor in: " + log, log.contains("hotkey: chord=win_grave keys=win+grave"));
        assertTrue("win_grave has no Recents conflict: " + log,
                !log.contains("note=system-recents-may-also-open"));
        assertTrue("a Win chord must not log a Win tap: " + log, !log.contains("hotkey: chord=meta_search"));
    }

    /**
     * `Alt+Tab` stays available and says so honestly: this reader cannot consume the key, so the
     * system opens its Recents at the same time. That limitation is logged, not hidden.
     */
    @Test
    public void deliversAltTabAndLogsTheSystemRecentsCaveat() throws Exception {
        List<String> delivered = new ArrayList<>();
        startWatching(delivered);

        key(GlobalHotkeyPolicy.KEY_LEFTALT, 1);
        key(GlobalHotkeyPolicy.KEY_TAB, 1);
        key(GlobalHotkeyPolicy.KEY_TAB, 0);
        key(GlobalHotkeyPolicy.KEY_LEFTALT, 0);

        awaitDelivered(delivered, 1);
        assertEquals(Collections.singletonList("alt_tab"), new ArrayList<>(delivered));
        String log = stdout.toString(StandardCharsets.UTF_8.name());
        assertTrue("missing alt_tab anchor in: " + log, log.contains("hotkey: alt_tab"));
        assertTrue("alt_tab must log the Recents caveat: " + log,
                log.contains("note=system-recents-may-also-open"));
    }

    // ---------------------------------------------------------------- helpers
    private void startWatching(List<String> delivered) {
        io = new ScriptedIo();
        watcher = new GlobalHotkeyWatcher(
                name -> {
                    synchronized (delivered) {
                        delivered.add(name);
                    }
                },
                () -> true,
                io,
                new NanoClock());
        assertTrue("the watcher must start", watcher.setEnabled(true));
    }

    /** Queues one {@code EV_KEY} record for the reader; the stream blocks when it runs dry. */
    private void key(int code, int value) {
        io.feed(code, value);
    }

    private static void awaitDelivered(List<String> delivered, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (System.nanoTime() < deadline) {
            synchronized (delivered) {
                if (delivered.size() >= expected) return;
            }
            Thread.sleep(5L);
        }
        synchronized (delivered) {
            assertEquals("timed out waiting for hotkey deliveries", expected, delivered.size());
        }
    }

    /** Monotonic wall clock; the production path uses {@code SystemClock.uptimeMillis()}. */
    private static final class NanoClock implements GlobalHotkeyWatcher.Clock {
        @Override
        public long uptimeMillis() {
            return System.nanoTime() / 1_000_000L;
        }
    }

    /** One keyboard node whose stream is fed record by record, exactly like {@code /dev/input/event4}. */
    private static final class ScriptedIo implements GlobalHotkeyWatcher.DeviceIo {
        private final BlockingQueue<byte[]> records = new LinkedBlockingQueue<>();

        void feed(int code, int value) {
            ByteBuffer bb = ByteBuffer.allocate(GlobalHotkeyPolicy.RECORD_BYTES_64)
                    .order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < GlobalHotkeyPolicy.RECORD_BYTES_64 - 8; i++) bb.put((byte) i);
            bb.putShort((short) GlobalHotkeyPolicy.EV_KEY);
            bb.putShort((short) code);
            bb.putInt(value);
            records.add(bb.array());
        }

        @Override
        public String readProcDevices() {
            return KEYBOARD_DUMP;
        }

        @Override
        public String runGeteventProbe() {
            return "";
        }

        @Override
        public InputStream open(String path) throws IOException {
            if (!NODE.equals(path)) throw new IOException("unexpected node " + path);
            return new ScriptedStream(records);
        }

        @Override
        public int inputEventBytes() {
            return GlobalHotkeyPolicy.RECORD_BYTES_64;
        }

        @Override
        public int uid() {
            return 2000;
        }
    }

    /** Blocks in {@code read()} until a record arrives; {@code close()} wakes it with EOF. */
    private static final class ScriptedStream extends InputStream {
        private static final byte[] POISON = new byte[0];
        private final BlockingQueue<byte[]> records;

        ScriptedStream(BlockingQueue<byte[]> records) {
            this.records = records;
        }

        @Override
        public int read() {
            byte[] one = new byte[1];
            return read(one, 0, 1) <= 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            byte[] record;
            try {
                record = records.take();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return -1;
            }
            if (record.length == 0) return -1;
            int copied = Math.min(record.length, length);
            System.arraycopy(record, 0, buffer, offset, copied);
            return copied;
        }

        @Override
        public void close() {
            records.add(POISON);
        }
    }
}
