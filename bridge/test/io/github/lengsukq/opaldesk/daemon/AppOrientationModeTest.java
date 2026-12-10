package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * "Follow the app" orientation (issue #8): rotation is polled independently of drawing and the
 * VirtualDisplay geometry stays frozen while the platform has the display rotated.
 */
public class AppOrientationModeTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private static final class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
        final List<Integer> requestedOrientationModes = new CopyOnWriteArrayList<>();
        final List<String> createdNames = new CopyOnWriteArrayList<>();
        final List<Integer> releasedDisplayIds = new CopyOnWriteArrayList<>();

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            requestedOrientationModes.add(orientationMode);
            createdNames.add(name);
            return new CreatedDisplay("vd-" + name, 300 + createdNames.size(), "uid-" + name);
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {}

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {}

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {
            releasedDisplayIds.add(displayId);
        }

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return new byte[0];
        }
    }

    private static final class FakeRuntime implements CompositorEngine.AppRuntimeBridge {
        volatile int rotation = 0;
        volatile int requestedRotation = -1;
        volatile boolean rescueEnabled = false;
        final List<String> orientationModeApplications = new CopyOnWriteArrayList<>();
        final List<String> envCompatApplications = new CopyOnWriteArrayList<>();
        final List<String> forceStoppedPackages = new CopyOnWriteArrayList<>();

        @Override
        public void applyDisplayOrientation(int displayId, int orientationMode) {
            orientationModeApplications.add(displayId + ":" + orientationMode);
        }

        @Override
        public void applyAppOrientationCompat(String pkg, int orientationMode) {
            envCompatApplications.add(pkg + ":" + orientationMode);
        }

        @Override
        public int probeAppRequestedRotation(String pkg, String cls, int userId) {
            return requestedRotation;
        }

        @Override
        public boolean isOrientationRescueEnabled() {
            return rescueEnabled;
        }

        @Override
        public void forceStopPackage(String pkg, int userId) {
            forceStoppedPackages.add(pkg);
        }

        @Override
        public String resolveAppLabel(String pkg) {
            return pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            return 900;
        }

        @Override
        public int findTopTaskIdOnDisplay(int displayId, String expectedPkg) {
            return 900;
        }

        @Override
        public Set<Integer> collectAliveTaskIds() {
            return Collections.singleton(900);
        }

        @Override
        public void removeTask(int taskId) {}

        @Override
        public void forceStopPackage(String pkg) {}

        @Override
        public void onDisplayReleased(int displayId) {}

        @Override
        public void releaseSurfaceHandle(Object surface) {}

        @Override
        public int pollDisplayRotation(int displayId) {
            return displayId > 0 ? rotation : -1;
        }
    }

    private DaemonConfig newConfig(String name) throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"), new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        return cfg;
    }

    @Test
    public void followModeIsCarriedIntoVirtualDisplayCreation() throws Exception {
        DaemonConfig cfg = newConfig("follow-create");
        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertEquals(BridgeProtocol.ORIENTATION_FOLLOW_APP, engine.getWindowSnapshot(wid).orientationMode);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        assertEquals(Collections.singletonList(BridgeProtocol.ORIENTATION_FOLLOW_APP),
                driver.requestedOrientationModes);
    }

    @Test
    public void rotatedFollowedDisplayFreezesGeometryUntilRotationClears() throws Exception {
        DaemonConfig cfg = newConfig("follow-freeze");
        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        WindowSession session = engine.getWindowSnapshot(wid);
        int baseW = session.contentWidth;
        int baseH = session.contentHeight;
        int baseDpi = session.contentDpi;

        runtime.rotation = 1;
        engine.pollDisplayRotations();
        assertEquals(1, engine.getWindowSnapshot(wid).displayRotation);

        engine.updateWindowFrame(wid, 40, 40, 1500, 700, BridgeProtocol.PRES_FLOATING);
        WindowSession rotated = engine.getWindowSnapshot(wid);
        assertEquals(1460, rotated.frame.width());
        assertEquals(baseW, rotated.contentWidth);
        assertEquals(baseH, rotated.contentHeight);
        assertEquals(baseDpi, rotated.contentDpi);

        runtime.rotation = 0;
        engine.pollDisplayRotations();
        engine.updateWindowFrame(wid, 40, 40, 1500, 700, BridgeProtocol.PRES_FLOATING);
        WindowSession landscape = engine.getWindowSnapshot(wid);
        assertEquals(0, landscape.displayRotation);
        assertTrue("geometry must follow the frame again once rotation cleared",
                landscape.contentWidth != baseW || landscape.contentHeight != baseH);
    }

    @Test
    public void switchingToFollowAppAppliesPlatformPolicyAndPollsInTheSameCall() throws Exception {
        DaemonConfig cfg = newConfig("follow-switch");
        FakeRuntime runtime = new FakeRuntime();
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        int displayId = engine.getWindowSnapshot(wid).displayId;
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE, engine.getWindowSnapshot(wid).orientationMode);

        // The platform had already turned the display for the app: the switch must pick that up now.
        runtime.rotation = 1;
        assertTrue(cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP));
        engine.reapplyAppOrientationMode("com.example.video");

        WindowSession switched = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.ORIENTATION_FOLLOW_APP, switched.orientationMode);
        assertEquals("the mode switch must poll the platform instead of waiting for a tick",
                1, switched.displayRotation);
        assertTrue(runtime.orientationModeApplications.contains(
                displayId + ":" + BridgeProtocol.ORIENTATION_FOLLOW_APP));
        assertTrue("the request-suppressing compat set must be released on the switch",
                runtime.envCompatApplications.contains(
                        "com.example.video:" + BridgeProtocol.ORIENTATION_FOLLOW_APP));
        // Rotation freeze: the committed (unrotated) buffer is kept, the client turns it.
        assertEquals(switched.contentHeight, engine.getWindowSnapshot(wid).contentHeight);
    }

    @Test
    public void switchingBackToIgnoreResetsTheReportedRotation() throws Exception {
        DaemonConfig cfg = newConfig("follow-switch-back");
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);

        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        engine.reapplyAppOrientationMode("com.example.video");
        runtime.rotation = 1;
        engine.pollDisplayRotations();
        assertEquals(1, engine.getWindowSnapshot(wid).displayRotation);

        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_IGNORE);
        engine.reapplyAppOrientationMode("com.example.video");
        assertEquals(0, engine.getWindowSnapshot(wid).displayRotation);
        assertTrue(runtime.envCompatApplications.contains(
                "com.example.video:" + BridgeProtocol.ORIENTATION_IGNORE));

        // The pinned mode is never polled again, so a stale turn can never come back.
        engine.pollDisplayRotations();
        assertEquals(0, engine.getWindowSnapshot(wid).displayRotation);
    }

    @Test
    public void optedInRescueRestartsAnAppWhoseRequestThePlatformIgnored() throws Exception {
        DaemonConfig cfg = newConfig("follow-rescue");
        FakeRuntime runtime = new FakeRuntime();
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        int firstDisplayId = engine.getWindowSnapshot(wid).displayId;

        // Landscape-declared app on a display the platform still reports as rotation 0.
        runtime.requestedRotation = 1;
        runtime.rotation = 0;
        runtime.rescueEnabled = true;
        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        engine.reapplyAppOrientationMode("com.example.video");
        assertTrue("nothing may be restarted before the grace window",
                runtime.forceStoppedPackages.isEmpty());

        Thread.sleep(CompositorEngine.ORIENTATION_RESCUE_GRACE_MS + 300L);
        engine.pollDisplayRotations();

        assertEquals(1, runtime.forceStoppedPackages.size());
        assertEquals("com.example.video", runtime.forceStoppedPackages.get(0));
        assertTrue("the rescue must hand the app a freshly created VirtualDisplay",
                driver.createdNames.size() >= 2);
        assertTrue(driver.releasedDisplayIds.contains(firstDisplayId));
        assertTrue("the woken window must point at the new display",
                engine.getWindowSnapshot(wid).displayId > firstDisplayId);

        engine.pollDisplayRotations();
        assertEquals("at most one rescue per window", 1, runtime.forceStoppedPackages.size());
    }

    @Test
    public void rescueStaysOffUnlessExplicitlyOptedIn() throws Exception {
        DaemonConfig cfg = newConfig("follow-rescue-off");
        FakeRuntime runtime = new FakeRuntime();
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);

        runtime.requestedRotation = 1;
        runtime.rotation = 0;
        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        engine.reapplyAppOrientationMode("com.example.video");
        Thread.sleep(CompositorEngine.ORIENTATION_RESCUE_GRACE_MS + 300L);
        engine.pollDisplayRotations();

        assertTrue("the default must never restart the user's app", runtime.forceStoppedPackages.isEmpty());
        assertEquals(1, driver.createdNames.size());
    }

    @Test
    public void ignoreModeWindowsAreNeverPolled() throws Exception {
        DaemonConfig cfg = newConfig("ignore-poll");
        FakeRuntime runtime = new FakeRuntime();
        runtime.rotation = 1;
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.notes", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        engine.pollDisplayRotations();
        assertEquals(0, engine.getWindowSnapshot(wid).displayRotation);
        assertTrue(!engine.hasFollowOrientationWindows());
    }

    @Test
    public void orientationModeRoundTripsThroughDisk() throws Exception {
        File conf = new File(tmpDir.getRoot(), "orientation.conf");
        File profiles = new File(tmpDir.getRoot(), "orientation-profiles.conf");
        DaemonConfig first = new DaemonConfig(conf, profiles);
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE, first.resolveEffectiveOrientationMode("com.example.video"));
        assertTrue(first.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_LANDSCAPE));
        DaemonConfig reloaded = new DaemonConfig(conf, profiles);
        reloaded.loadAll();
        assertEquals(BridgeProtocol.ORIENTATION_LANDSCAPE,
                reloaded.resolveEffectiveOrientationMode("com.example.video"));
        assertTrue(reloaded.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_IGNORE));
        DaemonConfig cleared = new DaemonConfig(conf, profiles);
        cleared.loadAll();
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE,
                cleared.resolveEffectiveOrientationMode("com.example.video"));
    }
}
