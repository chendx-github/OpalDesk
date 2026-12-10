package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The automatic per-app geometry memory ({@code opaldesk_app_bounds.conf}): it is written on change
 * with a debounce and a minimum spacing (never per drag frame), an unchanged frame is a no-op, and a
 * geometry remembered on a bigger workspace is clamped into the current one instead of restored
 * off-screen. This is the per-app auto memory, distinct from a manually saved slot layout.
 */
public class AppWindowGeometryPersistTest {

    private static final String PKG = "com.example.notes";

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private File boundsFile;

    private String read() throws Exception {
        return new String(Files.readAllBytes(boundsFile.toPath()), StandardCharsets.UTF_8);
    }

    private DaemonConfig newConfig(String name) throws Exception {
        DaemonConfig cfg = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"), new File(tmpDir.getRoot(), name + "-profiles.conf"));
        cfg.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        boundsFile = new File(tmpDir.getRoot(), "opaldesk_app_bounds.conf");
        return cfg;
    }

    /**
     * A settled change is persisted at once (a drag end or a window close must never be lost), while the
     * frames of a burst stay in memory and only the final geometry is written.
     */
    @Test
    public void aBurstOfFrameChangesIsCoalescedIntoOneWrite() throws Exception {
        DaemonConfig cfg = newConfig("debounce");
        cfg.rememberWindowBounds(PKG, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        assertTrue("the settled geometry is persisted immediately", boundsFile.exists());
        String settled = read();

        // A 120Hz drag would deliver these a few milliseconds apart: none of them may reach the disk.
        cfg.rememberWindowBounds(PKG, new IntRect(210, 105, 1110, 905), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.rememberWindowBounds(PKG, new IntRect(220, 110, 1120, 910), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        assertEquals("mid-burst frames stay in memory", settled, read());

        cfg.flushPendingWindowBounds();
        String coalesced = read();
        assertNotEquals("the coalesced write replaces the stale geometry", settled, coalesced);
        String[] parts = coalesced.trim().substring(PKG.length() + 1).split(",");
        assertEquals("the last frame of the burst is what lands",
                1120f / 1920f, Float.parseFloat(parts[2].trim()), 0.0001f);
    }

    /** Re-remembering the exact same frame must not dirty anything (focus/re-apply churn is free). */
    @Test
    public void identicalFrameIsANoOp() throws Exception {
        DaemonConfig cfg = newConfig("noop");
        IntRect frame = new IntRect(200, 100, 1100, 900);
        cfg.rememberWindowBounds(PKG, frame, 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();
        assertTrue(boundsFile.delete());

        cfg.rememberWindowBounds(PKG, frame, 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();
        assertFalse("an unchanged frame never reaches the disk", boundsFile.exists());
    }

    /**
     * The coalescing decision itself, driven by plain timestamps: a change after a quiet period writes at
     * once (leading edge), a change inside the minimum spacing is deferred to
     * {@code max(lastChange + 800ms, lastWrite + 3000ms)}.
     */
    @Test
    public void gateWritesAtOnceWhenQuietAndCoalescesABurst() {
        DaemonConfig.GeometryPersistGate gate = new DaemonConfig.GeometryPersistGate();
        assertEquals("nothing pending", -1L, gate.delayUntilWriteMs(1_000L));
        assertEquals("the first change is written at once", 0L, gate.markChanged(1_000L));
        gate.markWritten(1_000L);
        assertEquals("nothing pending after the write", -1L, gate.delayUntilWriteMs(1_100L));

        assertEquals("a change inside the minimum spacing is coalesced",
                2_500L, gate.markChanged(1_500L));
        assertEquals("a newer change restarts the quiet period", 2_400L, gate.markChanged(1_600L));
        assertEquals("the trailing write is due 800ms after the last change", 1_600L, gate.delayUntilWriteMs(2_400L));
        assertEquals(0L, gate.delayUntilWriteMs(4_000L));

        gate.markWritten(4_000L);
        assertEquals("a quiet period again writes at once",
                0L, gate.markChanged(4_000L + DaemonConfig.GEOMETRY_WRITE_MIN_INTERVAL_MS));
    }

    /** A geometry remembered on a bigger workspace is restored as-is while it still fits. */
    @Test
    public void rememberedRectIsRestoredWhenItFits() throws Exception {
        DaemonConfig cfg = newConfig("fits");
        DaemonConfig.SavedWindowBounds bounds = DaemonConfig.SavedWindowBounds.fromCanvasRect(
                new IntRect(200, 100, 1400, 1100), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        IntRect applied = bounds.toCanvasRect(1920, 1200, 240, 0);
        assertEquals(200, applied.left);
        assertEquals(100, applied.top);
        assertEquals(1400, applied.right);
        assertEquals(1100, applied.bottom);
        assertNotNull(cfg);
    }

    /**
     * The same remembered ratios on a much smaller workspace land inside the reachable area: the window
     * is clamped into the workspace, never restored to a position the user cannot grab.
     */
    @Test
    public void rememberedRectIsClampedWhenTheWorkspaceShrinks() throws Exception {
        DaemonConfig cfg = newConfig("clamp");
        DaemonConfig.SavedWindowBounds bounds = DaemonConfig.SavedWindowBounds.fromCanvasRect(
                new IntRect(3300, 2000, 3590, 2390), 3600, 2400, BridgeProtocol.PRES_FLOATING);
        int canvasW = 1280;
        int canvasH = 800;
        int maxReachableLeft = canvasW - DisplayGeometryUtil.dpToPx(96, 240);
        assertTrue("premise: the remembered left edge is out of reach on the small workspace",
                Math.round(bounds.leftRatio * canvasW) > maxReachableLeft);

        IntRect applied = bounds.toCanvasRect(canvasW, canvasH, 240, 0);
        assertEquals("clamped back to the reachable area", maxReachableLeft, applied.left);
        assertTrue(applied.top >= 0);
        assertTrue(applied.top <= canvasH - DisplayGeometryUtil.dpToPx(60, 240));
        assertTrue("the window itself still fits", applied.width() <= canvasW);
        assertTrue(applied.height() <= canvasH);
        assertNotNull(cfg);
    }

    /** A geometry file written by an older build (no presentation field) still loads. */
    @Test
    public void legacyBoundsFileWithoutPresentationLoads() throws Exception {
        DaemonConfig cfg = newConfig("legacy");
        try (PrintWriter out = new PrintWriter(boundsFile, "UTF-8")) {
            out.println(PKG + "=0.1000,0.1000,0.7000,0.8000");
        }
        cfg.loadAll();
        DaemonConfig.SavedWindowBounds loaded = cfg.getSavedWindowBounds(PKG);
        assertNotNull(loaded);
        assertEquals(BridgeProtocol.PRES_FLOATING, loaded.presentation);
        assertEquals(0.1f, loaded.leftRatio, 0.0001f);
    }

    /** The remembered geometry survives a daemon restart (the file is the only state). */
    @Test
    public void rememberedGeometrySurvivesARestart() throws Exception {
        DaemonConfig first = newConfig("restart");
        File conf = new File(tmpDir.getRoot(), "restart.conf");
        File profiles = new File(tmpDir.getRoot(), "restart-profiles.conf");
        first.rememberWindowBounds(PKG, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_SNAP_LEFT);
        first.flushPendingWindowBounds();

        DaemonConfig reloaded = new DaemonConfig(conf, profiles);
        reloaded.loadAll();
        DaemonConfig.SavedWindowBounds loaded = reloaded.getSavedWindowBounds(PKG);
        assertNotNull("the automatic memory is restored", loaded);
        assertEquals(BridgeProtocol.PRES_SNAP_LEFT, loaded.presentation);
        assertEquals(200f / 1920f, loaded.leftRatio, 0.0001f);
        assertEquals(900f / 1200f, loaded.bottomRatio, 0.0001f);
    }
}
