package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowProfile;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowSession;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.util.Collections;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Host-panel pixel budget clamp (issue #7): one coefficient on both axes, dpi scaled with it. */
public class WindowPixelBudgetTest {

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    /** Primary phone panel used by every engine-level case below. */
    private static final int[] PRIMARY_PANEL = {2412, 1080};
    private static final long PRIMARY_BUDGET_PX = 2412L * 1080L;

    @Test
    public void budgetBelowTargetClampsBothAxesWithOneCoefficient() {
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(3472, 1954, 260, 2_604_960L);
        assertTrue((long) capped[0] * capped[1] <= 2_604_960L);
        float sourceAspect = 3472f / 1954f;
        float cappedAspect = (float) capped[0] / (float) capped[1];
        assertEquals("aspect ratio must survive the clamp", sourceAspect, cappedAspect, 0.02f);
    }

    @Test
    public void budgetClampKeepsLogicalDpStable() {
        int w = 3472, h = 1954, dpi = 260;
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(w, h, dpi, 2_604_960L);
        float sourceDp = w * 160f / dpi;
        float cappedDp = capped[0] * 160f / capped[2];
        assertEquals(sourceDp, cappedDp, 8f);
    }

    @Test
    public void budgetIsNoOpForFullscreenSizedBuffers() {
        // Fullscreen slot pixels == primary panel pixels == budget -> 1:1 output, nothing to do.
        int[] spec = {2412, 1080, 400};
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(spec[0], spec[1], spec[2], 2412L * 1080L);
        assertEquals(spec[0], capped[0]);
        assertEquals(spec[1], capped[1]);
        assertEquals(spec[2], capped[2]);
    }

    @Test
    public void unknownBudgetLeavesSpecUntouched() {
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(1600, 900, 240, 0L);
        assertEquals(1600, capped[0]);
        assertEquals(900, capped[1]);
        assertEquals(240, capped[2]);
    }

    @Test
    public void budgetClampNeverExceedsRequestedPixels() {
        long budget = 1_000_000L;
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(4096, 4096, 560, budget);
        assertTrue((long) capped[0] * capped[1] <= budget);
        assertTrue(capped[0] % 2 == 0 && capped[1] % 2 == 0);
        assertTrue(capped[2] >= DisplayGeometryUtil.MIN_DPI && capped[2] <= DisplayGeometryUtil.MAX_DPI);
    }

    @Test
    public void supersampledWindowSpecStaysWithinPrimaryPanelBudget() {
        IntRect frame = new IntRect(0, 0, 1760, 980);
        int[] spec = DisplayGeometryUtil.resolveWindowBufferSpec(
                frame, 240, false, WindowProfile.DESKTOP, 50, 560, 0,
                DisplayGeometryUtil.WINDOW_SUPERSAMPLE_COMPAT);
        int[] capped = DisplayGeometryUtil.clampToPixelBudget(spec[0], spec[1], spec[2], 2412L * 1080L);
        assertTrue((long) capped[0] * capped[1] <= 2412L * 1080L);
        assertTrue(capped[0] <= spec[0] && capped[1] <= spec[1]);
        assertTrue("density must follow the pixel clamp so logical dp stays put",
                Math.abs(spec[2] - capped[2]) <= Math.max(2, spec[2] / 8));
    }

    // -------------------------------------------------------- where the budget comes from

    /**
     * An external HDMI/USB-C host larger than the phone panel must not be capped at the panel: the same
     * VirtualDisplay is presented there, so a 4K workstation would silently get a phone-sized buffer.
     */
    @Test
    public void externalPanelRaisesTheBudgetAboveThePhonePanel() throws Exception {
        CompositorEngine engine = newEngine("external", 3472, 1954, 260, 3840L * 2160L);
        int[] spec = openFullscreenSpec(engine, "com.example.ext");
        long pixels = (long) spec[0] * spec[1];
        assertTrue("a 4K host must out-budget the phone panel", pixels > PRIMARY_BUDGET_PX);
        assertEquals("no clamp when the presentation surface can show it", 3472, spec[0]);
        assertEquals(1954, spec[1]);
    }

    /**
     * Without an external presentation surface the budget keeps falling back to the primary panel, i.e.
     * exactly the formula this class has always asserted (one coefficient on both axes, dpi follows).
     */
    @Test
    public void primaryOnlyBudgetClampsExactlyLikeThePanelFormula() throws Exception {
        int[] unbounded = openFullscreenSpec(newEngine("unbounded", 3472, 1954, 260, Long.MAX_VALUE), "com.example.fb");
        int[] primaryOnly = openFullscreenSpec(newEngine("primary-only", 3472, 1954, 260, 0L), "com.example.fb");
        int[] expected = DisplayGeometryUtil.clampToPixelBudget(
                unbounded[0], unbounded[1], unbounded[2], PRIMARY_BUDGET_PX);
        assertEquals(expected[0], primaryOnly[0]);
        assertEquals(expected[1], primaryOnly[1]);
        assertEquals(expected[2], primaryOnly[2]);
        assertTrue((long) primaryOnly[0] * primaryOnly[1] <= PRIMARY_BUDGET_PX);
    }

    /** A canvas that fills the panel exactly stays 1:1, so the budget never reshapes a normal desktop. */
    @Test
    public void fullscreenOnAPanelSizedCanvasStaysOneToOne() throws Exception {
        int[] spec = openFullscreenSpec(newEngine("panel", PRIMARY_PANEL[0], PRIMARY_PANEL[1], 400, PRIMARY_BUDGET_PX),
                "com.example.panel");
        assertEquals(PRIMARY_PANEL[0], spec[0]);
        assertEquals(PRIMARY_PANEL[1], spec[1]);
    }

    // -------------------------------------------------------- harness

    private CompositorEngine newEngine(String name, int canvasW, int canvasH, int canvasDpi, long presentationBudgetPx)
            throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"), new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, canvasW, canvasH, canvasDpi);
        return new CompositorEngine(cfg, new VirtualDisplayPool(new RecordingDriver(), 4, false),
                new BudgetRuntime(presentationBudgetPx), null);
    }

    /** Opens one window and toggles it fullscreen, so the requested spec is the whole canvas. */
    private static int[] openFullscreenSpec(CompositorEngine engine, String pkg) {
        int windowId = engine.openOrFocusWindow(pkg, "", BridgeProtocol.PROFILE_DESKTOP, 0, 0, 0, 0);
        engine.performWindowAction(windowId, BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN, null);
        WindowSession session = engine.getWindowSnapshot(windowId);
        assertEquals(BridgeProtocol.PRES_FULLSCREEN, session.presentation);
        return new int[]{session.contentWidth, session.contentHeight, session.contentDpi};
    }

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

    /** Reports the phone panel plus an injectable presentation budget (0 = "cannot enumerate"). */
    private static final class BudgetRuntime implements CompositorEngine.AppRuntimeBridge {
        private final long presentationBudgetPx;

        BudgetRuntime(long presentationBudgetPx) {
            this.presentationBudgetPx = presentationBudgetPx;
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
        public int[] getHostDisplaySize() {
            return PRIMARY_PANEL.clone();
        }

        @Override
        public long getPresentationPixelBudgetPx() {
            return presentationBudgetPx;
        }
    }
}
