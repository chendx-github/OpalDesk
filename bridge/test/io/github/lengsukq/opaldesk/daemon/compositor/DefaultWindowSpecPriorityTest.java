package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.PrintWriter;
import java.util.Collections;
import java.util.Set;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * The one place a window's spec is resolved implements
 * {@code per-App 覆盖 > 全局默认 > profile 档位推导}: setting the default resolution of new windows must
 * not disturb an app that carries its own pinned pixels, and clearing it must fall back to exactly the
 * pre-existing profile derivation (the zero-change default).
 */
public class DefaultWindowSpecPriorityTest {

    private static final String PKG = "com.example.notes";
    private static final WindowProfile PROFILE = WindowProfile.RESPONSIVE;
    private static final IntRect FRAME = new IntRect(120, 80, 1020, 880);

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    /** No host display and no presentation budget, so the assertions compare raw specs. */
    private static final class SilentRuntime implements CompositorEngine.AppRuntimeBridge {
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

    private int[] spec(DaemonConfig cfg) {
        return new CompositorLayoutManager(cfg, new SilentRuntime())
                .computeWindowSpecLocked(FRAME, false, PROFILE, PKG);
    }

    /** Tier 3: without a default and without an app override the spec is the profile derivation. */
    @Test
    public void tierProfileIsTheZeroChangeDefault() throws Exception {
        DaemonConfig cfg = newConfig("profile");
        int[] baseline = spec(cfg);
        assertEquals(DaemonConfig.VD_SPEC_SRC_PROFILE, cfg.describeWindowSpecSource(PKG));
        assertFalse(cfg.hasDefaultWindowPixels());

        // A default that is then cleared must return to exactly this spec.
        assertTrue(cfg.setDefaultWindowSpec(1280, 800));
        assertTrue(cfg.setDefaultWindowSpec(0, 0));
        assertArrayEquals(baseline, spec(cfg));
        assertFalse(cfg.hasDefaultWindowPixels());
        assertEquals(DaemonConfig.VD_SPEC_SRC_PROFILE, cfg.describeWindowSpecSource(PKG));
    }

    /** Tier 2: the global default resolution drives the buffer of every app without its own pixels. */
    @Test
    public void tierDefaultPinsNewWindowPixels() throws Exception {
        DaemonConfig cfg = newConfig("default");
        cfg.setDefaultWindowSpec(1280, 800);
        int[] applied = spec(cfg);
        assertEquals(1280, applied[0]);
        assertEquals(800, applied[1]);
        assertEquals(DaemonConfig.VD_SPEC_SRC_DEFAULT, cfg.describeWindowSpecSource(PKG));

        // A geometry change no longer re-derives the pixels: the default pins them like a locked app.
        int[] afterDrag = new CompositorLayoutManager(cfg, new SilentRuntime()).computeWindowSpecLocked(
                new IntRect(40, 60, 520, 420), false, PROFILE, PKG);
        assertEquals(1280, afterDrag[0]);
        assertEquals(800, afterDrag[1]);
    }

    /** Tier 1: a per-app pinned resolution still wins over the global default. */
    @Test
    public void tierAppOverrideBeatsTheDefault() throws Exception {
        DaemonConfig cfg = newConfig("app-over-default");
        cfg.setDefaultWindowSpec(1280, 800);
        cfg.setAppResolutionLocked(PKG, true);
        cfg.setAppDisplayOverride(PKG, 1600, 900, 320);

        int[] applied = spec(cfg);
        assertEquals(1600, applied[0]);
        assertEquals(900, applied[1]);
        assertEquals(320, applied[2]);
        assertEquals(DaemonConfig.VD_SPEC_SRC_APP, cfg.describeWindowSpecSource(PKG));

        cfg.setAppDisplayOverride(PKG, 0, 0, 0);
        assertEquals("clearing the app record falls back to the default",
                DaemonConfig.VD_SPEC_SRC_DEFAULT, cfg.describeWindowSpecSource(PKG));
        assertEquals(1280, spec(cfg)[0]);
    }

    /** Density walks the same chain: per-app DPI, then the default DPI, then the derivation. */
    @Test
    public void densityFollowsPerAppThenDefaultThenDerivation() throws Exception {
        DaemonConfig cfg = newConfig("dpi-chain");
        cfg.setDefaultWindowSpec(1280, 800);

        cfg.setGlobalCustomDpi(400);
        assertEquals("the default DPI applies to a window that only has the default resolution",
                400, spec(cfg)[2]);

        cfg.setAppDisplayOverride(PKG, 0, 0, 320);
        assertEquals("a per-app DPI still wins", 320, spec(cfg)[2]);
        assertEquals("pixels stay on the default tier", 1280, spec(cfg)[0]);

        cfg.setAppDisplayOverride(PKG, 0, 0, 0);
        cfg.setGlobalCustomDpi(0);
        cfg.setDefaultWindowSpec(0, 0);
        assertEquals("clearing both defaults returns to the profile derivation",
                spec(newConfig("dpi-chain-reference"))[2], spec(cfg)[2]);
    }

    /** The default resolution is persisted in the main conf and reloaded by the next daemon start. */
    @Test
    public void defaultResolutionSurvivesARestart() throws Exception {
        File conf = new File(tmpDir.getRoot(), "restart.conf");
        File profiles = new File(tmpDir.getRoot(), "restart-profiles.conf");
        DaemonConfig first = new DaemonConfig(conf, profiles);
        first.setDefaultWindowSpec(1280, 800);

        DaemonConfig reloaded = new DaemonConfig(conf, profiles);
        reloaded.loadAll();
        assertTrue(reloaded.hasDefaultWindowPixels());
        assertEquals(1280, reloaded.getDefaultWindowWidth());
        assertEquals(800, reloaded.getDefaultWindowHeight());
    }

    /** A main conf written by an older build (no default-resolution fields) keeps the legacy behavior. */
    @Test
    public void legacyMainConfWithoutDefaultFieldsFollowsTheProfile() throws Exception {
        File conf = new File(tmpDir.getRoot(), "legacy.conf");
        File profiles = new File(tmpDir.getRoot(), "legacy-profiles.conf");
        try (PrintWriter out = new PrintWriter(conf, "UTF-8")) {
            out.println("1920,1200,240,6,0,0,100,1,0,0,0,1,0,0,0,0,256000,0");
        }
        DaemonConfig cfg = new DaemonConfig(conf, profiles);
        cfg.loadAll();
        assertFalse(cfg.hasDefaultWindowPixels());
        assertEquals(DaemonConfig.VD_SPEC_SRC_PROFILE, cfg.describeWindowSpecSource(PKG));

        cfg.setDefaultWindowSpec(1280, 800);
        cfg.saveMainConf();
        DaemonConfig reloaded = new DaemonConfig(conf, profiles);
        reloaded.loadAll();
        assertEquals(1280, reloaded.getDefaultWindowWidth());
        assertEquals(800, reloaded.getDefaultWindowHeight());
    }

    /** An invalid default pair is treated as "follow the profile" instead of a bogus buffer. */
    @Test
    public void invalidDefaultPairFallsBackToFollowingTheProfile() throws Exception {
        DaemonConfig cfg = newConfig("invalid");
        cfg.setDefaultWindowSpec(1280, 0);
        assertFalse(cfg.hasDefaultWindowPixels());
        int[] baseline = spec(cfg);
        cfg.setDefaultWindowSpec(10_000, 10_000);
        assertEquals("clamped, not rejected", DisplayGeometryUtil.MAX_WINDOW_EDGE_PX, cfg.getDefaultWindowWidth());
        assertTrue(baseline[0] > 0);
    }
}
