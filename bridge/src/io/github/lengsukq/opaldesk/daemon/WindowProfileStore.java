package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig.PackagePolicy;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig.SavedWindowBounds;
import io.github.lengsukq.opaldesk.daemon.compositor.WindowProfile;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.stream.SimpleJson;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Persistence serializer for per-app {@link WindowProfile}, launch counts, custom DPI overrides,
 * normalized {@link SavedWindowBounds} ({@code opaldesk_app_bounds.conf}: the automatic per-app
 * geometry memory, distinct from a manually saved slot layout), per-app display overrides
 * ({@code opaldesk_app_display.conf}), DeX IME config, and input binding rules for {@link DaemonConfig}.
 */
public final class WindowProfileStore {
    /** Version header of {@code opaldesk_app_display.conf}; its presence marks the file as migrated. */
    private static final String APP_DISPLAY_CONF_HEADER =
            "# opaldesk per-app display overrides v1: pkg=W,H,DPI (empty field = follow)\n";
    /**
     * Hard cap on the unified snapshot file, mirroring the cap of the other per-App maps so a hostile
     * or corrupted package list can never grow the file without bound.
     */
    static final int MAX_WINDOW_SNAPSHOTS = 512;

    static final class ImeConfSnapshot {
        final int displayMode;
        final String lockedImeId;
        final boolean muteHostOnCast;
        final int showWithHardKbd;
        final boolean autoBridgeImeOnCast;

        ImeConfSnapshot(
                int displayMode, String lockedImeId, boolean muteHostOnCast,
                int showWithHardKbd, boolean autoBridgeImeOnCast) {
            this.displayMode = displayMode;
            this.lockedImeId = lockedImeId;
            this.muteHostOnCast = muteHostOnCast;
            this.showWithHardKbd = showWithHardKbd;
            this.autoBridgeImeOnCast = autoBridgeImeOnCast;
        }
    }

    private final Object lock;
    private final Object ioLock;
    private final File profileFile;
    private final File launchCountsFile;
    private final File appDpisFile;
    private final File appBoundsFile;
    private final File imeConfFile;
    private final File inputBindingsFile;
    private final File appResLockFile;
    private final File appOrientationFile;
    private final File appDisplayOverrideFile;
    private final File windowSnapshotFile;

    WindowProfileStore(
            Object lock,
            Object ioLock,
            File profileFile,
            File launchCountsFile,
            File appDpisFile,
            File appBoundsFile,
            File imeConfFile,
            File inputBindingsFile,
            File appResLockFile,
            File appOrientationFile,
            File appDisplayOverrideFile,
            File windowSnapshotFile) {
        this.lock = lock;
        this.ioLock = ioLock;
        this.profileFile = profileFile;
        this.launchCountsFile = launchCountsFile;
        this.appDpisFile = appDpisFile;
        this.appBoundsFile = appBoundsFile;
        this.imeConfFile = imeConfFile;
        this.inputBindingsFile = inputBindingsFile;
        this.appResLockFile = appResLockFile;
        this.appOrientationFile = appOrientationFile;
        this.appDisplayOverrideFile = appDisplayOverrideFile;
        this.windowSnapshotFile = windowSnapshotFile;
    }

    boolean hasWindowSnapshotFile() {
        return windowSnapshotFile != null && windowSnapshotFile.isFile();
    }

