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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The restore and resize commits against the two states the user actually sees: no blank frame, and no
 * moment in which a rotated window is drawn as if it were portrait.
 *
 * <p>Both symptoms come from a half-updated scene. Waking a window publishes its live state before the
 * 250ms rotation poll has re-read the display, and waking, re-attaching a client Surface or committing a
 * {@code VirtualDisplay.resize()} all make the platform answer {@code ROTATION_0} for a display the
 * hosted app is still holding sideways. The engine therefore (a) polls the direction in the same frame
 * the window comes back, (b) keeps the last known rotation while that settle runs instead of falling
 * back to 0, and (c) never releases a display or emits an extra resize on the minimize / restore path.
 */
public class RestoreAndResizeCommitTest {

    private static final String PKG = "com.example.video";
    private static final int CANVAS_W = 1920;
    private static final int CANVAS_H = 1200;
    private static final int CANVAS_DPI = 240;
    /** A deliberately upright floating box, so its landscape shape is easy to recognize. */
    private static final int LEFT = 120, TOP = 80, RIGHT = 760, BOTTOM = 980;

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private static final class RecordingDriver implements VirtualDisplayPool.DisplayDriver {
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

    /** A "follow the app" display whose reported direction the test controls, and counts reads of. */
    private static final class ProbingRuntime implements CompositorEngine.AppRuntimeBridge {
        int rotation;
        int rotationProbes;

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
            rotationProbes++;
            return displayId > 0 ? rotation : -1;
        }
    }

