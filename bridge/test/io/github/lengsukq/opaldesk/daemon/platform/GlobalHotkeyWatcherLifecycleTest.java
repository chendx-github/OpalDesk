package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Concurrent lifecycle of {@link GlobalHotkeyWatcher}'s reader threads.
 *
 * <p>The watcher owns one blocking thread plus one file descriptor per eligible evdev node, and it
 * detaches them from three places: a helper disconnect, {@code setEnabled(false)}, and a dying reader.
 * A miss there is invisible until the device leaks threads/fds or two readers race on the same node,
 * so these tests drive the real scanner/reader threads through the {@link GlobalHotkeyWatcher.DeviceIo}
 * seam and assert the observable outcome: how many streams were opened vs closed, and how many
 * {@code OpalHk-*} reader threads are still alive.
 */
public class GlobalHotkeyWatcherLifecycleTest {

    /** KEY bitmap with Q (bit 16), LEFTCTRL (29) and LEFTALT (56) set, the way /proc prints it. */
    private static final String KEYBOARD_DUMP = "I: Bus=0003 Vendor=046d Product=c52b Version=0111\n"
            + "N: Name=\"USB Keyboard\"\n"
            + "H: Handlers=sysrq kbd leds event4\n"
            + "B: EV=120013\n"
            + "B: KEY=0 0 0 0 0 100000020010000\n"
            + "\n";

    private static final String NODE = "/dev/input/event4";
    private static final long WAIT_MS = 8_000L;
    /**
     * How long a parked read stays parked. Must stay well above {@link #WAIT_MS}: a leaked reader is
     * supposed to keep blocking, so a shorter bound here would silently release the very thread the
     * test is looking for.
     */
    private static final long READ_BLOCK_MS = 60_000L;

    private GlobalHotkeyWatcher watcher;

    @After
    public void stopWatcher() {
        GlobalHotkeyWatcher active = watcher;
        watcher = null;
        if (active != null) active.shutdown();
    }

    // ---------------------------------------------------------------- scenarios

    /**
     * A reader whose {@code open()} is still in flight when the helper disconnects used to attach its
     * stream to a reader entry the scanner had already dropped: nothing could ever close that fd, the
     * thread blocked in {@code read()} forever, and the next rescan opened a second reader on the same
     * node. The reader must instead notice that it no longer owns the slot.
     */
    @Test
    public void readerOpenedDuringHelperDisconnectReleasesItsStream() throws Exception {
        FakeIo io = new FakeIo();
        AtomicBoolean helperConnected = new AtomicBoolean(true);
        io.blockOpen = true;
        watcher = newWatcher(io, helperConnected::get);

        assertTrue("watcher must start", watcher.setEnabled(true));
        assertTrue("reader thread must reach its blocking open()", io.openEntered.await(5, TimeUnit.SECONDS));
        assertEquals(1, readerCount());

        helperConnected.set(false);
        // The scanner notices the disconnect on its next cycle and detaches every reader. The gate is
        // still held, so this is exactly the "open() in flight while the table is cleared" window.
        awaitTrue("the scanner must detach the reader", () -> readerCount() == 0);
        assertEquals("nothing to close yet: no stream was registered", 0, io.closed.get());

        io.releaseOpen.countDown();
        awaitTrue("the orphaned stream must be closed", () -> io.closed.get() == io.opened.get());
        awaitTrue("no reader thread may survive the detach", () -> liveReaderThreads() == 0);
    }

    /** A 2s rescan cycle must dedupe: one node keeps exactly one reader thread and one stream. */
    @Test
    public void rescanKeepsExactlyOneReaderPerNode() throws Exception {
        FakeIo io = new FakeIo();
        AtomicBoolean helperConnected = new AtomicBoolean(true);
        watcher = newWatcher(io, helperConnected::get);

        watcher.setEnabled(true);
        awaitTrue("the first scan must open the node", () -> io.opened.get() == 1);
        Thread.sleep(300L); // several rescan cycles while the reader is parked in read()
        assertEquals("a rescan must not open the node twice", 1, io.opened.get());
        assertEquals(1, liveReaderThreads());
        assertEquals(1, readerCount());
    }

