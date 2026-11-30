package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowProfile;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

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

    @Test
    public void tabletProfileGuaranteesSw600dpAcrossHighDpiScaleAndCompactFrames() {
        // Even at 140% global DPI scale, TABLET profile must never drop below sw600dp
        int dpiAt140 = WindowProfile.TABLET.resolveContentDpi(1280, 960, 140);
        float swAt140 = (960f * 160f) / dpiAt140;
        assertTrue("Expected sw >= 600dp at 140% scale, got " + swAt140, swAt140 >= 600f);

        // Compact floating frame (560x420) must upscale buffer short edge so sw >= 600dp in both 1x and COMPAT modes
        IntRect compactFrame = new IntRect(0, 0, 560, 420);
        int[] nativeSpec = DisplayGeometryUtil.resolveWindowBufferSpec(
                compactFrame, 240, false, WindowProfile.TABLET, 130, 560, 0,
                DisplayGeometryUtil.WINDOW_SUPERSAMPLE_NATIVE_1X);
        float nativeSw = (Math.min(nativeSpec[0], nativeSpec[1]) * 160f) / nativeSpec[2];
        assertTrue("Expected TABLET native 1x sw >= 600dp, got " + nativeSw, nativeSw >= 600f);

        int[] compatSpec = DisplayGeometryUtil.resolveWindowBufferSpec(
                compactFrame, 240, false, WindowProfile.TABLET, 130, 560, 0,
                DisplayGeometryUtil.WINDOW_SUPERSAMPLE_COMPAT);
        float compatSw = (Math.min(compatSpec[0], compatSpec[1]) * 160f) / compatSpec[2];
        assertTrue("Expected TABLET supersampled sw >= 600dp, got " + compatSw, compatSw >= 600f);
    }

    @Test
    public void tabletProfileResizeStabilizationNeverDropsBelowSw600dp() {
        // Shrinking a TABLET window while prevDpi was 320 must cap DPI so sw stays >= 600dp
        int[] next = new int[]{1200, 900, 225};
        int[] stable = DisplayGeometryUtil.stabilizeResizeBufferSpec(next, 320, 0, WindowProfile.TABLET);
        float sw = (Math.min(stable[0], stable[1]) * 160f) / stable[2];
        assertTrue("TABLET resize stabilization must keep sw >= 600dp, got " + sw, sw >= 600f);
    }
}
