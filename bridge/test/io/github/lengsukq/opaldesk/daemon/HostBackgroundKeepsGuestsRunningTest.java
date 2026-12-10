package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The user-reported bug: minimizing the desktop, or putting it in the background, paused or quit the hosted
 * App. Hiding the desktop is a change of <em>host visibility</em> and must never be a change of a hosted
 * App's <em>run state</em> (macdesk: minimizing is desktop bookkeeping, and its own "suspend" only lowers
 * the encoder frame rate).
 *
 * <p>Every assertion here is about which platform operation did or did not happen, driven through counting
 * fakes: the compositor may park a display so the reconciler stops judging it, and it may hold soft reclaim.
 * It may not change a window's state, release its {@code VirtualDisplay}, remove or restart its task,
 * force-stop its package, resize its display or put its screen to sleep. The only way this codebase can
 * sleep a hosted display is {@code releaseVirtualDisplay} (there is no per-display power setter on the
 * driver seam at all - {@code AndroidDisplayPowerHelper} only ever addresses the built-in panel), which is
 * exactly why {@code releaseCount} is the power assertion in disguise.
 */
public class HostBackgroundKeepsGuestsRunningTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    /** Counts every {@code VirtualDisplay} operation the compositor asks the platform to do. */
    private static final class CountingDriver implements VirtualDisplayPool.DisplayDriver {
        final List<String> events = new ArrayList<>();
        int createCount;
        int resizeCount;
        int releaseCount;
        int surfaceAttachCount;
        int surfaceDetachCount;
        private int nextDisplayId = 200;

        @Override
        public VirtualDisplayPool.DisplayDriver.CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            int id = nextDisplayId++;
            createCount++;
            events.add("createVd:" + id + " " + width + "x" + height + "@" + dpi);
            return new VirtualDisplayPool.DisplayDriver.CreatedDisplay("vd-" + id, id, "uid-" + id);
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
            resizeCount++;
            events.add("resizeVd:" + handle + " " + width + "x" + height + "@" + dpi);
        }

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {
            if (surface == null) {
                surfaceDetachCount++;
                events.add("detachSurface:" + handle);
            } else {
                surfaceAttachCount++;
                events.add("attachSurface:" + handle);
            }
        }

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {
            releaseCount++;
            events.add("releaseVd:" + displayId);
        }

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return ("jpeg-" + taskId).getBytes(StandardCharsets.UTF_8);
        }
    }

    /** Counts the task-side operations and answers the visibility probes the reconciler makes. */
    private static final class CountingRuntime implements CompositorEngine.AppRuntimeBridge {
        final List<String> events = new ArrayList<>();
        final Set<Integer> aliveTasks = new HashSet<>();
        final Set<Integer> runningBgTasks = new HashSet<>();
        final Map<Integer, Integer> topTaskByDisplay = new HashMap<>();
        final Map<Integer, Integer> visibleTaskByDisplay = new HashMap<>();
        final Set<Integer> removedTasks = new HashSet<>();
        final List<String> forceStopped = new ArrayList<>();
        final List<Integer> powerReads = new ArrayList<>();
        int launchCount;
        int focusDisplayCount;
        private int nextTaskId = 900;

        @Override
        public String resolveAppLabel(String pkg) {
            return "Label:" + pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            launchCount++;
            int tid = (existingTaskId > 0 && aliveTasks.contains(existingTaskId))
                    ? existingTaskId : nextTaskId++;
            aliveTasks.add(tid);
            runningBgTasks.add(tid);
            topTaskByDisplay.put(displayId, tid);
            visibleTaskByDisplay.put(displayId, tid);
            events.add("launch:" + tid + "@d" + displayId);
            return tid;
        }

        @Override
        public int findTopTaskIdOnDisplay(int displayId, String expectedPkg) {
            return topTaskByDisplay.getOrDefault(displayId, -1);
        }

        @Override
        public int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg) {
            return visibleTaskByDisplay.getOrDefault(displayId, -1);
        }

        @Override
        public boolean isTaskRunningWithActivities(int taskId, int displayId) {
            if (taskId > 0 && aliveTasks.contains(taskId) && runningBgTasks.contains(taskId)) return true;
            if (displayId <= 0) return false;
            Integer onDisplay = topTaskByDisplay.get(displayId);
            return onDisplay != null && aliveTasks.contains(onDisplay) && runningBgTasks.contains(onDisplay);
        }

        @Override
        public Set<Integer> collectAliveTaskIds() {
            return new HashSet<>(aliveTasks);
        }

        @Override
        public void removeTask(int taskId) {
            aliveTasks.remove(taskId);
            runningBgTasks.remove(taskId);
            topTaskByDisplay.values().removeIf(id -> id == taskId);
            visibleTaskByDisplay.values().removeIf(id -> id == taskId);
            removedTasks.add(taskId);
            events.add("removeTask:" + taskId);
        }

        @Override
        public void forceStopPackage(String pkg) {
            forceStopped.add(pkg);
            events.add("forceStop:" + pkg);
        }

        @Override
        public void focusDisplay(int displayId) {
            focusDisplayCount++;
            events.add("focusDisplay:" + displayId);
        }

        @Override
        public void onDisplayReleased(int displayId) {
            topTaskByDisplay.remove(displayId);
            visibleTaskByDisplay.remove(displayId);
            events.add("onDisplayReleased:" + displayId);
        }

        @Override
        public void releaseSurfaceHandle(Object surface) {}

        /**
         * Reports every managed display as awake, which is what a {@code VirtualDisplay} the daemon kept
         * leased really is. A read is the only power operation that exists: nothing here can switch a
         * display off.
         */
        @Override
        public String describeDisplayPower(int displayId) {
            powerReads.add(displayId);
            return "on";
        }
    }

    private static final class Fixture {
        final DaemonConfig config;
        final CountingDriver driver = new CountingDriver();
        final CountingRuntime runtime = new CountingRuntime();
        final VirtualDisplayPool vdPool;
        final CompositorEngine engine;

        Fixture(File dir, int maxDisplays) {
            config = new DaemonConfig(new File(dir, "hostbg_main.conf"), new File(dir, "hostbg_prof.conf"));
            config.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, maxDisplays, 2000, 1200, 240);
            vdPool = new VirtualDisplayPool(driver, maxDisplays, false);
            engine = new CompositorEngine(config, vdPool, runtime, null);
            // The scenario under test is a Helper whose process and Binder are alive while its UI stopped
            // drawing; a dead Binder is lane M's case, which arms the absent-client clock on top.
            engine.markHelperConnected(System.currentTimeMillis());
            assertTrue(engine.isHelperConnected());
        }

        int openAttached(String pkg) {
            int winId = engine.openOrFocusWindow(pkg, "", 0, BridgeProtocol.PROFILE_AUTO, 0, 0, 0, 0);
            assertTrue("openWindow must allocate an id", winId > 0);
            assertTrue("attach must allocate a display",
                    engine.attachWindowSurface(winId, new Object(), 960, 640, 240, 60f) > 0);
            return winId;
        }

        /** What the desktop does on its way to the background: every TextureView, and so every Surface, dies. */
        void detachAllSurfaces(int... windowIds) {
            for (int winId : windowIds) engine.detachWindowSurface(winId, false);
        }
    }

    private File subDir(String name) {
        File dir = new File(tmpDir.getRoot(), name);
        assertTrue(dir.mkdirs());
        return dir;
    }

    /**
     * The reported scenario end to end. The desktop goes to the background, so its surfaces are released,
     * and the platform stops reporting the tasks on those displays as visible. Before this change the
     * reconcile tick read that as "the user left these windows", minimized them, and 45s later destroyed
     * their displays - which reparents the task and stops the App.
     */
    @Test
    public void hidingTheDesktopNeverDemotesOrReleasesAHostedApp() {
        Fixture f = new Fixture(subDir("hide"), 4);
        int chat = f.openAttached("com.example.chat");
        int music = f.openAttached("com.example.music");
        WindowSession chatBefore = f.engine.getWindowSnapshot(chat);
        int chatDisplay = chatBefore.displayId;
        int chatTask = chatBefore.taskId;
        int musicDisplay = f.engine.getWindowSnapshot(music).displayId;
        int creates = f.driver.createCount;
        int launches = f.runtime.launchCount;

        f.detachAllSurfaces(chat, music);
        f.engine.setHostForeground(false, false, "desktop_stop", System.currentTimeMillis());

        // Nothing drew to those displays, so the platform no longer reports their tasks as visible.
        f.runtime.visibleTaskByDisplay.remove(chatDisplay);
        f.runtime.visibleTaskByDisplay.remove(musicDisplay);

        long t0 = System.currentTimeMillis();
        f.engine.reconcileWithSystemTasks(t0 + 3_000L);
        f.engine.reconcileWithSystemTasks(t0 + 20_000L);
        f.engine.reconcileWithSystemTasks(t0 + 46_000L);
        f.engine.reconcileWithSystemTasks(t0 + 600_000L);

        WindowSession chatAfter = f.engine.getWindowSnapshot(chat);
        WindowSession musicAfter = f.engine.getWindowSnapshot(music);
        assertNotNull(chatAfter);
        assertNotNull(musicAfter);
        assertEquals("A hidden host may not minimize a hosted window",
                BridgeProtocol.STATE_LIVE, chatAfter.state);
        assertEquals(BridgeProtocol.STATE_LIVE, musicAfter.state);
        assertEquals("The window must keep the display it already had", chatDisplay, chatAfter.displayId);
        assertEquals(musicDisplay, musicAfter.displayId);
        assertEquals(chatTask, chatAfter.taskId);
        assertEquals("Hiding the host must never release a VirtualDisplay", 0, f.driver.releaseCount);
        assertEquals("Hiding the host must never create a VirtualDisplay", creates, f.driver.createCount);
        assertEquals("Hiding the host must never resize a display", 0, f.driver.resizeCount);
        assertEquals("Hiding the host must never start an App again", launches, f.runtime.launchCount);
        assertTrue(f.runtime.removedTasks.isEmpty());
        assertTrue(f.runtime.forceStopped.isEmpty());
        assertEquals("The host is away, so reclaim is held by default", 0, f.vdPool.getReclaimedCount());

        // One grep answers "is it still LIVE and is its screen still awake".
        String dump = f.engine.describeGuestStates();
        assertTrue(dump, dump.contains("wid=" + chat + " pkg=com.example.chat user=0 state=LIVE"));
        assertTrue(dump, dump.contains("display=" + chatDisplay));
        assertTrue(dump, dump.contains("surface=detached"));
        assertTrue(dump, dump.contains("power=on"));
        assertFalse(dump, dump.contains("power=off"));
    }

    /**
     * Coming back from the background must be a Surface re-mount on the display the daemon never gave up:
     * no rebuild, no {@code am start}, no reload. This pins that the {@code OPALDESK_REATTACH reused=1}
     * path is the one this scenario actually walks.
     */
    @Test
    public void returningToTheDesktopReMountsTheSameDisplayWithoutRelaunching() {
        Fixture f = new Fixture(subDir("return"), 4);
        int winId = f.openAttached("com.example.video");
        int displayId = f.engine.getWindowSnapshot(winId).displayId;
        int taskId = f.engine.getWindowSnapshot(winId).taskId;
        int creates = f.driver.createCount;
        int launches = f.runtime.launchCount;

        f.detachAllSurfaces(winId);
        f.engine.setHostForeground(false, false, "desktop_stop", System.currentTimeMillis());
        f.runtime.visibleTaskByDisplay.remove(displayId);
        long t0 = System.currentTimeMillis();
        f.engine.reconcileWithSystemTasks(t0 + 3_000L);
        f.engine.reconcileWithSystemTasks(t0 + 90_000L);

        assertFalse("The desktop is not drawing any more", f.engine.isHostForeground());
        f.engine.markHelperConnected(t0);
        int rebound = f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);

        assertEquals("The returning desktop must reuse its display", displayId, rebound);
        assertEquals(creates, f.driver.createCount);
        assertEquals("Re-mounting an unchanged display must not resize it", 0, f.driver.resizeCount);
        assertEquals("A re-mount must not start the App again", launches, f.runtime.launchCount);
        assertEquals(0, f.driver.releaseCount);
        WindowSession after = f.engine.getWindowSnapshot(winId);
        assertEquals(taskId, after.taskId);
        assertEquals(BridgeProtocol.STATE_LIVE, after.state);
        assertFalse(after.awaitingHelperReattach);
        assertTrue(f.engine.isHostForeground());
        assertEquals("A mounted Surface releases the reclaim hold", false, f.vdPool.isHostHiddenHold());
        assertTrue(f.engine.describeGuestStates(), f.engine.describeGuestStates().contains("surface=mounted"));
    }

    /**
     * Soft reclaim (memory-pressure hibernation) is held while nobody is looking. The control case in the
     * next test proves the hold is what stops it, not a pool that could not have evicted anything.
     */
    @Test
    public void reclaimIsHeldWhileTheDesktopIsHidden() {
        Fixture f = new Fixture(subDir("hold"), 4);
        int a = f.openAttached("com.example.a");
        int b = f.openAttached("com.example.b");
        int c = f.openAttached("com.example.c");
        int d = f.openAttached("com.example.d");
        f.engine.performWindowAction(d, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
        // Old enough to be an LRU candidate, and minimized before the host disappeared.
        f.engine.getWindowSnapshot(d).minimizedAtMs = System.currentTimeMillis() - 31_000L;

        f.detachAllSurfaces(a, b, c);
        f.engine.setHostForeground(false, false, "desktop_stop", System.currentTimeMillis());
        assertTrue("A hidden desktop holds reclaim by default", f.vdPool.isHostHiddenHold());
        assertTrue(f.vdPool.isProtectedActivity());

        // 4 leased displays over a soft budget of 3, which is what normally hibernates one.
        f.engine.updateMemoryPressure(300_000L, 4_194_304L, false);

        assertEquals("Nothing may hibernate while the host is hidden", 0, f.driver.releaseCount);
        assertEquals(0, f.vdPool.getReclaimedCount());
        assertEquals(BridgeProtocol.STATE_LIVE, f.engine.getWindowSnapshot(a).state);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, f.engine.getWindowSnapshot(d).state);

        // The desktop is back: the hold is gone, so pressure reclaims exactly as it used to.
        f.engine.attachWindowSurface(a, new Object(), 0, 0, 0, 60f);
        f.engine.attachWindowSurface(b, new Object(), 0, 0, 0, 60f);
        f.engine.attachWindowSurface(c, new Object(), 0, 0, 0, 60f);
        assertFalse(f.vdPool.isHostHiddenHold());
        f.engine.updateMemoryPressure(300_000L, 4_194_304L, false);
        assertEquals("With the host visible, pressure reclaims again", 1, f.driver.releaseCount);
        assertEquals(1, f.vdPool.getReclaimedCount());
    }

    /** Control for {@link #reclaimIsHeldWhileTheDesktopIsHidden}: the hold is a real gate. */
    @Test
    public void reclaimRunsNormallyWhileTheDesktopIsVisible() {
        Fixture f = new Fixture(subDir("free"), 4);
        f.openAttached("com.example.a");
        f.openAttached("com.example.b");
        f.openAttached("com.example.c");
        int d = f.openAttached("com.example.d");
        f.engine.performWindowAction(d, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
        f.engine.getWindowSnapshot(d).minimizedAtMs = System.currentTimeMillis() - 31_000L;

        assertFalse(f.vdPool.isHostHiddenHold());
        f.engine.updateMemoryPressure(300_000L, 4_194_304L, false);

        assertEquals(1, f.driver.releaseCount);
        assertEquals(1, f.vdPool.getReclaimedCount());
    }

    /**
     * A minimized window is the same case in a different costume: destroying its display is what stops the
     * App, so by default no idle grace may release it. Arming the explicit power-save option restores the
     * 45s teardown, which is the only way back to the old behavior.
     */
    @Test
    public void aMinimizedWindowKeepsItsDisplayUnlessThePowerSaveOptionIsArmed() {
        Fixture kept = new Fixture(subDir("min-held"), 4);
        int win = kept.openAttached("com.example.game");
        int other = kept.openAttached("com.example.other");
        int displayId = kept.engine.getWindowSnapshot(win).displayId;
        kept.engine.performWindowAction(win, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
        // The other window is still under a Surface, so the host stays visible here: this exercises the
        // minimized grace on its own, not the hidden-host park.
        assertTrue(kept.engine.isHostForeground());
        long t0 = System.currentTimeMillis();
        kept.engine.reconcileWithSystemTasks(t0 + 46_000L);
        kept.engine.reconcileWithSystemTasks(t0 + 300_000L);
        assertEquals("A minimized window must not lose its display on a timer", 0, kept.driver.releaseCount);
        assertEquals(displayId, kept.engine.getWindowSnapshot(win).displayId);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, kept.engine.getWindowSnapshot(win).state);
        assertNotNull(kept.engine.getWindowSnapshot(other));

        Fixture released = new Fixture(subDir("min-released"), 4);
        int win2 = released.openAttached("com.example.game");
        released.openAttached("com.example.other");
        released.engine.setHostForeground(true, true, "setting", System.currentTimeMillis());
        assertTrue(released.engine.isHostSuspendWhenHidden());
        released.engine.performWindowAction(win2, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
        long t1 = System.currentTimeMillis();
        released.engine.reconcileWithSystemTasks(t1 + 44_000L);
        assertEquals("The power-save option must keep the old 45s grace", 0, released.driver.releaseCount);
        released.engine.reconcileWithSystemTasks(t1 + 46_000L);
        assertEquals(1, released.driver.releaseCount);
        assertEquals(-1, released.engine.getWindowSnapshot(win2).displayId);
    }

    /**
     * The visibility report is not a reason to unbind anything. When the desktop still has its Surfaces
     * mounted (a dialog or another app covering it), reporting "I am hidden" must leave them exactly where
     * they are: no {@code setSurface(null)}, no released lease, no changed state.
     */
    @Test
    public void theVisibilityReportItselfNeverUnbindsASurface() {
        Fixture f = new Fixture(subDir("nobind"), 4);
        int win = f.openAttached("com.example.app");
        int detachesBefore = f.driver.surfaceDetachCount;

        f.engine.setHostForeground(false, false, "desktop_stop", System.currentTimeMillis());

        assertEquals("The visibility report must not unbind a Surface",
                detachesBefore, f.driver.surfaceDetachCount);
        assertEquals(0, f.driver.releaseCount);
        assertEquals(1, f.driver.createCount);
        assertEquals(0, f.driver.resizeCount);
        assertEquals(BridgeProtocol.STATE_LIVE, f.engine.getWindowSnapshot(win).state);
        assertFalse("A window that is still drawn needs no park",
                f.engine.getWindowSnapshot(win).awaitingHelperReattach);
    }

    /** The defaults are the whole fix: an untouched daemon parks, holds and never suspends. */
    @Test
    public void powerSaveIsOffByDefaultAndParksInsteadOfSuspending() {
        Fixture f = new Fixture(subDir("defaults"), 4);
        int win = f.openAttached("com.example.app");
        assertFalse("The suspend-when-hidden opt-in must default to off", f.engine.isHostSuspendWhenHidden());

        f.detachAllSurfaces(win);
        // The last client Surface going away is itself the host-visibility edge, so a Helper that never
        // sends TX_SET_HOST_FOREGROUND still gets the macdesk behavior.
        assertFalse(f.engine.isHostForeground());
        assertTrue(f.vdPool.isHostHiddenHold());
        assertTrue("The display is parked, not judged", f.engine.getWindowSnapshot(win).awaitingHelperReattach);
        assertEquals(BridgeProtocol.STATE_LIVE, f.engine.getWindowSnapshot(win).state);
        assertEquals(0, f.driver.releaseCount);
    }

    /**
     * The explicit power-save option has to keep the pre-fix teardown reachable, including for the whole
     * desktop being backgrounded: the reconciler may still minimize what it cannot see and still release
     * the idle display afterwards.
     */
    @Test
    public void powerSaveOptionRestoresTheLegacyTeardown() {
        Fixture f = new Fixture(subDir("legacy"), 4);
        int win = f.openAttached("com.example.app");
        int displayId = f.engine.getWindowSnapshot(win).displayId;
        f.engine.setHostForeground(true, true, "setting", System.currentTimeMillis());

        f.detachAllSurfaces(win);
        f.engine.setHostForeground(false, true, "desktop_stop", System.currentTimeMillis());
        assertFalse(f.engine.isHostForeground());
        assertFalse("Power save must not hold reclaim", f.vdPool.isHostHiddenHold());
        f.runtime.visibleTaskByDisplay.remove(displayId);

        long t0 = System.currentTimeMillis();
        f.engine.reconcileWithSystemTasks(t0 + 3_000L);
        f.engine.reconcileWithSystemTasks(t0 + 4_000L);
        assertEquals(BridgeProtocol.STATE_MINIMIZED, f.engine.getWindowSnapshot(win).state);
        f.engine.reconcileWithSystemTasks(t0 + 50_000L);
        assertEquals(1, f.driver.releaseCount);
        assertEquals(-1, f.engine.getWindowSnapshot(win).displayId);
    }
}
