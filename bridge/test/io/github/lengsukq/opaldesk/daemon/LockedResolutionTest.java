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
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Locked per-app resolution (issue #7): the VirtualDisplay spec is pinned to the profile preset while
 * the window frame keeps changing, so dragging only mutates the host-side render scale.
 */
public class LockedResolutionTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private static final class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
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
        public int[] getHostDisplaySize() {
            return new int[]{2412, 1080};
        }
    }

    private DaemonConfig newConfig(String name) throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"), new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        return cfg;
    }

    @Test
    public void lockedWindowKeepsDisplaySpecWhileFrameChanges() throws Exception {
        DaemonConfig cfg = newConfig("lock");
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.notes", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        cfg.setAppResolutionLocked("com.example.notes", true);
        engine.reapplyAppResolutionLock("com.example.notes");
        WindowSession locked = engine.getWindowSnapshot(wid);
        assertTrue(locked.resolutionLocked);
        int w0 = locked.contentWidth, h0 = locked.contentHeight, d0 = locked.contentDpi;
        assertTrue(w0 > 0 && h0 > 0 && d0 > 0);

        engine.updateWindowFrame(wid, 60, 80, 700, 900, BridgeProtocol.PRES_FLOATING);
        WindowSession dragged = engine.getWindowSnapshot(wid);
        assertEquals(w0, dragged.contentWidth);
        assertEquals(h0, dragged.contentHeight);
        assertEquals(d0, dragged.contentDpi);
        assertEquals(640, dragged.frame.width());

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(w0, fullscreen.contentWidth);
        assertEquals(h0, fullscreen.contentHeight);
        assertEquals(d0, fullscreen.contentDpi);
    }

    @Test
    public void unlockedWindowStillTracksFrameGeometry() throws Exception {
        DaemonConfig cfg = newConfig("unlocked");
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.notes", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession initial = engine.getWindowSnapshot(wid);
        assertFalse(initial.resolutionLocked);
        int initialWidth = initial.contentWidth;
        engine.updateWindowFrame(wid, 60, 80, 700, 900, BridgeProtocol.PRES_FLOATING);
        WindowSession dragged = engine.getWindowSnapshot(wid);
        assertEquals(640, dragged.frame.width());
        assertNotEquals(initialWidth, dragged.contentWidth);
    }

    @Test
    public void unlockingAFullscreenWindowRestoresTheFullscreenBufferSpec() throws Exception {
        DaemonConfig cfg = newConfig("unlock-fullscreen");
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new FakeRuntime(), null);
        int wid = engine.openOrFocusWindow("com.example.player", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        // A fullscreen window owns the whole canvas, so its VirtualDisplay is 1:1 with it.
        assertEquals(cfg.getCanvasWidth(), fullscreen.contentWidth);
        assertEquals(cfg.getCanvasHeight(), fullscreen.contentHeight);

        cfg.setAppResolutionLocked("com.example.player", true);
        engine.reapplyAppResolutionLock("com.example.player");
        WindowSession locked = engine.getWindowSnapshot(wid);
        assertTrue(locked.resolutionLocked);
        assertNotEquals("precondition: the preset buffer is not the fullscreen one",
                cfg.getCanvasWidth(), locked.contentWidth);

        // Unlocking must re-derive from the *fullscreen* presentation: passing a constant `false` here
        // re-applied the floating spec (header-stripped, scale-scaled) to a fullscreen window.
        cfg.setAppResolutionLocked("com.example.player", false);
        engine.reapplyAppResolutionLock("com.example.player");
        WindowSession unlocked = engine.getWindowSnapshot(wid);
        assertFalse(unlocked.resolutionLocked);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, unlocked.presentation);
        assertEquals(cfg.getCanvasWidth(), unlocked.contentWidth);
        assertEquals(cfg.getCanvasHeight(), unlocked.contentHeight);
    }

    @Test
    public void lockFlagRoundTripsThroughDisk() throws Exception {
        File conf = new File(tmpDir.getRoot(), "roundtrip.conf");
        File profiles = new File(tmpDir.getRoot(), "roundtrip-profiles.conf");
        DaemonConfig first = new DaemonConfig(conf, profiles);
        assertTrue(first.setAppResolutionLocked("com.example.notes", true));
        assertFalse("second identical write must not report a change",
                first.setAppResolutionLocked("com.example.notes", true));
        DaemonConfig reloaded = new DaemonConfig(conf, profiles);
        reloaded.loadAll();
        assertTrue(reloaded.isAppResolutionLocked("com.example.notes"));
        assertFalse(reloaded.isAppResolutionLocked("com.example.other"));

        assertTrue(reloaded.setAppResolutionLocked("com.example.notes", false));
        DaemonConfig cleared = new DaemonConfig(conf, profiles);
        cleared.loadAll();
        assertFalse(cleared.isAppResolutionLocked("com.example.notes"));
    }
}
