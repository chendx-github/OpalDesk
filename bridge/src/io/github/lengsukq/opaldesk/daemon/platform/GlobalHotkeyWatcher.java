package io.github.lengsukq.opaldesk.daemon.platform;

import android.os.Process;
import android.os.SystemClock;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Shell-side evdev side-channel for the focus-independent named hotkeys
 * ({@code screenshot} = {@code Ctrl+Alt+Q}, {@code meta_search} = a bare {@code Win} tap).
 *
 * <p><b>Why a kernel side-channel</b>: {@code InputDispatcher} delivers key events by
 * {@code FocusedDisplayId}. While a guest {@code OpalWin-*} display owns keyboard focus (external
 * {@code Presentation} hosts run the host activity {@code FLAG_NOT_FOCUSABLE}), no key event ever
 * reaches the host window, and a partially delivered chord can never be completed in
 * {@code dispatchKeyEvent}. evdev sits upstream of the dispatcher, so the chord is readable no
 * matter who holds focus. The host therefore keeps its existing entry points and only gains this
 * fourth one.
 *
 * <p><b>Why not a {@code getevent} child per event</b>: {@code uid=2000} may {@code read()}
 * {@code /dev/input/event*} directly (this daemon already does the same for
 * {@link HostScreenWakeMonitor}), which saves a fork and any text/locale dependency. Only node
 * <em>discovery</em> falls back to {@code getevent -pl} on ROMs whose shell domain cannot read
 * {@code /proc/bus/input/devices}.
 *
 * <p><b>Why one blocking thread per node</b>: evdev reads block, so one thread cannot wait on
 * several nodes. A blocked read burns no CPU: the thread sleeps inside the kernel. The reader table
 * ({@code readers}) is the only authority on how many threads exist, and every mutation of it —
 * register, detach, self-remove — happens under one lock, so "at most one reader per node" holds
 * structurally instead of by timing. {@link GlobalHotkeyWatcherLifecycleTest} drives that invariant
 * through the {@link DeviceIo} seam with the real scanner/reader threads.
 *
 * <p>Log anchors are {@code key=value}: {@code hotkey: node-scan …}, {@code hotkey: node=… ok=…},
 * {@code hotkey: chord=…} and {@code hotkey: watch=…}. Failures (no permission, no node, no helper)
 * degrade to one line per state change and never throw.
 *
 * <p>The named hotkeys share one reader per node but not one state machine: a
 * {@link GlobalHotkeyPolicy.Chord}, a {@link GlobalHotkeyPolicy.SwitcherTab} and a
 * {@link GlobalHotkeyPolicy.MetaTap} are fed the same events, so a {@code Ctrl+Alt+Q} never fires
 * {@code meta_search} (or a switcher gesture) and vice versa.
 *
 * <p>Switcher chords ({@code win_tab} / {@code alt_tab} / {@code win_grave}) exist here because the
 * platform answers the first two itself: {@code PhoneWindowManager} turns {@code Alt+Tab} — and, as
 * measured on the emulator, {@code Win+Tab} — into {@code APP_SWITCH} and the host
 * {@code dispatchKeyEvent} never sees the {@code Tab}. evdev sits upstream of that decision, so the
 * gesture is readable, and {@code Win}+grave is the chord with no system meaning at all. This reader
 * is a passive listener: for the two consumed chords the system may still show its Recents.
 *
 * <p>The chord the user recorded in the settings page rides the same reader
 * ({@link #setSwitcherChord}): it is one more branch of the switcher machine, so it costs no extra
 * thread, fd or node scan and applies to readers that are already running.
 */
public final class GlobalHotkeyWatcher {

    /** Receiver of a completed chord; the daemon forwards the name to the connected helper. */
    public interface Listener {
        void onHotkey(String name);
    }

    /** Keyboard hotplug / late permission grants are picked up by this periodic rescan. */
    private static final long RESCAN_MS = 2_000L;
    /**
     * {@code getevent -pl} must be forked, so the fallback probe result is reused for longer than a
     * {@code /proc} rescan.
     */
    private static final long GETEVENT_RESCAN_MS = 6_000L;
    /** {@code getevent -pl} prints the device table immediately and then keeps running. */
    private static final long GETEVENT_PROBE_TIMEOUT_MS = 900L;
    private static final int GETEVENT_MAX_CHARS = 200_000;
    private static final String DEVICES_PATH = "/proc/bus/input/devices";
    private static final String GETEVENT_BINARY = "/system/bin/getevent";

    /**
     * Everything the reader lifecycle needs from the outside world, so a JVM test can drive the real
     * scanner/reader threads without {@code /dev/input}, {@code /proc} or a device clock.
     */
    interface DeviceIo {
        /** @return the {@code /proc/bus/input/devices} text, or {@code null} when it cannot be read. */
        String readProcDevices();

        /** @return the {@code getevent -pl} table, or {@code ""} when the probe produced nothing. */
        String runGeteventProbe();

        /** Opens one {@code /dev/input/event*} node for the reader thread's blocking read. */
        InputStream open(String path) throws IOException;

        /** {@code struct input_event} width of this process ({@code Process.is64Bit()} on device). */
        int inputEventBytes();

        /** Kernel uid, only used for the log anchors ({@code Process.myUid()} on device). */
        int uid();
    }

    /** Monotonic clock seam; {@code SystemClock.uptimeMillis()} on device. */
    interface Clock {
        long uptimeMillis();
    }

    /** Real device IO: direct {@code read()} on {@code /dev/input} plus the {@code getevent} fallback. */
    private static final class RealDeviceIo implements DeviceIo {
        @Override
        public String readProcDevices() {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(DEVICES_PATH), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) sb.append(line).append('\n');
                return sb.toString();
            } catch (IOException | RuntimeException unavailable) {
                // Normal on ROMs that deny /proc to the shell domain; the caller falls back to getevent
                // and only the aggregate discovery result is logged, so this never spams.
                return null;
            }
        }

        @Override
        public String runGeteventProbe() {
            final StringBuilder output = new StringBuilder();
            java.lang.Process process = null; // android.os.Process is imported for myUid()/is64Bit()
            try {
                process = new ProcessBuilder(GETEVENT_BINARY, "-pl").redirectErrorStream(true).start();
                final InputStream pipe = process.getInputStream();
                Thread drain = new Thread(() -> {
                    try (BufferedReader reader = new BufferedReader(
                            new InputStreamReader(pipe, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            synchronized (output) {
                                if (output.length() >= GETEVENT_MAX_CHARS) return;
                                output.append(line).append('\n');
                            }
                        }
                    } catch (IOException ignored) {
                    }
                }, "OpalHkProbe");
                drain.setDaemon(true);
                drain.start();
                drain.join(GETEVENT_PROBE_TIMEOUT_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException unavailable) {
                System.out.println("hotkey: node-scan ok=false source=" + GETEVENT_BINARY
                        + " reason=" + unavailable.getClass().getSimpleName());
            } finally {
                if (process != null) {
                    try {
                        process.destroyForcibly();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            synchronized (output) {
                return output.toString();
            }
        }

        @Override
        public InputStream open(String path) throws IOException {
            return new FileInputStream(path);
        }

        @Override
        public int inputEventBytes() {
            // struct input_event is 24 bytes on 64-bit (16-byte timeval) and 16 bytes on 32-bit. Only
            // the tail fields are read, so both layouts decode identically.
            try {
                return Process.is64Bit()
                        ? GlobalHotkeyPolicy.RECORD_BYTES_64 : GlobalHotkeyPolicy.RECORD_BYTES_32;
            } catch (RuntimeException unavailable) {
                return GlobalHotkeyPolicy.RECORD_BYTES_64;
            }
        }

        @Override
        public int uid() {
            return Process.myUid();
        }
    }

    /** The stream a reader thread is blocked on, so stop() can wake and release it. */
    private static final class Reader {
        volatile InputStream stream;
    }

    private final Object lock = new Object();
    private final Listener listener;
    private final BooleanSupplier helperConnected;
    private final DeviceIo io;
    private final Clock clock;
    /** path → reader, so {@link #stopReadersLocked()} can wake every blocked read and dedupe scans. */
    private final Map<String, Reader> readers = new LinkedHashMap<>();
    /** Nodes that cannot be opened (permission / SELinux); retried only after a restart. */
    private final Set<String> unreachable = new LinkedHashSet<>();
    /** Nodes skipped for being our own UHID devices: logged once instead of every rescan. */
    private final Set<String> skipLogged = new LinkedHashSet<>();

    private boolean running;
    /** Last value the helper asked for, kept across a helper reconnect and an internal stop. */
    private boolean requestedEnabled;
    /** Bumped on every start/stop so stale reader threads exit instead of re-firing events. */
    private long generation;
    private String lastScanSignature;
    private String lastEmptySignature;
    private String cachedGeteventProbe = "";
    private long lastGeteventProbeMs;
    /** Set by a dying reader (unplugged node) so the scanner rescans at once instead of waiting. */
    private boolean rescanRequested;
    /**
     * The switcher chord the user recorded ({@code TX_SET_SWITCHER_CHORD}); {@code null} = only the
     * built-in aliases. Volatile and read per event, so a recording applies to the readers that are
     * already blocked in {@code read()} instead of at the next helper reconnect.
     */
    private volatile GlobalHotkeyPolicy.SwitcherChord switcherChord;

    public GlobalHotkeyWatcher(Listener listener, BooleanSupplier helperConnected) {
        this(listener, helperConnected, new RealDeviceIo(), SystemClock::uptimeMillis);
    }

    GlobalHotkeyWatcher(Listener listener, BooleanSupplier helperConnected, DeviceIo io, Clock clock) {
        this.listener = listener;
        this.helperConnected = helperConnected;
        this.io = io;
        this.clock = clock;
    }

    /**
     * Arms (or clears) the user-recorded switcher chord. The arming itself is unchanged: the recorded
     * chord is one more branch of the {@link GlobalHotkeyPolicy.SwitcherTab} machine that every reader
     * already feeds, so a recording needs no extra thread, fd or node scan.
     *
     * @return {@code 1} when the request was applied (including {@code (0, 0)} = clear), {@code 0} when it
     *         was rejected as unrunnable and the previous chord stays armed
     */
    public int setSwitcherChord(int modsMask, int keyCode) {
        boolean clear = keyCode <= 0;
        GlobalHotkeyPolicy.SwitcherChord resolved = GlobalHotkeyPolicy.SwitcherChord.normalize(modsMask, keyCode);
        if (!clear && resolved.isNone()) {
            boolean zeroed = modsMask == 0;
            System.out.println("hotkey: chord-config mods=" + modsMask + " key=" + keyCode
                    + " applied=0 reason=" + (zeroed ? "modifier-only-key" : "bad-modifier-mask"));
            return 0;
        }
        switcherChord = resolved;
        System.out.println("hotkey: chord-config mods=" + modsMask + " key=" + keyCode + " applied=1");
        return 1;
    }

    /** The chord a reader should arm right now; {@code null} when only the built-in aliases are active. */
    private GlobalHotkeyPolicy.SwitcherChord currentSwitcherChord() {
        GlobalHotkeyPolicy.SwitcherChord chord = switcherChord;
        return (chord == null || chord.isNone()) ? null : chord;
    }

    public boolean isRunning() {
        synchronized (lock) {
            return running;
        }
    }

    /**
     * Turns the side-channel on or off. Idempotent; returns whether the watcher is actually running
     * afterwards (the switch may be on while the daemon cannot read any node — that stays silent).
     */
    public boolean setEnabled(boolean enabled) {
        if (!enabled) {
            synchronized (lock) {
                requestedEnabled = false;
            }
            stop("disabled");
            return false;
        }
        synchronized (lock) {
            requestedEnabled = true;
            if (running) return true;
            running = true;
            long gen = ++generation;
            lastScanSignature = null;
            lastEmptySignature = null;
            Thread scanner = new Thread(() -> scanLoop(gen), "OpalHkScan");
            scanner.setDaemon(true);
            scanner.start();
        }
        System.out.println("hotkey: watch=on uid=" + io.uid() + " source=" + DEVICES_PATH);
        return true;
    }

    /**
     * Re-applies the last helper request. A helper reconnect must never inherit a watcher that an
     * internal stop (or the previous Binder's teardown) left dead while the request still says on.
     *
     * @return true when the watcher had been stopped and was restarted by this call.
     */
    public boolean reapplyLastRequest() {
        synchronized (lock) {
            if (!requestedEnabled || running) return false;
            System.out.println("hotkey: watch=reapply uid=" + io.uid());
            return setEnabled(true);
        }
    }

    /**
     * Wakes the scanner so a just-connected helper is served without waiting out the current
     * {@link #RESCAN_MS} cycle. Used by the daemon's helper-bound callback, which is the exact
     * moment the scanner's {@link #isHelperConnected()} gate flips to true.
     */
    public void rescanNow() {
        synchronized (lock) {
            rescanRequested = true;
            lock.notifyAll();
        }
    }

    /** Stops every reader thread and releases the file descriptors it holds. */
    public void shutdown() {
        stop("shutdown");
    }

    private void stop(String reason) {
        List<InputStream> toClose;
        synchronized (lock) {
            if (!running) return;
            running = false;
            generation++;
            toClose = stopReadersLocked();
            lock.notifyAll();
        }
        closeQuietly(toClose);
        System.out.println("hotkey: watch=off reason=" + reason);
    }

    private boolean isActive(long gen) {
        synchronized (lock) {
            return running && generation == gen;
        }
    }

    // ------------------------------------------------------------ discovery + reader lifecycle

    private void scanLoop(long gen) {
        while (true) {
            if (!isActive(gen)) return;
            if (!isHelperConnected()) {
                // No helper to receive the chord: release every fd/thread now (the switch may stay on).
                // Detaching must happen under the lock: an unlocked `readers.clear()` can drop a reader
                // that startReaders() registered in the meantime, and that orphaned thread then holds an
                // fd nobody can ever close (plus a rescan opens a second reader on the same node).
                List<InputStream> detach;
                synchronized (lock) {
                    detach = stopReadersLocked();
                }
                closeQuietly(detach);
                if (!waitRescan(gen)) return;
                continue;
            }
            List<GlobalHotkeyPolicy.DeviceNode> eligible = new ArrayList<>();
            String source;
            try {
                source = collectEligibleNodes(eligible);
            } catch (RuntimeException unexpected) {
                source = "error:" + unexpected.getClass().getSimpleName();
            }
            String signature = source + " n=" + eligible.size() + " " + eligible;
            if (!signature.equals(lastScanSignature)) {
                lastScanSignature = signature;
                System.out.println("hotkey: node-scan source=" + source
                        + " nodes=" + eligible.size() + " [" + joinNodes(eligible) + "]");
            }
            startReaders(eligible, gen);
            noteWhenNoNode(eligible.size(), source);
            if (!waitRescan(gen)) return;
        }
    }

    /** @return the discovery source that produced {@code out}, for the log anchor. */
    private String collectEligibleNodes(List<GlobalHotkeyPolicy.DeviceNode> out) {
        String procText = io.readProcDevices();
        String source;
        List<GlobalHotkeyPolicy.DeviceNode> nodes;
        if (procText != null) {
            source = DEVICES_PATH;
            nodes = GlobalHotkeyPolicy.parseProcBusInputDevices(procText);
        } else {
            source = GETEVENT_BINARY + " -pl";
            nodes = GlobalHotkeyPolicy.parseGeteventProbe(readGeteventProbeCached());
        }
        for (GlobalHotkeyPolicy.DeviceNode node : nodes) {
            if (node.isEligible()) {
                out.add(node);
            } else if (node.isOwnDevice()) {
                boolean first;
                synchronized (lock) {
                    first = skipLogged.add(node.path);
                }
                if (first) {
                    System.out.println("hotkey: node-skip node=" + node.path + " name=" + node.name
                            + " reason=own-uhid-keyboard");
                }
            }
        }
        return source;
    }

    private void noteWhenNoNode(int eligibleCount, String source) {
        if (eligibleCount > 0) {
            lastEmptySignature = null;
            return;
        }
        String empty;
        synchronized (lock) {
            empty = source + " unreachable=" + unreachable.size();
        }
        if (empty.equals(lastEmptySignature)) return;
        lastEmptySignature = empty;
        System.out.println("hotkey: node=- ok=false reason=no-keyboard-node source=" + source
                + " unreachable=" + unreachable.size()
                + " hint=needs-keyboard-declaring-Q+CTRL+ALT-or-META");
    }

    private boolean isHelperConnected() {
        if (helperConnected == null) return true;
        try {
            return helperConnected.getAsBoolean();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void startReaders(List<GlobalHotkeyPolicy.DeviceNode> eligible, long gen) {
        for (GlobalHotkeyPolicy.DeviceNode node : eligible) {
            synchronized (lock) {
                if (!running || generation != gen) return;
                if (readers.containsKey(node.path) || unreachable.contains(node.path)) continue;
                String shortName = node.path.substring(node.path.lastIndexOf('/') + 1);
                // Registering before the thread opens its stream keeps a 2s rescan from starting a
                // duplicate reader for the same node.
                Reader reader = new Reader();
                Thread thread = new Thread(() -> readLoop(node, gen, reader), "OpalHk-" + shortName);
                thread.setDaemon(true);
                readers.put(node.path, reader);
                thread.start();
            }
        }
    }

    private void readLoop(GlobalHotkeyPolicy.DeviceNode node, long gen, Reader reader) {
        int recordBytes = io.inputEventBytes();
        InputStream stream = null;
        try {
            stream = io.open(node.path);
            synchronized (lock) {
                // Identity, not just the generation: a helper disconnect detaches readers WITHOUT
                // bumping the generation, so a reader whose open() was still in flight would otherwise
                // attach its stream to a slot nobody owns and block on it forever — one leaked thread
                // and fd, while the next rescan opens a second reader on the same node.
                if (!running || generation != gen || readers.get(node.path) != reader) {
                    closeQuietly(stream);
                    return;
                }
                reader.stream = stream;
            }
            System.out.println("hotkey: node=" + node.path + " name=" + node.name
                    + " ok=true fmt=" + recordBytes + "B uid=" + io.uid());
            GlobalHotkeyPolicy.Chord chord = new GlobalHotkeyPolicy.Chord();
            // The recorded chord is re-read on every event, so TX_SET_SWITCHER_CHORD reaches a reader
            // that is already blocked on this node.
            GlobalHotkeyPolicy.SwitcherTab switcherTab = new GlobalHotkeyPolicy.SwitcherTab(this::currentSwitcherChord);
            GlobalHotkeyPolicy.MetaTap metaTap = new GlobalHotkeyPolicy.MetaTap();
            GlobalHotkeyPolicy.Record record = new GlobalHotkeyPolicy.Record();
            byte[] buf = new byte[recordBytes];
            while (isActive(gen)) {
                if (!readFully(stream, buf)) {
                    System.out.println("hotkey: node=" + node.path + " ok=false reason=eof");
                    break;
                }
                if (!GlobalHotkeyPolicy.decodeRecord(buf, 0, recordBytes, record)) continue;
                if (record.type != GlobalHotkeyPolicy.EV_KEY) continue;
                long nowMs = clock.uptimeMillis();
                if (chord.onKey(record.code, record.value, nowMs)) {
                    fire(node, BridgeProtocol.HOTKEY_SCREENSHOT, "keys=ctrl+alt+q");
                }
                String switcher = switcherTab.onKey(record.code, record.value, nowMs);
                if (switcher != null) {
                    // Passive listener: the key is not consumed here, so a chord the platform also
                    // answers keeps its system meaning and may open the Recents view on top of our
                    // switcher. `win_grave` is the one chord that has no system answer.
                    System.out.println("hotkey: " + switcher + " node=" + node.path + " dev=" + node.name
                            + " uid=" + io.uid()
                            + (GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE.equals(switcher)
                                    ? "" : " note=system-recents-may-also-open"));
                    fire(node, switcher, switcherChordKeys(switcher));
                }
                if (metaTap.onKey(record.code, record.value, nowMs)) {
                    fire(node, GlobalHotkeyPolicy.HOTKEY_META_SEARCH, "keys=meta");
                }
            }
        } catch (FileNotFoundException denied) {
            // Permission / SELinux refused the node: remember it so the 2s rescan does not spam.
            System.out.println("hotkey: node=" + node.path + " name=" + node.name
                    + " ok=false reason=" + denied.getClass().getSimpleName());
            synchronized (lock) {
                unreachable.add(node.path);
            }
        } catch (IOException broken) {
            // Unplugged node or the stream was closed by stop(): both end this reader.
            if (isActive(gen)) {
                System.out.println("hotkey: node=" + node.path + " ok=false reason="
                        + broken.getClass().getSimpleName() + " " + broken.getMessage());
            }
        } catch (RuntimeException unexpected) {
            System.out.println("hotkey: node=" + node.path + " ok=false reason="
                    + unexpected.getClass().getSimpleName());
        } finally {
            if (stream != null) closeQuietly(stream);
            synchronized (lock) {
                if (readers.get(node.path) == reader) readers.remove(node.path);
                rescanRequested = true; // hotplug / unplug: rescan now instead of waiting a full cycle
                lock.notifyAll();
            }
        }
    }

    /**
     * Reads exactly one {@code input_event} record.
     *
     * @return false on end-of-stream (node unplugged or closed by {@link #stop(String)}).
     */
    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int filled = 0;
        while (filled < buf.length) {
            int read = in.read(buf, filled, buf.length - filled);
            if (read <= 0) return false;
            filled += read;
        }
        return true;
    }

    /** Human-readable chord for the {@code hotkey: chord=…} log anchor. */
    private String switcherChordKeys(String name) {
        if (GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE.equals(name)) return "keys=win+grave";
        if (GlobalHotkeyPolicy.HOTKEY_ALT_TAB.equals(name)) return "keys=alt+tab";
        if (GlobalHotkeyPolicy.HOTKEY_WIN_TAB.equals(name)) return "keys=win+tab";
        GlobalHotkeyPolicy.SwitcherChord recorded = currentSwitcherChord();
        return "keys=recorded(" + (recorded != null ? recorded : "none") + ")";
    }

    private void fire(GlobalHotkeyPolicy.DeviceNode node, String name, String keys) {
        Listener sink = listener;
        System.out.println("hotkey: chord=" + name + " " + keys + " node=" + node.path
                + " dev=" + node.name + " uid=" + io.uid());
        if (sink == null) return;
        try {
            sink.onHotkey(name);
        } catch (RuntimeException failed) {
            System.out.println("hotkey: chord=" + name + " ok=false reason="
                    + failed.getClass().getSimpleName());
        }
    }

    /**
     * Detaches every reader and returns the streams to close, which wakes the blocked reads. Callers
     * must hold {@link #lock}: a reader entry and the thread it names have to be dropped in one step,
     * otherwise a concurrently registered reader survives the detach without an owner.
     */
    private List<InputStream> stopReadersLocked() {
        List<InputStream> open = new ArrayList<>();
        for (Reader reader : readers.values()) {
            if (reader.stream != null) open.add(reader.stream);
        }
        readers.clear();
        return open;
    }

    private static void closeQuietly(List<InputStream> toClose) {
        for (InputStream stream : toClose) closeQuietly(stream);
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            // On Android a close() from another thread signals threads blocked on that fd
            // (AsynchronousCloseMonitor), so this also wakes a reader parked inside read().
            stream.close();
        } catch (IOException ignored) {
        }
    }

    private boolean waitRescan(long gen) {
        long deadline = clock.uptimeMillis() + RESCAN_MS;
        synchronized (lock) {
            while (running && generation == gen) {
                long remaining = deadline - clock.uptimeMillis();
                if (remaining <= 0L) return true;
                try {
                    lock.wait(remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                if (rescanRequested) {
                    rescanRequested = false;
                    return true;
                }
            }
        }
        return false;
    }

    private static String joinNodes(List<GlobalHotkeyPolicy.DeviceNode> nodes) {
        StringBuilder sb = new StringBuilder();
        for (GlobalHotkeyPolicy.DeviceNode node : nodes) {
            if (sb.length() > 0) sb.append(',');
            sb.append(node);
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ node sources

    /**
     * {@code getevent -pl} prints the whole device table and then keeps printing events, so the
     * probe is read on a throwaway thread and abandoned once the table had time to arrive.
     */
    private String readGeteventProbeCached() {
        long now = clock.uptimeMillis();
        if (lastGeteventProbeMs > 0L && (now - lastGeteventProbeMs) < GETEVENT_RESCAN_MS) {
            return cachedGeteventProbe;
        }
        lastGeteventProbeMs = now;
        cachedGeteventProbe = io.runGeteventProbe();
        return cachedGeteventProbe;
    }

    @Override
    public String toString() {
        boolean active;
        int openReaders;
        synchronized (lock) {
            active = running;
            openReaders = readers.size();
        }
        return "GlobalHotkeyWatcher{active=" + active + " readers=" + openReaders
                + " generation=" + generation + "}";
    }
}
