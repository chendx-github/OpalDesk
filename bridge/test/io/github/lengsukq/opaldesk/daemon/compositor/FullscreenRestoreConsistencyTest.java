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
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The fullscreen / restore-window round trip against the parameters that decide a window's buffer:
 * locked resolution, per-app pinned pixels, custom DPI, the global default resolution, the render scale
 * percentage, the orientation freeze and the persisted geometry.
 *
 * <p>The invariant under test is that fullscreen is a <em>render-layer</em> state, not a rewrite of the
 * parameter layer:
 * <ul>
 *   <li>entering fullscreen never touches the scale percentage, the lock flag or the pinned spec;</li>
 *   <li>leaving fullscreen returns the pre-fullscreen frame, presentation and spec, resolved by the same
 *       {@code per-App 覆盖 > 全局默认 > profile} resolver, through one atomic
 *       {@code VirtualDisplay.resize()} - zero display rebuilds and zero {@code am start};</li>
 *   <li>a locked / pinned window is only letterboxed while fullscreen (its pixels stay nailed, #7);</li>
 *   <li>a custom DPI is constant in both states;</li>
 *   <li>the snapshot stores the restore box, never the fullscreen box, and does not remember fullscreen
 *       itself.</li>
 * </ul>
 */
public class FullscreenRestoreConsistencyTest {

    private static final String PKG = "com.example.notes";
    private static final int CANVAS_W = 1920;
    private static final int CANVAS_H = 1200;
    private static final int CANVAS_DPI = 240;
    /** The floating box every test starts from, so its restore target is easy to assert. */
    private static final int FLOAT_LEFT = 120, FLOAT_TOP = 80, FLOAT_RIGHT = 760, FLOAT_BOTTOM = 980;

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    /** Records every platform call the round trip is not allowed to make extra of. */
    private static final class CountingDriver implements VirtualDisplayPool.DisplayDriver {
        final List<String> resizes = new ArrayList<>();
        int createCount;
        int releaseCount;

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

    /** No host display and no presentation budget, so the asserted specs are the raw resolved ones. */
    private static final class CountingRuntime implements CompositorEngine.AppRuntimeBridge {
        final List<String> launches = new ArrayList<>();
        int rotation;

        @Override
        public String resolveAppLabel(String pkg) {
            return pkg;
        }

        @Override
        public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
            launches.add(pkg + "@d" + displayId);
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
                new File(tmpDir.getRoot(), name + ".conf"),
                new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, CANVAS_W, CANVAS_H, CANVAS_DPI);
        return cfg;
    }

    private static CompositorEngine newEngine(
            DaemonConfig cfg, CountingDriver driver, CountingRuntime runtime) {
        return new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, () -> {});
    }

    /** Opens a window, parks it at the known floating frame and gives it a live VirtualDisplay. */
    private static int openLiveWindow(CompositorEngine engine) {
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(wid > 0);
        engine.updateWindowFrame(
                wid, FLOAT_LEFT, FLOAT_TOP, FLOAT_RIGHT, FLOAT_BOTTOM, BridgeProtocol.PRES_FLOATING);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        return wid;
    }

    private static String specOf(WindowSession ws) {
        return ws.contentWidth + "x" + ws.contentHeight + "@" + ws.contentDpi;
    }

    /** {@code getWindowSnapshot} hands out the live session, so frames are captured as immutable rects. */
    private static IntRect frameOf(CompositorEngine engine, int wid) {
        return engine.getWindowSnapshot(wid).frame;
    }

    private static void assertCanvas(IntRect frame) {
        assertEquals(0, frame.left);
        assertEquals(0, frame.top);
        assertEquals(CANVAS_W, frame.right);
        assertEquals(CANVAS_H, frame.bottom);
    }

    /**
     * Tier 3 (profile): entering fullscreen swaps the buffer to the canvas and nothing else. The density
     * - which is what the render scale percentage feeds - is identical on both sides, and exiting gives
     * back the floating frame plus the floating buffer through exactly one resize per direction.
     */
    @Test
    public void unlockedRoundTripResizesOncePerDirectionAndRestoresTheFloatingSpec() throws Exception {
        DaemonConfig cfg = newConfig("unlocked");
        CountingDriver driver = new CountingDriver();
        CountingRuntime runtime = new CountingRuntime();
        CompositorEngine engine = newEngine(cfg, driver, runtime);
        int wid = openLiveWindow(engine);

        IntRect floatingFrame = frameOf(engine, wid);
        String floatingSpec = specOf(engine.getWindowSnapshot(wid));
        int scalePctBefore = cfg.getWindowDpiScalePct();
        int launchesAfterAttach = runtime.launches.size();
        assertEquals(1, launchesAfterAttach);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertCanvas(fullscreen.frame);
        assertEquals("fullscreen is 1:1 with the presentation surface",
                CANVAS_W + "x" + CANVAS_H + "@" + floatingSpec.split("@")[1], specOf(fullscreen));
        assertEquals("one atomic resize on the way in", 1, driver.resizes.size());
        assertEquals(CANVAS_W + "x" + CANVAS_H + "@" + floatingSpec.split("@")[1], driver.resizes.get(0));
        assertEquals("no extra launch", launchesAfterAttach, runtime.launches.size());
        assertEquals("no display rebuild", 0, driver.releaseCount);
        assertEquals("fullscreen must not rewrite the render scale", scalePctBefore, cfg.getWindowDpiScalePct());

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession restored = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FLOATING, restored.presentation);
        assertEquals(floatingFrame, restored.frame);
        assertEquals(floatingSpec, specOf(restored));
        assertEquals("one atomic resize on the way out", 2, driver.resizes.size());
        assertEquals(floatingSpec, driver.resizes.get(1));
        assertEquals("no display rebuild", 0, driver.releaseCount);
        assertEquals("no app restart", launchesAfterAttach, runtime.launches.size());
        assertNull("the fullscreen bookmark is dropped once it no longer applies",
                restored.preFullscreenFrame);
        assertEquals(scalePctBefore, cfg.getWindowDpiScalePct());
    }

    /**
     * Locked resolution (issue #7): fullscreen only changes the host-side box, the pixels stay pinned and
     * the client letterboxes them - so the round trip must not resize the display at all.
     */
    @Test
    public void lockedWindowIsOnlyLetterboxedByFullscreenAndNeverResizes() throws Exception {
        DaemonConfig cfg = newConfig("locked");
        assertTrue(cfg.setAppResolutionLocked(PKG, true));
        CountingDriver driver = new CountingDriver();
        CountingRuntime runtime = new CountingRuntime();
        CompositorEngine engine = newEngine(cfg, driver, runtime);
        int wid = openLiveWindow(engine);

        WindowSession floating = engine.getWindowSnapshot(wid);
        assertTrue(floating.resolutionLocked);
        String pinnedSpec = specOf(floating);
        IntRect floatingFrame = floating.frame;

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertCanvas(fullscreen.frame);
        assertEquals(pinnedSpec, specOf(fullscreen));
        assertNotEquals("the pinned buffer must not be the fullscreen box",
                CANVAS_W + "x" + CANVAS_H, fullscreen.contentWidth + "x" + fullscreen.contentHeight);
        assertTrue("the client has to letterbox: buffer and surface differ",
                fullscreen.contentWidth != CANVAS_W || fullscreen.contentHeight != CANVAS_H);
        assertEquals(DaemonConfig.VD_SPEC_SRC_LOCK, cfg.describeWindowSpecSource(PKG));
        assertTrue(fullscreen.resolutionLocked);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession restored = engine.getWindowSnapshot(wid);
        assertEquals(floatingFrame, restored.frame);
        assertEquals(pinnedSpec, specOf(restored));
        assertEquals("a locked round trip never touches the display size", 0, driver.resizes.size());
        assertEquals(0, driver.releaseCount);
        assertEquals(1, runtime.launches.size());
    }

    /**
     * A custom DPI is an independent dimension of the same resolver: it must hold in both states, while
     * the pixels still follow the presentation.
     */
    @Test
    public void customDpiIsConstantAcrossFullscreen() throws Exception {
        DaemonConfig cfg = newConfig("custom-dpi");
        assertTrue(cfg.setAppDisplayOverride(PKG, 0, 0, 320));
        CompositorEngine engine = newEngine(cfg, new CountingDriver(), new CountingRuntime());
        int wid = openLiveWindow(engine);

        WindowSession floating = engine.getWindowSnapshot(wid);
        assertEquals(320, floating.contentDpi);
        IntRect floatingFrame = floating.frame;

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertEquals("custom DPI must survive fullscreen", 320, fullscreen.contentDpi);
        assertEquals(CANVAS_W, fullscreen.contentWidth);
        assertEquals(CANVAS_H, fullscreen.contentHeight);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession restored = engine.getWindowSnapshot(wid);
        assertEquals(floatingFrame, restored.frame);
        assertEquals(320, restored.contentDpi);
    }

    /**
     * Tier 2 (global default resolution): the default pins the buffer like a locked app does, so
     * fullscreen cannot stretch it either - the same semantics in both states.
     */
    @Test
    public void globalDefaultResolutionPinsTheBufferInBothStates() throws Exception {
        DaemonConfig cfg = newConfig("default-spec");
        assertTrue(cfg.setDefaultWindowSpec(1280, 800));
        CountingDriver driver = new CountingDriver();
        CompositorEngine engine = newEngine(cfg, driver, new CountingRuntime());
        int wid = openLiveWindow(engine);

        WindowSession floating = engine.getWindowSnapshot(wid);
        String pinned = specOf(floating);
        assertEquals(DaemonConfig.VD_SPEC_SRC_DEFAULT, cfg.describeWindowSpecSource(PKG));

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        assertEquals(pinned, specOf(engine.getWindowSnapshot(wid)));
        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        assertEquals(pinned, specOf(engine.getWindowSnapshot(wid)));
        assertEquals("a pinned default is never re-derived by the presentation", 0, driver.resizes.size());
    }

    /**
     * The other way in: a client push (context menu, quick layout, automation) asks for fullscreen with
     * a frame update instead of the toggle action. Both routes have to leave the same bookmark, so both
     * exit to the same box.
     */
    @Test
    public void clientDrivenFullscreenFrameUpdateExitsToTheSameBoxAsTheToggle() throws Exception {
        DaemonConfig cfg = newConfig("client-fullscreen");
        CompositorEngine engine = newEngine(cfg, new CountingDriver(), new CountingRuntime());
        int wid = openLiveWindow(engine);
        IntRect floatingFrame = frameOf(engine, wid);
        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        IntRect maximizedFrame = frameOf(engine, wid);
        engine.updateWindowFrame(wid, 0, 0, CANVAS_W, CANVAS_H, BridgeProtocol.PRES_FULLSCREEN);

        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertEquals(maximizedFrame, fullscreen.preFullscreenFrame);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, fullscreen.preFullscreenPresentation);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession restored = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, restored.presentation);
        assertEquals(maximizedFrame, restored.frame);
        assertEquals(floatingFrame, restored.restoreFrame);
    }

    /**
     * Entering fullscreen from maximize must come back to maximize, and the floating restore box has to
     * survive the whole detour (boundary case: the window was already maximized before fullscreen).
     */
    @Test
    public void maximizedWindowComesBackMaximizedAndStillRestoresDown() throws Exception {
        DaemonConfig cfg = newConfig("maximized-detour");
        CompositorEngine engine = newEngine(cfg, new CountingDriver(), new CountingRuntime());
        int wid = openLiveWindow(engine);
        IntRect floatingFrame = frameOf(engine, wid);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        WindowSession maximized = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, maximized.presentation);
        IntRect maximizedFrame = maximized.frame;

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertEquals(maximizedFrame, fullscreen.preFullscreenFrame);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, fullscreen.preFullscreenPresentation);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession backToMax = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, backToMax.presentation);
        assertEquals(maximizedFrame, backToMax.frame);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        assertEquals(BridgeProtocol.PRES_FLOATING, engine.getWindowSnapshot(wid).presentation);
        assertEquals(floatingFrame, frameOf(engine, wid));
    }

    /**
     * The snapshot must record the restore box, not the fullscreen box, and re-remembering the same
     * restore box must not churn the persisted geometry at all.
     */
    @Test
    public void snapshotKeepsTheRestoreBoxWhileFullscreen() throws Exception {
        DaemonConfig cfg = newConfig("snapshot-floating");
        CompositorEngine engine = newEngine(cfg, new CountingDriver(), new CountingRuntime());
        int wid = openLiveWindow(engine);
        IntRect floatingFrame = frameOf(engine, wid);
        DaemonConfig.SavedWindowBounds before = cfg.getSavedWindowBounds(PKG);
        assertEquals(BridgeProtocol.PRES_FLOATING, before.presentation);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, engine.getWindowSnapshot(wid).presentation);

        DaemonConfig.SavedWindowBounds during = cfg.getSavedWindowBounds(PKG);
        assertEquals(BridgeProtocol.PRES_FLOATING, during.presentation);
        assertEquals("the fullscreen box must never reach the snapshot",
                floatingFrame, during.toCanvasRect(CANVAS_W, CANVAS_H, CANVAS_DPI, 0));
        assertEquals(before.leftRatio, during.leftRatio, 0.0001f);
        assertEquals(before.bottomRatio, during.bottomRatio, 0.0001f);
    }

    /**
     * Boundary case of the same rule: a window that was maximized before fullscreen must not be demoted
     * to a plain floating window by the snapshot, otherwise "exit fullscreen" and "restart the daemon"
     * follow two different rules.
     */
    @Test
    public void snapshotKeepsTheMaximizedTierWhileFullscreen() throws Exception {
        DaemonConfig cfg = newConfig("snapshot-maximized");
        CompositorEngine engine = newEngine(cfg, new CountingDriver(), new CountingRuntime());
        int wid = openLiveWindow(engine);
        IntRect floatingFrame = frameOf(engine, wid);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        DaemonConfig.SavedWindowBounds maximizedBounds = cfg.getSavedWindowBounds(PKG);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, maximizedBounds.presentation);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        DaemonConfig.SavedWindowBounds fullscreenBounds = cfg.getSavedWindowBounds(PKG);
        assertEquals("fullscreen must not demote the remembered presentation",
                BridgeProtocol.PRES_MAXIMIZED, fullscreenBounds.presentation);
        assertEquals("the persisted rect is the restore box",
                floatingFrame, fullscreenBounds.toCanvasRect(CANVAS_W, CANVAS_H, CANVAS_DPI, 0));
        assertEquals(maximizedBounds.leftRatio, fullscreenBounds.leftRatio, 0.0001f);
    }

    /**
     * A window closed while fullscreen reopens at its restore box - fullscreen itself is deliberately not
     * remembered - and another fullscreen round trip on the new daemon lands on the very same box.
     */
    @Test
    public void closingWhileFullscreenReopensAtTheRestoreBoxIdempotently() throws Exception {
        DaemonConfig cfg = newConfig("reopen");
        CompositorEngine first = newEngine(cfg, new CountingDriver(), new CountingRuntime());
        int wid = openLiveWindow(first);
        IntRect floatingFrame = frameOf(first, wid);
        first.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, first.getWindowSnapshot(wid).presentation);
        first.performWindowAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, null);

        // A fresh engine on the same config is a daemon restart.
        CountingDriver driver = new CountingDriver();
        CompositorEngine second = newEngine(cfg, driver, new CountingRuntime());
        int reopened = second.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession restored = second.getWindowSnapshot(reopened);
        assertEquals(BridgeProtocol.PRES_FLOATING, restored.presentation);
        assertEquals("fullscreen is not remembered across a restart", floatingFrame, restored.frame);

        second.attachWindowSurface(reopened, new Object(), 0, 0, 0, 60f);
        String reopenedSpec = specOf(second.getWindowSnapshot(reopened));
        second.performWindowAction(reopened, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        second.performWindowAction(reopened, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession afterRoundTrip = second.getWindowSnapshot(reopened);
        assertEquals("the restore box is idempotent", floatingFrame, afterRoundTrip.frame);
        assertEquals(reopenedSpec, specOf(afterRoundTrip));
        assertEquals("one resize per direction", 2, driver.resizes.size());
        assertEquals(0, driver.releaseCount);
    }

    /**
     * Fullscreen while a "follow the app" display is rotated: the rotation geometry freeze still wins,
     * otherwise the re-derived bounds would make the platform reset the rotation and oscillate.
     */
    @Test
    public void fullscreenHonoursTheRotationFreeze() throws Exception {
        DaemonConfig cfg = newConfig("follow-freeze");
        assertTrue(cfg.setAppOrientationMode(PKG, BridgeProtocol.ORIENTATION_FOLLOW_APP));
        CountingRuntime runtime = new CountingRuntime();
        CompositorEngine engine = newEngine(cfg, new CountingDriver(), runtime);
        int wid = openLiveWindow(engine);
        runtime.rotation = 1;
        engine.pollDisplayRotations();
        assertEquals(1, engine.getWindowSnapshot(wid).displayRotation);

        WindowSession floating = engine.getWindowSnapshot(wid);
        String frozenSpec = specOf(floating);
        IntRect floatingFrame = floating.frame;

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, fullscreen.presentation);
        assertCanvas(fullscreen.frame);
        assertEquals("the frozen geometry outlives the presentation change", frozenSpec, specOf(fullscreen));

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession restored = engine.getWindowSnapshot(wid);
        assertEquals(floatingFrame, restored.frame);
        assertEquals(frozenSpec, specOf(restored));
    }
}
