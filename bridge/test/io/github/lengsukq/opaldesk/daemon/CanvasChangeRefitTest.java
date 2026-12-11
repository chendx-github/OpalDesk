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
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Canvas-change refit: what happens to already-open windows when the host canvas rotates.
 *
 * <p>The emulator acceptance failure this covers: on a 1080x2400 canvas a floating window kept its
 * portrait rectangle after the device turned to 2400x1080, so 648 px of it hung off the screen and
 * the title bar did not move at all. {@code refitAppOrientationWindows()} cannot answer that — it is
 * the per-app direction layer and skips floating windows and every {@code ORIENTATION_IGNORE} app by
 * design — so the compositing layer gets its own path, pinned here.
 */
public class CanvasChangeRefitTest {

    private static final int PORTRAIT_W = 1080;
    private static final int PORTRAIT_H = 2400;
    private static final int LANDSCAPE_W = 2400;
    private static final int LANDSCAPE_H = 1080;
    private static final int DPI = 320;

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    /** Portrait desktop: a floating window, a fullscreen window and a left-snapped window. */
    private CompositorEngine portraitDesktop(DaemonConfig cfg, WindowSession[] out) {
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, PORTRAIT_W, PORTRAIT_H, DPI);
        CompositorEngine engine = newEngine(cfg);