    private DaemonConfig newConfig(String name) throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"),
                new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, CANVAS_W, CANVAS_H, CANVAS_DPI);
        assertTrue("the window must follow its app for rotation to matter at all",
                cfg.setAppOrientationMode(PKG, BridgeProtocol.ORIENTATION_FOLLOW_APP));
        return cfg;
    }

    private static CompositorEngine newEngine(
            DaemonConfig cfg, RecordingDriver driver, ProbingRuntime runtime) {
        return new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, () -> {});
    }

    private static int openLiveWindow(CompositorEngine engine) {
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(wid > 0);
        engine.updateWindowFrame(wid, LEFT, TOP, RIGHT, BOTTOM, BridgeProtocol.PRES_FLOATING);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        return wid;
    }

    private static IntRect frameOf(CompositorEngine engine, int wid) {
        return engine.getWindowSnapshot(wid).frame;
    }

    private static boolean isLandscapeBox(IntRect frame) {
        return frame.width() > frame.height();
    }

    private WindowSession rotateAppLandscape(CompositorEngine engine, ProbingRuntime runtime, int wid) {
        runtime.rotation = 1;
        engine.pollDisplayRotations();
        WindowSession rotated = engine.getWindowSnapshot(wid);
        assertEquals(1, rotated.displayRotation);
        assertTrue("a quarter-turned app turns the window into a landscape box",
                isLandscapeBox(rotated.frame));
        return rotated;
    }

    /**
     * The restore path polls the platform direction immediately: the client's first frame after a wake
     * has to carry the real rotation, not the one the next 250ms tick happens to bring.
     */
    @Test
    public void wakingAWindowProbesTheRotationInThatSameFrame() throws Exception {
        ProbingRuntime runtime = new ProbingRuntime();
        CompositorEngine engine = newEngine(newConfig("wake-probe"), new RecordingDriver(), runtime);
        int wid = openLiveWindow(engine);
        rotateAppLandscape(engine, runtime, wid);

        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_MINIMIZE, null));
        assertEquals(BridgeProtocol.STATE_MINIMIZED, engine.getWindowSnapshot(wid).state);

        int probesBefore = runtime.rotationProbes;
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_FOCUS, null));

        assertTrue("the wake itself has to read the display direction",
                runtime.rotationProbes > probesBefore);
        WindowSession woken = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.STATE_LIVE, woken.state);
        assertEquals("the woken window is drawn with the direction it really has", 1, woken.displayRotation);
        assertTrue("the woken window keeps its landscape shape", isLandscapeBox(woken.frame));
    }

    /**
     * The symptom the user reports: a moment of portrait while reopening a window. The woken display
     * answers {@code ROTATION_0} until the hosted app re-applies its request, and adopting that answer
     * would swap the box back to portrait and resize the display around it.
     */
    @Test
    public void aWakeNeverPublishesALandscapeBoxWithRotationZero() throws Exception {
        ProbingRuntime runtime = new ProbingRuntime();
        CompositorEngine engine = newEngine(newConfig("wake-hold"), new RecordingDriver(), runtime);
        int wid = openLiveWindow(engine);
        IntRect uprightFrame = frameOf(engine, wid);
        WindowSession rotated = rotateAppLandscape(engine, runtime, wid);
        IntRect landscapeFrame = rotated.frame;
        String frozenSpec = rotated.contentWidth + "x" + rotated.contentHeight + "@" + rotated.contentDpi;

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_WAKE, null);

        // The app has not re-applied its orientation request yet: the platform answers 0.
        runtime.rotation = 0;
        engine.pollDisplayRotations();

        WindowSession duringSettle = engine.getWindowSnapshot(wid);
        assertEquals("the last known rotation is held; 0 is only used when nothing was ever observed",
                1, duringSettle.displayRotation);
        assertEquals("so the window is never published as (landscape box + rotation 0)",
                landscapeFrame, duringSettle.frame);
        assertEquals(frozenSpec,
                duringSettle.contentWidth + "x" + duringSettle.contentHeight + "@" + duringSettle.contentDpi);

        // Once the settle is over the same 0 is a real request for portrait and is adopted: the hold is
        // a timeout, not a latch.
        Thread.sleep(CompositorEngine.ROTATION_SETTLE_HOLD_MS + 120L);
        engine.pollDisplayRotations();

        WindowSession upright = engine.getWindowSnapshot(wid);
        assertEquals(0, upright.displayRotation);
        assertFalse("the upright box comes back", isLandscapeBox(upright.frame));
        assertEquals("and it is the box the user had before the app turned",
                uprightFrame.width(), upright.frame.width());
        assertEquals(uprightFrame.height(), upright.frame.height());
    }

    /**
     * Committing a drag on a rotated window changes the window box only: the display geometry stays
     * frozen, so the hosted App never re-lays out and there is nothing to reflash. Exactly one resize is
     * allowed per geometry change, and no display may be rebuilt (lane A/M invariant).
     */
    @Test
    public void committingAResizeOfARotatedWindowChangesNoDisplayGeometry() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        ProbingRuntime runtime = new ProbingRuntime();
        CompositorEngine engine = newEngine(newConfig("resize-frozen"), driver, runtime);
        int wid = openLiveWindow(engine);
        WindowSession rotated = rotateAppLandscape(engine, runtime, wid);
        int resizesBefore = driver.resizes.size();
        String frozenSpec = rotated.contentWidth + "x" + rotated.contentHeight + "@" + rotated.contentDpi;

        IntRect dragged = new IntRect(
                rotated.frame.left, rotated.frame.top, rotated.frame.right + 140, rotated.frame.bottom);
        assertTrue(engine.updateWindowFrame(
                wid, dragged.left, dragged.top, dragged.right, dragged.bottom, BridgeProtocol.PRES_FLOATING));

        assertEquals("the frozen geometry outlives the drag: no resize at all",
                resizesBefore, driver.resizes.size());
        assertEquals("no display is rebuilt", 0, driver.releaseCount);
        WindowSession after = engine.getWindowSnapshot(wid);
        assertEquals(1, after.displayRotation);
        assertEquals(frozenSpec, after.contentWidth + "x" + after.contentHeight + "@" + after.contentDpi);
        assertTrue("the window keeps its landscape shape while the user drags it",
                isLandscapeBox(after.frame));
    }

    /**
     * A resize that does reach the platform (the client-committed spec change) makes the hosted App
     * re-apply its orientation request afterwards. In between, the platform answers 0, and that answer
     * must not be published as "the App went portrait": that is the flash the user sees right after
     * they let go of a corner.
     */
    @Test
    public void aDisplayResizeCommitHoldsTheRotationWhileTheAppReAppliesItsRequest() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        ProbingRuntime runtime = new ProbingRuntime();
        CompositorEngine engine = newEngine(newConfig("resize-hold"), driver, runtime);
        int wid = openLiveWindow(engine);
        WindowSession rotated = rotateAppLandscape(engine, runtime, wid);
        int resizesBefore = driver.resizes.size();

        assertTrue(engine.resizeWindowDisplay(
                wid, rotated.contentWidth, rotated.contentHeight - 240, rotated.contentDpi));
        assertEquals("one atomic resize per commit, never one per axis",
                resizesBefore + 1, driver.resizes.size());

        runtime.rotation = 0;
        engine.pollDisplayRotations();

        WindowSession duringSettle = engine.getWindowSnapshot(wid);
        assertEquals("the commit's settle holds the direction",
                1, duringSettle.displayRotation);
        assertTrue("so the picture is never shown portrait for a moment",
                isLandscapeBox(duringSettle.frame));
    }

    /**
     * Minimize / restore must be a state change, not a rebuild: the window keeps its task, its display
     * lease and its buffer, or the App reloads and the user sees a fresh launch instead of their picture.
     */
    @Test
    public void minimizeAndRestoreRebuildsNothing() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        ProbingRuntime runtime = new ProbingRuntime();
        CompositorEngine engine = newEngine(newConfig("round-trip"), driver, runtime);
        int wid = openLiveWindow(engine);
        WindowSession rotated = rotateAppLandscape(engine, runtime, wid);
        int displayId = rotated.displayId;
        String spec = rotated.contentWidth + "x" + rotated.contentHeight + "@" + rotated.contentDpi;
        int creates = driver.createCount;
        int resizes = driver.resizes.size();

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_MINIMIZE, null);
        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_WAKE, null);
        // The client's TextureView hands its Surface back, exactly as WindowSurfaceHost does on wake.
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);

        WindowSession after = engine.getWindowSnapshot(wid);
        assertEquals("no new VirtualDisplay", creates, driver.createCount);
        assertEquals("no resize while the app holds the display frozen", resizes, driver.resizes.size());
        assertEquals("the same display", displayId, after.displayId);
        assertEquals(spec, after.contentWidth + "x" + after.contentHeight + "@" + after.contentDpi);
        assertEquals(BridgeProtocol.STATE_LIVE, after.state);
        assertEquals(1, after.displayRotation);
        assertTrue(isLandscapeBox(after.frame));
    }

    /** The pure rule behind both fixes, including the cases that must keep using the reported value. */
    @Test
    public void unrotatedReadingsAreOnlyUnknownDuringASettle() {
        long now = 10_000L;
        long settleUntil = now + CompositorEngine.ROTATION_SETTLE_HOLD_MS;

        assertTrue("a settle in flight: 0 is not yet a direction",
                CompositorEngine.shouldHoldUnrotatedRotation(1, 0, settleUntil, now));
        assertTrue("the other quarter turn is held the same way",
                CompositorEngine.shouldHoldUnrotatedRotation(3, 0, settleUntil, now));
        assertFalse("a window that never rotated has nothing to hold",
                CompositorEngine.shouldHoldUnrotatedRotation(0, 0, settleUntil, now));
        assertFalse("no wake and no resize: the reading is the truth",
                CompositorEngine.shouldHoldUnrotatedRotation(1, 0, null, now));
        assertFalse("once the settle expired the app really is portrait",
                CompositorEngine.shouldHoldUnrotatedRotation(
                        1, 0, now + CompositorEngine.ROTATION_SETTLE_HOLD_MS / 4,
                        now + CompositorEngine.ROTATION_SETTLE_HOLD_MS));
        assertFalse("a turn the platform did report is adopted at once",
                CompositorEngine.shouldHoldUnrotatedRotation(1, 2, settleUntil, now));
    }
}
