package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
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
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Issue ③'s last mile: the UI client (Helper) is killed or restarted, and the daemon must keep the
 * virtual screen and its task exactly as they were. A disconnect may only detach the client
 * {@code Surface}; a reconnect may only re-mount one. Nothing in between may release a
 * {@code VirtualDisplay}, remove a task, force-stop a package, resize a display or start an Activity -
 * every one of those is what makes the App reload and the window picture disappear.
 *
 * <p>Driven through counting fakes (no Android {@code VirtualDisplay} is created), so each assertion is
 * about which platform operation did or did not happen.
 */
public class HelperDisconnectReattachTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    /** Records every {@code VirtualDisplay} operation the compositor asks the platform to do. */
    private static final class CountingDriver implements VirtualDisplayPool.DisplayDriver {
        final List<String> events = new ArrayList<>();
        int createCount = 0;
        int resizeCount = 0;
        int releaseCount = 0;
        int surfaceAttachCount = 0;
        int surfaceDetachCount = 0;
        private int nextDisplayId = 200;

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            int id = nextDisplayId++;
            createCount++;
            events.add("createVd:" + id + " " + width + "x" + height + "@" + dpi);
            return new CreatedDisplay("vd-" + id, id, "uid-" + id);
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

    /** Counts the task-side operations: launches/moves, removals and force-stops. */
    private static final class CountingRuntime implements CompositorEngine.AppRuntimeBridge {
        final List<String> events = new ArrayList<>();
        final Set<Integer> aliveTasks = new HashSet<>();
        final Set<Integer> runningBgTasks = new HashSet<>();
        final Map<Integer, Integer> topTaskByDisplay = new HashMap<>();
        final Map<Integer, Integer> visibleTaskByDisplay = new HashMap<>();
        final Set<Integer> removedTasks = new HashSet<>();
        final List<String> forceStopped = new ArrayList<>();
        int launchCount = 0;
        int focusDisplayCount = 0;
        private int nextTaskId = 900;

        @Override
        public String resolveAppLabel(String pkg) {
            return "Label:" + pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            launchCount++;
            // A task that is still alive is reparented onto the display; a reclaimed one starts fresh and
            // gets a new id, which is what lets the tests tell a move from a reload.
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
    }

    private static final class Fixture {
        final DaemonConfig config;
        final CountingDriver driver = new CountingDriver();
        final CountingRuntime runtime = new CountingRuntime();
        final CompositorEngine engine;

        Fixture(File dir) {
            config = new DaemonConfig(new File(dir, "reconnect_main.conf"), new File(dir, "reconnect_prof.conf"));
            config.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 2000, 1200, 240);
            engine = new CompositorEngine(config, new VirtualDisplayPool(driver, 4, false), runtime, null);
        }

        /** Opens one window of {@code pkg} for {@code userId} and mounts a client surface on it. */
        int openAttached(String pkg, int userId) {
            int winId = engine.openOrFocusWindow(pkg, "", userId, BridgeProtocol.PROFILE_AUTO, 0, 0, 0, 0);
            assertTrue("openWindow must allocate an id", winId > 0);
            assertTrue("attach must allocate a display", engine.attachWindowSurface(winId, new Object(), 960, 640, 240, 60f) > 0);
            return winId;
        }
    }

    private File subDir(String name) {
        File dir = new File(tmpDir.getRoot(), name);
        assertTrue(dir.mkdirs());
        return dir;
    }

    @Test
    public void disconnectDetachesSurfacesOnlyAndReattachReusesTheSameDisplayAndTask() {
        Fixture f = new Fixture(tmpDir.getRoot());
        int winId = f.openAttached("com.example.chat", 0);
        WindowSession attached = f.engine.getWindowSnapshot(winId);
        int displayId = attached.displayId;
        int taskId = attached.taskId;
        assertEquals(1, f.runtime.launchCount);
        assertEquals(1, f.driver.createCount);

        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());

        // The disconnect itself: the Surface leaves the display, and the display, task and App stay put.
        assertEquals("A disconnect must never release a VirtualDisplay", 0, f.driver.releaseCount);
        assertEquals("A disconnect must never create a VirtualDisplay", 1, f.driver.createCount);
        assertEquals("A disconnect must never resize the display", 0, f.driver.resizeCount);
        assertEquals(1, f.driver.surfaceDetachCount);
        assertEquals(Set.of(taskId), f.runtime.aliveTasks);
        assertTrue(f.runtime.removedTasks.isEmpty());
        assertTrue(f.runtime.forceStopped.isEmpty());
        assertEquals("A disconnect must not start the App", 1, f.runtime.launchCount);
        WindowSession frozen = f.engine.getWindowSnapshot(winId);
        assertEquals("The window must stay on its display while the client is away", displayId, frozen.displayId);
        assertEquals(taskId, frozen.taskId);
        assertEquals(BridgeProtocol.STATE_LIVE, frozen.state);
        assertTrue(frozen.awaitingHelperReattach);
        assertFalse(f.engine.isHelperConnected());
        assertFalse(f.engine.hasAttachedClientSurfaces());

        // The client comes back and mounts a Surface again: that is the only operation it needs.
        f.engine.markHelperConnected(System.currentTimeMillis());
        assertTrue(f.engine.isHelperConnected());
        int rebound = f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);

        assertEquals("A returning client must reuse the display it already had", displayId, rebound);
        assertEquals(1, f.driver.createCount);
        assertEquals("Re-mounting an unchanged display must not resize it", 0, f.driver.resizeCount);
        assertEquals("A reattach must not start the App again", 1, f.runtime.launchCount);
        assertEquals(0, f.driver.releaseCount);
        assertTrue(f.runtime.removedTasks.isEmpty());
        assertTrue(f.runtime.forceStopped.isEmpty());
        assertEquals(1, f.driver.surfaceAttachCount);
        assertTrue(f.driver.events.contains("attachSurface:vd-" + displayId));
        WindowSession reattached = f.engine.getWindowSnapshot(winId);
        assertEquals(taskId, reattached.taskId);
        assertFalse("The reattach marker is one-shot", reattached.awaitingHelperReattach);
        assertTrue(reattached.isLive());
    }

    @Test
    public void invisibleTaskOnAFrozenDisplayIsReusedWithoutAnyLaunch() {
        Fixture f = new Fixture(tmpDir.getRoot());
        int winId = f.openAttached("com.example.map", 0);
        int displayId = f.engine.getWindowSnapshot(winId).displayId;
        int taskId = f.engine.getWindowSnapshot(winId).taskId;

        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());
        // Nothing drew to the display while the client was away, so the platform stops reporting the task
        // as visible even though it is still sitting on that display.
        f.runtime.visibleTaskByDisplay.remove(displayId);

        f.engine.markHelperConnected(System.currentTimeMillis());
        int rebound = f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);

        assertEquals(displayId, rebound);
        assertEquals("A task that never left its display must not be relaunched", 1, f.runtime.launchCount);
        assertEquals("Focusing the display is the whole reattach", 1, f.runtime.focusDisplayCount);
        assertEquals(0, f.driver.releaseCount);
        assertEquals(1, f.driver.createCount);
        WindowSession after = f.engine.getWindowSnapshot(winId);
        assertEquals(taskId, after.taskId);
        assertEquals(after.displayId, after.taskConfirmedDisplayId);
    }

    @Test
    public void reconciliationKeepsAnAbsentClientsWindowsAndDisplaysAlive() {
        Fixture f = new Fixture(tmpDir.getRoot());
        int winId = f.openAttached("com.example.browser", 0);
        int displayId = f.engine.getWindowSnapshot(winId).displayId;

        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());
        f.runtime.visibleTaskByDisplay.remove(displayId);

        // The 2s/10s reconcile ticks keep running while nobody is looking. Before this change they saw an
        // invisible task, minimized the window, and 45s later released its display.
        long t0 = System.currentTimeMillis();
        f.engine.reconcileWithSystemTasks(t0 + 3_000L);
        f.engine.reconcileWithSystemTasks(t0 + CompositorEngine.EMPTY_DISPLAY_SETTLE_MS + 50L);
        f.engine.reconcileWithSystemTasks(t0 + 20_000L);

        WindowSession ws = f.engine.getWindowSnapshot(winId);
        assertNotNull("No window may be auto-closed while the client is merely away", ws);
        assertEquals(BridgeProtocol.STATE_LIVE, ws.state);
        assertEquals(displayId, ws.displayId);
        assertEquals(0, f.driver.releaseCount);
        assertEquals(1, f.driver.createCount);
        assertEquals(1, f.runtime.launchCount);
        assertEquals(0, f.runtime.removedTasks.size());

        // The user comes back: same display, same task, still no start.
        f.engine.markHelperConnected(System.currentTimeMillis());
        assertEquals(displayId, f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f));
        assertEquals(1, f.runtime.launchCount);
    }

    @Test
    public void taskReclaimedWhileClientWasAwayIsStartedExactlyOnce() {
        Fixture f = new Fixture(tmpDir.getRoot());
        int winId = f.openAttached("com.example.music", 0);
        int displayId = f.engine.getWindowSnapshot(winId).displayId;
        int lostTaskId = f.engine.getWindowSnapshot(winId).taskId;

        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());
        // The system reclaimed the task itself (low memory, or the user swiped it out of recents).
        f.runtime.aliveTasks.remove(lostTaskId);
        f.runtime.runningBgTasks.remove(lostTaskId);
        f.runtime.topTaskByDisplay.remove(displayId);
        f.runtime.visibleTaskByDisplay.remove(displayId);

        f.engine.markHelperConnected(System.currentTimeMillis());
        int rebound = f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);

        assertEquals("The display is still the one the daemon never released", displayId, rebound);
        assertEquals("A genuinely lost task is started exactly once", 2, f.runtime.launchCount);
        assertEquals(1, f.driver.createCount);
        assertEquals(0, f.driver.releaseCount);
        assertTrue(f.runtime.forceStopped.isEmpty());
        assertTrue(f.runtime.removedTasks.isEmpty());
        WindowSession after = f.engine.getWindowSnapshot(winId);
        assertNotNull(after);
        assertNotEquals("A cold start gets the new task the platform reports", lostTaskId, after.taskId);
        assertFalse(after.awaitingHelperReattach);

        // Re-mounting another Surface for the same window must not start anything again.
        f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);
        assertEquals(2, f.runtime.launchCount);
        assertEquals(1, f.driver.createCount);
    }

    @Test
    public void taskMovedOffTheDisplayIsMovedBackOnceWithoutForceStopOrANewDisplay() {
        Fixture f = new Fixture(tmpDir.getRoot());
        int winId = f.openAttached("com.example.shop", 0);
        int displayId = f.engine.getWindowSnapshot(winId).displayId;
        int taskId = f.engine.getWindowSnapshot(winId).taskId;

        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());
        // An OEM ROM reparented the task elsewhere: it is alive, just not on this display.
        f.runtime.topTaskByDisplay.remove(displayId);
        f.runtime.visibleTaskByDisplay.remove(displayId);

        f.engine.markHelperConnected(System.currentTimeMillis());
        int rebound = f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);

        assertEquals(displayId, rebound);
        assertEquals("A moved task is handed back once", 2, f.runtime.launchCount);
        assertEquals(1, f.driver.createCount);
        assertEquals(0, f.driver.releaseCount);
        assertTrue(f.runtime.forceStopped.isEmpty());
        assertTrue(f.runtime.removedTasks.isEmpty());
        WindowSession after = f.engine.getWindowSnapshot(winId);
        assertEquals("A surviving task is reparented, never replaced", taskId, after.taskId);
        assertEquals(displayId, after.displayId);
    }

    @Test
    public void displaysAreReleasedOnlyOnceTheAbsenceDeadlineExpires() {
        Fixture f = new Fixture(tmpDir.getRoot());
        f.engine.setHelperAbsentReleaseMs(60_000L);
        int w1 = f.openAttached("com.example.a", 0);
        int w2 = f.openAttached("com.example.b", 0);
        int d1 = f.engine.getWindowSnapshot(w1).displayId;
        int d2 = f.engine.getWindowSnapshot(w2).displayId;
        int t1 = f.engine.getWindowSnapshot(w1).taskId;
        assertEquals(2, f.runtime.launchCount);
        long absentSince = System.currentTimeMillis();

        f.engine.markHelperDisconnected("binder_death", absentSince);

        f.engine.expireHelperAbsence(absentSince + 30_000L);
        assertEquals("Nothing may be released before the deadline", 0, f.driver.releaseCount);
        assertEquals(d1, f.engine.getWindowSnapshot(w1).displayId);
        assertEquals(d2, f.engine.getWindowSnapshot(w2).displayId);

        f.engine.expireHelperAbsence(absentSince + 61_000L);
        assertEquals("The deadline releases the displays", 2, f.driver.releaseCount);
        assertEquals(-1, f.engine.getWindowSnapshot(w1).displayId);
        assertEquals(BridgeProtocol.STATE_HIBERNATED, f.engine.getWindowSnapshot(w1).state);
        assertFalse(f.engine.getWindowSnapshot(w1).awaitingHelperReattach);
        assertNotNull("A released window keeps a snapshot card so the picture is still there",
                f.engine.getHibernatedSnapshotBytes(w1));
        assertEquals("The deadline releases displays, not tasks", t1, f.engine.getWindowSnapshot(w1).taskId);
        assertTrue(f.runtime.removedTasks.isEmpty());
        assertTrue(f.runtime.forceStopped.isEmpty());
        assertTrue(f.runtime.events.contains("onDisplayReleased:" + d1));
        assertTrue(f.runtime.events.contains("onDisplayReleased:" + d2));

        // A late return still works: a new display, and the task that survived underneath is moved back.
        f.engine.markHelperConnected(System.currentTimeMillis());
        assertTrue(f.engine.attachWindowSurface(w1, new Object(), 0, 0, 0, 60f) > 0);
        assertEquals(3, f.driver.createCount);
        assertEquals(3, f.runtime.launchCount);
        assertEquals(t1, f.engine.getWindowSnapshot(w1).taskId);
    }

    @Test
    public void userCloseAndExitDesktopReleaseImmediately() {
        Fixture f = new Fixture(tmpDir.getRoot());
        int w1 = f.openAttached("com.example.mail", 0);
        int d1 = f.engine.getWindowSnapshot(w1).displayId;
        int tid = f.engine.getWindowSnapshot(w1).taskId;

        assertTrue(f.engine.performWindowAction(w1, BridgeProtocol.WIN_ACTION_CLOSE, null));
        assertEquals("A user close releases its display at once", 1, f.driver.releaseCount);
        assertTrue(f.runtime.removedTasks.contains(tid));

        int w2 = f.openAttached("com.example.cal", 0);
        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());
        assertEquals("Exiting the desktop is not a reason to release anything", 1, f.driver.releaseCount);

        f.engine.closeAllWindows(false, "shutdown");
        assertEquals("Closing every window releases every display", 2, f.driver.releaseCount);
        assertEquals(0, f.engine.getWindowCount());
        assertNull(f.engine.getWindowSnapshot(w2));
        assertEquals("removeUnderlyingTasks=false must not touch tasks", 1, f.runtime.removedTasks.size());
        assertTrue(f.runtime.events.contains("onDisplayReleased:" + d1));
    }

    @Test
    public void fullscreenPresentationFrameAndDirectionSurviveAHelperDeath() {
        Fixture f = new Fixture(subDir("keep-fullscreen"));
        String pkg = "com.example.video";
        assertTrue(f.config.setAppOrientationMode(pkg, BridgeProtocol.ORIENTATION_FOLLOW_APP));
        int winId = f.openAttached(pkg, 0);
        assertTrue(f.engine.performWindowAction(winId, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        WindowSession fullscreen = f.engine.getWindowSnapshot(winId);
        IntRect frame = fullscreen.frame;
        int orientationMode = fullscreen.orientationMode;
        int specWidth = fullscreen.contentWidth;
        int specHeight = fullscreen.contentHeight;
        int specDpi = fullscreen.contentDpi;
        int resizesBefore = f.driver.resizeCount;

        f.engine.markHelperDisconnected("binder_death", System.currentTimeMillis());
        f.engine.reconcileWithSystemTasks(System.currentTimeMillis() + 30_000L);

        f.engine.markHelperConnected(System.currentTimeMillis());
        f.engine.attachWindowSurface(winId, new Object(), 0, 0, 0, 60f);

        // The old path minimized the window first, and minimizing dropped fullscreen plus the fullscreen
        // box. A disconnect is not a minimize, so every parameter the user was looking at stays.
        WindowSession after = f.engine.getWindowSnapshot(winId);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, after.presentation);
        assertEquals(frame, after.frame);
        assertEquals(orientationMode, after.orientationMode);
        assertEquals(specWidth, after.contentWidth);
        assertEquals(specHeight, after.contentHeight);
        assertEquals(specDpi, after.contentDpi);
        assertEquals(resizesBefore, f.driver.resizeCount);
        assertEquals(0, f.driver.releaseCount);
    }

    @Test
    public void appCloneRestoresItsOwnSnapshotInsteadOfThePrimaries() {
        Fixture f = new Fixture(subDir("clone"));
        String pkg = "com.example.clone";
        IntRect primaryBounds = new IntRect(200, 120, 1000, 720);
        IntRect cloneBounds = new IntRect(120, 200, 720, 800);

        int primary = f.openAttached(pkg, 0);
        assertTrue(f.engine.updateWindowFrame(primary, primaryBounds.left, primaryBounds.top,
                primaryBounds.right, primaryBounds.bottom, BridgeProtocol.PRES_FLOATING));
        assertTrue(f.engine.performWindowAction(primary, BridgeProtocol.WIN_ACTION_CLOSE, null));

        int clone = f.openAttached(pkg, 11);
        assertNotEquals("A clone with no record of its own must not inherit the primary's rect",
                primaryBounds, f.engine.getWindowSnapshot(clone).frame);
        assertTrue(f.engine.updateWindowFrame(clone, cloneBounds.left, cloneBounds.top,
                cloneBounds.right, cloneBounds.bottom, BridgeProtocol.PRES_FLOATING));
        assertTrue(f.engine.performWindowAction(clone, BridgeProtocol.WIN_ACTION_CLOSE, null));

        // The per-package bounds file has only one slot, and the clone's close overwrote it. Restoring by
        // package alone would hand the primary the clone's position.
        int cloneAgain = f.engine.openOrFocusWindow(pkg, "", 11, BridgeProtocol.PROFILE_AUTO, 0, 0, 0, 0);
        IntRect restoredClone = f.engine.getWindowSnapshot(cloneAgain).frame;
        assertEquals(cloneBounds.left, restoredClone.left);
        assertEquals(cloneBounds.top, restoredClone.top);
        assertEquals(cloneBounds.width(), restoredClone.width());
        assertEquals(cloneBounds.height(), restoredClone.height());
        assertTrue(f.engine.performWindowAction(cloneAgain, BridgeProtocol.WIN_ACTION_CLOSE, null));

        int primaryAgain = f.engine.openOrFocusWindow(pkg, "", 0, BridgeProtocol.PROFILE_AUTO, 0, 0, 0, 0);
        IntRect restoredPrimary = f.engine.getWindowSnapshot(primaryAgain).frame;
        assertEquals(primaryBounds.left, restoredPrimary.left);
        assertEquals(primaryBounds.top, restoredPrimary.top);
        assertEquals(primaryBounds.width(), restoredPrimary.width());
        assertEquals(primaryBounds.height(), restoredPrimary.height());
    }

    @Test
    public void cloneWithoutItsOwnRecordFallsBackToTheCascadeNotThePrimariesRect() {
        Fixture f = new Fixture(subDir("clone2"));
        String pkg = "com.example.twins";
        IntRect primaryBounds = new IntRect(200, 120, 1000, 720);

        int primary = f.openAttached(pkg, 0);
        assertTrue(f.engine.updateWindowFrame(primary, primaryBounds.left, primaryBounds.top,
                primaryBounds.right, primaryBounds.bottom, BridgeProtocol.PRES_FLOATING));
        assertTrue(f.engine.performWindowAction(primary, BridgeProtocol.WIN_ACTION_CLOSE, null));

        // This profile never had a window: no record at all beats the wrong window's record.
        int fresh = f.engine.openOrFocusWindow(pkg, "", 12, BridgeProtocol.PROFILE_AUTO, 0, 0, 0, 0);
        assertNotEquals(primaryBounds, f.engine.getWindowSnapshot(fresh).frame);
        assertTrue(f.engine.performWindowAction(fresh, BridgeProtocol.WIN_ACTION_CLOSE, null));

        // The primary still restores exactly its own rect, even though its clone wrote the bounds file last.
        IntRect restored = f.engine.getWindowSnapshot(
                f.engine.openOrFocusWindow(pkg, "", 0, BridgeProtocol.PROFILE_AUTO, 0, 0, 0, 0)).frame;
        assertEquals(primaryBounds.left, restored.left);
        assertEquals(primaryBounds.top, restored.top);
        assertEquals(primaryBounds.width(), restored.width());
        assertEquals(primaryBounds.height(), restored.height());
    }
}
