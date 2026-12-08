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

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            requestedOrientationModes.add(orientationMode);
            return new CreatedDisplay("vd-" + name, 300, "uid-" + name);
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {}

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {}

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {}

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return new byte[0];
        }
    }

    private static final class FakeRuntime implements CompositorEngine.AppRuntimeBridge {
        volatile int rotation = 0;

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
