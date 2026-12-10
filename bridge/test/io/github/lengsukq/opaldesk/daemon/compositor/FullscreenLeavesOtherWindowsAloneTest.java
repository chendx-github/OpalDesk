package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Fullscreen belongs to the window the user put there: entering it fills that window and raises it, and
 * <em>nothing else</em> about the desktop changes.
 *
 * <p>This is a regression test for "全屏时会把其它窗口全部收起来": every other window keeps its state,
 * its frame, its presentation, its {@code VirtualDisplay} lease and its place in the z-order, and a window
 * the user minimized themselves is never brought back by entering or leaving fullscreen.
 */
public class FullscreenLeavesOtherWindowsAloneTest {

    private static final int CANVAS_W = 1920;
    private static final int CANVAS_H = 1200;
    private static final int CANVAS_DPI = 240;
    private static final String FULLSCREEN_PKG = "com.example.player";
    private static final String MAXIMIZED_PKG = "com.example.notes";
    private static final String FLOATING_PKG = "com.example.mail";
    private static final String MINIMIZED_PKG = "com.example.chat";

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private static final class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
        int createCount;
        int releaseCount;
        final List<String> resizes = new ArrayList<>();

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            createCount++;
            return new CreatedDisplay("vd-" + name, 200 + createCount, "uid-" + name);
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
            resizes.add(width + "x" + height + "@" + dpi);
        }

        @Override
        public void setVirtualDisplaySurface(Object handle, Object surface) {}

        @Override
        public void releaseVirtualDisplay(Object handle, int displayId) {
            releaseCount++;
        }

        @Override
        public byte[] captureTaskSnapshotBytes(int taskId) {
            return new byte[0];
        }
    }

    private static final class CountingRuntime implements CompositorEngine.AppRuntimeBridge {
        final List<String> launches = new ArrayList<>();
        int focusDisplayCount;

        @Override
        public String resolveAppLabel(String pkg) {
            return pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            launches.add(pkg + "@d" + displayId);
            return 900 + launches.size();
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
        public void focusDisplay(int displayId) {
            focusDisplayCount++;
        }
    }

    /** The identity a window must keep across a fullscreen round trip. */
    private static final class WindowIdentity {
        final String state;
        final String presentation;
        final IntRect frame;
        final int zOrder;
        final int displayId;
        final String spec;
        final long minimizedAtMs;

        WindowIdentity(WindowSession ws) {
            this.state = ws.state;
            this.presentation = ws.presentation;
            this.frame = ws.frame;
            this.zOrder = ws.zOrder;
            this.displayId = ws.displayId;
            this.spec = ws.contentWidth + "x" + ws.contentHeight + "@" + ws.contentDpi;
            this.minimizedAtMs = ws.minimizedAtMs;
        }

        void assertUnchanged(String where, String pkg, WindowSession now) {
            assertEquals(pkg + " state changed while " + where, state, now.state);
            assertEquals(pkg + " presentation changed while " + where, presentation, now.presentation);
            assertEquals(pkg + " frame changed while " + where, frame, now.frame);
            assertEquals(pkg + " zOrder changed while " + where, zOrder, now.zOrder);
            assertEquals(pkg + " VirtualDisplay changed while " + where, displayId, now.displayId);
            assertEquals(pkg + " buffer spec changed while " + where, spec,
                    now.contentWidth + "x" + now.contentHeight + "@" + now.contentDpi);
            assertEquals(pkg + " minimize stamp changed while " + where, minimizedAtMs, now.minimizedAtMs);
            // Focus is the one thing a fullscreen window legitimately takes over (the caller asserts it),
            // so it is not part of the identity: every other window only has to end up un-focused.
            assertFalse(pkg + " kept the focus while " + where, now.focused);
        }

        @Override
        public String toString() {
            return state + "/" + presentation + "/" + frame.left + "," + frame.top + ","
                    + frame.right + "," + frame.bottom + "@z" + zOrder;
        }
    }

    @Test
    public void enteringAndLeavingFullscreenLeavesEveryOtherWindowUntouched() throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), "r2.conf"), new File(tmpDir.getRoot(), "r2-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 8, CANVAS_W, CANVAS_H, CANVAS_DPI);
        RecordingDriver driver = new RecordingDriver();
        CountingRuntime runtime = new CountingRuntime();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 8, false), runtime, () -> {});

        int fullscreenWid = openLiveWindow(engine, FULLSCREEN_PKG, 100, 90, 700, 1000);
        int maximizedWid = openLiveWindow(engine, MAXIMIZED_PKG, 760, 120, 1400, 900);
        int floatingWid = openLiveWindow(engine, FLOATING_PKG, 400, 300, 1000, 800);
        int minimizedWid = openLiveWindow(engine, MINIMIZED_PKG, 200, 620, 620, 1120);
        assertTrue(engine.performWindowAction(maximizedWid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null));
        assertTrue(engine.performWindowAction(minimizedWid, BridgeProtocol.WIN_ACTION_MINIMIZE, null));
        assertEquals(BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(minimizedWid).state);

        Map<Integer, WindowIdentity> before = snapshot(engine,
                fullscreenWid, maximizedWid, floatingWid, minimizedWid);
        List<Integer> zOrderBefore = drawOrder(engine, maximizedWid, floatingWid, minimizedWid);
        int resizesBefore = driver.resizes.size();
        int launchesBefore = runtime.launches.size();
        int focusDisplayBefore = runtime.focusDisplayCount;

        assertTrue(engine.performWindowAction(fullscreenWid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));

        WindowSession fullscreen = engine.getWindowSnapshot(fullscreenWid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertEquals("only the fullscreen window itself is filled",
                new IntRect(0, 0, CANVAS_W, CANVAS_H), fullscreen.frame);
        assertEquals("the fullscreen window holds the focus", true, fullscreen.focused);
        assertTrue("the fullscreen window is the top one", fullscreen.zOrder > before.get(floatingWid).zOrder
                && fullscreen.zOrder > before.get(maximizedWid).zOrder);
        assertOthersUnchanged(engine, before, "entering fullscreen", maximizedWid, floatingWid, minimizedWid);
        assertEquals("the relative z-order of the other windows is not rewritten",
                zOrderBefore, drawOrder(engine, maximizedWid, floatingWid, minimizedWid));
        assertEquals("only the fullscreen window's own display is resized",
                resizesBefore + 1, driver.resizes.size());
        assertEquals("no window is launched or re-surfaced", launchesBefore, runtime.launches.size());
        assertEquals("no display is focused as a side effect", focusDisplayBefore, runtime.focusDisplayCount);

        assertTrue(engine.performWindowAction(fullscreenWid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));

        WindowSession restored = engine.getWindowSnapshot(fullscreenWid);
        assertEquals(BridgeProtocol.PRES_FLOATING, restored.presentation);
        assertEquals("the fullscreen window returns to its own box",
                before.get(fullscreenWid).frame, restored.frame);
        assertOthersUnchanged(engine, before, "leaving fullscreen", maximizedWid, floatingWid, minimizedWid);
        assertEquals("nobody was put back to where they were, because nobody was moved",
                0, runtime.focusDisplayCount - focusDisplayBefore);
        assertEquals("a window the user minimized stays minimized",
                BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(minimizedWid).state);
        assertNotNull(engine.getWindowSnapshot(minimizedWid));
        assertFalse(engine.getWindowSnapshot(minimizedWid).focused);
    }

    private static void assertOthersUnchanged(
            CompositorEngine engine, Map<Integer, WindowIdentity> before, String where, int... windowIds) {
        for (int wid : windowIds) {
            WindowSession now = engine.getWindowSnapshot(wid);
            assertNotNull("window " + wid + " disappeared while " + where, now);
            before.get(wid).assertUnchanged(where, "wid=" + wid, now);
        }
    }

    private static Map<Integer, WindowIdentity> snapshot(CompositorEngine engine, int... windowIds) {
        Map<Integer, WindowIdentity> out = new LinkedHashMap<>();
        for (int wid : windowIds) {
            out.put(wid, new WindowIdentity(engine.getWindowSnapshot(wid)));
        }
        return out;
    }

    /** Window ids in draw order (by z), which is what "全体相对层序" means for the client. */
    private static List<Integer> drawOrder(CompositorEngine engine, int... windowIds) {
        List<int[]> pairs = new ArrayList<>();
        for (int wid : windowIds) {
            pairs.add(new int[]{engine.getWindowSnapshot(wid).zOrder, wid});
        }
        pairs.sort((a, b) -> (a[0] != b[0]) ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        List<Integer> order = new ArrayList<>();
        for (int[] pair : pairs) order.add(pair[1]);
        return order;
    }

    private static int openLiveWindow(
            CompositorEngine engine, String pkg, int left, int top, int right, int bottom) {
        int wid = engine.openOrFocusWindow(pkg, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(wid > 0);
        engine.updateWindowFrame(wid, left, top, right, bottom, BridgeProtocol.PRES_FLOATING);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        return wid;
    }
}
