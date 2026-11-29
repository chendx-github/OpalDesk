package io.github.lengsukq.opaldesk.daemon;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class DisplayDpiStabilityTest {
    @Test
    public void smallResizeJitterKeepsPreviousDpi() {
        int[] next = new int[]{1928, 1534, 292};
        int[] stable = DisplayGeometryUtil.stabilizeResizeBufferSpec(next, 295, 0);
        assertEquals(1928, stable[0]);
        assertEquals(1534, stable[1]);
        assertEquals(295, stable[2]);
    }

    @Test
    public void fullscreenToggleFromHealthyDesktopDpiLocksDpi() {
        int[] next = new int[]{1920, 1200, 300};
        int[] stable = DisplayGeometryUtil.stabilizeResizeBufferSpec(next, 240, 0);
        assertEquals(240, stable[2]);
    }

    @Test
    public void extremeSmallWindowToFullscreenJumpIsBounded() {
        // Reproduces OPALDESK-24: 940x582@146dpi -> 1920x1200@300dpi
        int[] next = new int[]{1920, 1200, 300};
        int[] stable = DisplayGeometryUtil.stabilizeResizeBufferSpec(next, 146, 0);
        assertEquals(175, stable[2]);
    }

    @Test
    public void explicitCustomDpiOverrideBypassesStabilization() {
        int[] next = new int[]{1920, 1200, 360};
        int[] stable = DisplayGeometryUtil.stabilizeResizeBufferSpec(next, 200, 360);
        assertEquals(360, stable[2]);
    }

    @Test
    public void invalidPrevDpiUsesNextSpecDirectly() {
        int[] next = new int[]{1920, 1200, 280};
        int[] stable = DisplayGeometryUtil.stabilizeResizeBufferSpec(next, 0, 0);
        assertEquals(280, stable[2]);
    }
}
