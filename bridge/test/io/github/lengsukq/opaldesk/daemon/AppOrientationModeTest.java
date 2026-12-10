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
        /** Every {@code resize()} the daemon emitted; a shape swap must never add one (issue #8). */
        final List<String> resizes = new CopyOnWriteArrayList<>();

        @Override
        public CreatedDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int orientationMode,
                float fps, Object surface, boolean allowSecure) {
            requestedOrientationModes.add(orientationMode);
            createdNames.add(name);
            return new CreatedDisplay("vd-" + name, 300 + createdNames.size(), "uid-" + name);
        }

        @Override
        public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
            resizes.add(width + "x" + height + "@" + dpi);
        }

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
    public void quarterTurnSwapsTheWindowBoxWithoutTouchingTheDisplaySpec() throws Exception {
        DaemonConfig cfg = newConfig("follow-shape");
        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        FakeRuntime runtime = new FakeRuntime();
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        engine.updateWindowFrame(wid, 120, 80, 760, 980, BridgeProtocol.PRES_FLOATING);
        WindowSession portrait = engine.getWindowSnapshot(wid);
        IntRect portraitFrame = portrait.frame;
        String frozenSpec = specOf(portrait);
        assertTrue("the fixture starts from a portrait window", portraitFrame.height() > portraitFrame.width());
        int resizesBefore = driver.resizes.size();

        runtime.rotation = 1;
        engine.pollDisplayRotations();

        WindowSession landscape = engine.getWindowSnapshot(wid);
        assertEquals(1, landscape.displayRotation);
        assertTrue("the window itself has to turn into a landscape box, not only the picture",
                landscape.frame.width() > landscape.frame.height());
        assertEquals("the two edges swap: the long edge becomes the short one",
                portraitFrame.width(), landscape.frame.height());
        assertEquals(portraitFrame.height(), landscape.frame.width());
        assertEquals("the area is preserved (a rotation is not a maximize)",
                portraitFrame.width() * portraitFrame.height(),
                landscape.frame.width() * landscape.frame.height());
        assertEquals("the VirtualDisplay geometry stays frozen", frozenSpec, specOf(landscape));
        assertEquals("a shape swap must never resize the display", resizesBefore, driver.resizes.size());

        // 1 -> 3 is the same orientation: the box must not be swapped a second time.
        IntRect landscapeFrame = landscape.frame;
        runtime.rotation = 3;
        engine.pollDisplayRotations();
        assertEquals(landscapeFrame, engine.getWindowSnapshot(wid).frame);
        assertEquals(resizesBefore, driver.resizes.size());

        runtime.rotation = 0;
        engine.pollDisplayRotations();
        WindowSession back = engine.getWindowSnapshot(wid);
        assertEquals(0, back.displayRotation);
        assertEquals("the reverse turn gives the remembered upright box back", portraitFrame, back.frame);
        assertEquals(frozenSpec, specOf(back));
        assertEquals("neither direction may resize the display", resizesBefore, driver.resizes.size());
    }

    @Test
    public void aResizeWhileLandscapeIsWhatTheReverseTurnSwapsBack() throws Exception {
        DaemonConfig cfg = newConfig("follow-shape-resize");
        cfg.setAppOrientationMode("com.example.video", BridgeProtocol.ORIENTATION_FOLLOW_APP);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow("com.example.video", "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        engine.updateWindowFrame(wid, 120, 80, 760, 980, BridgeProtocol.PRES_FLOATING);
        IntRect portraitFrame = engine.getWindowSnapshot(wid).frame;

        runtime.rotation = 1;
        engine.pollDisplayRotations();
        // The user drags the now-landscape window to their own size.
        engine.updateWindowFrame(wid, 100, 100, 1000, 700, BridgeProtocol.PRES_FLOATING);
        int userW = engine.getWindowSnapshot(wid).frame.width();
        int userH = engine.getWindowSnapshot(wid).frame.height();
        assertEquals(900, userW);
        assertEquals(600, userH);

        runtime.rotation = 0;
        engine.pollDisplayRotations();
        WindowSession back = engine.getWindowSnapshot(wid);
        assertEquals("the user's own box is swapped back instead of a stale pre-rotation one",
                userH, back.frame.width());
        assertEquals(userW, back.frame.height());
        assertTrue("the user's gesture wins over the remembered box", !portraitFrame.equals(back.frame));
    }

    @Test
    public void displaySettingsSurviveARotationSwap() throws Exception {
        String pkg = "com.example.video";
        DaemonConfig cfg = newConfig("follow-shape-settings");
        cfg.setAppOrientationMode(pkg, BridgeProtocol.ORIENTATION_FOLLOW_APP);
        cfg.setAppResolutionLocked(pkg, true);
        cfg.setAppCustomDpi(pkg, 300);
        cfg.updateDisplayPrefs(0, 115);
        FakeRuntime runtime = new FakeRuntime();
        RecordingDriver driver = new RecordingDriver();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(driver, 4, false), runtime, null);
        int wid = engine.openOrFocusWindow(pkg, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        engine.updateWindowFrame(wid, 120, 80, 760, 980, BridgeProtocol.PRES_FLOATING);
        WindowSession portrait = engine.getWindowSnapshot(wid);
        String lockedSpec = specOf(portrait);
        int resizesBefore = driver.resizes.size();

        runtime.rotation = 1;
        engine.pollDisplayRotations();
        WindowSession landscape = engine.getWindowSnapshot(wid);
        assertTrue(landscape.frame.width() > landscape.frame.height());
        assertEquals("pinned pixels are not rewritten by a rotation", lockedSpec, specOf(landscape));
        assertTrue("the resolution lock is not touched by a rotation", landscape.resolutionLocked);
        assertEquals(115, cfg.getWindowDpiScalePct());
        assertEquals(300, cfg.resolveEffectiveCustomDpi(pkg));
        assertEquals(resizesBefore, driver.resizes.size());
    }

    @Test
    public void aFullscreenWindowKeepsItsCanvasBoxWhenTheAppRotates() throws Exception {
        String pkg = "com.example.video";
        DaemonConfig cfg = newConfig("follow-shape-fullscreen");
        cfg.setAppOrientationMode(pkg, BridgeProtocol.ORIENTATION_FOLLOW_APP);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow(pkg, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        engine.updateWindowFrame(wid, 120, 80, 760, 980, BridgeProtocol.PRES_FLOATING);
        IntRect floating = engine.getWindowSnapshot(wid).frame;
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        IntRect fullscreen = engine.getWindowSnapshot(wid).frame;

        runtime.rotation = 1;
        engine.pollDisplayRotations();
        assertEquals("a canvas-derived box is not a subject of the shape swap",
                fullscreen, engine.getWindowSnapshot(wid).frame);

        runtime.rotation = 0;
        engine.pollDisplayRotations();
        assertTrue(engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null));
        WindowSession back = engine.getWindowSnapshot(wid);
        assertEquals(BridgeProtocol.PRES_FLOATING, back.presentation);
        assertEquals(floating, back.frame);
    }

    @Test
    public void leavingFollowTheAppGivesTheUprightBoxBack() throws Exception {
        String pkg = "com.example.video";
        DaemonConfig cfg = newConfig("follow-shape-leave");
        cfg.setAppOrientationMode(pkg, BridgeProtocol.ORIENTATION_FOLLOW_APP);
        FakeRuntime runtime = new FakeRuntime();
        CompositorEngine engine = new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), runtime, null);
        int wid = engine.openOrFocusWindow(pkg, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertTrue(engine.attachWindowSurface(wid, new Object(), 0, 0, 0, 60f) > 0);
        engine.updateWindowFrame(wid, 120, 80, 760, 980, BridgeProtocol.PRES_FLOATING);
        IntRect portraitFrame = engine.getWindowSnapshot(wid).frame;
        runtime.rotation = 1;
        engine.pollDisplayRotations();
        assertTrue(engine.getWindowSnapshot(wid).frame.width() > engine.getWindowSnapshot(wid).frame.height());

        cfg.setAppOrientationMode(pkg, BridgeProtocol.ORIENTATION_PORTRAIT);
        engine.reapplyAppOrientationMode(pkg);

        WindowSession pinned = engine.getWindowSnapshot(wid);
        assertEquals(0, pinned.displayRotation);
        assertEquals("a pinned mode is not a landscape window", portraitFrame, pinned.frame);
    }

    private static String specOf(WindowSession ws) {
        return ws.contentWidth + "x" + ws.contentHeight + "@" + ws.contentDpi;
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