        int floating = engine.openOrFocusWindow("com.example.float", "", 0, 0, 0, 0);
        engine.updateWindowFrame(floating, 131, 248, 949, 1048, BridgeProtocol.PRES_FLOATING);
        int fullscreen = engine.openOrFocusWindow("com.example.fs", "", 0, 0, 0, 0);
        assertTrue(engine.performWindowAction(fullscreen, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        int snapped = engine.openOrFocusWindow("com.example.snap", "", 0, 0, 0, 0);
        engine.updateWindowFrame(snapped, 0, 0, 500, 900, BridgeProtocol.PRES_SNAP_LEFT);

        out[0] = engine.getWindowSnapshot(floating);
        out[1] = engine.getWindowSnapshot(fullscreen);
        out[2] = engine.getWindowSnapshot(snapped);
        return engine;
    }

    @Test
    public void portraitToLandscapePutsFloatingFullscreenAndSnappedWindowsInsideTheCanvas() {
        WindowSession[] windows = new WindowSession[3];
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "canvas-rotate.conf"));
        CompositorEngine engine = portraitDesktop(cfg, windows);
        assertEquals(BridgeProtocol.PRES_FLOATING, windows[0].presentation);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, windows[1].presentation);
        assertEquals(BridgeProtocol.PRES_SNAP_LEFT, windows[2].presentation);

        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, LANDSCAPE_W, LANDSCAPE_H, DPI);
        assertTrue(engine.refitWindowsForCanvasChange(PORTRAIT_W, PORTRAIT_H));

        IntRect expectedSnap = WindowSnapGeometry.computeSnapFrame(BridgeProtocol.PRES_SNAP_LEFT,
                LANDSCAPE_W, LANDSCAPE_H, DPI, cfg.getDockReservedBottomDp(), cfg.getTopBarReservedDp(),
                cfg.getDockReservedLeftDp(), cfg.getDockReservedRightDp());
        for (WindowSession ws : windows) {
            assertInsideCanvas(ws);
        }
        // The layout-managed windows are re-derived from the new canvas by the layout manager's own
        // algorithm - not scaled, and not left at their portrait boxes.
        assertEquals(LANDSCAPE_W, windows[1].frame.width());
        assertEquals(LANDSCAPE_H, windows[1].frame.height());
        assertEquals(expectedSnap.left, windows[2].frame.left);
        assertEquals(expectedSnap.top, windows[2].frame.top);
        assertEquals(expectedSnap.right, windows[2].frame.right);
        assertEquals(expectedSnap.bottom, windows[2].frame.bottom);
    }

    @Test
    public void floatingWindowThatStillFitsKeepsItsExactSizeAndOnlySlidesInside() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "canvas-fits.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, PORTRAIT_W, PORTRAIT_H, DPI);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow("com.example.float", "", 0, 0, 0, 0);
        // 600x300 near the bottom edge of the portrait canvas: it fits a landscape canvas by size, so
        // only its position may change.
        engine.updateWindowFrame(wid, 200, 1900, 800, 2200, BridgeProtocol.PRES_FLOATING);
        WindowSession ws = engine.getWindowSnapshot(wid);
        int width = ws.frame.width();
        int height = ws.frame.height();

        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, LANDSCAPE_W, LANDSCAPE_H, DPI);
        assertTrue(engine.refitWindowsForCanvasChange(PORTRAIT_W, PORTRAIT_H));

        assertEquals("a window that fits must not be resized", width, ws.frame.width());
        assertEquals(height, ws.frame.height());
        assertEquals(200, ws.frame.left);
        assertEquals(LANDSCAPE_H - height, ws.frame.top);
        assertInsideCanvas(ws);
    }

    @Test
    public void floatingWindowThatNoLongerFitsIsScaledDownProportionally() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "canvas-scale.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, PORTRAIT_W, PORTRAIT_H, DPI);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow("com.example.float", "", 0, 0, 0, 0);
        // 818x1500 is taller than the whole landscape canvas.
        engine.updateWindowFrame(wid, 131, 248, 949, 1748, BridgeProtocol.PRES_FLOATING);
        WindowSession ws = engine.getWindowSnapshot(wid);
        int oldWidth = ws.frame.width();
        int oldHeight = ws.frame.height();
        assertEquals(818, oldWidth);
        assertEquals(1500, oldHeight);

        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, LANDSCAPE_W, LANDSCAPE_H, DPI);
        assertTrue(engine.refitWindowsForCanvasChange(PORTRAIT_W, PORTRAIT_H));

        assertInsideCanvas(ws);
        assertTrue("the window must actually shrink", ws.frame.width() < oldWidth);
        assertTrue(ws.frame.height() < oldHeight);
        assertTrue("the scaled window must use the canvas height budget",
                ws.frame.height() > LANDSCAPE_H - 8 && ws.frame.height() <= LANDSCAPE_H);
        float expectedHeight = (float) ws.frame.width() * oldHeight / oldWidth;
        assertEquals("frame aspect must survive the scale", expectedHeight, ws.frame.height(), 1.0f);
    }

    @Test
    public void canvasChangeLeavesIgnoreModeDirectionStateUntouched() {
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "canvas-ignore.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, PORTRAIT_W, PORTRAIT_H, DPI);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow("com.example.ignored", "", 0, 0, 0, 0);
        engine.updateWindowFrame(wid, 131, 248, 949, 1748, BridgeProtocol.PRES_FLOATING);
        WindowSession ws = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE, ws.orientationMode);
        // What an app request leaves behind even when the per-app mode ignores it.
        ws.orientationRequest = 0;
        ws.manualOrientationOverride = true;

        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, LANDSCAPE_W, LANDSCAPE_H, DPI);
        // The direction layer alone must stay a no-op for this window (the documented ignore rule).
        engine.refitAppOrientationWindows();
        assertEquals(BridgeProtocol.PRES_FLOATING, ws.presentation);
        assertTrue("ignore-mode window must not be reshaped by the direction layer",
                ws.frame.height() > LANDSCAPE_H);

        assertTrue(engine.refitWindowsForCanvasChange(PORTRAIT_W, PORTRAIT_H));
        assertEquals(BridgeProtocol.PRES_FLOATING, ws.presentation);
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE, ws.orientationMode);
        assertEquals(0, ws.orientationRequest);
        assertTrue(ws.manualOrientationOverride);
        assertEquals(0, ws.displayRotation);
        assertEquals("canvas refit is not a direction change", 0, ws.preAutoOrientationFrame == null ? 0 : 1);
        assertInsideCanvas(ws);
    }

    @Test
    public void unchangedCanvasIsANoOp() {
        WindowSession[] windows = new WindowSession[3];
        DaemonConfig cfg = new DaemonConfig(new File(tmpDir.getRoot(), "canvas-noop.conf"));
        CompositorEngine engine = portraitDesktop(cfg, windows);
        IntRect floatingBefore = windows[0].frame;
        long seqBefore = engine.getStateSeq();

        // Same canvas: the caller may report it unchanged, and the engine must not even walk the windows.
        assertFalse(engine.refitWindowsForCanvasChange(PORTRAIT_W, PORTRAIT_H));
        assertEquals(seqBefore, engine.getStateSeq());
        assertEquals(floatingBefore.left, windows[0].frame.left);
        assertEquals(floatingBefore.top, windows[0].frame.top);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, windows[1].presentation);

        // A real rotation does bump the sequence, and a second refit for the same canvas is silent.
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, LANDSCAPE_W, LANDSCAPE_H, DPI);
        assertTrue(engine.refitWindowsForCanvasChange(PORTRAIT_W, PORTRAIT_H));
        long seqAfterRotation = engine.getStateSeq();
        assertTrue(seqAfterRotation > seqBefore);
        assertFalse(engine.refitWindowsForCanvasChange(LANDSCAPE_W, LANDSCAPE_H));
        assertEquals(seqAfterRotation, engine.getStateSeq());
    }

    // ---------------------------------------------------------------- harness

    private static void assertInsideCanvas(WindowSession ws) {
        String where = ws.pkg + " " + ws.frame.left + "," + ws.frame.top + ","
                + ws.frame.right + "," + ws.frame.bottom;
        assertTrue("left edge off canvas: " + where, ws.frame.left >= 0);
        assertTrue("top edge off canvas: " + where, ws.frame.top >= 0);
        assertTrue("right edge off canvas: " + where, ws.frame.right <= LANDSCAPE_W);
        assertTrue("bottom edge off canvas: " + where, ws.frame.bottom <= LANDSCAPE_H);
    }

    private static CompositorEngine newEngine(DaemonConfig cfg) {
        return new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false),
                new TestRuntime(), null);
    }

    /** Minimal driver: nothing in this test reaches the platform, only the frame bookkeeping does. */
    private static final class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            return new CreatedDisplay(new Object(), 301, "uid-301");
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {}

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {}

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {}

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return ("jpeg-" + taskId).getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final class TestRuntime implements CompositorEngine.AppRuntimeBridge {
        private final Set<Integer> aliveTasks = new HashSet<>();
        private int nextTaskId = 700;

        @Override
        public String resolveAppLabel(String pkg) {
            return pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            int taskId = (existingTaskId > 0) ? existingTaskId : nextTaskId++;
            aliveTasks.add(taskId);
            return taskId;
        }

        @Override
        public int findTopTaskIdOnDisplay(int displayId, String expectedPkg) {
            return aliveTasks.isEmpty() ? -1 : Collections.min(aliveTasks);
        }

        @Override
        public Set<Integer> collectAliveTaskIds() {
            return new HashSet<>(aliveTasks);
        }

        @Override
        public void removeTask(int taskId) {
            aliveTasks.remove(taskId);
        }

        @Override
        public void forceStopPackage(String pkg) {}

        @Override
        public void onDisplayReleased(int displayId) {}

        @Override
        public void releaseSurfaceHandle(Object surface) {}
    }
}
