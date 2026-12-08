package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Issue #13: a geometry change is exactly one atomic {@code VirtualDisplay.resize(w, h, dpi)} on the
 * existing display — never release + re-create (task would migrate to Display 0), never a surface
 * detach/rebind for the sake of a new size, and never one call per axis.
 */
public class DisplayGeometryAtomicityTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private static final class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
        int createCount;
        int releaseCount;
        int detachCount;
        final List<String> resizeSpecs = new ArrayList<>();

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            createCount++;
            return new CreatedDisplay("vd", 400, "uid");
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
            resizeSpecs.add(width + "x" + height + "@" + dpi);
        }

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {
            if (surface == null) detachCount++;
        }

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {
            releaseCount++;
        }

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return new byte[0];
        }
    }

    private static final class FakeRuntime implements CompositorEngine.AppRuntimeBridge {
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
    }

    @Test
    public void frameResizeIssuesOneAtomicResizeOnTheExistingDisplay() throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), "atomic.conf"), new File(tmpDir.getRoot(), "atomic-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.notes", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        assertEquals(1, driver.createCount);
        driver.resizeSpecs.clear();
        driver.detachCount = 0;

        engine.updateWindowFrame(wid, 60, 80, 900, 1000, BridgeProtocol.PRES_FLOATING);
        WindowSession session = engine.getWindowSnapshot(wid);
        assertEquals("exactly one resize call per geometry change", 1, driver.resizeSpecs.size());
        assertEquals(session.contentWidth + "x" + session.contentHeight + "@" + session.contentDpi,
                driver.resizeSpecs.get(0));
        assertEquals("the display must never be released for a geometry change", 0, driver.releaseCount);
        assertEquals(1, driver.createCount);
        assertEquals(0, driver.detachCount);
    }

    @Test
    public void repeatedFrameUpdatesCoalesceIntoTheLatestGeometry() throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), "coalesce.conf"), new File(tmpDir.getRoot(), "coalesce-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.notes", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        driver.resizeSpecs.clear();

        for (int step = 0; step < 6; step++) {
            engine.updateWindowFrame(wid, 60, 80, 700 + step * 40, 900, BridgeProtocol.PRES_FLOATING);
        }
        WindowSession session = engine.getWindowSnapshot(wid);
        assertTrue("committed geometry must match the final frame", session.frame.width() > 700);
        assertEquals(session.contentWidth + "x" + session.contentHeight + "@" + session.contentDpi,
                driver.resizeSpecs.get(driver.resizeSpecs.size() - 1));
        assertEquals("geometry changes never recreate the display", 1, driver.createCount);
        assertEquals(0, driver.releaseCount);
    }
}
