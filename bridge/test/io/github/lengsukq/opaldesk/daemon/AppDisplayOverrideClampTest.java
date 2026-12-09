package io.github.lengsukq.opaldesk.daemon;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Explicit per-app resolution clamp order, override record parsing, and conf/IPC payload parsing. */
public class AppDisplayOverrideClampTest {

    @Test
    public void specInsideEveryRuleIsAppliedVerbatim() {
        int[] spec = DisplayGeometryUtil.clampAppOverrideSpec(1920, 1080, 320, 0L);
        assertEquals(1920, spec[0]);
        assertEquals(1080, spec[1]);
        assertEquals("an explicit density is never rescaled by the clamp", 320, spec[2]);
    }

    @Test
    public void shortEdgeGrowsToTheMinimumAtThatDensity() {
        // 220dp at 320dpi = 440px, so a 320x200 request grows proportionally (aspect kept) to 704x440.
        int[] spec = DisplayGeometryUtil.clampAppOverrideSpec(320, 200, 320, 0L);
        assertEquals(704, spec[0]);
        assertEquals(440, spec[1]);
        assertEquals(320, spec[2]);
        assertEquals("the shortest edge reaches 220dp",
                220, Math.round(spec[1] * 160f / spec[2]));
    }

    @Test
    public void edgesAreCappedAtTheWindowEdgeMaximum() {
        int[] spec = DisplayGeometryUtil.clampAppOverrideSpec(5003, 3000, 240, 0L);
        assertEquals(DisplayGeometryUtil.MAX_WINDOW_EDGE_PX, spec[0]);
        assertEquals(3000, spec[1]);
    }

    @Test
    public void edgesAreEvenAligned() {
        int[] spec = DisplayGeometryUtil.clampAppOverrideSpec(1281, 801, 240, 0L);
        assertEquals(1280, spec[0]);
        assertEquals(800, spec[1]);
        assertEquals(0, spec[0] % 2);
        assertEquals(0, spec[1] % 2);
    }

    @Test
    public void presentationBudgetShrinksThePixelsButKeepsTheDensity() {
        int[] spec = DisplayGeometryUtil.clampAppOverrideSpec(1920, 1080, 320, 1_000_000L);
        assertTrue("budget respected", (long) spec[0] * spec[1] <= 1_000_000L);
        assertTrue(spec[0] <= 1920 && spec[1] <= 1080);
        assertEquals("a user-specified dpi survives the budget clamp", 320, spec[2]);
    }

    @Test
    public void noRequestedPixelsYieldsTheDensityOnlySpec() {
        int[] spec = DisplayGeometryUtil.clampAppOverrideSpec(0, 0, 400, 0L);
        assertEquals(0, spec[0]);
        assertEquals(0, spec[1]);
        assertEquals(400, spec[2]);
    }

    @Test
    public void recordKeepsPixelsAndDensityIndependentAndClampsThemSeparately() {
        DaemonConfig.DisplayOverride pixelsOnly = new DaemonConfig.DisplayOverride(1920, 1080, 0);
        assertTrue(pixelsOnly.hasPixels());
        assertFalse(pixelsOnly.hasDpi());

        DaemonConfig.DisplayOverride dpiOnly = new DaemonConfig.DisplayOverride(0, 1080, 480);
        assertFalse("one edge alone is not a pixel size", dpiOnly.hasPixels());
        assertEquals(480, dpiOnly.dpi);

        DaemonConfig.DisplayOverride clamped = new DaemonConfig.DisplayOverride(9000, -4, 900);
        assertTrue("out-of-range values are dropped, not silently stored", clamped.isEmpty());

        DaemonConfig.DisplayOverride capped = new DaemonConfig.DisplayOverride(9000, 5000, 120);
        assertEquals(DisplayGeometryUtil.MAX_WINDOW_EDGE_PX, capped.width);
        assertEquals(DisplayGeometryUtil.MAX_WINDOW_EDGE_PX, capped.height);
    }

    @Test
    public void specTextRoundTripsAnAbsentDimensionAsAnEmptyField() {
        assertEquals("1920,1080,320", new DaemonConfig.DisplayOverride(1920, 1080, 320).formatSpec());
        assertEquals(",,480", new DaemonConfig.DisplayOverride(0, 0, 480).formatSpec());
        assertEquals("1280,800,", new DaemonConfig.DisplayOverride(1280, 800, 0).formatSpec());

        assertEquals(new DaemonConfig.DisplayOverride(1920, 1080, 320),
                DaemonConfig.DisplayOverride.parse("1920,1080,320"));
        assertEquals(new DaemonConfig.DisplayOverride(0, 0, 480), DaemonConfig.DisplayOverride.parse(",,480"));
        assertEquals(new DaemonConfig.DisplayOverride(1280, 800, 0), DaemonConfig.DisplayOverride.parse("1280,800,"));
        assertNull(DaemonConfig.DisplayOverride.parse(",,,"));
        assertNull(DaemonConfig.DisplayOverride.parse("1920"));
        assertNull(DaemonConfig.DisplayOverride.parse(null));
    }

    @Test
    public void payloadParsingSkipsCommentsAndMalformedLines() {
        String raw = "# opaldesk per-app display overrides v1\n"
                + "com.example.notes=1920,1080,320\n"
                + "com.example.reader=,,480\n"
                + "com.example.video=1280,800,\n"
                + "com.example.full=1,2\n"
                + "not-a-package=1000,600,240\n"
                + "\n"
                + "com.example.empty=,,\n";
        Map<String, DaemonConfig.DisplayOverride> parsed = WindowProfileStore.parseAppDisplayOverridePayload(raw);
        assertEquals(3, parsed.size());
        assertEquals(320, parsed.get("com.example.notes").dpi);
        assertEquals(1920, parsed.get("com.example.notes").width);
        assertFalse(parsed.get("com.example.reader").hasPixels());
        assertEquals(480, parsed.get("com.example.reader").dpi);
        assertEquals(1280, parsed.get("com.example.video").width);
        assertFalse(parsed.get("com.example.video").hasDpi());

        assertTrue(WindowProfileStore.parseAppDisplayOverridePayload("").isEmpty());
        assertTrue(WindowProfileStore.parseAppDisplayOverridePayload(null).isEmpty());
    }
}
