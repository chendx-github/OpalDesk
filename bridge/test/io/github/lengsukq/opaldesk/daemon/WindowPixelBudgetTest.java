package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowProfile;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Host-panel pixel budget clamp (issue #7): one coefficient on both axes, dpi scaled with it. */
public class WindowPixelBudgetTest {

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
}
