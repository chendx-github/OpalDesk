package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.input.MouseScheme;
import io.github.lengsukq.opaldesk.daemon.input.MouseSchemeStore;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The unified per-App window snapshot ({@code opaldesk_window_snapshots.conf}): it exists for every App
 * that ever opened a window (no manual save), covers every window parameter through one field registry,
 * and is written through the same coalescing gate as the geometry file.
 */
public class AppWindowSnapshotTest {

    private static final String PKG = "com.example.notes";

    @Rule
    public TemporaryFolder tmpDir = new TemporaryFolder();

    private DaemonConfig config;

    @After
    public void clearMouseSchemes() {
        MouseSchemeStore.replaceAll(java.util.Collections.emptyMap());
    }

    private File snapshotFile() {
        return new File(tmpDir.getRoot(), "opaldesk_window_snapshots.conf");
    }

    private File boundsFile() {
        return new File(tmpDir.getRoot(), "opaldesk_app_bounds.conf");
    }

    private String readSnapshotFile() throws Exception {
        return new String(Files.readAllBytes(snapshotFile().toPath()), StandardCharsets.UTF_8);
    }

    private DaemonConfig newConfig(String name) {
        config = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"));
        config.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1920, 1200, 240);
        return config;
    }

    /** A fresh instance over the same files, i.e. what a daemon restart sees. */
    private DaemonConfig reload(String name) {
        DaemonConfig reloaded = new DaemonConfig(
                new File(tmpDir.getRoot(), name + ".conf"));
        reloaded.loadAll();
        return reloaded;
    }

    /**
     * The registry completeness check: every declared field of {@link WindowSnapshot} must have a
     * registry entry, so a future window parameter cannot be added to the class and silently left out of
     * the file. This is the guard against "we forgot to persist the new field".
     */
    @Test
    public void theFieldRegistryCoversEverySnapshotField() throws Exception {
        List<String> declared = new ArrayList<>();
        for (Field field : WindowSnapshot.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers())) continue;
            if (field.isSynthetic()) continue;
            declared.add(field.getName());
        }
        assertEquals("no field may be added to WindowSnapshot without a registry entry",
                new LinkedHashSet<>(declared), new LinkedHashSet<>(WindowSnapshot.registryKeys()));
        assertEquals("the registry has no duplicate keys",
                WindowSnapshot.registryKeys().size(), new LinkedHashSet<>(WindowSnapshot.registryKeys()).size());
    }

    /** Every registered field survives a write/read round trip with a non-default value. */
    @Test
    public void everyFieldSurvivesEncodeAndDecode() {
        WindowSnapshot.Builder builder = WindowSnapshot.builder();
        builder.pkg = PKG;
        builder.userId = 10;
        builder.leftRatio = 0.125f;
        builder.topRatio = 0.25f;
        builder.rightRatio = 0.5f;
        builder.bottomRatio = 0.75f;
        builder.presentation = BridgeProtocol.PRES_MAXIMIZED;
        builder.scalePct = 115;
        builder.profileTier = "TABLET";
        builder.orientationMode = BridgeProtocol.ORIENTATION_FOLLOW_APP;
        builder.mouseScheme = MouseScheme.SCRCPY_TOUCH.wire();
        builder.displayWidth = 1600;
        builder.displayHeight = 1000;
        builder.displayDpi = 300;
        builder.resolutionLocked = true;
        builder.updatedAtMs = 1_700_000_000_123L;
        WindowSnapshot encoded = builder.build();

        WindowSnapshot decoded = WindowSnapshot.decodeLine(WindowSnapshot.encodeLine(encoded));
        assertNotNull(decoded);
        assertEquals(encoded.pkg, decoded.pkg);
        assertEquals(encoded.userId, decoded.userId);
        assertEquals(encoded.leftRatio, decoded.leftRatio, 0.0001f);
        assertEquals(encoded.topRatio, decoded.topRatio, 0.0001f);
        assertEquals(encoded.rightRatio, decoded.rightRatio, 0.0001f);
        assertEquals(encoded.bottomRatio, decoded.bottomRatio, 0.0001f);
        assertEquals(encoded.presentation, decoded.presentation);
        assertEquals(encoded.scalePct, decoded.scalePct);
        assertEquals(encoded.profileTier, decoded.profileTier);
        assertEquals(encoded.orientationMode, decoded.orientationMode);
        assertEquals(encoded.mouseScheme, decoded.mouseScheme);
        assertEquals(encoded.displayWidth, decoded.displayWidth);
        assertEquals(encoded.displayHeight, decoded.displayHeight);
        assertEquals(encoded.displayDpi, decoded.displayDpi);
        assertEquals(encoded.resolutionLocked, decoded.resolutionLocked);
        assertEquals(encoded.updatedAtMs, decoded.updatedAtMs);
    }

    /**
     * The user-facing case: an App that was opened once and never touched again must reopen where it was.
     * The baseline snapshot is written the moment the window appears, not when the user saves a layout.
     */
    @Test
    public void anAppThatWasOpenedOnceReopensWithTheSameParameters() {
        DaemonConfig first = newConfig("baseline");
        first.rememberWindowBounds(
                PKG, 0, new IntRect(300, 150, 1200, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        assertTrue("the baseline is written immediately", snapshotFile().isFile());
        first.flushPendingWindowBounds();

        DaemonConfig reloaded = reload("baseline");
        Map<String, WindowSnapshot> snapshots = reloaded.getAllWindowSnapshots();
        WindowSnapshot record = snapshots.get(PKG);
        assertNotNull("an App that only ever opened a window still has a record", record);
        assertEquals(300f / 1920f, record.leftRatio, 0.0001f);
        assertEquals(150f / 1200f, record.topRatio, 0.0001f);
        assertEquals(1200f / 1920f, record.rightRatio, 0.0001f);
        assertEquals(900f / 1200f, record.bottomRatio, 0.0001f);
        assertEquals(BridgeProtocol.PRES_FLOATING, record.presentation);
        assertTrue("the record says when it was written", record.updatedAtMs > 0L);

        DaemonConfig.SavedWindowBounds restored = reloaded.getSavedWindowBounds(PKG);
        assertNotNull(restored);
        assertEquals(300f / 1920f, restored.leftRatio, 0.0001f);
    }

    /** Moving without resizing is a parameter change like any other and must be saved. */
    @Test
    public void movingOnlyAlsoUpdatesTheSnapshot() throws Exception {
        DaemonConfig cfg = newConfig("move-only");
        cfg.rememberWindowBounds(PKG, 0, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();
        String afterFirst = readSnapshotFile();

        cfg.rememberWindowBounds(PKG, 0, new IntRect(400, 100, 1300, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();
        String afterMove = readSnapshotFile();

        assertNotEquals("a pure move must reach the file", afterFirst, afterMove);
        assertTrue(afterMove.contains("leftRatio=" + (400f / 1920f)));
        assertEquals("the size is unchanged", 900f / 1920f, cfg.getAllWindowSnapshots().get(PKG).rightRatio
                - cfg.getAllWindowSnapshots().get(PKG).leftRatio, 0.0001f);
    }

    /** A drag burst is coalesced: the records stay in memory and reach the disk together. */
    @Test
    public void aDragBurstWritesTheSnapshotOnce() throws Exception {
        DaemonConfig cfg = newConfig("burst");
        cfg.rememberWindowBounds(PKG, 0, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        int writesAfterBaseline = cfg.windowSnapshotWriteCount();
        String settled = readSnapshotFile();

        for (int i = 1; i <= 5; i++) {
            cfg.rememberWindowBounds(
                    PKG, 0, new IntRect(200 + i * 10, 100, 1100 + i * 10, 900), 1920, 1200,
                    BridgeProtocol.PRES_FLOATING);
        }
        assertEquals("no burst frame reaches the disk", writesAfterBaseline, cfg.windowSnapshotWriteCount());
        assertEquals(settled, readSnapshotFile());

        cfg.flushPendingWindowBounds();
        assertEquals("the coalesced burst is one write", writesAfterBaseline + 1, cfg.windowSnapshotWriteCount());
        assertEquals("flush", cfg.lastWindowStateWriteReason());
    }

    /**
     * A geometry remembered on a bigger workspace is clamped into the current one, and the clamped rect
     * becomes the new baseline: re-reading it on the same small workspace must not move it again.
     */
    @Test
    public void aClampedRestoreBecomesTheNewBaseline() {
        DaemonConfig big = newConfig("clamp");
        big.rememberWindowBounds(
                PKG, 0, new IntRect(3300, 2000, 3590, 2390), 3600, 2400, BridgeProtocol.PRES_FLOATING);
        big.flushPendingWindowBounds();

        DaemonConfig small = reload("clamp");
        small.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1280, 800, 240);
        DaemonConfig.SavedWindowBounds restored = small.getSavedWindowBounds(PKG);
        assertNotNull(restored);
        int appliedLeft = restored.toCanvasRect(1280, 800, 240, small.getTopBarReservedDp()).left;
        int maxReachableLeft = 1280 - DisplayGeometryUtil.dpToPx(96, 240);
        assertEquals("the remembered position was clamped into the workspace", maxReachableLeft, appliedLeft);

        small.flushPendingWindowBounds();
        WindowSnapshot stored = small.getAllWindowSnapshots().get(PKG);
        assertNotNull(stored);
        assertEquals("the clamped rect is the new baseline",
                appliedLeft / 1280f, stored.leftRatio, 0.0001f);

        DaemonConfig again = reload("clamp");
        again.updateRuntimeConfig(BridgeProtocol.INPUT_BACKEND_AUTO, 4, 1280, 800, 240);
        DaemonConfig.SavedWindowBounds second = again.getSavedWindowBounds(PKG);
        assertNotNull(second);
        assertEquals("a clamped record is stable, not re-clamped on every open",
                appliedLeft, second.toCanvasRect(1280, 800, 240, again.getTopBarReservedDp()).left);
    }

    /** An App clone (different userId) keeps its own record; the package alone is not the identity. */
    @Test
    public void anAppCloneKeepsItsOwnRecord() {
        DaemonConfig cfg = newConfig("clone");
        cfg.rememberWindowBounds(PKG, 0, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.rememberWindowBounds(PKG, 10, new IntRect(600, 400, 1500, 1100), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();

        Map<String, WindowSnapshot> snapshots = cfg.getAllWindowSnapshots();
        assertEquals(2, snapshots.size());
        WindowSnapshot primary = snapshots.get(PKG);
        WindowSnapshot clone = snapshots.get(WindowSnapshot.key(PKG, 10));
        assertNotNull(primary);
        assertNotNull(clone);
        assertEquals(0, primary.userId);
        assertEquals(10, clone.userId);
        assertEquals(200f / 1920f, primary.leftRatio, 0.0001f);
        assertEquals(600f / 1920f, clone.leftRatio, 0.0001f);
    }

    /**
     * A record that is missing a key (older build) or carries an unknown one (newer build) still loads:
     * missing fields fall back to their defaults and nothing throws away the whole line.
     */
    @Test
    public void aRecordWithMissingOrUnknownKeysStillLoads() throws Exception {
        DaemonConfig cfg = newConfig("legacy-snapshot");
        try (PrintWriter out = new PrintWriter(snapshotFile(), "UTF-8")) {
            out.println(WindowSnapshot.HEADER.trim());
            out.println("pkg=" + PKG + ",userId=0,leftRatio=0.2,topRatio=0.1,presentation=MAXIMIZED");
            out.println("pkg=com.example.future,userId=0,leftRatio=0.3,somethingNew=42");
            out.println("garbage-line-without-a-package");
        }
        cfg.loadAll();

        Map<String, WindowSnapshot> snapshots = cfg.getAllWindowSnapshots();
        WindowSnapshot legacy = snapshots.get(PKG);
        assertNotNull(legacy);
        assertEquals(0.2f, legacy.leftRatio, 0.0001f);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, legacy.presentation);
        assertEquals("a missing key keeps its default", WindowSnapshot.SCALE_FOLLOW_GLOBAL, legacy.scalePct);
        assertEquals(WindowSnapshot.FOLLOW_GLOBAL, legacy.mouseScheme);
        assertFalse(legacy.resolutionLocked);
        assertNotNull("a newer key does not drop the line", snapshots.get("com.example.future"));
        assertEquals("a line without a package is skipped", 2, snapshots.size());
    }

    /**
     * The tier column is a historical string, not an enum any more: a snapshot written before the merge
     * (when the tier was a {@code WindowProfile} name) must load, survive a rewrite and still hold the
     * same string. Losing it would silently drop the user's stored value, and dropping the whole record
     * would lose the geometry with it.
     */
    @Test
    public void aHistoricProfileTierStringSurvivesARestart() throws Exception {
        String[] historicTiers = {"TABLET", "DESKTOP", "RESPONSIVE"};
        try (PrintWriter out = new PrintWriter(snapshotFile(), "UTF-8")) {
            out.println(WindowSnapshot.HEADER.trim());
            for (int i = 0; i < historicTiers.length; i++) {
                out.println("pkg=" + PKG + i + ",userId=0,leftRatio=0.125,topRatio=0.25,rightRatio=0.5"
                        + ",bottomRatio=0.75,presentation=" + BridgeProtocol.PRES_FLOATING
                        + ",profileTier=" + historicTiers[i] + ",updatedAtMs=1");
            }
        }

        DaemonConfig loaded = newConfig("historic-tier");
        loaded.loadAll();
        for (int i = 0; i < historicTiers.length; i++) {
            assertEquals(historicTiers[i], loaded.getAllWindowSnapshots().get(PKG + i).profileTier);
        }

        // A settings change rewrites the file through the capture path; the tier must not move.
        loaded.refreshAllWindowSnapshots("tier");
        String rewritten = readSnapshotFile();
        for (String tier : historicTiers) {
            assertTrue("the rewritten file still carries tier=" + tier,
                    rewritten.contains("profileTier=" + tier));
        }

        DaemonConfig restarted = reload("historic-tier");
        for (int i = 0; i < historicTiers.length; i++) {
            WindowSnapshot record = restarted.getAllWindowSnapshots().get(PKG + i);
            assertNotNull(record);
            assertEquals(historicTiers[i], record.profileTier);
            assertEquals("the geometry survives with the tier", 0.125f, record.leftRatio, 0.0001f);
        }
    }

    /** A record carries every per-App window parameter, not just the geometry. */
    @Test
    public void theRecordCarriesEveryWindowParameter() {
        DaemonConfig cfg = newConfig("all-params");
        cfg.setAppDisplayOverride(PKG, 1600, 1000, 300);
        cfg.setAppResolutionLocked(PKG, true);
        cfg.setAppOrientationMode(PKG, BridgeProtocol.ORIENTATION_FOLLOW_APP);
        cfg.setAppCustomDpi(PKG, 1150); // 1000 + 150 = "150% render scale" app preference
        MouseSchemeStore.put(PKG, MouseScheme.SCRCPY_TOUCH);
        cfg.rememberWindowBounds(PKG, 0, new IntRect(300, 150, 1200, 900), 1920, 1200, BridgeProtocol.PRES_MAXIMIZED);
        cfg.flushPendingWindowBounds();

        WindowSnapshot record = cfg.getAllWindowSnapshots().get(PKG);
        assertNotNull(record);
        assertEquals(BridgeProtocol.PRES_MAXIMIZED, record.presentation);
        assertEquals(150, record.scalePct);
        assertEquals(WindowSnapshot.PROFILE_TIER_DEFAULT, record.profileTier);
        assertEquals(BridgeProtocol.ORIENTATION_FOLLOW_APP, record.orientationMode);
        assertEquals(MouseScheme.SCRCPY_TOUCH.wire(), record.mouseScheme);
        assertEquals(1600, record.displayWidth);
        assertEquals(1000, record.displayHeight);
        assertEquals(300, record.displayDpi);
        assertTrue(record.resolutionLocked);
    }

    /** The file has exactly one version header and one registry-encoded line per App instance. */
    @Test
    public void theFileHasOneVersionHeaderAndOneLinePerApp() throws Exception {
        DaemonConfig cfg = newConfig("header");
        cfg.rememberWindowBounds(PKG, 0, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.rememberWindowBounds("com.example.other", 0, new IntRect(300, 200, 1300, 1000), 1920, 1200,
                BridgeProtocol.PRES_SNAP_LEFT);
        cfg.flushPendingWindowBounds();
        assertTrue(boundsFile().isFile());

        String content = readSnapshotFile();
        List<String> lines = new ArrayList<>();
        for (String line : content.split("\n")) {
            if (line.startsWith("#")) {
                assertEquals(WindowSnapshot.HEADER.trim(), line.trim());
                continue;
            }
            if (!line.trim().isEmpty()) lines.add(line);
        }
        assertEquals(2, lines.size());
        assertEquals(1, content.split("#").length - 1);
        for (String line : lines) {
            assertNotNull("every line decodes through the single codec entry", WindowSnapshot.decodeLine(line));
        }
    }

    /** The snapshot never invents an App that was only configured in the settings page. */
    @Test
    public void aPackageThatNeverOpenedAWindowGetsNoRecord() {
        DaemonConfig cfg = newConfig("settings-only");
        cfg.setAppDisplayOverride("com.example.neveropened", 1200, 800, 240);
        cfg.flushPendingWindowBounds();
        assertTrue(cfg.getAllWindowSnapshots().isEmpty());
    }

    /** The dump lists every App with its parameters and last write time (the "it is being saved" proof). */
    @Test
    public void theDumpListsEachAppAndItsLastWriteTime() {
        DaemonConfig cfg = newConfig("dump");
        cfg.rememberWindowBounds(PKG, 0, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();

        String dump = cfg.describeWindowSnapshots();
        assertTrue(dump, dump.contains("windowSnapshots=1"));
        assertTrue(dump, dump.contains("writes="));
        assertTrue(dump, dump.contains("pkg=" + PKG));
        assertTrue(dump, dump.contains("at="));
        assertTrue(cfg.toAdvancedStateJson().contains("\"windowSnapshots\""));
    }

    /** A file deleted by the user is regenerated from the live state on the next change. */
    @Test
    public void aDeletedFileIsRegeneratedOnTheNextChange() throws Exception {
        DaemonConfig cfg = newConfig("regenerate");
        cfg.rememberWindowBounds(PKG, 0, new IntRect(200, 100, 1100, 900), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();
        assertTrue(snapshotFile().delete());

        cfg.rememberWindowBounds(PKG, 0, new IntRect(260, 160, 1160, 960), 1920, 1200, BridgeProtocol.PRES_FLOATING);
        cfg.flushPendingWindowBounds();
        assertTrue("the record is written back", snapshotFile().isFile());
        Set<String> keys = cfg.getAllWindowSnapshots().keySet();
        assertTrue(keys.contains(PKG));
    }
}