    /** Repeated enable/disable (the helper toggle) must end with zero streams and zero threads. */
    @Test
    public void repeatedEnableDisableLeavesNoReaderBehind() throws Exception {
        FakeIo io = new FakeIo();
        AtomicBoolean helperConnected = new AtomicBoolean(true);
        watcher = newWatcher(io, helperConnected::get);

        watcher.setEnabled(true);
        awaitTrue("first enable opens the node", () -> io.opened.get() == 1);
        assertTrue("re-enabling while running is idempotent", watcher.setEnabled(true));
        assertEquals(1, liveReaderThreads());

        watcher.setEnabled(false);
        awaitTrue("disable closes the stream", () -> io.closed.get() == 1);
        awaitTrue("disable joins the reader", () -> liveReaderThreads() == 0);

        watcher.setEnabled(true);
        awaitTrue("re-enable reopens the node", () -> io.opened.get() == 2);
        assertEquals(1, liveReaderThreads());

        watcher.shutdown();
        watcher.shutdown(); // idempotent
        awaitTrue("shutdown closes the second stream", () -> io.closed.get() == 2);
        awaitTrue("shutdown joins the second reader", () -> liveReaderThreads() == 0);
        assertEquals("every stream that was opened must have been closed",
                io.opened.get(), io.closed.get());
    }

    /**
     * A helper reconnect must not inherit a watcher that an internal stop left dead while the last
     * request still said "on". {@code shutdown()} deliberately keeps the request, because it models
     * the daemon's own teardown, not a user turning the switch off.
     */
    @Test
    public void helperReconnectRebuildsAWatchThatWasUnexpectedlyStopped() throws Exception {
        FakeIo io = new FakeIo();
        AtomicBoolean helperConnected = new AtomicBoolean(true);
        watcher = newWatcher(io, helperConnected::get);

        assertTrue(watcher.setEnabled(true));
        awaitTrue("the first enable opens the node", () -> io.opened.get() == 1);

        watcher.shutdown();
        awaitTrue("shutdown closes the stream", () -> io.closed.get() == 1);
        assertFalse(watcher.isRunning());

        assertTrue("the remembered on request must be rebuilt", watcher.reapplyLastRequest());
        awaitTrue("the rebuild reopens the node", () -> io.opened.get() == 2);
        assertFalse("reapplying while already running is idempotent", watcher.reapplyLastRequest());

        watcher.setEnabled(false);
        assertFalse("a later off request must win over the reconnect rebuild", watcher.reapplyLastRequest());
        awaitTrue("disable closes the rebuilt stream", () -> io.closed.get() == 2);
    }

    /**
     * An unplugged node ends its reader (EOF), which must drop the stale entry so the rescan can open
     * a fresh reader — without ever having two live readers for the same node.
     */
    @Test
    public void unpluggedNodeIsReopenedByTheRescanWithoutDuplicatingReaders() throws Exception {
        FakeIo io = new FakeIo();
        AtomicBoolean helperConnected = new AtomicBoolean(true);
        watcher = newWatcher(io, helperConnected::get);

        watcher.setEnabled(true);
        awaitTrue("the first scan must open the node", () -> io.opened.get() == 1);

        io.unplugAll();
        awaitTrue("the rescan must reopen the unplugged node", () -> io.opened.get() == 2);
        assertEquals("never two live readers on one node", 1, liveReaderThreads());
        assertEquals("never two live streams on one node", 1, io.maxConcurrentStreams.get());
    }

    /**
     * {@code TX_SET_SWITCHER_CHORD} replies {@code 1} = applied, {@code 0} = refused.
     *
     * <p>The refusal path matters more than the accept one: a stored chord the readers could never
     * fire (a bare modifier as the main key, an unknown mask bit) would look configured in the settings
     * page while doing nothing on device, so the daemon answers "no" instead of arming it. No reader is
     * started here — the setter is pure state, which is also why it needs no thread to test.
     */
    @Test
    public void theRecordedSwitcherChordRequestIsAppliedOrRefused() {
        watcher = newWatcher(new FakeIo(), () -> true);

        assertEquals(1, watcher.setSwitcherChord(
                GlobalHotkeyPolicy.MOD_CTRL | GlobalHotkeyPolicy.MOD_SHIFT, 45));
        // (0, 0) clears the recording and leaves only the built-in aliases.
        assertEquals(1, watcher.setSwitcherChord(0, 0));
        assertEquals("a modifier as the main key can never fire", 0,
                watcher.setSwitcherChord(GlobalHotkeyPolicy.MOD_META, GlobalHotkeyPolicy.KEY_LEFTMETA));
        assertEquals("an unknown mask bit makes an exact match unsatisfiable", 0,
                watcher.setSwitcherChord(0x10, 45));
        assertEquals("a refused request must not disarm the previous chord", 1,
                watcher.setSwitcherChord(GlobalHotkeyPolicy.MOD_META, GlobalHotkeyPolicy.KEY_GRAVE));
        assertEquals("no reader was started by a settings-only transaction", 0, readerCount());
        assertFalse(watcher.isRunning());
    }

