package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.PrintWriter;
import java.util.Collections;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The per-app display override semantic table: "lock resolution" pins pixels only, while a custom DPI is
 * an independent dimension that never moves with the window (issue #7). Each table row below is one
 * test method, and the runtime reports no presentation budget so the rows test the pinning itself.
 */
public class AppDisplayOverrideSemanticsTest {

    private static final String PKG = "com.example.notes";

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

    /** No host display and no presentation budget: the spec is never capped, so rows stay comparable. */
    private static final class UnboundedRuntime implements CompositorEngine.AppRuntimeBridge {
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

    private DaemonConfig newConfig(String name) throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"), new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        return cfg;
    }

    private CompositorEngine newEngine(DaemonConfig cfg) {
        return new CompositorEngine(
                cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false), new UnboundedRuntime(), null);
    }

    /** Row 1: no override + lock on -> profile preset pixels, profile-derived density, letterboxed. */
    @Test
    public void row1_noOverrideLockedPinsTheProfilePreset() throws Exception {
        DaemonConfig cfg = newConfig("row1");
        cfg.setAppResolutionLocked(PKG, true);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession opened = engine.getWindowSnapshot(wid);
        int w0 = opened.contentWidth, h0 = opened.contentHeight, d0 = opened.contentDpi;

        engine.updateWindowFrame(wid, 40, 60, 520, 420, BridgeProtocol.PRES_FLOATING);
        WindowSession dragged = engine.getWindowSnapshot(wid);
        assertEquals("preset pixels survive the drag", w0, dragged.contentWidth);
        assertEquals(h0, dragged.contentHeight);
        assertEquals(d0, dragged.contentDpi);
        assertTrue(dragged.resolutionLocked);
        assertEquals(DaemonConfig.VD_SPEC_SRC_LOCK, cfg.describeWindowSpecSource(PKG));
    }

    /** Row 2: no override + lock off -> the VirtualDisplay follows the live window. */
    @Test
    public void row2_noOverrideUnlockedFollowsTheWindow() throws Exception {
        DaemonConfig cfg = newConfig("row2");
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        int w0 = engine.getWindowSnapshot(wid).contentWidth;
        engine.updateWindowFrame(wid, 40, 60, 520, 420, BridgeProtocol.PRES_FLOATING);
        WindowSession dragged = engine.getWindowSnapshot(wid);
        assertNotEquals(w0, dragged.contentWidth);
        assertFalse(dragged.resolutionLocked);
        assertEquals(DaemonConfig.VD_SPEC_SRC_PROFILE, cfg.describeWindowSpecSource(PKG));
    }

    /** Row 3: custom pixels + lock on -> the VirtualDisplay is exactly the (clamped) user pixels. */
    @Test
    public void row3_customPixelsLockedPinsTheUserResolution() throws Exception {
        DaemonConfig cfg = newConfig("row3");
        cfg.setAppResolutionLocked(PKG, true);
        cfg.setAppDisplayOverride(PKG, 1280, 800, 0);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession opened = engine.getWindowSnapshot(wid);
        assertEquals(1280, opened.contentWidth);
        assertEquals(800, opened.contentHeight);
        // No custom DPI: the responsive tier maps the pinned short edge to its 800dp workspace target,
        // derived from the pinned pixels only (never from the live window frame).
        assertEquals(160, opened.contentDpi);
        assertEquals(DaemonConfig.VD_SPEC_SRC_CUSTOM, cfg.describeWindowSpecSource(PKG));

        engine.updateWindowFrame(wid, 40, 60, 520, 420, BridgeProtocol.PRES_FLOATING);
        WindowSession dragged = engine.getWindowSnapshot(wid);
        assertEquals("dragging must not move pinned pixels", 1280, dragged.contentWidth);
        assertEquals(800, dragged.contentHeight);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession fullscreen = engine.getWindowSnapshot(wid);
        assertEquals("fullscreen must not move pinned pixels either", 1280, fullscreen.contentWidth);
        assertEquals(800, fullscreen.contentHeight);
    }

    /** Row 3 (density variant): custom pixels + custom DPI -> both pinned exactly. */
    @Test
    public void row3_customPixelsAndDpiArePinnedIndependently() throws Exception {
        DaemonConfig cfg = newConfig("row3-dpi");
        cfg.setAppResolutionLocked(PKG, true);
        cfg.setAppDisplayOverride(PKG, 1600, 900, 320);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession opened = engine.getWindowSnapshot(wid);
        assertEquals(1600, opened.contentWidth);
        assertEquals(900, opened.contentHeight);
        assertEquals(320, opened.contentDpi);
    }

    /** Row 4: custom pixels + lock off -> pixels follow the window but the density stays the user's. */
    @Test
    public void row4_customPixelsUnlockedFollowTheWindowWhileDpiStays() throws Exception {
        DaemonConfig overridden = newConfig("row4-override");
        overridden.setAppDisplayOverride(PKG, 1280, 800, 400);
        CompositorEngine withOverride = newEngine(overridden);
        int wid = withOverride.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession opened = withOverride.getWindowSnapshot(wid);

        // Same window with no override at all: the pixels must be identical, so the custom 1280x800 is
        // not pinning anything while the lock switch is off.
        DaemonConfig baseline = newConfig("row4-baseline");
        CompositorEngine plain = newEngine(baseline);
        int plainWid = plain.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        WindowSession reference = plain.getWindowSnapshot(plainWid);
        assertEquals(reference.contentWidth, opened.contentWidth);
        assertEquals(reference.contentHeight, opened.contentHeight);

        assertFalse(opened.resolutionLocked);
        assertEquals(400, opened.contentDpi);
        assertEquals(DaemonConfig.VD_SPEC_SRC_PROFILE, overridden.describeWindowSpecSource(PKG));

        int beforeDrag = opened.contentWidth;
        withOverride.updateWindowFrame(wid, 40, 60, 520, 420, BridgeProtocol.PRES_FLOATING);
        WindowSession dragged = withOverride.getWindowSnapshot(wid);
        assertNotEquals("pixels still track the window", beforeDrag, dragged.contentWidth);
        assertEquals("custom dpi is independent of the pixels", 400, dragged.contentDpi);
    }

    /** Row 5: only a custom DPI -> dragging and going fullscreen never change it (issue #7). */
    @Test
    public void row5_onlyCustomDpiNeverMovesWithTheWindow() throws Exception {
        DaemonConfig cfg = newConfig("row5");
        cfg.setAppDisplayOverride(PKG, 0, 0, 380);
        CompositorEngine engine = newEngine(cfg);
        int wid = engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        assertEquals(380, engine.getWindowSnapshot(wid).contentDpi);

        engine.updateWindowFrame(wid, 40, 60, 520, 420, BridgeProtocol.PRES_FLOATING);
        assertEquals("dragging must not re-derive a custom dpi", 380, engine.getWindowSnapshot(wid).contentDpi);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        assertEquals("fullscreen must not re-derive a custom dpi", 380, engine.getWindowSnapshot(wid).contentDpi);

        engine.performWindowAction(wid, BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE, null);
        assertEquals(380, engine.getWindowSnapshot(wid).contentDpi);

        // Locking the resolution only pins pixels; the density is untouched and still the user's.
        cfg.setAppResolutionLocked(PKG, true);
        engine.reapplyAppResolutionLock(PKG);
        WindowSession locked = engine.getWindowSnapshot(wid);
        assertEquals(380, locked.contentDpi);
        assertEquals(DaemonConfig.VD_SPEC_SRC_LOCK, cfg.describeWindowSpecSource(PKG));
    }

    /** Clearing a dimension only clears that dimension: pixels and density never drag each other. */
    @Test
    public void clearingOneDimensionKeepsTheOther() throws Exception {
        DaemonConfig cfg = newConfig("independent-clear");
        cfg.setAppDisplayOverride(PKG, 1280, 800, 320);
        assertTrue(cfg.setAppDisplayOverride(PKG, 1280, 800, 0));
        DaemonConfig.DisplayOverride keptPixels = cfg.getAppDisplayOverride(PKG);
        assertEquals(1280, keptPixels.width);
        assertEquals(800, keptPixels.height);
        assertFalse(keptPixels.hasDpi());

        assertTrue(cfg.setAppDisplayOverride(PKG, 0, 0, 320));
        DaemonConfig.DisplayOverride keptDpi = cfg.getAppDisplayOverride(PKG);
        assertFalse(keptDpi.hasPixels());
        assertEquals(320, keptDpi.dpi);

        assertTrue(cfg.setAppDisplayOverride(PKG, 0, 0, 0));
        assertNull("all-zero clears the record", cfg.getAppDisplayOverride(PKG));
        assertFalse(cfg.setAppDisplayOverride(PKG, 0, 0, 0));
    }

    /** The scene JSON publishes the applied spec plus its provenance and the raw typed pixels. */
    @Test
    public void sceneJsonReportsTheAppliedSpecAndItsSource() throws Exception {
        DaemonConfig cfg = newConfig("scene");
        cfg.setAppResolutionLocked(PKG, true);
        cfg.setAppDisplayOverride(PKG, 1280, 800, 320);
        CompositorEngine engine = newEngine(cfg);
        engine.openOrFocusWindow(PKG, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        String scene = engine.toSceneJson();
        assertTrue(scene, scene.contains("\"vdSrc\":\"" + DaemonConfig.VD_SPEC_SRC_CUSTOM + "\""));
        assertTrue(scene, scene.contains("\"vdReqW\":1280"));
        assertTrue(scene, scene.contains("\"vdReqH\":800"));
        assertTrue(scene, scene.contains("\"contentW\":1280"));
        assertTrue(scene, scene.contains("\"contentDpi\":320"));
    }

    /** The override survives a daemon restart, and a cleared override stays cleared after reload. */
    @Test
    public void overridesRoundTripThroughDiskAndClearedOnesStayCleared() throws Exception {
        File conf = new File(tmpDir.getRoot(), "roundtrip.conf");
        File profiles = new File(tmpDir.getRoot(), "roundtrip-profiles.conf");
        DaemonConfig first = new DaemonConfig(conf, profiles);
        first.setAppDisplayOverride(PKG, 1920, 1080, 480);
        first.setAppDisplayOverride("com.example.reader", 0, 0, 300);

        DaemonConfig reloaded = new DaemonConfig(conf, profiles);
        reloaded.loadAll();
        assertEquals(1920, reloaded.getAppDisplayOverride(PKG).width);
        assertEquals(1080, reloaded.getAppDisplayOverride(PKG).height);
        assertEquals(480, reloaded.resolveEffectiveCustomDpi(PKG));
        assertEquals(300, reloaded.resolveEffectiveCustomDpi("com.example.reader"));
        assertNull(reloaded.getAppDisplayOverride("com.example.other"));

        reloaded.setAppDisplayOverride(PKG, 0, 0, 0);
        DaemonConfig cleared = new DaemonConfig(conf, profiles);
        cleared.loadAll();
        assertNull("a cleared override must not come back on restart", cleared.getAppDisplayOverride(PKG));
        assertEquals(0, cleared.resolveEffectiveCustomDpi(PKG));
    }

    /**
     * Legacy {@code opaldesk_app_dpis.conf} densities become override {@code dpi} values on the first
     * start after the upgrade, and tagged scale percentages (1000+percent) are not densities.
     */
    @Test
    public void legacyCustomDpisMigrateIntoTheOverrideRecordOnce() throws Exception {
        File conf = new File(tmpDir.getRoot(), "legacy.conf");
        File profiles = new File(tmpDir.getRoot(), "legacy-profiles.conf");
        try (PrintWriter out = new PrintWriter(new File(tmpDir.getRoot(), "opaldesk_app_dpis.conf"), "UTF-8")) {
            out.println(PKG + "=340");
            out.println("com.example.scaled=" + io.github.lengsukq.opaldesk.input.DisplayTuningBounds.encodeAppScalePercent(125));
        }
        DaemonConfig migrated = new DaemonConfig(conf, profiles);
        migrated.loadAll();
        assertEquals(340, migrated.resolveEffectiveCustomDpi(PKG));
        assertEquals(340, migrated.getAppDisplayOverride(PKG).dpi);
        assertEquals("a scale percentage is not a density",
                125, migrated.resolveEffectiveWindowScalePct("com.example.scaled"));
        assertEquals(0, migrated.resolveEffectiveCustomDpi("com.example.scaled"));
        assertTrue(new File(tmpDir.getRoot(), "opaldesk_app_display.conf").isFile());

        // Clearing the migrated density must survive a restart even though the legacy value is still on disk.
        migrated.setAppDisplayOverride(PKG, 0, 0, 0);
        DaemonConfig cleared = new DaemonConfig(conf, profiles);
        cleared.loadAll();
        assertEquals(0, cleared.resolveEffectiveCustomDpi(PKG));
    }

    /** A user-typed density travels on the legacy per-app preference channel without a second source. */
    @Test
    public void legacyDensityChannelWritesTheOverrideRecordOnly() throws Exception {
        DaemonConfig cfg = newConfig("legacy-channel");
        cfg.setAppCustomDpi(PKG, 420);
        assertEquals("a density is not a scale preference", 420, cfg.resolveEffectiveCustomDpi(PKG));
        assertTrue("the density must not also land in the scale map", cfg.getAllAppCustomDpisSnapshot().isEmpty());

        cfg.setAppCustomDpi(PKG, io.github.lengsukq.opaldesk.input.DisplayTuningBounds.encodeAppScalePercent(125));
        assertEquals("a scale percentage still lands in the scale map",
                125, cfg.resolveEffectiveWindowScalePct(PKG));
        assertEquals(420, cfg.resolveEffectiveCustomDpi(PKG));

        cfg.setAppCustomDpi(PKG, 0);
        assertEquals("clearing the preference drops the density", 0, cfg.resolveEffectiveCustomDpi(PKG));
        assertEquals(100, cfg.resolveEffectiveWindowScalePct(PKG));
    }
}