    /**
     * Loads the unified per-App window snapshots ({@code opaldesk_window_snapshots.conf}).
     *
     * <p>Every line is decoded through {@link WindowSnapshot#decodeLine(String)}, i.e. the single
     * registry-driven entry, so a key this build does not know about is skipped instead of dropping
     * the whole record. A torn or unknown header is tolerated: the file is a cache of window
     * parameters, never the only copy of a user setting, so it must not fail the daemon start.
     */
    void loadWindowSnapshots(Map<String, WindowSnapshot> windowSnapshots) {
        if (windowSnapshotFile == null || !windowSnapshotFile.isFile()) return;
        synchronized (lock) {
            windowSnapshots.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(windowSnapshotFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    WindowSnapshot snapshot = WindowSnapshot.decodeLine(ln);
                    if (snapshot == null) continue;
                    if (windowSnapshots.size() >= WindowProfileStore.MAX_WINDOW_SNAPSHOTS
                            && !windowSnapshots.containsKey(snapshot.key())) continue;
                    windowSnapshots.put(snapshot.key(), snapshot);
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_WINDOW_SNAPSHOT_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    /** Writes the unified snapshot file with one version header and one registry-encoded line per App. */
    void saveWindowSnapshots(Map<String, WindowSnapshot> windowSnapshots) {
        if (windowSnapshotFile == null) return;
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder(WindowSnapshot.HEADER);
            synchronized (lock) {
                for (WindowSnapshot snapshot : windowSnapshots.values()) {
                    if (snapshot == null) continue;
                    sb.append(WindowSnapshot.encodeLine(snapshot)).append('\n');
                }
            }
            try {
                if (sb.length() == WindowSnapshot.HEADER.length()) {
                    Files.deleteIfExists(windowSnapshotFile.toPath());
                } else {
                    AtomicFiles.writeAtomicUtf8(windowSnapshotFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_WINDOW_SNAPSHOT_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppProfiles(Map<String, WindowProfile> appProfiles) {
        if (!profileFile.isFile()) return;
        synchronized (lock) {
            appProfiles.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(profileFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    WindowProfile p = WindowProfile.fromName(ln.substring(eq + 1).trim());
                    if (PackagePolicy.isValidPackageName(pkg) && p != null) {
                        appProfiles.put(pkg, WindowProfile.RESPONSIVE);
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_PROFILES_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppProfiles(Map<String, WindowProfile> appProfiles) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, WindowProfile> e : appProfiles.entrySet()) {
                    sb.append(e.getKey()).append('=').append(e.getValue().name()).append('\n');
                }
            }
            try {
                AtomicFiles.writeAtomicUtf8(profileFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_PROFILES_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppLaunchCounts(Map<String, Integer> appLaunchCounts) {
        if (!launchCountsFile.isFile()) return;
        synchronized (lock) {
            appLaunchCounts.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(launchCountsFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    try {
                        int c = Integer.parseInt(ln.substring(eq + 1).trim());
                        if (c > 0) appLaunchCounts.put(pkg, c);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_COUNTS_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppLaunchCounts(Map<String, Integer> appLaunchCounts) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, Integer> e : appLaunchCounts.entrySet()) {
                    if (e.getValue() != null && e.getValue() > 0) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                    }
                }
            }
            try {
                AtomicFiles.writeAtomicUtf8(launchCountsFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_COUNTS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppCustomDpis(Map<String, Integer> appCustomDpis) {
        if (!appDpisFile.isFile()) return;
        synchronized (lock) {
            appCustomDpis.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(appDpisFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    try {
                        int dpi = Integer.parseInt(ln.substring(eq + 1).trim());
                        if (io.github.lengsukq.opaldesk.input.DisplayTuningBounds.normalizeAppDisplayPreference(dpi) > 0) {
                            appCustomDpis.put(pkg, dpi);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_DPIS_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppCustomDpis(Map<String, Integer> appCustomDpis) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, Integer> e : appCustomDpis.entrySet()) {
                    if (e.getValue() != null && io.github.lengsukq.opaldesk.input.DisplayTuningBounds.normalizeAppDisplayPreference(e.getValue()) > 0) {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                    }
                }
            }
            try {
                if (sb.length() == 0) Files.deleteIfExists(appDpisFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appDpisFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_DPIS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppWindowBounds(Map<String, SavedWindowBounds> appWindowBounds) {        if (!appBoundsFile.isFile()) return;
        synchronized (lock) {
            appWindowBounds.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(appBoundsFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    String[] parts = ln.substring(eq + 1).trim().split(",");
                    if (parts.length < 4) continue;
                    try {
                        float l = Float.parseFloat(parts[0].trim());
                        float t = Float.parseFloat(parts[1].trim());
                        float r = Float.parseFloat(parts[2].trim());
                        float b = Float.parseFloat(parts[3].trim());
                        String pres = parts.length >= 5 ? parts[4].trim() : BridgeProtocol.PRES_FLOATING;
                        appWindowBounds.put(pkg, new SavedWindowBounds(l, t, r, b, pres));
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_BOUNDS_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppWindowBounds(Map<String, SavedWindowBounds> appWindowBounds) {
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, SavedWindowBounds> e : appWindowBounds.entrySet()) {
                    SavedWindowBounds b = e.getValue();
                    if (b == null) continue;
                    sb.append(e.getKey()).append('=')
                            .append(String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f,",
                                    b.leftRatio, b.topRatio, b.rightRatio, b.bottomRatio))
                            .append(b.presentation).append('\n');
                }
            }
            try {
                if (sb.length() == 0) Files.deleteIfExists(appBoundsFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appBoundsFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_BOUNDS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    ImeConfSnapshot loadImeConf() {
        if (!imeConfFile.isFile()) return null;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(imeConfFile), StandardCharsets.UTF_8))) {
            int mode = BridgeProtocol.DEX_IME_DISPLAY_AUTO;
            String locked = "";
            boolean muteCast = false;
            int hardKbd = BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
            boolean autoBridgeCast = true;
            String ln;
            while ((ln = br.readLine()) != null) {
                int eq = ln.indexOf('=');
                if (eq <= 0) continue;
                String k = ln.substring(0, eq).trim();
                String v = ln.substring(eq + 1).trim();
                try {
                    if ("displayMode".equals(k)) {
                        int parsed = Integer.parseInt(v);
                        if (parsed >= BridgeProtocol.DEX_IME_DISPLAY_AUTO
                                && parsed <= BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST) {
                            mode = parsed;
                        }
                    } else if ("lockedImeId".equals(k)) {
                        if (v.isEmpty() || PackagePolicy.isValidImeId(v)) locked = v;
                    } else if ("muteHostOnCast".equals(k)) {
                        muteCast = Integer.parseInt(v) != 0;
                    } else if ("showWithHardKbd".equals(k)) {
                        int parsed = Integer.parseInt(v);
                        hardKbd = (parsed == BridgeProtocol.HARD_KBD_SOFT_IME_HIDE
                                || parsed == BridgeProtocol.HARD_KBD_SOFT_IME_SHOW)
                                ? parsed : BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
                    } else if ("autoBridgeImeOnCast".equals(k)) {
                        autoBridgeCast = Integer.parseInt(v) != 0;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return new ImeConfSnapshot(mode, locked, muteCast, hardKbd, autoBridgeCast);
        } catch (IOException e) {
            System.err.println("OPALDESK_IME_CONF_LOAD_WARN: " + e.getMessage());
            return null;
        }
    }

    void saveImeConf(ImeConfSnapshot snap) {
        synchronized (ioLock) {
            String content = "displayMode=" + snap.displayMode + "\n"
                    + "lockedImeId=" + snap.lockedImeId + "\n"
                    + "muteHostOnCast=" + (snap.muteHostOnCast ? 1 : 0) + "\n"
                    + "showWithHardKbd=" + snap.showWithHardKbd + "\n"
                    + "autoBridgeImeOnCast=" + (snap.autoBridgeImeOnCast ? 1 : 0) + "\n";
            try {
                AtomicFiles.writeAtomicUtf8(imeConfFile, content, AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_IME_CONF_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    String loadInputBindingsJson() {
        if (inputBindingsFile == null || !inputBindingsFile.isFile()) return null;
        try {
            byte[] bytes = Files.readAllBytes(inputBindingsFile.toPath());
            return new String(bytes, StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            System.err.println("OPALDESK_INPUT_BINDINGS_LOAD_WARN: " + e.getMessage());
            return null;
        }
    }

    void saveInputBindingsJson(String json) {
        if (inputBindingsFile == null) return;
        synchronized (ioLock) {
            String content = (json != null ? json : "[]") + "\n";
            try {
                AtomicFiles.writeAtomicUtf8(inputBindingsFile, content, AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_INPUT_BINDINGS_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    /**
     * Loads packages that opted into "locked resolution" ({@code pkg=1} lines). Any non-empty value
     * counts as enabled so future flags can reuse the same file layout without breaking old builds.
     */
    void loadAppResolutionLocks(java.util.Set<String> appResolutionLocks) {
        if (appResLockFile == null || !appResLockFile.isFile()) return;
        synchronized (lock) {
            appResolutionLocks.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(appResLockFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    String value = ln.substring(eq + 1).trim();
                    if (!value.isEmpty() && !"0".equals(value)) appResolutionLocks.add(pkg);
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_RES_LOCK_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppResolutionLocks(java.util.Set<String> appResolutionLocks) {
        if (appResLockFile == null) return;
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (String pkg : appResolutionLocks) {
                    if (PackagePolicy.isValidPackageName(pkg)) sb.append(pkg).append("=1\n");
                }
            }
            try {
                if (sb.length() == 0) Files.deleteIfExists(appResLockFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appResLockFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_RES_LOCK_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    void loadAppOrientationModes(Map<String, Integer> appOrientationModes) {
        if (appOrientationFile == null || !appOrientationFile.isFile()) return;
        synchronized (lock) {
            appOrientationModes.clear();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(appOrientationFile), StandardCharsets.UTF_8))) {
                String ln;
                while ((ln = br.readLine()) != null) {
                    int eq = ln.indexOf('=');
                    if (eq <= 0) continue;
                    String pkg = ln.substring(0, eq).trim();
                    if (!PackagePolicy.isValidPackageName(pkg)) continue;
                    try {
                        int mode = BridgeProtocol.normalizeOrientationMode(
                                Integer.parseInt(ln.substring(eq + 1).trim()));
                        if (mode != BridgeProtocol.ORIENTATION_IGNORE) appOrientationModes.put(pkg, mode);
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_ORIENTATION_LOAD_WARN: " + e.getMessage());
            }
        }
    }

    void saveAppOrientationModes(Map<String, Integer> appOrientationModes) {
        if (appOrientationFile == null) return;
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder();
            synchronized (lock) {
                for (Map.Entry<String, Integer> e : appOrientationModes.entrySet()) {
                    if (!PackagePolicy.isValidPackageName(e.getKey()) || e.getValue() == null) continue;
                    int mode = BridgeProtocol.normalizeOrientationMode(e.getValue());
                    if (mode == BridgeProtocol.ORIENTATION_IGNORE) continue;
                    sb.append(e.getKey()).append('=').append(mode).append('\n');
                }
            }
            try {
                if (sb.length() == 0) Files.deleteIfExists(appOrientationFile.toPath());
                else AtomicFiles.writeAtomicUtf8(appOrientationFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_ORIENTATION_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    /** Parses {@code pkg=mode} lines from {@code TX_SET_APP_ORIENTATION_MODE} replace-all payloads. */
    public static Map<String, Integer> parseAppOrientationPayload(String raw) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String pkg = line.substring(0, eq).trim();
            if (!PackagePolicy.isValidPackageName(pkg)) continue;
            try {
                int mode = BridgeProtocol.normalizeOrientationMode(Integer.parseInt(line.substring(eq + 1).trim()));
                if (mode != BridgeProtocol.ORIENTATION_IGNORE) out.put(pkg, mode);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    /** Parses {@code pkg=1} lines from {@code TX_SET_APP_RESOLUTION_LOCK} replace-all payloads. */
    public static java.util.Set<String> parseAppResolutionLockPayload(String raw) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\\r?\\n")) {
            int eq = line.indexOf('=');
            String pkg = (eq > 0 ? line.substring(0, eq) : line).trim();
            if (!PackagePolicy.isValidPackageName(pkg)) continue;
            if (eq <= 0 || !"0".equals(line.substring(eq + 1).trim())) out.add(pkg);
        }
        return out;
    }

    /**
     * Loads {@code pkg=W,H,DPI} per-app display overrides ({@code opaldesk_app_display.conf}). An empty
     * field means "follow the window/profile", so {@code pkg=,,480} only pins the density. Comment
     * lines ({@code #}) are the file's version header and are skipped, which also keeps an existing
     * (possibly empty of records) file distinguishable from a pre-override install.
     */
    void loadAppDisplayOverrides(Map<String, DaemonConfig.DisplayOverride> appDisplayOverrides) {
        if (appDisplayOverrideFile == null || !appDisplayOverrideFile.isFile()) return;
        synchronized (lock) {
            appDisplayOverrides.clear();
            for (Map.Entry<String, DaemonConfig.DisplayOverride> e
                    : parseAppDisplayOverridePayload(readConfText(appDisplayOverrideFile,
                            "OPALDESK_APP_DISPLAY_LOAD_WARN")).entrySet()) {
                appDisplayOverrides.put(e.getKey(), e.getValue());
            }
        }
    }

    void saveAppDisplayOverrides(Map<String, DaemonConfig.DisplayOverride> appDisplayOverrides) {
        if (appDisplayOverrideFile == null) return;
        synchronized (ioLock) {
            StringBuilder sb = new StringBuilder(APP_DISPLAY_CONF_HEADER);
            synchronized (lock) {
                for (Map.Entry<String, DaemonConfig.DisplayOverride> e : appDisplayOverrides.entrySet()) {
                    DaemonConfig.DisplayOverride override = e.getValue();
                    if (override == null || override.isEmpty()) continue;
                    if (!PackagePolicy.isValidPackageName(e.getKey())) continue;
                    sb.append(e.getKey()).append('=').append(override.formatSpec()).append('\n');
                }
            }
            try {
                // Always written (header included) even with zero records: the file's existence is what
                // marks the legacy appCustomDpis -> override migration as done.
                AtomicFiles.writeAtomicUtf8(appDisplayOverrideFile, sb.toString(), AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_APP_DISPLAY_SAVE_WARN: " + e.getMessage());
            }
        }
    }

    boolean appDisplayOverrideFileExists() {
        return appDisplayOverrideFile != null && appDisplayOverrideFile.isFile();
    }

    private static String readConfText(File file, String warnTag) {
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println(warnTag + ": " + e.getMessage());
            return "";
        }
    }

    /** Parses {@code pkg=W,H,DPI} lines from {@code TX_SET_APP_DISPLAY_OVERRIDE} replace-all payloads. */
    public static Map<String, DaemonConfig.DisplayOverride> parseAppDisplayOverridePayload(String raw) {
        Map<String, DaemonConfig.DisplayOverride> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int eq = trimmed.indexOf('=');
            if (eq <= 0) continue;
            String pkg = trimmed.substring(0, eq).trim();
            if (!PackagePolicy.isValidPackageName(pkg)) continue;
            DaemonConfig.DisplayOverride override = DaemonConfig.DisplayOverride.parse(trimmed.substring(eq + 1));
            if (override != null) out.put(pkg, override);
        }
        return out;
    }

    static String toAdvancedStateJson(
            int globalCustomDpi,
            Map<String, Integer> appCustomDpis,
            Map<String, SavedWindowBounds> appWindowBounds,
            Map<String, WindowSnapshot> windowSnapshots,
            int defaultWindowWidth,
            int defaultWindowHeight) {
        SimpleJson.ObjectBuilder dpisObj = new SimpleJson.ObjectBuilder();
        for (Map.Entry<String, Integer> e : appCustomDpis.entrySet()) {
            dpisObj.put(e.getKey(), e.getValue());
        }
        SimpleJson.ObjectBuilder boundsObj = new SimpleJson.ObjectBuilder();
        for (Map.Entry<String, SavedWindowBounds> e : appWindowBounds.entrySet()) {
            SavedWindowBounds b = e.getValue();
            String entryJson = new SimpleJson.ObjectBuilder()
                    .put("l", Math.round(b.leftRatio * 10000f))
                    .put("t", Math.round(b.topRatio * 10000f))
                    .put("r", Math.round(b.rightRatio * 10000f))
                    .put("b", Math.round(b.bottomRatio * 10000f))
                    .put("p", b.presentation)
                    .build();
            boundsObj.putRaw(e.getKey(), entryJson);
        }
        return new SimpleJson.ObjectBuilder()
                .put("globalCustomDpi", globalCustomDpi)
                .put("defaultWindowWidth", defaultWindowWidth)
                .put("defaultWindowHeight", defaultWindowHeight)
                .putRaw("appCustomDpis", dpisObj.build())
                .putRaw("appWindowBounds", boundsObj.build())
                .putRaw("windowSnapshots", windowSnapshotsJson(windowSnapshots))
                .build();
    }

    /**
     * The dump view of the unified per-App window snapshot: identity, every stored parameter, and
     * {@code updatedAtMs}, so the user can confirm on a real device that window parameters are being
     * written continuously ({@code TX_GET_ADVANCED_CONFIG_STATE}).
     */
    private static String windowSnapshotsJson(Map<String, WindowSnapshot> windowSnapshots) {
        SimpleJson.ArrayBuilder out = new SimpleJson.ArrayBuilder();
        if (windowSnapshots != null) {
            for (WindowSnapshot snapshot : windowSnapshots.values()) {
                if (snapshot == null) continue;
                out.addRaw(new SimpleJson.ObjectBuilder()
                            .put("key", snapshot.key())
                            .put("pkg", snapshot.pkg)
                            .put("userId", snapshot.userId)
                            .put("leftRatio", Math.round(snapshot.leftRatio * 10000f))
                            .put("topRatio", Math.round(snapshot.topRatio * 10000f))
                            .put("rightRatio", Math.round(snapshot.rightRatio * 10000f))
                            .put("bottomRatio", Math.round(snapshot.bottomRatio * 10000f))
                            .put("presentation", snapshot.presentation)
                            .put("scalePct", snapshot.scalePct)
                            .put("profileTier", snapshot.profileTier)
                            .put("orientationMode", snapshot.orientationMode)
                            .put("mouseScheme", snapshot.mouseScheme)
                            .put("displayWidth", snapshot.displayWidth)
                            .put("displayHeight", snapshot.displayHeight)
                            .put("displayDpi", snapshot.displayDpi)
                            .put("resolutionLocked", snapshot.resolutionLocked ? 1 : 0)
                            .put("updatedAtMs", snapshot.updatedAtMs)
                            .build());
            }
        }
        return out.build();
    }

    public static Map<String, Integer> parseAppDpisPayload(String raw) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String pkg = line.substring(0, eq).trim();
            try {
                int dpi = Integer.parseInt(line.substring(eq + 1).trim());
                if (dpi > 0) out.put(pkg, dpi);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static Map<String, SavedWindowBounds> parseAppBoundsPayload(String raw) {
        Map<String, SavedWindowBounds> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String pkg = line.substring(0, eq).trim();
            String[] parts = line.substring(eq + 1).trim().split(",");
            if (parts.length < 4) continue;
            try {
                float l = Float.parseFloat(parts[0].trim());
                float t = Float.parseFloat(parts[1].trim());
                float r = Float.parseFloat(parts[2].trim());
                float b = Float.parseFloat(parts[3].trim());
                String pres = parts.length >= 5 ? parts[4].trim() : BridgeProtocol.PRES_FLOATING;
                out.put(pkg, new SavedWindowBounds(l, t, r, b, pres));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }
}
