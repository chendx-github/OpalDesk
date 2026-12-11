package io.github.lengsukq.opaldesk.daemon;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@code opaldesk_v2.conf} field 18 is ambiguous across builds: the fork wrote the default window
 * <em>width</em> there (with the height next to it), upstream writes the geometry <em>preset</em> there
 * (with the "follow the app" and mouse-compatibility flags next to it). A pixel width can never be a
 * preset value, which is what lets one line serve both readers without losing the user's setting - and
 * what would silently flip {@code followAppOrientation} to {@code false} if the two layouts were parsed
 * as one.
 */
public class MainConfLegacyLayoutTest {

    /**
     * The 18 fields both builds agree on, so only the trailing layout is under test here:
     * canvasW, canvasH, canvasDpi, maxDisplays, inputBackend, targetFps, dpiScalePct, mouseTarget,
     * globalDpi, remoteMic, remoteCamera, audioRoute, supersample, phoneSpeaker, localAudio,
     * resourceMode, castAudioBitrate, pseudoBlackout.
     */
    private static final String SHARED_FIELDS = "1920,1200,240,4,0,60,100,0,0,0,0,0,0,0,0,0,256000,0";

    /** The canonical layout this build writes: upstream's 18/19/20 then the fork's 21/22. */
    private static final int CANONICAL_FIELD_COUNT = 23;

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private File confFile(String name) {
        return new File(tmpDir.getRoot(), name + ".conf");
    }

    private DaemonConfig writeConf(String name, String line) throws Exception {
        File file = confFile(name);
        try (PrintWriter out = new PrintWriter(file, StandardCharsets.UTF_8.name())) {
            out.println(line);
        }
        DaemonConfig cfg = new DaemonConfig(file);
        cfg.loadAll();
        return cfg;
    }

    private String[] writtenFields(String name) throws Exception {
        String content = new String(Files.readAllBytes(confFile(name).toPath()), StandardCharsets.UTF_8).trim();
        return content.split(",");
    }

    /**
     * Values 0..259 cannot be a pixel width (the smallest window edge is 260) and must therefore be read
     * as the upstream preset layout - including 4 and 259, which normalize to the portrait preset instead
     * of being mistaken for pixels.
     */
    @Test
    public void smallField18IsReadAsTheUpstreamPresetLayout() throws Exception {
        int[] upstreamValues = {0, 2, 4, 259};
        for (int field18 : upstreamValues) {
            String name = "upstream-" + field18;
            // preset,followAppOrientation,mouseTouchCompatibility
            DaemonConfig cfg = writeConf(name, SHARED_FIELDS + "," + field18 + ",1,1");
            assertEquals("field18=" + field18 + " must not become pixels", 0, cfg.getDefaultWindowWidth());
            assertEquals(0, cfg.getDefaultWindowHeight());
            assertFalse(cfg.hasDefaultWindowPixels());
            assertEquals(WindowSnapGeometry.normalizeInitialWindowPreset(field18),
                    cfg.getDefaultWindowPreset());
            assertTrue("field 19 stays the follow-app flag", cfg.isFollowAppOrientation());
            assertTrue("field 20 stays the mouse-compatibility flag", cfg.isMouseTouchCompatibility());
        }
    }

    /** 260 is the smallest legal window edge, so it is the first value that can only be a pixel width. */
    @Test
    public void pixelSizedField18IsReadAsTheLegacyForkLayout() throws Exception {
        int[] forkValues = {260, 1080};
        for (int field18 : forkValues) {
            String name = "fork-" + field18;
            // width,height - the fork never wrote the two upstream flags
            DaemonConfig cfg = writeConf(name, SHARED_FIELDS + "," + field18 + ",800");
            assertEquals(DisplayGeometryUtil.alignEven(
                            field18, DisplayGeometryUtil.MIN_WINDOW_EDGE_PX, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX),
                    cfg.getDefaultWindowWidth());
            assertEquals(800, cfg.getDefaultWindowHeight());
            assertTrue(cfg.hasDefaultWindowPixels());
            assertEquals("a legacy fork conf carries no preset, so the default one survives",
                    WindowSnapGeometry.PRESET_PORTRAIT, cfg.getDefaultWindowPreset());
            assertTrue("field 19 is a height here, not a flag - it must never disable follow-app",
                    cfg.isFollowAppOrientation());
            assertFalse(cfg.isMouseTouchCompatibility());
        }
    }

    /**
     * The ambiguity is read at most once: the next write is always the canonical layout, and reading that
     * file back gives the same values (otherwise an upgraded daemon would oscillate between layouts).
     */
    @Test
    public void canonicalWriteIsStableAcrossReloads() throws Exception {
        String name = "canonical";
        DaemonConfig legacy = writeConf(name, SHARED_FIELDS + ",1080,800");
        assertTrue(legacy.hasDefaultWindowPixels());
        legacy.saveMainConf();

        String[] fields = writtenFields(name);
        assertEquals("canonical layout is upstream's three fields plus our two", CANONICAL_FIELD_COUNT,
                fields.length);
        assertEquals("field 18 is the preset in the canonical layout", "0", fields[18]);
        assertEquals("field 19 is follow-app", "1", fields[19]);
        assertEquals("field 20 is mouse compatibility", "0", fields[20]);
        assertEquals("field 21 is the default width", "1080", fields[21]);
        assertEquals("field 22 is the default height", "800", fields[22]);

        DaemonConfig reloaded = new DaemonConfig(confFile(name));
        reloaded.loadAll();
        assertArrayEquals(new int[]{legacy.getDefaultWindowWidth(), legacy.getDefaultWindowHeight()},
                new int[]{reloaded.getDefaultWindowWidth(), reloaded.getDefaultWindowHeight()});
        assertEquals(legacy.getDefaultWindowPreset(), reloaded.getDefaultWindowPreset());
        assertEquals(legacy.isFollowAppOrientation(), reloaded.isFollowAppOrientation());
        assertEquals(legacy.isMouseTouchCompatibility(), reloaded.isMouseTouchCompatibility());

        // A second round trip must not move anything either: the canonical layout is a fixed point.
        reloaded.saveMainConf();
        assertArrayEquals(fields, writtenFields(name));
    }
}