    // ---------------------------------------------------------------- helpers

    private static GlobalHotkeyWatcher newWatcher(FakeIo io, BooleanSupplier helperConnected) {
        return new GlobalHotkeyWatcher(null, helperConnected, io, new NanoClock());
    }

    /**
     * Reader count read through the production {@code toString()} anchor, so the test observes the
     * real reader table instead of a test-only accessor.
     */
    private int readerCount() {
        String state = watcher.toString();
        String anchor = "readers=";
        int at = state.indexOf(anchor);
        assertTrue("toString must expose the reader count: " + state, at >= 0);
        int end = at + anchor.length();
        while (end < state.length() && Character.isDigit(state.charAt(end))) end++;
        return Integer.parseInt(state.substring(at + anchor.length(), end));
    }

    private static void awaitTrue(String what, Condition condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        while (System.nanoTime() < deadline) {
            if (condition.holds()) return;
            Thread.sleep(5L);
        }
        assertTrue("timed out waiting: " + what, condition.holds());
    }

    private static int liveReaderThreads() {
        int alive = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith("OpalHk-")) alive++;
        }
        return alive;
    }

    private interface Condition {
        boolean holds();
    }

    /** Monotonic wall clock; the production path uses {@code SystemClock.uptimeMillis()}. */
    private static final class NanoClock implements GlobalHotkeyWatcher.Clock {
        @Override
        public long uptimeMillis() {
            return System.nanoTime() / 1_000_000L;
        }
    }

    /**
     * Fake evdev world: one keyboard node whose stream parks inside {@code read()} exactly like a real
     * {@code /dev/input/event*} file, and can be unplugged (EOF) or have its {@code open()} gated.
     */
    private static final class FakeIo implements GlobalHotkeyWatcher.DeviceIo {
        final CountDownLatch openEntered = new CountDownLatch(1);
        final CountDownLatch releaseOpen = new CountDownLatch(1);
        final AtomicInteger opened = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        final AtomicInteger maxConcurrentStreams = new AtomicInteger();
        private final AtomicInteger liveStreams = new AtomicInteger();
        private final List<BlockingStream> streams = new ArrayList<>();
        volatile boolean blockOpen;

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
            maxConcurrentStreams.accumulateAndGet(liveStreams.incrementAndGet(), Math::max);
            opened.incrementAndGet();
            openEntered.countDown();
            if (blockOpen) {
                try {
                    releaseOpen.await(WAIT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            BlockingStream stream = new BlockingStream(this);
            synchronized (streams) {
                streams.add(stream);
            }
            return stream;
        }

        @Override
        public int inputEventBytes() {
            return GlobalHotkeyPolicy.RECORD_BYTES_64;
        }

        @Override
        public int uid() {
            return 2000;
        }

        void streamClosed() {
            liveStreams.decrementAndGet();
        }

        void unplugAll() {
            List<BlockingStream> snapshot;
            synchronized (streams) {
                snapshot = new ArrayList<>(streams);
                streams.clear();
            }
            for (BlockingStream stream : snapshot) stream.unplug();
        }
    }

    /** A node that blocks in {@code read()} until it is closed (or unplugged: then it reports EOF). */
    private static final class BlockingStream extends InputStream {
        private final FakeIo io;
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicBoolean closedByOwner = new AtomicBoolean(false);

        BlockingStream(FakeIo io) {
            this.io = io;
        }

        @Override
        public int read() {
            return awaitRelease();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            return awaitRelease();
        }

        @Override
        public void close() {
            released.countDown();
            if (closedByOwner.compareAndSet(false, true)) {
                io.closed.incrementAndGet();
                io.streamClosed();
            }
        }

        void unplug() {
            released.countDown();
        }

        private int awaitRelease() {
            try {
                released.await(READ_BLOCK_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return -1;
        }
    }
}
