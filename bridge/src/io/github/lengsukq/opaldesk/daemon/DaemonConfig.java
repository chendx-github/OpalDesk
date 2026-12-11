package io.github.lengsukq.opaldesk.daemon;

import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.input.InputBindingRule;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.util.AtomicFiles;
import io.github.lengsukq.opaldesk.daemon.util.DaemonStorage;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * OEM-agnostic persistent daemon configuration ({@code /data/local/tmp/opaldesk<suffix>/config/opaldesk_v2.conf}
 * ({@link DaemonStorage#CONFIG}), {@code …/config/opaldesk_app_dpis.conf},
 * {@code …/config/opaldesk_app_bounds.conf}, {@code …/config/opaldesk_app_res_lock.conf},
 * {@code …/config/opaldesk_app_orientation.conf}, {@code …/config/opaldesk_app_display.conf}, and
 * {@code …/config/opaldesk_window_snapshots.conf}, which is the durable union of all the per-App
 * parameter maps) and package safety policy.
 *
 * <p>Contains zero vendor-specific (MIUI/HyperOS/ColorOS/OneUI) package hardcodes.
 */
public final class DaemonConfig {
    public static final String DEFAULT_CONF_PATH = DaemonStorage.CONFIG + "/opaldesk_v2.conf";
    public static final String DEFAULT_LAUNCH_COUNTS_PATH = DaemonStorage.CONFIG + "/opaldesk_app_counts.conf";
    public static final String DEFAULT_APP_DPIS_PATH = DaemonStorage.CONFIG + "/opaldesk_app_dpis.conf";
    public static final String DEFAULT_APP_BOUNDS_PATH = DaemonStorage.CONFIG + "/opaldesk_app_bounds.conf";
    public static final String DEFAULT_APP_RES_LOCK_PATH = DaemonStorage.CONFIG + "/opaldesk_app_res_lock.conf";
    public static final String DEFAULT_APP_ORIENTATION_PATH = DaemonStorage.CONFIG + "/opaldesk_app_orientation.conf";
    public static final String DEFAULT_APP_DISPLAY_PATH = DaemonStorage.CONFIG + "/opaldesk_app_display.conf";
    /**
     * The unified per-App window snapshot: one durable record per App instance with every window
     * parameter. Written automatically (baseline when a window first appears, then on every settled
     * change), so no manual "save layout" step is needed. See {@link WindowSnapshot}.
     */
    public static final String DEFAULT_WINDOW_SNAPSHOT_PATH = DaemonStorage.CONFIG + "/opaldesk_window_snapshots.conf";
    public static final String DEFAULT_IME_CONF_PATH = DaemonStorage.CONFIG + "/opaldesk_ime.conf";
    public static final String DEFAULT_IME_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_ime_backup.conf";
    public static final String DEFAULT_COMPAT_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_compat_backup.conf";
    public static final String DEFAULT_AUDIO_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_audio_backup.conf";
    public static final String DEFAULT_EXT_DISPLAY_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_ext_display_backup.conf";
    public static final String DEFAULT_EXT_IME_POLICY_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_ext_ime_policy_backup.conf";
    public static final String DEFAULT_BLACKOUT_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_blackout_backup.conf";
    public static final String DEFAULT_ROOT_ENHANCE_BACKUP_PATH = DaemonStorage.BACKUP + "/opaldesk_root_enhance_backup.conf";
    public static final String DEFAULT_INPUT_BINDINGS_PATH = DaemonStorage.CONFIG + "/opaldesk_input_bindings.json";
    public static final int DEFAULT_ROOTLESS_MAX_VD = 6;
    public static final int DEFAULT_ROOT_ENHANCED_MAX_VD = 10;
    public static final int MIN_MAX_VD = 2;
    public static final int HARD_MAX_VD = 12;

    /**
     * Per-app display override: one record carrying the two independent dimensions a user can pin for
     * an app. {@code width}/{@code height} are the VirtualDisplay pixels the user typed and only apply
     * while that app's "lock resolution" switch is on; {@code dpi} is the VirtualDisplay density and is
     * honoured regardless of the switch. Any of them is absent ({@code 0}) = follow the window/profile,
     * and they never move each other: setting a density never rewrites the pixels and vice versa.
     */
    public static final class DisplayOverride {
        public final int width;
        public final int height;
        public final int dpi;

        public DisplayOverride(int width, int height, int dpi) {
            boolean hasPixels = width > 0 && height > 0;
            this.width = hasPixels ? Math.min(width, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX) : 0;
            this.height = hasPixels ? Math.min(height, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX) : 0;
            this.dpi = (dpi >= DisplayGeometryUtil.MIN_DPI && dpi <= DisplayGeometryUtil.MAX_DPI) ? dpi : 0;
        }

        public boolean hasPixels() {
            return width > 0 && height > 0;
        }

        public boolean hasDpi() {
            return dpi > 0;
        }

        public boolean isEmpty() {
            return !hasPixels() && !hasDpi();
        }

        /** {@code W,H,DPI} conf/IPC value; an absent dimension is an empty field ({@code ,,480}). */
        public String formatSpec() {
            return (hasPixels() ? String.valueOf(width) : "") + ','
                    + (hasPixels() ? String.valueOf(height) : "") + ','
                    + (hasDpi() ? String.valueOf(dpi) : "");
        }

        /** Parses {@link #formatSpec()}; returns {@code null} for an empty or malformed record. */
        public static DisplayOverride parse(String raw) {
            if (raw == null) return null;
            String[] parts = raw.trim().split(",", -1);
            if (parts.length != 3) return null;
            DisplayOverride parsed = new DisplayOverride(
                    parseIntOrZero(parts[0]), parseIntOrZero(parts[1]), parseIntOrZero(parts[2]));
            return parsed.isEmpty() ? null : parsed;
        }

        private static int parseIntOrZero(String raw) {
            if (raw == null || raw.trim().isEmpty()) return 0;
            try {
                return Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof DisplayOverride)) return false;
            DisplayOverride other = (DisplayOverride) o;
            return width == other.width && height == other.height && dpi == other.dpi;
        }

        @Override
        public int hashCode() {
            return (width * 31 + height) * 31 + dpi;
        }
    }

    /**
     * Which of the four inputs of the {@code per-App override > 全局默认 > 锁定预设 > 窗口推导} chain
     * produced a window's applied VirtualDisplay pixels (see {@link #describeWindowSpecSource}).
     *
     * <ul>
     *   <li>{@code app} - the user pinned pixels for this package (only while locked).</li>
     *   <li>{@code default} - the global default resolution for new windows.</li>
     *   <li>{@code lock} - locked, but to the window preset rather than to user pixels.</li>
     *   <li>{@code profile} - follows the live window. The wire value is historical: it is what the
     *       client already parses for "derived from the window", so it keeps its spelling.</li>
     * </ul>
     */
    public static final String VD_SPEC_SRC_APP = "app";
    public static final String VD_SPEC_SRC_DEFAULT = "default";
    public static final String VD_SPEC_SRC_LOCK = "lock";
    public static final String VD_SPEC_SRC_PROFILE = "profile";

    /** Normalized last-closed window geometry for a package (adapts across display resolutions). */
    public static final class SavedWindowBounds {
        public final float leftRatio;
        public final float topRatio;
        public final float rightRatio;
        public final float bottomRatio;
        public final String presentation;

        public SavedWindowBounds(
                float leftRatio,
                float topRatio,
                float rightRatio,
                float bottomRatio,
                String presentation) {
            this.leftRatio = clampRatio(leftRatio, -0.5f, 0.95f);
            this.topRatio = clampRatio(topRatio, 0.0f, 0.95f);
            this.rightRatio = clampRatio(rightRatio, this.leftRatio + 0.10f, 1.5f);
            this.bottomRatio = clampRatio(bottomRatio, this.topRatio + 0.10f, 1.2f);
            this.presentation = (presentation != null && !presentation.isEmpty())
                    ? presentation : BridgeProtocol.PRES_FLOATING;
        }

        private static float clampRatio(float v, float lo, float hi) {
            if (!Float.isFinite(v)) return lo;
            return Math.max(lo, Math.min(hi, v));
        }

        public IntRect toCanvasRect(int canvasW, int canvasH, int canvasDpi) {
            return toCanvasRect(canvasW, canvasH, canvasDpi, DisplayGeometryUtil.TOP_BAR_HEIGHT_DP);
        }

        public IntRect toCanvasRect(int canvasW, int canvasH, int canvasDpi, int topBarInsetDp) {
            int w = Math.max(360, canvasW);
            int h = Math.max(360, canvasH);
            int l = Math.round(leftRatio * w);
            int t = Math.round(topRatio * h);
            int r = Math.round(rightRatio * w);
            int b = Math.round(bottomRatio * h);
            return WindowSnapGeometry.clampWindowFrame(new IntRect(l, t, r, b), w, h, canvasDpi, topBarInsetDp);
        }

        public static SavedWindowBounds fromCanvasRect(
                IntRect frame, int canvasW, int canvasH, String presentation) {
            if (frame == null || frame.isEmpty() || canvasW <= 0 || canvasH <= 0) return null;
            return new SavedWindowBounds(
                    frame.left / (float) canvasW,
                    frame.top / (float) canvasH,
                    frame.right / (float) canvasW,
                    frame.bottom / (float) canvasH,
                    presentation);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SavedWindowBounds)) return false;
            SavedWindowBounds other = (SavedWindowBounds) o;
            return Float.compare(leftRatio, other.leftRatio) == 0
                    && Float.compare(topRatio, other.topRatio) == 0
                    && Float.compare(rightRatio, other.rightRatio) == 0
                    && Float.compare(bottomRatio, other.bottomRatio) == 0
                    && presentation.equals(other.presentation);
        }

        @Override
        public int hashCode() {
            return presentation.hashCode() + 31 * (Float.floatToIntBits(leftRatio) * 31
                    + Float.floatToIntBits(topRatio) * 31 + Float.floatToIntBits(rightRatio) * 31
                    + Float.floatToIntBits(bottomRatio));
        }
    }

    /**
     * Leading-edge + trailing throttle for the per-app geometry file, kept free of clocks and IO so the
     * JVM tests can drive it with plain timestamps instead of sleeping.
     *
     * <p>A drag or a snap burst can change the frame many times per second, and rewriting the whole
     * {@code opaldesk_app_bounds.conf} on every change was wasted work. A change that arrives after a
     * quiet period is written at once (a window close or an isolated drag end must survive a crash),
     * while changes that arrive within {@link #GEOMETRY_WRITE_MIN_INTERVAL_MS} of the last write are
     * coalesced into one trailing write {@link #GEOMETRY_WRITE_DEBOUNCE_MS} after the last of them.
     */
    static final class GeometryPersistGate {
        private boolean dirty;
        private boolean writtenOnce;
        private long lastChangeMs;
        private long lastWriteMs;

        /**
         * Records a change. Returns {@code 0} when it should be written right away - the leading edge,
         * where the geometry settled and the previous write is old enough - otherwise the delay to wait
         * for, because the change is part of a burst that is being coalesced.
         */
        long markChanged(long nowMs) {
            dirty = true;
            lastChangeMs = nowMs;
            if (!writtenOnce || nowMs - lastWriteMs >= GEOMETRY_WRITE_MIN_INTERVAL_MS) return 0L;
            return delayUntilWriteMs(nowMs);
        }

        /** Milliseconds until a write is due; a negative value means "nothing pending". */
        long delayUntilWriteMs(long nowMs) {
            if (!dirty) return -1L;
            long due = lastChangeMs + GEOMETRY_WRITE_DEBOUNCE_MS;
            if (writtenOnce) due = Math.max(due, lastWriteMs + GEOMETRY_WRITE_MIN_INTERVAL_MS);
            return Math.max(0L, due - nowMs);
        }

        boolean isDirty() {
            return dirty;
        }

        void markWritten(long nowMs) {
            dirty = false;
            writtenOnce = true;
            lastWriteMs = nowMs;
        }
    }

    public boolean isPseudoBlackoutPreferred() {
        synchronized (lock) { return pseudoBlackoutPreferred; }
    }

    public void setPseudoBlackoutPreferred(boolean preferred) {
        synchronized (lock) { pseudoBlackoutPreferred = preferred; }
        saveMainConf();
    }

    public int getCastAudioBitrate() {
        synchronized (lock) { return castAudioBitrate; }
    }

    public void setCastAudioBitrate(int bitrate) {
        synchronized (lock) {
            castAudioBitrate = io.github.lengsukq.opaldesk.daemon.audio.AudioStreamCapturer.normalizeBitrate(bitrate);
        }
        saveMainConf();
    }

    public int resolveEffectiveWindowScalePct(String pkg) {
        synchronized (lock) {
            Integer perApp = appCustomDpis.get(pkg);
            return perApp != null && io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(perApp)
                    ? io.github.lengsukq.opaldesk.input.DisplayTuningBounds.decodeAppScalePercent(perApp)
                    : windowDpiScalePct;
        }
    }

    /** Universal AOSP package validation & system task protection rules. */
    public static final class PackagePolicy {
        private static final Pattern PKG_PATTERN = Pattern.compile("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$");
        private static final Pattern CLS_PATTERN = Pattern.compile("^[a-zA-Z0-9_$]+(\\.[a-zA-Z0-9_$]+)+$");
        private static final Pattern IME_ID_PATTERN = Pattern.compile(
                "^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+/(\\.?[a-zA-Z0-9_$]+(\\.[a-zA-Z0-9_$]+)*)$");

        private static final Set<String> CORE_BLOCKED_PKGS = Set.of(
                "android",
                BridgeBuildConfig.HELPER_PACKAGE,
                "com.android.systemui",
                "com.android.phone",
                "com.android.server.telecom"
        );

        /**
         * Standard AOSP system utility packages that do not play background media and should not be
         * killed via {@code am force-stop} on window close (avoids disrupting system services or
         * unrelated host Display 0 tasks).
         */
        private static final Set<String> NO_FORCE_STOP_ON_CLOSE_PKGS = Set.of(
                "com.android.settings"
        );

        private PackagePolicy() {}

        public static boolean isValidPackageName(String pkg) {
            return pkg != null && pkg.length() >= 3 && pkg.length() <= 160 && PKG_PATTERN.matcher(pkg).matches();
        }

        public static boolean isValidClassName(String cls) {
            return cls != null && cls.length() >= 3 && cls.length() <= 220 && CLS_PATTERN.matcher(cls).matches();
        }

        public static boolean isValidImeId(String imeId) {
            return imeId != null && imeId.length() >= 5 && imeId.length() <= 240 && IME_ID_PATTERN.matcher(imeId).matches();
        }

        public static boolean isBlockedWindowPkg(String pkg) {
            if (!isValidPackageName(pkg) || CORE_BLOCKED_PKGS.contains(pkg)) return true;
            return pkg.contains("permissioncontroller")
                    || pkg.contains("packageinstaller")
                    || pkg.contains("keyguard");
        }

        public static boolean shouldSkipForceStopOnClose(String pkg) {
            return pkg != null && NO_FORCE_STOP_ON_CLOSE_PKGS.contains(pkg);
        }
    }

    /**
     * Quiet period after the last geometry change before {@code opaldesk_app_bounds.conf} is rewritten.
     */
    static final long GEOMETRY_WRITE_DEBOUNCE_MS = 800L;
    /** Minimum spacing between two writes of the same file (a drag never costs more than one write). */
    static final long GEOMETRY_WRITE_MIN_INTERVAL_MS = 3000L;

    private final Object lock = new Object();
    private final Object ioLock = new Object();
    private final File confFile;
    private final File imeBackupFile;
    private final File compatBackupFile;
    private final File audioBackupFile;
    private final File extDisplayBackupFile;
    private final File extImePolicyBackupFile;
    private final File blackoutBackupFile;
    private final File rootEnhanceBackupFile;
    private final WindowProfileStore profileStore;
    private final Map<String, Integer> appLaunchCounts = new HashMap<>();
    private final Map<String, Integer> appCustomDpis = new LinkedHashMap<>();
    private final Map<String, SavedWindowBounds> appWindowBounds = new LinkedHashMap<>();
    /** Debounce state of the {@code appWindowBounds} map; the map itself is always up to date. */
    private final GeometryPersistGate windowBoundsGate = new GeometryPersistGate();
    /** Last geometry-restore outcome logged per package, so a reopen loop cannot spam the log. */
    private final Map<String, String> lastGeometryRestoreSignature = new LinkedHashMap<>();
    private java.util.concurrent.ScheduledExecutorService windowBoundsFlusher;
    private java.util.concurrent.ScheduledFuture<?> pendingWindowBoundsWrite;
    /** Packages whose VirtualDisplay pixels/dpi stay pinned to the window preset while the window resizes. */
    private final java.util.Set<String> appResolutionLocks = new java.util.LinkedHashSet<>();
    /** Per-app user-pinned pixels ({@code w}/{@code h}) and/or density ({@code dpi}); see {@link DisplayOverride}. */
    private final Map<String, DisplayOverride> appDisplayOverrides = new LinkedHashMap<>();
    /** Per-app orientation semantics: {@link BridgeProtocol#ORIENTATION_IGNORE} keeps legacy behavior. */
    private final Map<String, Integer> appOrientationModes = new LinkedHashMap<>();
    /**
     * The unified per-App window snapshots, keyed by {@code pkg} (or {@code pkg@userId} for a clone).
     * The per-field maps above stay the single authority; this map is their durable union projection and
     * is what {@code opaldesk_window_snapshots.conf} and the advanced-state dump report.
     */
    private final Map<String, WindowSnapshot> windowSnapshots = new LinkedHashMap<>();
    /** Written-file counter and last reason, so a test and the daemon log can prove the write happened. */
    private int windowSnapshotWriteCount;
    private String lastWindowStateWriteReason = "";
    /** Reason of the change that armed the pending coalesced write (goes into the write log line). */
    private String pendingWindowStateReason = "change";
    private long lastWindowSnapshotWriteMs;

    public volatile boolean shuttingDown = false;
    private int canvasWidth = 1920;
    private int canvasHeight = 1200;
    private int canvasDpi = 240;
    // Ephemeral negotiated desktop geometry, owned by the exclusive Moonlight lease.
    private long gameStreamCanvasLease;
    private int gameStreamCanvasWidth, gameStreamCanvasHeight, gameStreamCanvasDpi;
    private int dockReservedBottomDp = DisplayGeometryUtil.DOCK_RESERVED_BOTTOM_DP;
    private int dockReservedLeftDp;
    private int dockReservedRightDp;
    private int topBarReservedDp = DisplayGeometryUtil.TOP_BAR_HEIGHT_DP;
    private int maxActiveDisplays = DEFAULT_ROOTLESS_MAX_VD;
    private int resourceMode = 0;
    private int inputBackendMode = BridgeProtocol.INPUT_BACKEND_AUTO;
    private int targetFps = 0; // 0 = auto match display refresh rate
    private int windowDpiScalePct = 100; // 85=compact, 100=standard/auto, 115=large
    private int windowSupersampleMode = DisplayGeometryUtil.WINDOW_SUPERSAMPLE_COMPAT;
    private int defaultWindowPreset = WindowSnapGeometry.PRESET_PORTRAIT;
    private boolean followAppOrientation = true;
    private boolean mouseTouchCompatibility = false;
    private int globalCustomDpi = 0; // 0 = auto (use profile + scalePct), 120..560 = fixed global DPI
    // Default VirtualDisplay pixels of a new window; 0 = follow the profile tier (the legacy behavior).
    private int defaultWindowWidth = 0;
    private int defaultWindowHeight = 0;
    private int mouseTargetMode = BridgeProtocol.MOUSE_TARGET_EXTERNAL;
    private boolean rootEnhanced = false;
    private boolean secureCaptureEnabled = false;
    private boolean remoteMicEnabled = false;
    private boolean remoteCameraEnabled = false;
    private int audioRouteMode = BridgeProtocol.AUDIO_ROUTE_SPLIT_BY_APP;
    private int castAudioBitrate = 256_000;
    private boolean pseudoBlackoutPreferred;
    private boolean forcePhoneSpeaker = false;
    private boolean preferLocalAudio = false;
    private int dexImeDisplayMode = BridgeProtocol.DEX_IME_DISPLAY_AUTO;
    private String dexLockedImeId = "";
    private boolean muteHostImeOnCast = false;
    private int showImeWithHardKeyboard = BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
    private boolean autoBridgeImeOnCast = true;
    private String inputBindingsJson = InputBindingRule.toJsonList(InputBindingRule.defaultRules());

    public DaemonConfig() {
        this(new File(DEFAULT_CONF_PATH));
    }

    public DaemonConfig(File confFile) {
        this.confFile = (confFile != null) ? confFile : new File(DEFAULT_CONF_PATH);
        File resolvedCountsFile = deriveSiblingFile(this.confFile, "opaldesk_app_counts.conf", DEFAULT_LAUNCH_COUNTS_PATH);
        File appDpisFile = deriveSiblingFile(this.confFile, "opaldesk_app_dpis.conf", DEFAULT_APP_DPIS_PATH);
        File appBoundsFile = deriveSiblingFile(this.confFile, "opaldesk_app_bounds.conf", DEFAULT_APP_BOUNDS_PATH);
        File appResLockFile = deriveSiblingFile(this.confFile, "opaldesk_app_res_lock.conf", DEFAULT_APP_RES_LOCK_PATH);
        File appOrientationFile = deriveSiblingFile(
                this.confFile, "opaldesk_app_orientation.conf", DEFAULT_APP_ORIENTATION_PATH);
        File appDisplayFile = deriveSiblingFile(
                this.confFile, "opaldesk_app_display.conf", DEFAULT_APP_DISPLAY_PATH);
        File windowSnapshotFile = deriveSiblingFile(
                this.confFile, "opaldesk_window_snapshots.conf", DEFAULT_WINDOW_SNAPSHOT_PATH);
        File imeConfFile = deriveSiblingFile(this.confFile, "opaldesk_ime.conf", DEFAULT_IME_CONF_PATH);
        File inputBindingsFile = deriveSiblingFile(
                this.confFile, "opaldesk_input_bindings.json", DEFAULT_INPUT_BINDINGS_PATH);
        this.imeBackupFile = deriveSiblingFile(this.confFile, "opaldesk_ime_backup.conf", DEFAULT_IME_BACKUP_PATH);
        this.compatBackupFile = deriveSiblingFile(this.confFile, "opaldesk_compat_backup.conf", DEFAULT_COMPAT_BACKUP_PATH);
        this.audioBackupFile = deriveSiblingFile(this.confFile, "opaldesk_audio_backup.conf", DEFAULT_AUDIO_BACKUP_PATH);
        this.extDisplayBackupFile = deriveSiblingFile(
                this.confFile, "opaldesk_ext_display_backup.conf", DEFAULT_EXT_DISPLAY_BACKUP_PATH);
        this.extImePolicyBackupFile = deriveSiblingFile(
                this.confFile, "opaldesk_ext_ime_policy_backup.conf", DEFAULT_EXT_IME_POLICY_BACKUP_PATH);
        this.blackoutBackupFile = deriveSiblingFile(
                this.confFile, "opaldesk_blackout_backup.conf", DEFAULT_BLACKOUT_BACKUP_PATH);
        this.rootEnhanceBackupFile = deriveSiblingFile(
                this.confFile, "opaldesk_root_enhance_backup.conf", DEFAULT_ROOT_ENHANCE_BACKUP_PATH);
        this.profileStore = new WindowProfileStore(
                lock, ioLock, resolvedCountsFile,
                appDpisFile, appBoundsFile, imeConfFile, inputBindingsFile, appResLockFile, appOrientationFile,
                appDisplayFile, windowSnapshotFile);
    }

    private static File deriveSiblingFile(File confFile, String fileName, String defaultPath) {
        if (confFile != null && confFile.getParentFile() != null) {
            if (DEFAULT_CONF_PATH.equals(confFile.getAbsolutePath())) return new File(defaultPath);
            return new File(confFile.getParentFile(), fileName);
        }
        return new File(defaultPath);
    }

    public void loadAll() {
        loadMainConf();
        profileStore.loadAppLaunchCounts(appLaunchCounts);
        profileStore.loadAppCustomDpis(appCustomDpis);
        profileStore.loadAppWindowBounds(appWindowBounds);
        profileStore.loadAppResolutionLocks(appResolutionLocks);
        profileStore.loadAppOrientationModes(appOrientationModes);
        profileStore.loadAppDisplayOverrides(appDisplayOverrides);
        migrateLegacyAppCustomDpisIntoOverrides();
        loadWindowSnapshots();
        WindowProfileStore.ImeConfSnapshot imeSnap = profileStore.loadImeConf();
        if (imeSnap != null) {
            synchronized (lock) {
                dexImeDisplayMode = imeSnap.displayMode;
                dexLockedImeId = imeSnap.lockedImeId;
                muteHostImeOnCast = imeSnap.muteHostOnCast;
                showImeWithHardKeyboard = imeSnap.showWithHardKbd;
                autoBridgeImeOnCast = imeSnap.autoBridgeImeOnCast;
            }
        }
        String loadedBindings = profileStore.loadInputBindingsJson();
        if (loadedBindings != null && !loadedBindings.isEmpty()) {
            try {
                List<InputBindingRule> parsed = InputBindingRule.fromJsonList(loadedBindings);
                synchronized (lock) {
                    inputBindingsJson = InputBindingRule.toJsonList(parsed);
                }
            } catch (RuntimeException e) {
                System.err.println("OPALDESK_INPUT_BINDINGS_PARSE_WARN: " + e.getMessage());
            }
        }
    }

    public String getInputBindingsJson() {
        synchronized (lock) { return inputBindingsJson; }
    }

    public String setInputBindingsJson(String rawJson) {
        String normalized;
        if (rawJson == null || rawJson.trim().isEmpty()) {
            normalized = InputBindingRule.toJsonList(InputBindingRule.defaultRules());
        } else {
            List<InputBindingRule> parsed = InputBindingRule.fromJsonList(rawJson);
            normalized = InputBindingRule.toJsonList(parsed);
        }
        synchronized (lock) {
            this.inputBindingsJson = normalized;
        }
        profileStore.saveInputBindingsJson(normalized);
        return normalized;
    }

    public File getImeBackupFile() {
        return imeBackupFile;
    }

    public File getCompatBackupFile() {
        return compatBackupFile;
    }

    public File getAudioBackupFile() {
        return audioBackupFile;
    }

    public File getExtDisplayBackupFile() {
        return extDisplayBackupFile;
    }

    public File getExtImePolicyBackupFile() {
        return extImePolicyBackupFile;
    }

    public File getBlackoutBackupFile() {
        return blackoutBackupFile;
    }

    public File getRootEnhanceBackupFile() {
        return rootEnhanceBackupFile;
    }

    public int getDexImeDisplayMode() {
        synchronized (lock) { return dexImeDisplayMode; }
    }

    public String getDexLockedImeId() {
        synchronized (lock) { return dexLockedImeId; }
    }

    public boolean isMuteHostImeOnCast() {
        synchronized (lock) { return muteHostImeOnCast; }
    }

    public int getShowImeWithHardKeyboard() {
        synchronized (lock) { return showImeWithHardKeyboard; }
    }

    public boolean isAutoBridgeImeOnCast() {
        synchronized (lock) { return autoBridgeImeOnCast; }
    }

    public void updateDexImeConfig(
            int displayMode,
            String lockedImeId,
            boolean muteHostOnCast,
            int showWithHardKbd) {
        updateDexImeConfig(displayMode, lockedImeId, muteHostOnCast, showWithHardKbd, isAutoBridgeImeOnCast());
    }

    public void updateDexImeConfig(
            int displayMode,
            String lockedImeId,
            boolean muteHostOnCast,
            int showWithHardKbd,
            boolean autoBridgeOnCast) {
        int clampedMode = (displayMode >= BridgeProtocol.DEX_IME_DISPLAY_AUTO
                && displayMode <= BridgeProtocol.DEX_IME_DISPLAY_FALLBACK_HOST)
                ? displayMode
                : BridgeProtocol.DEX_IME_DISPLAY_AUTO;
        String cleanIme = (lockedImeId != null) ? lockedImeId.trim() : "";
        if (!cleanIme.isEmpty() && !PackagePolicy.isValidImeId(cleanIme)) {
            cleanIme = "";
        }
        int clampedHardKbd = (showWithHardKbd == BridgeProtocol.HARD_KBD_SOFT_IME_HIDE
                || showWithHardKbd == BridgeProtocol.HARD_KBD_SOFT_IME_SHOW)
                ? showWithHardKbd
                : BridgeProtocol.HARD_KBD_SOFT_IME_SYSTEM;
        WindowProfileStore.ImeConfSnapshot snap;
        synchronized (lock) {
            this.dexImeDisplayMode = clampedMode;
            this.dexLockedImeId = cleanIme;
            this.muteHostImeOnCast = muteHostOnCast;
            this.showImeWithHardKeyboard = clampedHardKbd;
            this.autoBridgeImeOnCast = autoBridgeOnCast;
            snap = new WindowProfileStore.ImeConfSnapshot(
                    dexImeDisplayMode, dexLockedImeId, muteHostImeOnCast, showImeWithHardKeyboard, autoBridgeImeOnCast);
        }
        profileStore.saveImeConf(snap);
    }

    public int getCanvasWidth() {
        synchronized (lock) { return gameStreamCanvasLease != 0 ? gameStreamCanvasWidth : canvasWidth; }
    }

    public int getCanvasHeight() {
        synchronized (lock) { return gameStreamCanvasLease != 0 ? gameStreamCanvasHeight : canvasHeight; }
    }

    public int getCanvasDpi() {
        synchronized (lock) { return gameStreamCanvasLease != 0 ? gameStreamCanvasDpi : canvasDpi; }
    }

    public boolean beginGameStreamCanvas(long lease, int width, int height, int dpi) {
        synchronized (lock) {
            if (lease <= 0 || gameStreamCanvasLease != 0 || width < 320 || height < 240
                    || width > 4096 || height > 4096 || (width & 1) != 0 || (height & 1) != 0) return false;
            gameStreamCanvasWidth = width;
            gameStreamCanvasHeight = height;
            gameStreamCanvasDpi = DisplayGeometryUtil.clampDpi(dpi);
            gameStreamCanvasLease = lease;
            return true;
        }
    }

    public void endGameStreamCanvas(long lease) {
        synchronized (lock) {
            if (lease != 0 && gameStreamCanvasLease == lease) gameStreamCanvasLease = 0;
        }
    }

    public int getDockReservedBottomDp() {
        synchronized (lock) { return dockReservedBottomDp; }
    }
    public int getDockReservedLeftDp() {
        synchronized (lock) { return dockReservedLeftDp; }
    }
    public int getDockReservedRightDp() {
        synchronized (lock) { return dockReservedRightDp; }
    }

    public int getTopBarReservedDp() {
        synchronized (lock) { return topBarReservedDp; }
    }

    public int getMaxActiveDisplays() {
        synchronized (lock) { return maxActiveDisplays; }
    }

    public int getResourceMode() { synchronized (lock) { return resourceMode; } }

    public void setResourceMode(int mode) {
        if (mode < 0 || mode > 2) return;
        synchronized (lock) { resourceMode = mode; }
        saveMainConf();
    }

    public int getInputBackendMode() {
        synchronized (lock) { return inputBackendMode; }
    }

    public int getTargetFps() {
        synchronized (lock) { return targetFps; }
    }

    public int getWindowDpiScalePct() {
        synchronized (lock) { return windowDpiScalePct; }
    }

    public int getWindowSupersampleMode() {
        synchronized (lock) { return windowSupersampleMode; }
    }

    public int getDefaultWindowPreset() {
        synchronized (lock) { return defaultWindowPreset; }
    }

    public boolean isFollowAppOrientation() {
        synchronized (lock) { return followAppOrientation; }
    }

    public boolean isMouseTouchCompatibility() {
        synchronized (lock) { return mouseTouchCompatibility; }
    }

    public int getGlobalCustomDpi() {
        synchronized (lock) { return globalCustomDpi; }
    }

    /**
     * Default VirtualDisplay pixels of a newly opened window, or {@code 0}/{@code 0} when new windows
     * follow the profile tier. This is the second tier of
     * {@code per-App 覆盖 > 全局默认 > profile 档位推导} (see {@link #resolveEffectiveCustomDpi} for the
     * density half of the same chain).
     */
    public int getDefaultWindowWidth() {
        synchronized (lock) { return defaultWindowWidth; }
    }

    public int getDefaultWindowHeight() {
        synchronized (lock) { return defaultWindowHeight; }
    }

    /** {@code true} when a user-set default resolution should drive new windows' buffers. */
    public boolean hasDefaultWindowPixels() {
        synchronized (lock) { return defaultWindowWidth > 0 && defaultWindowHeight > 0; }
    }

    /**
     * Sets the default resolution of new windows; {@code (0, 0)} (or an invalid pair) means "follow the
     * profile tier", which is the zero-change default. Windows that are already open are not re-spec'd:
     * a default only decides what a window opens with, so a settings change never rescales a live window
     * under the user's hands.
     */
    public boolean setDefaultWindowSpec(int width, int height) {
        int[] pixels = normalizeDefaultWindowPixels(width, height);
        int nextW = pixels[0];
        int nextH = pixels[1];
        boolean changed;
        synchronized (lock) {
            changed = nextW != defaultWindowWidth || nextH != defaultWindowHeight;
            defaultWindowWidth = nextW;
            defaultWindowHeight = nextH;
        }
        if (changed) saveMainConf();
        return changed;
    }

    /**
     * Canonical clamp of the user's default window pixels: {@code {0, 0}} when either half is unset (the
     * window then follows {@link #getDefaultWindowPreset()}), otherwise both edges aligned inside
     * {@code [MIN_WINDOW_EDGE_PX, MAX_WINDOW_EDGE_PX]}. Shared by the conf loader and the setter so the
     * two can never disagree about what a stored {@code w,h} means.
     */
    private static int[] normalizeDefaultWindowPixels(int width, int height) {
        if (width <= 0 || height <= 0) return new int[]{0, 0};
        return new int[]{
                DisplayGeometryUtil.alignEven(
                        width, DisplayGeometryUtil.MIN_WINDOW_EDGE_PX, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX),
                DisplayGeometryUtil.alignEven(
                        height, DisplayGeometryUtil.MIN_WINDOW_EDGE_PX, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX)};
    }

    public void setGlobalCustomDpi(int dpi) {
        synchronized (lock) {
            if (dpi <= 0) {
                this.globalCustomDpi = 0;
            } else {
                this.globalCustomDpi = DisplayGeometryUtil.clampDpi(dpi);
            }
        }
        saveMainConf();
    }

    /** The per-app pinned density, or {@code 0} when it follows the profile/global density. */
    public int getAppCustomDpi(String pkg) {
        DisplayOverride override = getAppDisplayOverride(pkg);
        return (override != null && override.hasDpi()) ? override.dpi : 0;
    }

    /**
     * Resolves the effective custom DPI override for {@code pkg}: the per-app display override's
     * {@code dpi} takes precedence over the global default DPI; returns {@code 0} for Auto mode.
     *
     * <p>This is the density half of the single {@code per-App 覆盖 > 全局默认 > profile 档位推导} chain
     * (the pixels half lives in {@code CompositorLayoutManager#computeWindowSpecLocked}).
     *
     * <p>An explicit per-app density is deliberately independent of the window's pixels: it is
     * returned unchanged no matter how the window is dragged, maximized or made fullscreen (#7).
     */
    public int resolveEffectiveCustomDpi(String pkg) {
        synchronized (lock) {
            if (PackagePolicy.isValidPackageName(pkg)) {
                DisplayOverride override = appDisplayOverrides.get(pkg);
                if (override != null && override.hasDpi()) return override.dpi;
            }
            return (globalCustomDpi >= DisplayGeometryUtil.MIN_DPI && globalCustomDpi <= DisplayGeometryUtil.MAX_DPI)
                    ? globalCustomDpi : 0;
        }
    }

    /**
     * Applies the per-app display preference carried on {@code TX_SET_APP_CUSTOM_DPI}: a scale
     * percentage ({@code 1000 + percent}) stays in {@link #appCustomDpis}, an absolute density becomes
     * the display override's {@code dpi} (never both), and {@code 0} clears the density override while
     * keeping any pinned pixels. Absolute densities therefore have exactly one source of truth. The
     * upper bound is {@link DisplayGeometryUtil#MAX_DPI}: raising it would mean changing the shared
     * display math ({@code DisplayGeometryUtil} + {@code DisplayTuningBounds}) and re-checking the
     * supersample assertions at the same time.
     */
    public void setAppCustomDpi(String pkg, int dpi) {
        if (!PackagePolicy.isValidPackageName(pkg)) return;
        int normalized = io.github.lengsukq.opaldesk.input.DisplayTuningBounds.normalizeAppDisplayPreference(dpi);
        if (io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(normalized)) {
            synchronized (lock) {
                if (appCustomDpis.size() < 512 || appCustomDpis.containsKey(pkg)) appCustomDpis.put(pkg, normalized);
            }
            profileStore.saveAppCustomDpis(appCustomDpis);
            refreshWindowSnapshot(pkg, "scale");
            return;
        }
        DisplayOverride current = getAppDisplayOverride(pkg);
        setAppDisplayOverride(pkg,
                current != null ? current.width : 0,
                current != null ? current.height : 0,
                normalized);
        boolean legacyCleared;
        synchronized (lock) {
            legacyCleared = appCustomDpis.remove(pkg) != null;
        }
        if (legacyCleared) {
            profileStore.saveAppCustomDpis(appCustomDpis);
            refreshWindowSnapshot(pkg, "scale");
        }
    }

    /**
     * Helper full-sync of the per-app display preferences. Scale percentages land in
     * {@link #appCustomDpis}; legacy absolute densities (pre-override builds still send them here) are
     * folded into the display override record so the resolver keeps honouring them with one source.
     */
    public void replaceAllAppCustomDpis(Map<String, Integer> nextMap) {
        Map<String, Integer> legacyDensities = new LinkedHashMap<>();
        synchronized (lock) {
            appCustomDpis.clear();
            if (nextMap != null) {
                for (Map.Entry<String, Integer> e : nextMap.entrySet()) {
                    String pkg = e.getKey();
                    Integer v = e.getValue();
                    if (!PackagePolicy.isValidPackageName(pkg) || v == null) continue;
                    if (io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(v)) {
                        if (appCustomDpis.size() < 512) appCustomDpis.put(pkg, v);
                    } else if (v >= DisplayGeometryUtil.MIN_DPI && v <= DisplayGeometryUtil.MAX_DPI) {
                        if (legacyDensities.size() < 512) legacyDensities.put(pkg, v);
                    }
                }
            }
        }
        profileStore.saveAppCustomDpis(appCustomDpis);
        boolean overrideChanged = false;
        synchronized (lock) {
            for (Map.Entry<String, Integer> e : legacyDensities.entrySet()) {
                DisplayOverride current = appDisplayOverrides.get(e.getKey());
                if (current != null && current.hasDpi()) continue;
                appDisplayOverrides.put(e.getKey(), new DisplayOverride(
                        current != null ? current.width : 0,
                        current != null ? current.height : 0,
                        e.getValue()));
                overrideChanged = true;
            }
        }
        if (overrideChanged) profileStore.saveAppDisplayOverrides(appDisplayOverrides);
        refreshAllWindowSnapshots("sync");
    }

    public Map<String, Integer> getAllAppCustomDpisSnapshot() {
        synchronized (lock) {
            return new LinkedHashMap<>(appCustomDpis);
        }
    }

    /**
     * One-time migration of {@code opaldesk_app_dpis.conf} densities into the display override record.
     * Only runs while {@code opaldesk_app_display.conf} does not exist yet: from then on the override
     * record is the single source for a per-app density, so a cleared density stays cleared after a
     * restart. Tagged scale percentages are not densities and stay in {@link #appCustomDpis}.
     */
    private void migrateLegacyAppCustomDpisIntoOverrides() {
        if (profileStore.appDisplayOverrideFileExists()) return;
        boolean migrated = false;
        synchronized (lock) {
            for (Map.Entry<String, Integer> e : appCustomDpis.entrySet()) {
                Integer v = e.getValue();
                if (v == null || appDisplayOverrides.containsKey(e.getKey())) continue;
                if (io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(v)) continue;
                if (v < DisplayGeometryUtil.MIN_DPI || v > DisplayGeometryUtil.MAX_DPI) continue;
                appDisplayOverrides.put(e.getKey(), new DisplayOverride(0, 0, v));
                migrated = true;
            }
        }
        if (migrated) {
            profileStore.saveAppDisplayOverrides(appDisplayOverrides);
            System.out.println("OPALDESK_APP_DISPLAY_MIGRATED entries=" + appDisplayOverrides.size());
        }
    }

    /** The pinned pixels/density for {@code pkg}, or {@code null} when it follows the window/profile. */
    public DisplayOverride getAppDisplayOverride(String pkg) {
        if (!PackagePolicy.isValidPackageName(pkg)) return null;
        synchronized (lock) {
            DisplayOverride override = appDisplayOverrides.get(pkg);
            return (override != null && !override.isEmpty()) ? override : null;
        }
    }

    /**
     * Replaces the whole override record for {@code pkg}. Pixels and density are independent: pass
     * {@code 0} for the one that should follow the window/profile. All-zero clears the record.
     */
    public boolean setAppDisplayOverride(String pkg, int width, int height, int dpi) {
        if (!PackagePolicy.isValidPackageName(pkg)) return false;
        DisplayOverride next = new DisplayOverride(width, height, dpi);
        boolean changed;
        synchronized (lock) {
            DisplayOverride prev = appDisplayOverrides.get(pkg);
            if (next.isEmpty()) {
                changed = appDisplayOverrides.remove(pkg) != null;
            } else if (appDisplayOverrides.size() >= 512 && prev == null) {
                changed = false;
            } else {
                changed = !next.equals(prev);
                if (changed) appDisplayOverrides.put(pkg, next);
            }
        }
        if (changed) {
            profileStore.saveAppDisplayOverrides(appDisplayOverrides);
            refreshWindowSnapshot(pkg, "display-override");
        }
        return changed;
    }

    /** Replaces the whole override map (helper reconnect full-sync) so stale records cannot linger. */
    public void replaceAllAppDisplayOverrides(Map<String, DisplayOverride> next) {
        synchronized (lock) {
            appDisplayOverrides.clear();
            if (next != null) {
                for (Map.Entry<String, DisplayOverride> e : next.entrySet()) {
                    if (appDisplayOverrides.size() >= 512) break;
                    if (!PackagePolicy.isValidPackageName(e.getKey())) continue;
                    DisplayOverride override = e.getValue();
                    if (override != null && !override.isEmpty()) appDisplayOverrides.put(e.getKey(), override);
                }
            }
        }
        profileStore.saveAppDisplayOverrides(appDisplayOverrides);
        refreshAllWindowSnapshots("sync");
    }

    public Map<String, DisplayOverride> getAllAppDisplayOverridesSnapshot() {
        synchronized (lock) {
            return new LinkedHashMap<>(appDisplayOverrides);
        }
    }

    /**
     * Which of the three inputs produced this window's applied VirtualDisplay pixels, for the scene
     * JSON's {@code vdSrc}: pinned to the user's own pixels ({@code app}), pinned to the global default
     * resolution ({@code default}), pinned to the window preset ({@code lock}), or driven by the live
     * window ({@code profile}). The density is reported separately by {@link #resolveEffectiveCustomDpi}.
     */
    public String describeWindowSpecSource(String pkg) {
        boolean valid = PackagePolicy.isValidPackageName(pkg);
        synchronized (lock) {
            DisplayOverride override = valid ? appDisplayOverrides.get(pkg) : null;
            if (valid && appResolutionLocks.contains(pkg) && override != null && override.hasPixels()) {
                return VD_SPEC_SRC_APP;
            }
            // The default pixels are applied whether or not the app is locked, so they outrank the
            // locked-preset branch below exactly like they do in the spec resolver.
            if (defaultWindowWidth > 0 && defaultWindowHeight > 0) return VD_SPEC_SRC_DEFAULT;
            if (valid && appResolutionLocks.contains(pkg)) return VD_SPEC_SRC_LOCK;
            return VD_SPEC_SRC_PROFILE;
        }
    }

    /**
     * {@code true} when {@code pkg} opted into "locked resolution": its VirtualDisplay pixels and
     * density stay pinned to the window preset, so resizing the host window only changes the
     * client-side render scale (possible letterbox) and never re-lays-out the app.
     */
    public boolean isAppResolutionLocked(String pkg) {
        if (!PackagePolicy.isValidPackageName(pkg)) return false;
        synchronized (lock) {
            return appResolutionLocks.contains(pkg);
        }
    }

    public boolean setAppResolutionLocked(String pkg, boolean locked) {
        if (!PackagePolicy.isValidPackageName(pkg)) return false;
        boolean changed;
        synchronized (lock) {
            changed = locked
                    ? (appResolutionLocks.size() < 512 || appResolutionLocks.contains(pkg))
                            && appResolutionLocks.add(pkg)
                    : appResolutionLocks.remove(pkg);
        }
        if (changed) {
            profileStore.saveAppResolutionLocks(appResolutionLocks);
            refreshWindowSnapshot(pkg, "resolution-lock");
        }
        return changed;
    }

    public java.util.Set<String> getAllAppResolutionLocksSnapshot() {
        synchronized (lock) {
            return new java.util.LinkedHashSet<>(appResolutionLocks);
        }
    }

    /** Replaces the whole lock set (helper sync on reconnect) so stale daemon-side locks cannot linger. */
    public void replaceAllAppResolutionLocks(java.util.Set<String> next) {
        synchronized (lock) {
            appResolutionLocks.clear();
            if (next != null) {
                for (String pkg : next) {
                    if (appResolutionLocks.size() >= 512) break;
                    if (PackagePolicy.isValidPackageName(pkg)) appResolutionLocks.add(pkg);
                }
            }
        }
        profileStore.saveAppResolutionLocks(appResolutionLocks);
        refreshAllWindowSnapshots("sync");
    }

    /** Effective per-app orientation semantics; {@code ORIENTATION_IGNORE} is the legacy default. */
    public int resolveEffectiveOrientationMode(String pkg) {
        if (!PackagePolicy.isValidPackageName(pkg)) return BridgeProtocol.ORIENTATION_IGNORE;
        synchronized (lock) {
            Integer mode = appOrientationModes.get(pkg);
            return BridgeProtocol.normalizeOrientationMode(
                    mode != null ? mode : BridgeProtocol.ORIENTATION_IGNORE);
        }
    }

    public boolean setAppOrientationMode(String pkg, int mode) {
        if (!PackagePolicy.isValidPackageName(pkg)) return false;
        int normalized = BridgeProtocol.normalizeOrientationMode(mode);
        boolean changed;
        synchronized (lock) {
            int previous = BridgeProtocol.normalizeOrientationMode(
                    appOrientationModes.getOrDefault(pkg, BridgeProtocol.ORIENTATION_IGNORE));
            if (previous == normalized) return false;
            if (normalized == BridgeProtocol.ORIENTATION_IGNORE) {
                changed = appOrientationModes.remove(pkg) != null;
            } else {
                changed = appOrientationModes.size() < 512 || appOrientationModes.containsKey(pkg);
                if (changed) appOrientationModes.put(pkg, normalized);
            }
        }
        if (changed) {
            profileStore.saveAppOrientationModes(appOrientationModes);
            refreshWindowSnapshot(pkg, "orientation");
        }
        return changed;
    }

    public Map<String, Integer> getAllAppOrientationModesSnapshot() {
        synchronized (lock) {
            return new LinkedHashMap<>(appOrientationModes);
        }
    }

    /** Replaces the whole orientation map (helper sync on reconnect) so stale modes cannot linger. */
    public void replaceAllAppOrientationModes(Map<String, Integer> next) {
        synchronized (lock) {
            appOrientationModes.clear();
            if (next != null) {
                for (Map.Entry<String, Integer> e : next.entrySet()) {
                    if (appOrientationModes.size() >= 512) break;
                    if (!PackagePolicy.isValidPackageName(e.getKey()) || e.getValue() == null) continue;
                    int mode = BridgeProtocol.normalizeOrientationMode(e.getValue());
                    if (mode != BridgeProtocol.ORIENTATION_IGNORE) appOrientationModes.put(e.getKey(), mode);
                }
            }
        }
        profileStore.saveAppOrientationModes(appOrientationModes);
        refreshAllWindowSnapshots("sync");
    }

    /* ------------------------------------------------------------------------------------------------
     * Unified per-App window snapshot ("window parameters are always saved").
     *
     * One durable record per App instance covering the geometry, the presentation (maximize/fullscreen/
     * snap), the render scale, the direction tier, the orientation mode, the mouse grade, the display
     * override plus the resolution lock, and the package/user identity. It is captured the first time a
     * window appears (baseline) and on every settled change. Geometry-driven updates ride the same
     * coalescing gate as the bounds file, so a drag never writes per frame; a settings-level change is
     * discrete and is written at once.
     *
     * The per-field maps above stay the single authority for their own field; the snapshot is their
     * durable union projection and the one place a future window parameter must be registered
     * (WindowSnapshot.FIELDS), which is what keeps this file complete instead of best-effort.
     * ---------------------------------------------------------------------------------------------- */

    /**
     * Loads the durable records and seeds them once from the legacy per-field confs of an older build, so
     * upgrading never loses the geometry of an App that has already opened a window.
     */
    private void loadWindowSnapshots() {
        profileStore.loadWindowSnapshots(windowSnapshots);
        boolean seeded = false;
        if (!profileStore.hasWindowSnapshotFile()) {
            long nowMs = System.currentTimeMillis();
            Map<String, SavedWindowBounds> boundsSnapshot = null;
            Map<String, WindowSnapshot> windowState = null;
            synchronized (lock) {
                for (String pkg : new java.util.ArrayList<>(appWindowBounds.keySet())) {
                    String key = WindowSnapshot.key(pkg, 0);
                    if (windowSnapshots.containsKey(key)) continue;
                    windowSnapshots.put(key, captureWindowSnapshotLocked(pkg, 0, null, nowMs));
                }
                seeded = !windowSnapshots.isEmpty();
                if (seeded) {
                    boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
                    windowState = new LinkedHashMap<>(windowSnapshots);
                }
            }
            if (seeded) persistWindowState(boundsSnapshot, windowState, "migrate");
        }
        int apps;
        synchronized (lock) {
            apps = windowSnapshots.size();
        }
        System.out.println("OPALDESK_WINDOW_SNAPSHOT_LOAD apps=" + apps + " migrated=" + (seeded ? 1 : 0));
    }

    /**
     * The single capture entry: reads the current in-memory state of every window parameter of one App
     * instance into one durable record. {@code presentation} is the live presentation when the caller has
     * a window session (a fullscreen window is recorded as fullscreen, even though the bounds file keeps
     * its pre-fullscreen restore rect), and {@code null} on a settings change, where the last known
     * presentation is kept.
     */
    private WindowSnapshot captureWindowSnapshotLocked(String pkg, int userId, String presentation, long nowMs) {
        WindowSnapshot previous = windowSnapshots.get(WindowSnapshot.key(pkg, userId));
        SavedWindowBounds bounds = appWindowBounds.get(pkg);
        DisplayOverride override = appDisplayOverrides.get(pkg);
        Integer customDensity = appCustomDpis.get(pkg);
        io.github.lengsukq.opaldesk.daemon.input.MouseScheme mouseScheme =
                io.github.lengsukq.opaldesk.daemon.input.MouseSchemeStore.snapshot().get(pkg);
        WindowSnapshot.Builder builder = WindowSnapshot.builder();
        builder.pkg = pkg;
        builder.userId = userId;
        if (bounds != null) {
            builder.leftRatio = bounds.leftRatio;
            builder.topRatio = bounds.topRatio;
            builder.rightRatio = bounds.rightRatio;
            builder.bottomRatio = bounds.bottomRatio;
        } else if (previous != null) {
            builder.leftRatio = previous.leftRatio;
            builder.topRatio = previous.topRatio;
            builder.rightRatio = previous.rightRatio;
            builder.bottomRatio = previous.bottomRatio;
        }
        builder.presentation = (presentation != null && !presentation.isEmpty())
                ? presentation
                : (previous != null ? previous.presentation
                        : (bounds != null ? bounds.presentation : BridgeProtocol.PRES_FLOATING));
        builder.scalePct = (customDensity != null
                && io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(customDensity))
                ? io.github.lengsukq.opaldesk.input.DisplayTuningBounds.decodeAppScalePercent(customDensity)
                : WindowSnapshot.SCALE_FOLLOW_GLOBAL;
        builder.profileTier = (previous != null) ? previous.profileTier : WindowSnapshot.PROFILE_TIER_DEFAULT;
        builder.orientationMode = BridgeProtocol.normalizeOrientationMode(
                appOrientationModes.getOrDefault(pkg, BridgeProtocol.ORIENTATION_IGNORE));
        builder.mouseScheme = (mouseScheme != null)
                ? mouseScheme.wire()
                : (previous != null ? previous.mouseScheme : WindowSnapshot.FOLLOW_GLOBAL);
        if (override != null) {
            builder.displayWidth = override.width;
            builder.displayHeight = override.height;
            builder.displayDpi = override.dpi;
        }
        builder.resolutionLocked = appResolutionLocks.contains(pkg);
        builder.updatedAtMs = nowMs;
        return builder.build();
    }

    /**
     * Re-captures the snapshot record(s) of {@code pkg} after one of its per-field settings changed; a
     * settings change is discrete, so it is persisted at once. Only an existing record is refreshed: a
     * package gets its record when one of its windows first appears, so the file never holds an App that
     * was only ever configured in the settings page and never opened.
     */
    public void refreshWindowSnapshot(String pkg, String reason) {
        if (!PackagePolicy.isValidPackageName(pkg)) return;
        refreshWindowSnapshots(java.util.Collections.singleton(pkg), reason);
    }

    /** Re-captures every existing record; used after a helper replace-all sync replaces the whole map. */
    public void refreshAllWindowSnapshots(String reason) {
        refreshWindowSnapshots(null, reason);
    }

    private void refreshWindowSnapshots(java.util.Collection<String> pkgs, String reason) {
        Map<String, SavedWindowBounds> boundsSnapshot;
        Map<String, WindowSnapshot> windowState;
        int apps;
        synchronized (lock) {
            long nowMs = System.currentTimeMillis();
            boolean changed = false;
            for (WindowSnapshot record : new java.util.ArrayList<>(windowSnapshots.values())) {
                if (record == null) continue;
                if (pkgs != null && !pkgs.contains(record.pkg)) continue;
                windowSnapshots.put(
                        record.key(), captureWindowSnapshotLocked(record.pkg, record.userId, null, nowMs));
                changed = true;
            }
            if (!changed) return;
            boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
            windowState = new LinkedHashMap<>(windowSnapshots);
            apps = windowState.size();
        }
        // A settings-level change (tier, orientation, display override, mouse grade) is discrete, not a
        // per-frame burst, so it is written at once - and it deliberately leaves the geometry coalescing
        // gate alone, otherwise changing a setting would delay the next drag settle by up to 3s.
        profileStore.saveAppWindowBounds(boundsSnapshot);
        profileStore.saveWindowSnapshots(windowState);
        synchronized (lock) {
            windowSnapshotWriteCount++;
            lastWindowStateWriteReason = reason;
            lastWindowSnapshotWriteMs = System.currentTimeMillis();
        }
        System.out.println("OPALDESK_WINDOW_SNAPSHOT_WRITE apps=" + apps + " reason=" + reason);
    }

    /**
     * Loads the normalized last geometry of {@code pkg}, or {@code null} when it has none.
     *
     * <p>This is also the restore anchor: the caller turns the ratios into a canvas rect, which is
     * clamped to the live workspace, so a window remembered on a larger display lands inside the
     * current one instead of off-screen. One log line per distinct outcome records whether the
     * remembered rect was restored as-is or clamped (a silently moved window is unexplainable), and a
     * clamped rect is written back as the new baseline so the next open restores what the user saw.
     */
    public SavedWindowBounds getSavedWindowBounds(String pkg) {
        if (!PackagePolicy.isValidPackageName(pkg)) return null;
        SavedWindowBounds bounds;
        synchronized (lock) {
            bounds = appWindowBounds.get(pkg);
        }
        if (bounds == null) return null;
        int canvasW = getCanvasWidth();
        int canvasH = getCanvasHeight();
        IntRect applied = bounds.toCanvasRect(canvasW, canvasH, getCanvasDpi(), getTopBarReservedDp());
        boolean moved = noteGeometryRestore(pkg, bounds, applied, canvasW, canvasH);
        if (moved) {
            // The remembered position does not fit this workspace: the clamped rect becomes the new
            // baseline, so the next open restores exactly what the user just saw.
            rememberWindowBounds(pkg, 0, applied, canvasW, canvasH, bounds.presentation);
        }
        return bounds;
    }

    /**
     * One log anchor per distinct restore outcome: {@code moved=1} means the remembered position did
     * not fit this workspace and was clamped into it (the size is kept, only the position moves).
     *
     * @return whether the remembered rect was clamped for this workspace
     */
    private boolean noteGeometryRestore(
            String pkg, SavedWindowBounds bounds, IntRect applied, int canvasW, int canvasH) {
        int rawLeft = Math.round(bounds.leftRatio * Math.max(360, canvasW));
        int rawTop = Math.round(bounds.topRatio * Math.max(360, canvasH));
        boolean moved = rawLeft != applied.left || rawTop != applied.top;
        String signature = applied.left + "," + applied.top + "," + applied.width() + "x" + applied.height()
                + "," + bounds.presentation + "," + canvasW + "x" + canvasH;
        synchronized (lock) {
            if (signature.equals(lastGeometryRestoreSignature.get(pkg))) return moved;
            if (lastGeometryRestoreSignature.size() >= 512 && !lastGeometryRestoreSignature.containsKey(pkg)) {
                return moved;
            }
            lastGeometryRestoreSignature.put(pkg, signature);
        }
        System.out.println("OPALDESK_APP_GEOMETRY_RESTORE pkg=" + pkg
                + " pres=" + bounds.presentation
                + " canvas=" + canvasW + "x" + canvasH
                + " remembered=" + rawLeft + "," + rawTop
                + " applied=" + applied.left + "," + applied.top
                + " size=" + applied.width() + "x" + applied.height()
                + (moved ? " moved=1" : " moved=0"));
        return moved;
    }

    public void rememberWindowBounds(String pkg, IntRect frame, int curCanvasW, int curCanvasH, String presentation) {
        rememberWindowBounds(pkg, 0, frame, curCanvasW, curCanvasH, presentation);
    }

    /**
     * Writes the baseline record of one window the moment it appears (the unified snapshot has to exist
     * for every App, not only for the ones the user moved or saved).
     *
     * <p>It deliberately does not touch the coalescing gate: the baseline is a one-shot at window
     * creation, and consuming the leading edge here would delay the first real drag/snap write by up to
     * {@link #GEOMETRY_WRITE_MIN_INTERVAL_MS} while a close-and-reopen sequence is still in progress.
     */
    public void rememberWindowBaseline(
            String pkg, int userId, IntRect frame, int curCanvasW, int curCanvasH, String presentation) {
        if (!PackagePolicy.isValidPackageName(pkg) || frame == null || frame.isEmpty()) return;
        String savedPresentation = BridgeProtocol.PRES_FULLSCREEN.equals(presentation)
                ? BridgeProtocol.PRES_FLOATING : presentation;
        SavedWindowBounds bounds = SavedWindowBounds.fromCanvasRect(frame, curCanvasW, curCanvasH, savedPresentation);
        if (bounds == null) return;
        Map<String, SavedWindowBounds> boundsSnapshot;
        Map<String, WindowSnapshot> windowState;
        synchronized (lock) {
            String key = WindowSnapshot.key(pkg, userId);
            boolean hasRoom = windowSnapshots.containsKey(key)
                    || windowSnapshots.size() < WindowProfileStore.MAX_WINDOW_SNAPSHOTS;
            if (!hasRoom || (appWindowBounds.size() >= 512 && !appWindowBounds.containsKey(pkg))) return;
            appWindowBounds.put(pkg, bounds);
            windowSnapshots.put(key, captureWindowSnapshotLocked(pkg, userId, presentation, System.currentTimeMillis()));
            boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
            windowState = new LinkedHashMap<>(windowSnapshots);
        }
        // No gate interaction on purpose (see the javadoc): write now, leave the coalescing state alone.
        profileStore.saveAppWindowBounds(boundsSnapshot);
        profileStore.saveWindowSnapshots(windowState);
        int apps;
        synchronized (lock) {
            windowSnapshotWriteCount++;
            lastWindowStateWriteReason = "baseline";
            lastWindowSnapshotWriteMs = System.currentTimeMillis();
            apps = windowSnapshots.size();
        }
        System.out.println("OPALDESK_WINDOW_SNAPSHOT_WRITE apps=" + apps
                + " reason=baseline pkg=" + WindowSnapshot.key(pkg, userId));
    }

    /**
     * Records one window's settled frame *and* refreshes its unified snapshot in the same step, so the two
     * files can never disagree about an App. {@code presentation} is the live presentation: the bounds
     * file keeps the pre-fullscreen restore rect for a fullscreen window (the existing convention) while
     * the snapshot records that the window was fullscreen.
     */
    public void rememberWindowBounds(
            String pkg, int userId, IntRect frame, int curCanvasW, int curCanvasH, String presentation) {
        if (!PackagePolicy.isValidPackageName(pkg) || frame == null || frame.isEmpty()) return;
        String savedPresentation = BridgeProtocol.PRES_FULLSCREEN.equals(presentation)
                ? BridgeProtocol.PRES_FLOATING : presentation;
        SavedWindowBounds bounds = SavedWindowBounds.fromCanvasRect(frame, curCanvasW, curCanvasH, savedPresentation);
        if (bounds == null) return;
        Map<String, SavedWindowBounds> boundsSnapshot = null;
        Map<String, WindowSnapshot> windowState = null;
        synchronized (lock) {
            SavedWindowBounds previous = appWindowBounds.get(pkg);
            // An unchanged frame (focus change, re-apply, no-op drag tick) must not dirty the file at all.
            if (bounds.equals(previous)) return;
            if (appWindowBounds.size() >= 512 && !appWindowBounds.containsKey(pkg)) return;
            appWindowBounds.put(pkg, bounds);
            long nowMs = System.currentTimeMillis();
            pendingWindowStateReason = "geometry";
            String key = WindowSnapshot.key(pkg, userId);
            if (windowSnapshots.size() < WindowProfileStore.MAX_WINDOW_SNAPSHOTS
                    || windowSnapshots.containsKey(key)) {
                windowSnapshots.put(key, captureWindowSnapshotLocked(pkg, userId, presentation, nowMs));
            }
            if (windowBoundsGate.markChanged(nowMs) <= 0L) {
                // Leading edge: the geometry settled and the last write is old enough, so persist now. A
                // window close or an isolated drag ends here, and nothing may be lost if the daemon dies.
                boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
                windowState = new LinkedHashMap<>(windowSnapshots);
                if (pendingWindowBoundsWrite != null) {
                    pendingWindowBoundsWrite.cancel(false);
                    pendingWindowBoundsWrite = null;
                }
            } else {
                armWindowBoundsWriteLocked(windowBoundsGate.delayUntilWriteMs(nowMs));
            }
        }
        if (windowState != null) persistWindowState(boundsSnapshot, windowState, "geometry");
    }

    /** Arms the coalescing (trailing) write; the in-memory maps are authoritative in the meantime. */
    private void armWindowBoundsWriteLocked(long delayMs) {
        if (windowBoundsFlusher == null) {
            windowBoundsFlusher = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "opaldesk-app-bounds");
                t.setDaemon(true);
                return t;
            });
        }
        if (pendingWindowBoundsWrite != null) pendingWindowBoundsWrite.cancel(false);
        pendingWindowBoundsWrite = windowBoundsFlusher.schedule(
                this::runWindowBoundsWrite, Math.max(0L, delayMs), java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void runWindowBoundsWrite() {
        Map<String, SavedWindowBounds> boundsSnapshot;
        Map<String, WindowSnapshot> windowState;
        String reason;
        synchronized (lock) {
            long delayMs = windowBoundsGate.delayUntilWriteMs(System.currentTimeMillis());
            if (delayMs < 0L) {
                pendingWindowBoundsWrite = null;
                return;
            }
            if (delayMs > 0L) {
                // A newer change arrived while this task was waiting: coalesce once more.
                pendingWindowBoundsWrite = windowBoundsFlusher.schedule(
                        this::runWindowBoundsWrite, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                return;
            }
            boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
            windowState = new LinkedHashMap<>(windowSnapshots);
            reason = pendingWindowStateReason;
            pendingWindowBoundsWrite = null;
        }
        persistWindowState(boundsSnapshot, windowState, reason);
    }

    /**
     * Writes any pending (coalesced) window state - geometry *and* the unified snapshot - now instead of
     * dropping it. Called on a window close and on daemon shutdown.
     */
    public void flushPendingWindowBounds() {
        Map<String, SavedWindowBounds> boundsSnapshot;
        Map<String, WindowSnapshot> windowState;
        synchronized (lock) {
            if (!windowBoundsGate.isDirty()) return;
            if (pendingWindowBoundsWrite != null) {
                pendingWindowBoundsWrite.cancel(false);
                pendingWindowBoundsWrite = null;
            }
            boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
            windowState = new LinkedHashMap<>(windowSnapshots);
        }
        persistWindowState(boundsSnapshot, windowState, "flush");
    }

    /** The single write of the two per-App window-state files. */
    private void persistWindowState(
            Map<String, SavedWindowBounds> boundsSnapshot,
            Map<String, WindowSnapshot> windowState,
            String reason) {
        profileStore.saveAppWindowBounds(boundsSnapshot);
        profileStore.saveWindowSnapshots(windowState);
        int apps;
        synchronized (lock) {
            windowBoundsGate.markWritten(System.currentTimeMillis());
            windowSnapshotWriteCount++;
            lastWindowStateWriteReason = reason;
            lastWindowSnapshotWriteMs = System.currentTimeMillis();
            apps = windowSnapshots.size();
        }
        System.out.println("OPALDESK_WINDOW_SNAPSHOT_WRITE apps=" + apps + " reason=" + reason);
    }

    /** Test/observability hook: how many times the window-state files were written. */
    int windowSnapshotWriteCount() {
        synchronized (lock) {
            return windowSnapshotWriteCount;
        }
    }

    /** Test/observability hook: the reason of the last written window state. */
    String lastWindowStateWriteReason() {
        synchronized (lock) {
            return lastWindowStateWriteReason;
        }
    }

    /** Slot synchronization overrides only apps that actually have saved bounds. */
    public void mergeWindowBounds(Map<String, SavedWindowBounds> nextMap) {
        if (nextMap == null || nextMap.isEmpty()) return;
        synchronized (lock) {
            for (Map.Entry<String, SavedWindowBounds> e : nextMap.entrySet()) {
                if (PackagePolicy.isValidPackageName(e.getKey()) && e.getValue() != null
                        && (appWindowBounds.size() < 512 || appWindowBounds.containsKey(e.getKey()))) {
                    appWindowBounds.put(e.getKey(), e.getValue());
                }
            }
        }
        profileStore.saveAppWindowBounds(appWindowBounds);
    }

    public void replaceAllWindowBounds(Map<String, SavedWindowBounds> nextMap) {
        // A coalesced write still in flight belongs to the map this sync is about to replace.
        flushPendingWindowBounds();
        Map<String, SavedWindowBounds> boundsSnapshot;
        Map<String, WindowSnapshot> windowState;
        synchronized (lock) {
            appWindowBounds.clear();
            if (nextMap != null) {
                for (Map.Entry<String, SavedWindowBounds> e : nextMap.entrySet()) {
                    if (appWindowBounds.size() >= 512) break;
                    if (PackagePolicy.isValidPackageName(e.getKey()) && e.getValue() != null) {
                        appWindowBounds.put(e.getKey(), e.getValue());
                    }
                }
            }
            // The replace-all sync carries geometry the helper owned until now: refresh every record it
            // touches, so the snapshot keeps describing the same window the bounds file does.
            long nowMs = System.currentTimeMillis();
            for (WindowSnapshot record : new java.util.ArrayList<>(windowSnapshots.values())) {
                if (record == null || !appWindowBounds.containsKey(record.pkg)) continue;
                windowSnapshots.put(
                        record.key(), captureWindowSnapshotLocked(record.pkg, record.userId, null, nowMs));
            }
            boundsSnapshot = new LinkedHashMap<>(appWindowBounds);
            windowState = new LinkedHashMap<>(windowSnapshots);
        }
        persistWindowState(boundsSnapshot, windowState, "sync");
    }

    public Map<String, SavedWindowBounds> getAllSavedWindowBoundsSnapshot() {
        synchronized (lock) {
            return new LinkedHashMap<>(appWindowBounds);
        }
    }

    /** The unified per-App window snapshots (the durable "window parameters are always saved" record). */
    public Map<String, WindowSnapshot> getAllWindowSnapshots() {
        synchronized (lock) {
            return new LinkedHashMap<>(windowSnapshots);
        }
    }

    /** One-line-per-App dump of the unified snapshot, for the daemon log and the debug channel. */
    public String describeWindowSnapshots() {
        StringBuilder sb = new StringBuilder();
        Map<String, WindowSnapshot> snapshot;
        synchronized (lock) {
            snapshot = new LinkedHashMap<>(windowSnapshots);
            sb.append("windowSnapshots=").append(snapshot.size())
                    .append(" writes=").append(windowSnapshotWriteCount)
                    .append(" lastReason=").append(lastWindowStateWriteReason)
                    .append(" lastWriteAt=").append(lastWindowSnapshotWriteMs).append('\n');
        }
        for (WindowSnapshot record : snapshot.values()) {
            sb.append("  ").append(record.describe()).append('\n');
        }
        return sb.toString();
    }

    public String toAdvancedStateJson() {
        synchronized (lock) {
            return WindowProfileStore.toAdvancedStateJson(
                    globalCustomDpi, appCustomDpis, appWindowBounds, windowSnapshots,
                    defaultWindowWidth, defaultWindowHeight);
        }
    }

    public int getMouseTargetMode() {
        synchronized (lock) { return mouseTargetMode; }
    }

    public void setMouseTargetMode(int mode) {
        synchronized (lock) {
            this.mouseTargetMode = (mode == BridgeProtocol.MOUSE_TARGET_LOCAL)
                    ? BridgeProtocol.MOUSE_TARGET_LOCAL
                    : BridgeProtocol.MOUSE_TARGET_EXTERNAL;
        }
        saveMainConf();
    }

    public void updateDisplayPrefs(int reqTargetFps, int reqDpiScalePct) {
        updateDisplayPrefs(reqTargetFps, reqDpiScalePct, -1);
    }

    public void updateDisplayPrefs(int reqTargetFps, int reqDpiScalePct, int reqSupersampleMode) {
        updateDisplayPrefs(reqTargetFps, reqDpiScalePct, reqSupersampleMode, -1);
    }

    public void updateDisplayPrefs(int reqTargetFps, int reqDpiScalePct, int reqSupersampleMode, int reqWindowPreset) {
        updateDisplayPrefs(reqTargetFps, reqDpiScalePct, reqSupersampleMode, reqWindowPreset, -1);
    }

    public void updateDisplayPrefs(int reqTargetFps, int reqDpiScalePct, int reqSupersampleMode, int reqWindowPreset, int reqFollowOrientation) {
        updateDisplayPrefs(reqTargetFps, reqDpiScalePct, reqSupersampleMode, reqWindowPreset, reqFollowOrientation, -1);
    }

    public void updateDisplayPrefs(int reqTargetFps, int reqDpiScalePct, int reqSupersampleMode, int reqWindowPreset, int reqFollowOrientation, int reqMouseTouchCompatibility) {
        synchronized (lock) {
            if (reqTargetFps == 0 || (reqTargetFps >= 30 && reqTargetFps <= 165)) {
                this.targetFps = reqTargetFps;
            }
            if (reqDpiScalePct >= io.github.lengsukq.opaldesk.input.DisplayTuningBounds.MIN_DPI_SCALE_PERCENT && reqDpiScalePct <= io.github.lengsukq.opaldesk.input.DisplayTuningBounds.MAX_DPI_SCALE_PERCENT) {
                this.windowDpiScalePct = reqDpiScalePct;
            }
            if (reqSupersampleMode >= 0) {
                this.windowSupersampleMode = DisplayGeometryUtil.clampWindowSupersampleMode(reqSupersampleMode);
            }
            if (reqWindowPreset >= WindowSnapGeometry.PRESET_PORTRAIT
                    && reqWindowPreset <= WindowSnapGeometry.PRESET_DESKTOP) {
                this.defaultWindowPreset = reqWindowPreset;
            }
            if (reqFollowOrientation == 0 || reqFollowOrientation == 1) {
                followAppOrientation = reqFollowOrientation == 1;
            }
            if (reqMouseTouchCompatibility == 0 || reqMouseTouchCompatibility == 1) {
                mouseTouchCompatibility = reqMouseTouchCompatibility == 1;
            }
        }
        saveMainConf();
    }

    public boolean isRootEnhanced() {
        synchronized (lock) { return rootEnhanced; }
    }

    public boolean isSecureCaptureEnabled() {
        synchronized (lock) { return secureCaptureEnabled; }
    }

    public boolean isRemoteMicEnabled() {
        synchronized (lock) { return remoteMicEnabled; }
    }

    public boolean isRemoteCameraEnabled() {
        synchronized (lock) { return rootEnhanced && remoteCameraEnabled; }
    }

    public boolean setRemoteMediaConfig(boolean micEnabled, boolean cameraEnabled) {
        boolean accepted;
        synchronized (lock) {
            this.remoteMicEnabled = micEnabled;
            accepted = !cameraEnabled || this.rootEnhanced;
            this.remoteCameraEnabled = this.rootEnhanced && cameraEnabled;
        }
        saveMainConf();
        return accepted;
    }

    public int getAudioRouteMode() {
        synchronized (lock) { return audioRouteMode; }
    }

    public void setAudioRouteMode(int mode) {
        int clamped = (mode == BridgeProtocol.AUDIO_ROUTE_ALL_TO_DEX)
                ? BridgeProtocol.AUDIO_ROUTE_ALL_TO_DEX
                : BridgeProtocol.AUDIO_ROUTE_SPLIT_BY_APP;
        synchronized (lock) {
            this.audioRouteMode = clamped;
        }
        saveMainConf();
    }

    public boolean isForcePhoneSpeaker() {
        synchronized (lock) { return forcePhoneSpeaker; }
    }

    public void setForcePhoneSpeaker(boolean enabled) {
        setHostAudioPreference(enabled, isPreferLocalAudio());
    }

    public boolean isPreferLocalAudio() {
        synchronized (lock) { return preferLocalAudio; }
    }

    public void setHostAudioPreference(boolean enabled, boolean preferLocal) {
        synchronized (lock) {
            this.forcePhoneSpeaker = enabled;
            this.preferLocalAudio = preferLocal;
        }
        saveMainConf();
    }

    public void markRootEnhanced(boolean enhanced, boolean secureCapture) {
        synchronized (lock) {
            this.rootEnhanced = enhanced;
            this.secureCaptureEnabled = secureCapture;
            if (!enhanced) {
                this.remoteCameraEnabled = false;
            }
            if (enhanced && this.maxActiveDisplays == DEFAULT_ROOTLESS_MAX_VD) {
                this.maxActiveDisplays = DEFAULT_ROOT_ENHANCED_MAX_VD;
            }
        }
    }

    public void updateRuntimeConfig(int inputMode, int maxVd, int workW, int workH, int workDpi) {
        updateRuntimeConfig(inputMode, maxVd, workW, workH, workDpi, -1, -1);
    }

    public void updateRuntimeConfig(int inputMode, int maxVd, int workW, int workH, int workDpi, int dockInsetDp) {
        updateRuntimeConfig(inputMode, maxVd, workW, workH, workDpi, dockInsetDp, -1);
    }

    public void updateRuntimeConfig(
            int inputMode, int maxVd, int workW, int workH, int workDpi, int dockInsetDp, int topBarInsetDp) {
        updateRuntimeConfig(inputMode, maxVd, workW, workH, workDpi, dockInsetDp, topBarInsetDp, -1, -1);
    }

    public void updateRuntimeConfig(
            int inputMode, int maxVd, int workW, int workH, int workDpi, int dockInsetDp, int topBarInsetDp,
            int leftDockInsetDp, int rightDockInsetDp) {
        synchronized (lock) {
            if (inputMode >= BridgeProtocol.INPUT_BACKEND_AUTO && inputMode <= BridgeProtocol.INPUT_BACKEND_UHID) {
                this.inputBackendMode = inputMode;
            }
            if (maxVd >= MIN_MAX_VD && maxVd <= HARD_MAX_VD) {
                this.maxActiveDisplays = maxVd;
            }
            if (gameStreamCanvasLease == 0 && workW >= 360 && workH >= 360) {
                this.canvasWidth = DisplayGeometryUtil.alignEven(workW, 360, 4096);
                this.canvasHeight = DisplayGeometryUtil.alignEven(workH, 360, 4096);
            }
            if (gameStreamCanvasLease == 0 && workDpi >= DisplayGeometryUtil.MIN_DPI && workDpi <= DisplayGeometryUtil.MAX_DPI) {
                this.canvasDpi = workDpi;
            }
            // Ignore competing phone-view layout/inset updates during a negotiated desktop.
            // Resource limits and input backend updates above still apply.
            boolean matchingCanvas = gameStreamCanvasLease == 0
                    || (workW == gameStreamCanvasWidth && workH == gameStreamCanvasHeight);
            if (gameStreamCanvasLease != 0 && matchingCanvas
                    && workDpi >= DisplayGeometryUtil.MIN_DPI && workDpi <= DisplayGeometryUtil.MAX_DPI) {
                gameStreamCanvasDpi = workDpi;
            }
            if (matchingCanvas && dockInsetDp >= 0) {
                this.dockReservedBottomDp = Math.min(200, dockInsetDp);
            }
            if (matchingCanvas && topBarInsetDp >= 0) {
                this.topBarReservedDp = Math.min(160, topBarInsetDp);
            }
            if (matchingCanvas && leftDockInsetDp >= 0) this.dockReservedLeftDp = Math.min(200, leftDockInsetDp);
            if (matchingCanvas && rightDockInsetDp >= 0) this.dockReservedRightDp = Math.min(200, rightDockInsetDp);
        }
        saveMainConf();
    }

    public int getAppLaunchCount(String pkg) {
        if (!PackagePolicy.isValidPackageName(pkg)) return 0;
        synchronized (lock) {
            Integer c = appLaunchCounts.get(pkg);
            return c != null ? c : 0;
        }
    }

    public int recordAppLaunch(String pkg) {
        if (!PackagePolicy.isValidPackageName(pkg)) return 0;
        int next;
        synchronized (lock) {
            if (appLaunchCounts.size() >= 1024 && !appLaunchCounts.containsKey(pkg)) {
                return 0;
            }
            Integer prev = appLaunchCounts.get(pkg);
            next = (prev != null ? prev : 0) + 1;
            appLaunchCounts.put(pkg, next);
        }
        profileStore.saveAppLaunchCounts(appLaunchCounts);
        return next;
    }

    private void loadMainConf() {
        if (!confFile.isFile()) return;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(confFile), StandardCharsets.UTF_8))) {
            String line = br.readLine();
            if (line == null) return;
            String[] parts = line.trim().split(",");
            if (parts.length < 5) return;
            int w = Integer.parseInt(parts[0].trim());
            int h = Integer.parseInt(parts[1].trim());
            int dpi = Integer.parseInt(parts[2].trim());
            int maxVd = Integer.parseInt(parts[3].trim());
            int inMode = Integer.parseInt(parts[4].trim());
            synchronized (lock) {
                if (w >= 360 && h >= 360) {
                    canvasWidth = DisplayGeometryUtil.alignEven(w, 360, 4096);
                    canvasHeight = DisplayGeometryUtil.alignEven(h, 360, 4096);
                }
                canvasDpi = DisplayGeometryUtil.clampDpi(dpi);
                maxActiveDisplays = Math.max(MIN_MAX_VD, Math.min(HARD_MAX_VD, maxVd));
                if (inMode >= BridgeProtocol.INPUT_BACKEND_AUTO && inMode <= BridgeProtocol.INPUT_BACKEND_UHID) {
                    inputBackendMode = inMode;
                }
                if (parts.length >= 6) {
                    int fps = Integer.parseInt(parts[5].trim());
                    if (fps == 0 || (fps >= 30 && fps <= 165)) targetFps = fps;
                }
                if (parts.length >= 7) {
                    int dpiPct = Integer.parseInt(parts[6].trim());
                    if (dpiPct >= io.github.lengsukq.opaldesk.input.DisplayTuningBounds.MIN_DPI_SCALE_PERCENT && dpiPct <= io.github.lengsukq.opaldesk.input.DisplayTuningBounds.MAX_DPI_SCALE_PERCENT) windowDpiScalePct = dpiPct;
                }
                if (parts.length >= 8) {
                    int mt = Integer.parseInt(parts[7].trim());
                    mouseTargetMode = (mt == BridgeProtocol.MOUSE_TARGET_LOCAL)
                            ? BridgeProtocol.MOUSE_TARGET_LOCAL
                            : BridgeProtocol.MOUSE_TARGET_EXTERNAL;
                }
                if (parts.length >= 9) {
                    int gDpi = Integer.parseInt(parts[8].trim());
                    globalCustomDpi = (gDpi >= DisplayGeometryUtil.MIN_DPI && gDpi <= DisplayGeometryUtil.MAX_DPI)
                            ? gDpi : 0;
                }
                if (parts.length >= 10) {
                    remoteMicEnabled = Integer.parseInt(parts[9].trim()) != 0;
                }
                if (parts.length >= 11) {
                    remoteCameraEnabled = Integer.parseInt(parts[10].trim()) != 0;
                }
                if (parts.length >= 12) {
                    int arm = Integer.parseInt(parts[11].trim());
                    audioRouteMode = (arm == BridgeProtocol.AUDIO_ROUTE_ALL_TO_DEX)
                            ? BridgeProtocol.AUDIO_ROUTE_ALL_TO_DEX
                            : BridgeProtocol.AUDIO_ROUTE_SPLIT_BY_APP;
                }
                if (parts.length >= 13) {
                    windowSupersampleMode = DisplayGeometryUtil.clampWindowSupersampleMode(
                            Integer.parseInt(parts[12].trim()));
                }
                if (parts.length >= 14) {
                    forcePhoneSpeaker = Integer.parseInt(parts[13].trim()) != 0;
                }
                if (parts.length >= 15) {
                    preferLocalAudio = Integer.parseInt(parts[14].trim()) != 0;
                }
                if (parts.length >= 16) {
                    int mode = Integer.parseInt(parts[15].trim());
                    if (mode >= 0 && mode <= 2) resourceMode = mode;
                }
                if (parts.length >= 17) {
                    castAudioBitrate = io.github.lengsukq.opaldesk.daemon.audio.AudioStreamCapturer.normalizeBitrate(Integer.parseInt(parts[16].trim()));
                }
                if (parts.length >= 18) {
                    pseudoBlackoutPreferred = "1".equals(parts[17].trim());
                }
                if (parts.length >= 19) {
                    int field18 = Integer.parseInt(parts[18].trim());
                    if (field18 >= DisplayGeometryUtil.MIN_WINDOW_EDGE_PX) {
                        // Legacy fork layout: this slot held the default window WIDTH (pixels) with the height
                        // next to it. A geometry preset is 0..PRESET_DESKTOP (<= 4), so a pixel-sized value
                        // identifies the writer unambiguously - and the ambiguity is read at most once,
                        // because saveMainConf() always writes the canonical layout below.
                        int defH = (parts.length >= 20) ? Integer.parseInt(parts[19].trim()) : 0;
                        int[] pixels = normalizeDefaultWindowPixels(field18, defH);
                        defaultWindowWidth = pixels[0];
                        defaultWindowHeight = pixels[1];
                        System.out.println("OPALDESK_CONF_LEGACY_FORK_LAYOUT field18=" + field18
                                + " defaultWindow=" + defaultWindowWidth + "x" + defaultWindowHeight);
                    } else {
                        defaultWindowPreset = WindowSnapGeometry.normalizeInitialWindowPreset(field18);
                        if (parts.length >= 20) {
                            followAppOrientation = "1".equals(parts[19].trim());
                        }
                        if (parts.length >= 21) {
                            mouseTouchCompatibility = "1".equals(parts[20].trim());
                        }
                        if (parts.length >= 22) {
                            int defH = (parts.length >= 23) ? Integer.parseInt(parts[22].trim()) : 0;
                            int[] pixels = normalizeDefaultWindowPixels(
                                    Integer.parseInt(parts[21].trim()), defH);
                            defaultWindowWidth = pixels[0];
                            defaultWindowHeight = pixels[1];
                        }
                    }
                }
            }
        } catch (IOException | NumberFormatException e) {
            System.err.println("OPALDESK_CONF_LOAD_WARN: " + e.getMessage());
        }
    }

    public void saveMainConf() {
        synchronized (ioLock) {
            String content;
            synchronized (lock) {
                content = canvasWidth + "," + canvasHeight + "," + canvasDpi + ","
                        + maxActiveDisplays + "," + inputBackendMode + ","
                        + targetFps + "," + windowDpiScalePct + "," + mouseTargetMode + ","
                        + globalCustomDpi + ","
                        + (remoteMicEnabled ? 1 : 0) + ","
                        + (remoteCameraEnabled ? 1 : 0) + ","
                        + audioRouteMode + ","
                        + windowSupersampleMode + ","
                        + (forcePhoneSpeaker ? 1 : 0) + "," + (preferLocalAudio ? 1 : 0) + ","
                        + resourceMode + "," + castAudioBitrate + "," + (pseudoBlackoutPreferred ? 1 : 0)
                        + "," + defaultWindowPreset + "," + (followAppOrientation ? 1 : 0)
                        + "," + (mouseTouchCompatibility ? 1 : 0)
                        + "," + defaultWindowWidth + "," + defaultWindowHeight + "\n";
            }
            try {
                AtomicFiles.writeAtomicUtf8(confFile, content, AtomicFiles.MODE_OWNER_RW);
            } catch (IOException e) {
                System.err.println("OPALDESK_CONF_SAVE_WARN: " + e.getMessage());
            }
        }
    }
}
