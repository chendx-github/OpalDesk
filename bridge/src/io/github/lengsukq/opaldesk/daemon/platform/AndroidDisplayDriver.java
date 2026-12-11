package io.github.lengsukq.opaldesk.daemon.platform;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Display;
import android.view.Surface;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig.PackagePolicy;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.compositor.CompositorEngine;
import io.github.lengsukq.opaldesk.daemon.compositor.VirtualDisplayPool;
import io.github.lengsukq.opaldesk.daemon.input.PerDisplayInputRouter;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.util.ShellCommand;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Concrete Android implementation of {@link VirtualDisplayPool.DisplayDriver} and
 * {@link CompositorEngine.AppRuntimeBridge}.
 *
 * <p>Allocates isolated {@link VirtualDisplay}s per window and runs every app in pure
 * {@code WINDOWING_MODE_FULLSCREEN (1)} with zero OEM multi-window / freeform hooks.
 */
public final class AndroidDisplayDriver
        implements VirtualDisplayPool.DisplayDriver, CompositorEngine.AppRuntimeBridge {

    /**
     * Opt-in switch for the "this ROM ignored the app's request" rescue path.
     *
     * <p>Off by default on purpose: the rescue force-stops and relaunches the app, which costs its
     * state, so it must be a deliberate choice on a ROM where the rotation-capable display still does
     * not rotate. {@code adb shell setprop persist.opaldesk.orientation_rescue 1}.
     */
    private static final String PROP_ORIENTATION_RESCUE = "persist.opaldesk.orientation_rescue";

    /** Optional provider (e.g. AOSP VirtualDeviceManager VirtualCamera host) for VirtualDisplay creation. */
    public interface VirtualDisplayProvider {
        VirtualDisplay createVirtualDisplay(
                String name, int width, int height, int dpi, int flags, float refreshRate, Surface surface);
    }

    @Override
    public boolean detachVirtualDisplaySurface(Object handle) {
        if (!(handle instanceof VirtualDisplay)) return false;
        VirtualDisplay vd = (VirtualDisplay) handle;
        try {
            if (vd.getDisplay() == null || !vd.getDisplay().isValid()) return true;
            vd.setSurface(null);
            return vd.getSurface() == null;
        } catch (RuntimeException failure) {
            System.err.println("OPALDESK_VD_DETACH_FAILED " + failure.getMessage());
            return false;
        }
    }

    private final AndroidServices services;
    private final TaskApiAdapter taskApi;
    private final VirtualDisplayStatusBarInset statusBarInset;
    private final TaskLocalStatusInset taskLocalStatusInset;
    private final Map<Integer, Integer> ownedDisplayWidths = new ConcurrentHashMap<>();
    /** Live VirtualDisplay handles by displayId, used to poll {@code Display.getRotation()}. */
    private final Map<Integer, VirtualDisplay> virtualDisplaysById = new ConcurrentHashMap<>();
    /** Creation flags by displayId: reported by the orientation log, which has no flag getter. */
    private final Map<Integer, Integer> displayFlagsById = new ConcurrentHashMap<>();
    /** Per-package orientation mode last pushed by the engine; selects the compat set a launch uses. */
    private final Map<String, Integer> orientationModeByPackage = new ConcurrentHashMap<>();
    private final AppOrientationCompatHelper orientationCompat;
    private final Map<Integer, Boolean> trustedByDisplayId = new ConcurrentHashMap<>();
    private volatile int desiredWindowImePolicy = BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
    /** Presentation pixel budget cache: the layout path asks once per drag frame. */
    private static final long PRESENTATION_BUDGET_TTL_MS = 2_000L;
    private volatile long presentationBudgetPx;
    private volatile long presentationBudgetAtMs;
    private volatile PerDisplayInputRouter inputRouter;
    private volatile Runnable allSurfacesDetachedListener;
    private volatile VirtualDisplayProvider customVirtualDisplayProvider;
    /** Lazily resolved {@code persist.opaldesk.orientation_rescue} switch (default off). */
    private volatile Boolean orientationRescueEnabled;

    public AndroidDisplayDriver(AndroidServices services, TaskApiAdapter taskApi) {
        this(services, taskApi, null);
    }

    public AndroidDisplayDriver(AndroidServices services, TaskApiAdapter taskApi, File compatBackupFile) {
        this.services = services;
        this.taskApi = taskApi;
        this.statusBarInset = new VirtualDisplayStatusBarInset(services.context, null);
        this.taskLocalStatusInset = new TaskLocalStatusInset(taskApi);
        this.orientationCompat = new AppOrientationCompatHelper(compatBackupFile);
    }

    public int recoverFromPreviousCrashIfNeeded() {
        return orientationCompat.recoverFromPreviousCrashIfNeeded(Build.VERSION.SDK_INT);
    }

    public int reconcileOrientationCompatForActivePackages(Set<String> activePackages) {
        return orientationCompat.reconcileActivePackages(Build.VERSION.SDK_INT, activePackages);
    }

    public void setInputRouter(PerDisplayInputRouter inputRouter) {
        this.inputRouter = inputRouter;
    }

    public void setAllSurfacesDetachedListener(Runnable listener) {
        this.allSurfacesDetachedListener = listener;
    }

    public void setCustomVirtualDisplayProvider(VirtualDisplayProvider provider) {
        this.customVirtualDisplayProvider = provider;
    }

    /**
     * Dynamically updates the {@code DisplayImePolicy} ({@code LOCAL}, {@code FALLBACK_DISPLAY},
     * or {@code HIDE}) across all live trusted {@code OpalWin-*} VirtualDisplays whenever a
     * physical keyboard connects/disconnects, remote casting toggles, or the user updates DeX IME prefs.
     */
    public void updateWindowImePolicy(int desiredPolicy) {
        int clamped = normalizeImePolicy(desiredPolicy);
        this.desiredWindowImePolicy = clamped;
        for (Map.Entry<Integer, Boolean> entry : trustedByDisplayId.entrySet()) {
            int dispId = entry.getKey();
            boolean trusted = Boolean.TRUE.equals(entry.getValue());
            int effective = trusted ? clamped : BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
            boolean ok = services.setDisplayImePolicy(dispId, effective);
            System.out.println("OPALDESK_VD_IME_POLICY displayId=" + dispId
                    + " policy=" + imePolicyName(effective)
                    + " trusted=" + trusted
                    + " ok=" + ok);
        }
    }

    public int getDesiredWindowImePolicy() {
        return desiredWindowImePolicy;
    }

    private static int normalizeImePolicy(int policy) {
        if (policy == BridgeProtocol.DISPLAY_IME_POLICY_LOCAL
                || policy == BridgeProtocol.DISPLAY_IME_POLICY_HIDE) {
            return policy;
        }
        return BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
    }

    private static String imePolicyName(int policy) {
        if (policy == BridgeProtocol.DISPLAY_IME_POLICY_LOCAL) return "LOCAL";
        if (policy == BridgeProtocol.DISPLAY_IME_POLICY_HIDE) return "HIDE";
        return "FALLBACK";
    }

    private static String orientationModeName(int mode) {
        switch (BridgeProtocol.normalizeOrientationMode(mode)) {
            case BridgeProtocol.ORIENTATION_FOLLOW_APP: return "FOLLOW_APP";
            case BridgeProtocol.ORIENTATION_LANDSCAPE: return "LANDSCAPE";
            case BridgeProtocol.ORIENTATION_PORTRAIT: return "PORTRAIT";
            default: return "IGNORE";
        }
    }

    /**
     * Runtime half of the per-app orientation semantics: flips {@code ignoreOrientationRequest} and
     * issues (or releases, or resets) the {@code cmd window} rotation pins.
     *
     * <p>The creation-time half — {@code ROTATES_WITH_CONTENT} — is unconditional, so this method is
     * what makes a mode switch take effect on an already running window without recreating its
     * VirtualDisplay (which would migrate the task back onto Display 0).
     */
    public void applyOrientationCommands(int displayId, int orientationMode) {
        if (displayId <= 0) return;
        boolean ignore = DisplayOrientationPolicy.shouldIgnoreOrientationRequest(orientationMode);
        boolean ignoreApplied = services.setIgnoreOrientationRequest(displayId, ignore);
        int appliedCommands = runOrientationCommands(displayId, orientationMode);
        logOrientationMode("switch", displayId, orientationMode, ignore, ignoreApplied, appliedCommands);
    }

    /**
     * Runs the {@code cmd window ...} pins for {@code orientationMode} and returns how many succeeded.
     *
     * <p>The forced directions carry their own {@code user-rotation lock}. The legacy ignore mode issues
     * no command unless the display is still turned by a previous "follow the app" session, in which
     * case it is pinned back to rotation 0 — releasing {@code ignoreOrientationRequest} alone does not
     * un-rotate a display the platform already turned.
     */
    private int runOrientationCommands(int displayId, int orientationMode) {
        String[][] commands = DisplayOrientationPolicy.rotationCommands(displayId, orientationMode);
        if (commands == null) {
            commands = DisplayOrientationPolicy.rotationResetCommands(
                    displayId, orientationMode, pollDisplayRotation(displayId));
        }
        if (commands == null) return 0;
        int applied = 0;
        for (String[] argv : commands) {
            ShellCommand.Result result = ShellCommand.runWithTimeout(argv, 2000L);
            boolean ok = result != null && result.isSuccess();
            if (ok) applied++;
            System.out.println("OPALDESK_DISPLAY_ORIENTATION displayId=" + displayId
                    + " mode=" + orientationModeName(orientationMode)
                    + " cmd=" + String.join(" ", argv)
                    + " ok=" + ok);
        }
        return applied;
    }

    /** One line per creation and per mode switch so a device log explains the whole orientation chain. */
    private void logOrientationMode(
            String phase, int displayId, int orientationMode, boolean ignore, boolean ignoreApplied,
            int appliedCommands) {
        Integer flags = displayFlagsById.get(displayId);
        System.out.println("OPALDESK_ORIENT mode=" + orientationModeName(orientationMode)
                + " display=" + displayId
                + " ignore=" + (ignore ? 1 : 0)
                + " ignoreOk=" + (ignoreApplied ? 1 : 0)
                + " flags=0x" + ((flags != null) ? Integer.toHexString(flags) : "?")
                + " cmds=" + appliedCommands
                + " phase=" + phase);
    }

    /**
     * Records the package's orientation mode and installs the matching {@code platform_compat} set:
     * "follow the app" needs the app's own request to survive, so the two changes that override it are
     * released instead of enabled. Called for every open/mode-switched window, hence idempotent.
     */
    @Override
    public void applyAppOrientationCompat(String pkg, int orientationMode) {
        if (pkg == null || pkg.isEmpty()) return;
        int mode = BridgeProtocol.normalizeOrientationMode(orientationMode);
        orientationModeByPackage.put(pkg, mode);
        orientationCompat.ensureApplied(Build.VERSION.SDK_INT, pkg, mode);
    }

    /** The mode last pushed for {@code pkg}; a launch before the first push keeps the legacy default. */
    private int orientationModeForPackage(String pkg) {
        Integer mode = (pkg != null) ? orientationModeByPackage.get(pkg) : null;
        return (mode != null) ? mode : BridgeProtocol.ORIENTATION_IGNORE;
    }

    /**
     * The app's own declared orientation request for its current activity, as a {@code Surface.ROTATION_*}
     * quarter turn ({@code -1} when the app accepts any direction or cannot be inspected).
     *
     * <p>Only read by the rescue probe, never to rotate anything: the platform owns that decision.
     */
    @Override
    public int probeAppRequestedRotation(String pkg, String cls, int userId) {
        if (services.context == null || !PackagePolicy.isValidPackageName(pkg)) return -1;
        try {
            PackageManager pm = services.context.getPackageManager();
            ComponentName component = PackagePolicy.isValidClassName(cls)
                    ? new ComponentName(pkg, cls)
                    : services.resolveLaunchComponentForUser(pkg, Math.max(0, userId));
            if (component == null) return -1;
            android.content.pm.ActivityInfo info = pm.getActivityInfo(component, 0);
            return OrientationRescuePolicy.requestedRotationForScreenOrientation(info.screenOrientation);
        } catch (RuntimeException | PackageManager.NameNotFoundException unavailable) {
            return -1;
        }
    }

    /** {@code persist.opaldesk.orientation_rescue=1} arms the restart-the-app rescue path. */
    @Override
    public boolean isOrientationRescueEnabled() {
        Boolean cached = orientationRescueEnabled;
        if (cached == null) {
            cached = readBooleanProperty(PROP_ORIENTATION_RESCUE);
            orientationRescueEnabled = cached;
        }
        return cached;
    }

    /**
     * Same opt-in mechanism as the {@code daemon/input} toggles: a system property so a build can be
     * exercised on a device without a new protocol transaction. Defaults to off.
     */
    private static boolean readBooleanProperty(String name) {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            Object value = props.getMethod("get", String.class, String.class).invoke(null, name, "0");
            if (value instanceof String) {
                String text = ((String) value).trim();
                return "1".equals(text) || "true".equalsIgnoreCase(text);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Plain JVM unit tests and ROMs without the hidden class: keep the documented default.
        }
        return false;
    }

    public void shutdown() {
        taskLocalStatusInset.detachAll();
        ownedDisplayWidths.clear();
        virtualDisplaysById.clear();
        displayFlagsById.clear();
        orientationModeByPackage.clear();
        trustedByDisplayId.clear();
        statusBarInset.detachAll();
        orientationCompat.resetAllApplied(Build.VERSION.SDK_INT);
    }

    // ---- VirtualDisplayPool.DisplayDriver ----

    @Override
    public CreatedDisplay createVirtualDisplay(
            String name, int width, int height, int dpi, int orientationMode,
            float fps, Object surfaceObj, boolean allowSecure) {
        if (!(surfaceObj instanceof Surface) || services.displayManager == null) return null;
        Surface surface = (Surface) surfaceObj;
        if (!surface.isValid()) return null;

        if (Build.VERSION.SDK_INT >= 30) {
            try {
                surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
            } catch (RuntimeException ignored) {
            }
        }

        int secBit = allowSecure ? BridgeProtocol.VD_FLAG_SECURE : 0;
        int dcor = BridgeProtocol.VD_FLAG_DESTROY_CONTENT_ON_REMOVAL;
        // Prefer VD_FLAGS_TRUSTED_FOCUS (0x04449: includes OWN_FOCUS, omits STEAL_TOP_FOCUS_DISABLED)
        // so both Display 0 (host IME bridge / Dock) and each OpalWin-* maintain independent
        // mCurrentFocus simultaneously — opening the host soft keyboard never strips cursor focus
        // from the managed app, while tapping inside the app still registers IMMS client requests.
        int[] candidates = allowSecure
                ? new int[]{
                        BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | dcor | secBit,
                        BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | dcor,
                        BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | secBit,
                        BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS,
                        BridgeProtocol.VD_FLAGS_TRUSTED_IME | dcor | secBit,
                        BridgeProtocol.VD_FLAGS_TRUSTED_IME | dcor,
                        BridgeProtocol.VD_FLAGS_BASE_PUBLIC | dcor | secBit,
                        BridgeProtocol.VD_FLAGS_BASE_PUBLIC | secBit,
                        BridgeProtocol.VD_FLAGS_BASE_PUBLIC
                }
                : new int[]{
                        BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | dcor,
                        BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS,
                        BridgeProtocol.VD_FLAGS_TRUSTED_IME | dcor,
                        BridgeProtocol.VD_FLAGS_TRUSTED_IME,
                        BridgeProtocol.VD_FLAGS_BASE_PUBLIC | dcor,
                        BridgeProtocol.VD_FLAGS_BASE_PUBLIC
                };

        // Every managed display is created rotation-capable: VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT
        // is baked in at creation and the platform reads it only then, so adding it later (or on mode
        // switch) is inert. The orientation mode is therefore a pure runtime property; see
        // DisplayOrientationPolicy.vdFlags for why the flag cannot leak rotation into the pinned modes.
        for (int i = 0; i < candidates.length; i++) {
            candidates[i] = DisplayOrientationPolicy.vdFlags(candidates[i]);
        }

        float vdRefreshRate = (fps > 60.5f) ? fps : 0f;
        int[] chosenFlags = new int[1];
        VirtualDisplay vd = null;
        VirtualDisplayProvider customProvider = this.customVirtualDisplayProvider;
        if (customProvider != null) {
            for (int candFlags : candidates) {
                VirtualDisplay customVd = customProvider.createVirtualDisplay(
                        name, width, height, dpi, candFlags, vdRefreshRate, surface);
                if (customVd != null && customVd.getDisplay() != null) {
                    vd = customVd;
                    chosenFlags[0] = candFlags;
                    break;
                }
            }
        }
        if (vd == null) {
            vd = VirtualDisplayFactory.createWithFlagFallback(
                    services.displayManager, name, width, height, dpi, candidates, vdRefreshRate, surface, chosenFlags);
        }
        if (vd == null || vd.getDisplay() == null) {
            System.err.println("OPALDESK_VD_CREATE_FAIL name=" + name
                    + " size=" + width + "x" + height + "@" + dpi + "dpi allowSecure=" + allowSecure);
            return null;
        }

        Display disp = vd.getDisplay();
        int displayId = disp.getDisplayId();
        String uniqueId = VirtualDisplayFactory.getUniqueId(disp);
        boolean isTrusted = VirtualDisplayFactory.resolveTrusted(vd,
                (chosenFlags[0] & BridgeProtocol.VD_FLAG_TRUSTED) != 0);
        int effectiveImePolicy = isTrusted
                ? desiredWindowImePolicy
                : BridgeProtocol.DISPLAY_IME_POLICY_FALLBACK_DISPLAY;
        trustedByDisplayId.put(displayId, isTrusted);
        ownedDisplayWidths.put(displayId, width);
        virtualDisplaysById.put(displayId, vd);
        displayFlagsById.put(displayId, chosenFlags[0]);
        System.out.println("OPALDESK_VD_CREATED name=" + name
                + " displayId=" + displayId
                + " size=" + width + "x" + height + "@" + dpi + "dpi"
                + " flags=0x" + Integer.toHexString(chosenFlags[0])
                + " trusted=" + isTrusted + " imePolicy=" + imePolicyName(effectiveImePolicy)
                + " uid=" + (uniqueId != null ? uniqueId : "")
                + " orientation=" + orientationModeName(orientationMode));
        // Use DISPLAY_IME_POLICY_LOCAL on physical external monitors, physical keyboards, ALWAYS_LOCAL,
        // or cast bridge IME so the system IME renders natively inside the trusted OpalWin-* display;
        // use DISPLAY_IME_POLICY_FALLBACK_DISPLAY for Display 0 touch-only local DeX or explicit FALLBACK_HOST.
        boolean createdIgnore = DisplayOrientationPolicy.shouldIgnoreOrientationRequest(orientationMode);
        boolean createdIgnoreApplied = services.configureVirtualDisplayWindowing(
                displayId, effectiveImePolicy, createdIgnore);
        statusBarInset.attach(disp, 1);
        int createdCommands = runOrientationCommands(displayId, orientationMode);
        logOrientationMode("create", displayId, orientationMode,
                createdIgnore, createdIgnoreApplied, createdCommands);
        return new CreatedDisplay(vd, displayId, uniqueId);
    }

    @Override
    public void resizeVirtualDisplay(Object handle, int width, int height, int dpi) {
        resizeAndVerify(handle, width, height, dpi);
    }

    @Override
    public boolean resizeAndVerify(Object handle, int width, int height, int dpi) {
        if (!(handle instanceof VirtualDisplay)) return false;
        VirtualDisplay vd = (VirtualDisplay) handle;
        Display disp = vd.getDisplay();
        Surface savedSurface = vd.getSurface();
        int displayId = (disp != null) ? disp.getDisplayId() : -1;
        try {
            PerDisplayInputRouter router = inputRouter;
            if (router != null && !displayMatchesSpec(disp, width, height, dpi)) {
                router.cancelMotionsForDisplay(displayId);
            }
            VirtualDisplayResizeCoordinator.ResizeOutcome outcome =
                    VirtualDisplayResizeCoordinator.performResize(
                            Build.VERSION.SDK_INT,
                            width,
                            height,
                            dpi,
                            new VirtualDisplayResizeCoordinator.ResizeAdapter() {
                                @Override
                                public boolean hasValidAttachedSurface() {
                                    return savedSurface != null && savedSurface.isValid();
                                }

                                @Override
                                public boolean matchesTargetSpec(int targetW, int targetH, int targetDpi) {
                                    return displayMatchesSpec(disp, targetW, targetH, targetDpi);
                                }

                                @Override
                                public void detachSurface() {
                                    vd.setSurface(null);
                                }

                                @Override
                                public boolean isDisplayStateOff() {
                                    return disp != null && disp.getState() == Display.STATE_OFF;
                                }

                                @Override
                                public void applyResize(int targetW, int targetH, int targetDpi) {
                                    vd.resize(targetW, targetH, targetDpi);
                                }

                                @Override
                                public void reattachSurface() {
                                    if (savedSurface != null && savedSurface.isValid()) {
                                        vd.setSurface(savedSurface);
                                    }
                                }

                                @Override
                                public void sleepMs(long ms) {
                                    if (ms > 0L) {
                                        SystemClock.sleep(ms);
                                    }
                                }

                                @Override
                                public long uptimeMs() {
                                    return SystemClock.uptimeMillis();
                                }
                            });
            if (outcome.usedOffSurfacePath) {
                System.out.println("OPALDESK_VD_RESIZE_OFF_SURFACE displayId=" + displayId
                        + " size=" + width + "x" + height + "@" + dpi + "dpi"
                        + " off=" + outcome.observedStateOff + "(" + outcome.stateOffElapsedMs + "ms)"
                        + " spec=" + outcome.observedTargetSpec + "(" + outcome.resizeAppliedElapsedMs + "ms)");
            }
            long deadline = SystemClock.uptimeMillis() + 64L;
            while (!displayMatchesSpec(disp, width, height, dpi) && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(4L);
            }
            boolean verified = displayMatchesSpec(disp, width, height, dpi);
            if (verified && trustedByDisplayId.containsKey(displayId)) {
                services.verifyVirtualDisplayDecorPolicy(displayId);
                ownedDisplayWidths.put(displayId, width);
                taskLocalStatusInset.resize(displayId, width);
            }
            return verified;
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_VD_RESIZE_WARN: " + e.getMessage());
            return false;
        }
    }

    private static boolean displayMatchesSpec(Display disp, int width, int height, int dpi) {
        if (disp == null) return false;
        try {
            Display.Mode mode = disp.getMode();
            if (mode == null
                    || mode.getPhysicalWidth() != width
                    || mode.getPhysicalHeight() != height) {
                return false;
            }
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            disp.getRealMetrics(dm);
            return dm.densityDpi == dpi;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    @Override
    public void setVirtualDisplaySurface(Object handle, Object surfaceObj) {
        if (!(handle instanceof VirtualDisplay)) return;
        Surface surf = (surfaceObj instanceof Surface) ? (Surface) surfaceObj : null;
        try {
            ((VirtualDisplay) handle).setSurface(surf);
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_VD_SET_SURF_WARN: " + e.getMessage());
        }
    }

    @Override
    public void setSurfaceFrameRate(Object surfaceObj, float fps) {
        if (Build.VERSION.SDK_INT < 30 || !(surfaceObj instanceof Surface)) return;
        Surface surf = (Surface) surfaceObj;
        if (!surf.isValid()) return;
        try {
            // Always use FRAME_RATE_COMPATIBILITY_DEFAULT so Android 12–17 LTPO / VRR displays can
            // scale down to 30–60Hz on static reading/note pages instead of pinning 120Hz hardware lock.
            surf.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT);
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void releaseVirtualDisplay(Object handle, int displayId) {
        ownedDisplayWidths.remove(displayId);
        virtualDisplaysById.remove(displayId);
        displayFlagsById.remove(displayId);
        taskLocalStatusInset.detach(displayId);
        trustedByDisplayId.remove(displayId);
        statusBarInset.detach(displayId);
        if (!(handle instanceof VirtualDisplay)) return;
        VirtualDisplay vd = (VirtualDisplay) handle;
        try {
            vd.setSurface(null);
        } catch (RuntimeException ignored) {
        }
        try {
            vd.release();
        } catch (RuntimeException e) {
            System.err.println("OPALDESK_VD_RELEASE_WARN id=" + displayId + ": " + e.getMessage());
        }
    }

    @Override
    public byte[] captureTaskSnapshotBytes(int taskId) {
        return taskApi.captureTaskSnapshotJpeg(taskId);
    }

    // ---- CompositorEngine.AppRuntimeBridge ----

    @Override
    public String resolveAppLabel(String pkg) {
        return resolveAppLabel(pkg, UserProfileAppPolicy.PRIMARY_USER_ID);
    }

    @Override
    public String resolveAppLabel(String pkg, int userId) {
        return services.resolveAppLabelForUser(pkg, userId);
    }

    @Override
    public String resolveProfileType(int userId) {
        return services.resolveProfileTypeForUser(userId);
    }

    @Override
    public boolean supportsIndependentLaunch(String pkg, String cls, int userId) {
        // If metadata cannot be verified for the target user, fail closed.
        try {
            Intent intent = resolveSafeLaunchIntent(pkg, cls, userId);
            if (intent == null || intent.getComponent() == null || userId != 0) return false;
            android.content.pm.ActivityInfo info = services.context.getPackageManager().getActivityInfo(intent.getComponent(), 0);
            return (info.launchMode == android.content.pm.ActivityInfo.LAUNCH_MULTIPLE ||
                    info.launchMode == android.content.pm.ActivityInfo.LAUNCH_SINGLE_TOP)
                    && info.documentLaunchMode != android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_NEVER
                    && info.documentLaunchMode != android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING;
        } catch (Exception e) { return false; }
    }

    @Override
    public int launchIndependentFullscreenApp(String pkg, String cls, int userId, int displayId, int ownedTaskId) {
        if (displayId <= 0 || PackagePolicy.isBlockedWindowPkg(pkg)) return CompositorEngine.LAUNCH_REJECTED;
        int existing = taskApi.findExactTaskOnDisplay(displayId, pkg, userId);
        if (existing > 0 && (ownedTaskId <= 0 || existing == ownedTaskId)) {
            services.focusDisplay(displayId);
            return existing;
        }
        if (ownedTaskId > 0) {
            TaskApiAdapter.TaskCandidate owned = taskApi.inspectTaskById(ownedTaskId);
            if (owned != null && owned.displayId != displayId) {
                if (!taskApi.matchesTaskIdentity(ownedTaskId, pkg, userId)) return CompositorEngine.LAUNCH_REJECTED;
                taskApi.moveRootTaskToDisplay(ownedTaskId, displayId);
                if (taskApi.findExactTaskOnDisplay(displayId, pkg, userId) == ownedTaskId) return ownedTaskId;
                return CompositorEngine.LAUNCH_REJECTED;
            }
        }
        if (!supportsIndependentLaunch(pkg, cls, userId)) return CompositorEngine.LAUNCH_REJECTED;
        Intent intent = resolveSafeLaunchIntent(pkg, cls, userId);
        if (intent == null) return CompositorEngine.LAUNCH_REJECTED;
        // Never recycle another package task, use CLEAR_TASK, or fall back to global task lookup.
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        Bundle opts = TaskApiAdapter.makeFullscreenLaunchOptions(displayId).toBundle();
        if (!startActivityWithAmFallback(intent, opts, displayId, false, userId)) return CompositorEngine.LAUNCH_REJECTED;
        for (int i = 0; i < 10; i++) {
            int task = taskApi.findExactTaskOnDisplay(displayId, pkg, userId);
            if (task > 0) { services.focusDisplay(displayId); return task; }
            SystemClock.sleep(50L);
        }
        return CompositorEngine.LAUNCH_REJECTED;
    }

    @Override
    public int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId) {
        return launchOrMoveFullscreenApp(pkg, cls, UserProfileAppPolicy.PRIMARY_USER_ID, displayId, existingTaskId);
    }

    @Override
    public int launchOrMoveFullscreenApp(String pkg, String cls, int userId, int displayId, int existingTaskId) {
        if (displayId <= 0 || PackagePolicy.isBlockedWindowPkg(pkg)) return -1;
        int safeUserId = Math.max(0, userId);
        orientationCompat.ensureApplied(Build.VERSION.SDK_INT, pkg, orientationModeForPackage(pkg));
        Bundle launchOpts = TaskApiAdapter.makeFullscreenLaunchOptions(displayId).toBundle();

        // Fast path: task is already alive on this VirtualDisplay (e.g. waking from minimize).
        // NEVER call startActivityFromRecents() here: on ColorOS / OEM ROMs it invokes
        // moveTaskToFront on Display 0 and hijacks the host phone screen over DesktopActivity!
        int existingOnTarget = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        if (existingOnTarget > 0) {
            if (taskApi.findTopVisibleTaskIdOnDisplay(displayId, pkg, safeUserId) == existingOnTarget) {
                services.focusDisplay(displayId);
                System.out.println("OPALDESK_LAUNCH_FOCUS_OK pkg=" + pkg + " user=" + safeUserId
                        + " displayId=" + displayId + " tid=" + existingOnTarget);
                reconcileTaskLocalInset(displayId, existingOnTarget);
                return existingOnTarget;
            }
        }

        ResolvedLaunchIntent resolvedLaunch = resolveLaunchIntentInfo(pkg, cls, safeUserId);
        if (resolvedLaunch == null) {
            System.err.println("OPALDESK_LAUNCH_NO_INTENT pkg=" + pkg + " user=" + safeUserId
                    + " cls=" + cls + " displayId=" + displayId);
            return existingOnTarget > 0 ? existingOnTarget : CompositorEngine.LAUNCH_REJECTED;
        }
        Intent launchIntent = resolvedLaunch.intent;

        // When launching an explicit non-launcher sub-activity (e.g. Wi-Fi / Bluetooth settings),
        // avoid pulling an unrelated background task for the same package (which often has a
        // different taskAffinity, e.g. com.android.settings.root) onto this VirtualDisplay.
        TaskApiAdapter.TaskCandidate candidate = (existingTaskId > 0 || resolvedLaunch.isExplicitSubActivity)
                ? null
                : taskApi.findTaskCandidateForPackage(pkg, safeUserId);
        int candidateTid = (existingTaskId > 0)
                ? existingTaskId
                : (candidate != null ? candidate.taskId : -1);
        int candidateDisplayId = (candidate != null) ? candidate.displayId : -1;
        String preCleanReason = (candidate != null) ? candidate.cleanLaunchReason : null;
        boolean cleanedBeforeLaunch = false;
        if (TaskLaunchPolicy.shouldCleanLaunchBeforeReparent(
                existingTaskId,
                resolvedLaunch.isExplicitSubActivity,
                candidateTid,
                existingOnTarget,
                candidateDisplayId,
                preCleanReason)) {
            // Tasks running in ActivityEmbedding or letterbox/size-compat mode on Display 0 can
            // retain Display-0 input-region / letterbox detector state if reparented directly onto
            // a VirtualDisplay, causing single taps outside the stale Display-0 strip to be
            // rewritten to ACTION_CANCEL. Remove the stale Display-0 task and cold-launch cleanly.
            System.out.println("OPALDESK_LAUNCH_CLEAN_EMBEDDED_TASK pkg=" + pkg + " user=" + safeUserId
                    + " oldTid=" + candidateTid + " srcDisplay=" + candidateDisplayId
                    + " dstDisplay=" + displayId + " reason=" + preCleanReason);
            taskApi.removeTask(candidateTid);
            SystemClock.sleep(80L);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
            cleanedBeforeLaunch = true;
        } else if (candidateTid > 0 && candidateTid != existingOnTarget) {
            taskApi.moveRootTaskToDisplay(candidateTid, displayId);
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (!startActivityWithAmFallback(launchIntent, launchOpts, displayId, cleanedBeforeLaunch, safeUserId)) {
            System.err.println("OPALDESK_LAUNCH_START_FAIL pkg=" + pkg + " user=" + safeUserId
                    + " displayId=" + displayId);
            if (candidateTid <= 0 && existingOnTarget <= 0) {
                int landed = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
                return landed > 0 ? landed : CompositorEngine.LAUNCH_REJECTED;
            }
            return existingOnTarget;
        }
        services.focusDisplay(displayId);
        SystemClock.sleep(60L);
        int topTid = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        // On ColorOS / OEM ROMs where a background Display-0 task refuses to reparent via moveRootTaskToDisplay,
        // remove the stale Display-0 task and cold-launch directly into the target VirtualDisplay.
        if (topTid <= 0 && candidateTid > 0 && candidateTid != existingOnTarget && !cleanedBeforeLaunch) {
            taskApi.removeTask(candidateTid);
            SystemClock.sleep(80L);
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivityWithAmFallback(launchIntent, launchOpts, displayId, true, safeUserId);
            services.focusDisplay(displayId);
            SystemClock.sleep(80L);
            topTid = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        } else if (topTid > 0 && !cleanedBeforeLaunch && existingTaskId <= 0 && candidateTid > 0 && candidateDisplayId <= 0) {
            TaskApiAdapter.TaskCandidate landed = taskApi.inspectTaskById(topTid);
            String landedReason = (landed != null) ? landed.cleanLaunchReason : null;
            if (TaskLaunchPolicy.shouldCleanLaunchAfterRecycle(
                    cleanedBeforeLaunch, existingTaskId, candidateTid, candidateDisplayId, topTid, landedReason)) {
                System.out.println("OPALDESK_LAUNCH_CLEAN_RECYCLED_TASK pkg=" + pkg + " user=" + safeUserId
                        + " oldTid=" + topTid + " dstDisplay=" + displayId + " reason=" + landedReason);
                taskApi.removeTask(topTid);
                SystemClock.sleep(80L);
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK);
                startActivityWithAmFallback(launchIntent, launchOpts, displayId, true, safeUserId);
                services.focusDisplay(displayId);
                SystemClock.sleep(80L);
                topTid = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
            }
        }
        int resolvedTid = (topTid > 0) ? topTid
                : (existingOnTarget > 0 ? existingOnTarget : taskApi.findRunningOrRecentTaskForPackage(pkg, safeUserId));
        System.out.println("OPALDESK_LAUNCH_START_OK pkg=" + pkg + " user=" + safeUserId
                + " displayId=" + displayId + " tid=" + resolvedTid);
        reconcileTaskLocalInset(displayId, resolvedTid);
        return resolvedTid;
    }

    @Override
    public int relaunchFreshFullscreenApp(String pkg, String cls, int displayId) {
        return relaunchFreshFullscreenApp(pkg, cls, UserProfileAppPolicy.PRIMARY_USER_ID, displayId);
    }

    @Override
    public int relaunchFreshFullscreenApp(String pkg, String cls, int userId, int displayId) {
        if (displayId <= 0 || PackagePolicy.isBlockedWindowPkg(pkg)) return -1;
        int safeUserId = Math.max(0, userId);
        orientationCompat.ensureApplied(Build.VERSION.SDK_INT, pkg, orientationModeForPackage(pkg));
        Bundle launchOpts = TaskApiAdapter.makeFullscreenLaunchOptions(displayId).toBundle();
        Intent launchIntent = resolveSafeLaunchIntent(pkg, cls, safeUserId);
        if (launchIntent == null) {
            System.err.println("OPALDESK_RELOAD_NO_INTENT pkg=" + pkg + " user=" + safeUserId
                    + " cls=" + cls + " displayId=" + displayId);
            return -1;
        }
        launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TASK
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (!startActivityWithAmFallback(launchIntent, launchOpts, displayId, true, safeUserId)) {
            System.err.println("OPALDESK_RELOAD_START_FAIL pkg=" + pkg + " user=" + safeUserId
                    + " displayId=" + displayId);
            return -1;
        }
        services.focusDisplay(displayId);
        SystemClock.sleep(100L);
        int topTid = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        int resolvedTid = (topTid > 0) ? topTid : taskApi.findRunningOrRecentTaskForPackage(pkg, safeUserId);
        System.out.println("OPALDESK_RELOAD_FRESH_OK pkg=" + pkg + " user=" + safeUserId
                + " displayId=" + displayId + " tid=" + resolvedTid);
        reconcileTaskLocalInset(displayId, resolvedTid);
        return resolvedTid;
    }

    @Override
    public int launchExplicitActivityOnDisplay(String pkg, String cls, int displayId) {
        return launchExplicitActivityOnDisplay(pkg, cls, UserProfileAppPolicy.PRIMARY_USER_ID, displayId);
    }

    @Override
    public int launchExplicitActivityOnDisplay(String pkg, String cls, int userId, int displayId) {
        if (displayId <= 0 || PackagePolicy.isBlockedWindowPkg(pkg)) return -1;
        int safeUserId = Math.max(0, userId);
        orientationCompat.ensureApplied(Build.VERSION.SDK_INT, pkg, orientationModeForPackage(pkg));
        Bundle launchOpts = TaskApiAdapter.makeFullscreenLaunchOptions(displayId).toBundle();
        Intent launchIntent = resolveSafeLaunchIntent(pkg, cls, safeUserId);
        if (launchIntent == null) {
            System.err.println("OPALDESK_LAUNCH_EXPLICIT_NO_INTENT pkg=" + pkg + " user=" + safeUserId
                    + " cls=" + cls + " displayId=" + displayId);
            return taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        }
        launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        if (!startActivityWithAmFallback(launchIntent, launchOpts, displayId, false, safeUserId)) {
            System.err.println("OPALDESK_LAUNCH_EXPLICIT_FAIL pkg=" + pkg + " user=" + safeUserId
                    + " cls=" + cls + " displayId=" + displayId);
            return taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        }
        services.focusDisplay(displayId);
        SystemClock.sleep(60L);
        int topTid = taskApi.findTopTaskIdOnDisplay(displayId, pkg, safeUserId);
        int resolvedTid = (topTid > 0) ? topTid : taskApi.findRunningOrRecentTaskForPackage(pkg, safeUserId);
        System.out.println("OPALDESK_LAUNCH_EXPLICIT_OK pkg=" + pkg + " user=" + safeUserId
                + " cls=" + cls + " displayId=" + displayId + " tid=" + resolvedTid);
        reconcileTaskLocalInset(displayId, resolvedTid);
        return resolvedTid;
    }

    private void reconcileTaskLocalInset(int displayId, int taskId) {
        Integer width = ownedDisplayWidths.get(displayId);
        if (width != null && statusBarInset.requiresTaskLocalFallback()
                && Boolean.TRUE.equals(trustedByDisplayId.get(displayId))) {
            taskLocalStatusInset.reconcile(displayId, taskId, width);
        }
    }

    /**
     * Launches an Activity via {@code IActivityTaskManager.startActivity[AsUser]} and falls back to
     * {@code am start [--user <userId>] --display <id> --windowingMode 1} if an OEM ROM rejects
     * direct hidden-API Binder calls.
     */
    private boolean startActivityWithAmFallback(
            Intent launchIntent, Bundle launchOpts, int displayId, boolean clearTask, int userId) {
        return services.startActivityAsShellWithAmFallback(launchIntent, launchOpts, displayId, clearTask, userId);
    }

    @Override
    public int findTopTaskIdOnDisplay(int displayId, String expectedPkg) {
        return taskApi.findTopTaskIdOnDisplay(displayId, expectedPkg);
    }

    @Override
    public int findTopTaskIdOnDisplay(int displayId, String expectedPkg, int userId) {
        return taskApi.findTopTaskIdOnDisplay(displayId, expectedPkg, Math.max(0, userId));
    }

    /** Negative means the OEM task service did not expose a trustworthy current location. */
    public int inspectTaskDisplayId(int taskId) {
        if (taskId <= 0) return -1;
        TaskApiAdapter.TaskCandidate candidate = taskApi.inspectTaskById(taskId);
        return candidate == null ? -1 : candidate.displayId;
    }

    @Override
    public List<Integer> findAllTaskIdsOnDisplay(int displayId) {
        return taskApi.findAllTaskIdsOnDisplay(displayId);
    }

    @Override
    public int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg) {
        return taskApi.findTopVisibleTaskIdOnDisplay(displayId, expectedPkg);
    }

    @Override
    public int findOwnedVisibleTask(int displayId, String pkg, int userId, int ownedTaskId) {
        return taskApi.findExactVisibleTaskOnDisplay(displayId, pkg, userId, ownedTaskId);
    }

    @Override
    public boolean taskIdentityMatches(int taskId, String pkg, int userId) {
        return taskApi.matchesTaskIdentity(taskId, pkg, userId);
    }

    @Override
    public int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg, int userId) {
        return taskApi.findTopVisibleTaskIdOnDisplay(displayId, expectedPkg, Math.max(0, userId));
    }

    /**
     * Returns the foreground user app package on {@code displayId} (e.g. Display 0 for Handoff),
     * filtering out the current Home launcher and blocked system/self packages.
     */
    public String findTopVisibleUserAppPackageOnDisplay(int displayId) {
        String pkg = taskApi.findTopVisiblePackageOnDisplay(displayId);
        if (pkg == null || pkg.isEmpty() || PackagePolicy.isBlockedWindowPkg(pkg)) {
            return "";
        }
        String homePkg = resolveDefaultHomePackage();
        if (!homePkg.isEmpty() && homePkg.equals(pkg)) {
            return "";
        }
        return pkg;
    }

    private String resolveDefaultHomePackage() {
        if (services.context == null) return "";
        try {
            PackageManager pm = services.context.getPackageManager();
            Intent homeIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo ri = pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null) {
                return ri.activityInfo.packageName;
            }
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    @Override
    public boolean isTaskRunningWithActivities(int taskId, int displayId) {
        return taskApi.isTaskRunningWithActivities(taskId, displayId);
    }

    @Override
    public Set<Integer> collectAliveTaskIds() {
        return taskApi.collectAliveTaskIds();
    }

    @Override
    public void removeTask(int taskId) {
        taskApi.removeTask(taskId);
    }

    @Override
    public void forceStopPackage(String pkg) {
        forceStopPackage(pkg, UserProfileAppPolicy.PRIMARY_USER_ID);
    }

    @Override
    public void forceStopPackage(String pkg, int userId) {
        if (PackagePolicy.isBlockedWindowPkg(pkg)) return;
        int safeUserId = Math.max(0, userId);
        if (safeUserId > 0) {
            ShellCommand.runOutput("am", "force-stop", "--user", String.valueOf(safeUserId), pkg);
        } else {
            ShellCommand.runOutput("am", "force-stop", pkg);
        }
        SystemClock.sleep(150L);
    }

    @Override
    public void focusDisplay(int displayId) {
        if (displayId > 0) {
            services.focusDisplay(displayId);
        }
    }

    @Override
    public void onAllClientSurfacesDetached() {
        Runnable listener = allSurfacesDetachedListener;
        if (listener != null) {
            listener.run();
        }
    }

    @Override
    public void onDisplayReleased(int displayId) {
        PerDisplayInputRouter router = inputRouter;
        if (router != null && displayId > 0) {
            router.releaseDisplayResources(displayId);
        }
    }

    @Override
    public void releaseSurfaceHandle(Object surface) {
        if (surface instanceof Surface) {
            try {
                ((Surface) surface).release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public int getHostDisplayDpi() {
        int[] metrics = services.getPrimaryDisplayMetrics();
        return (metrics != null && metrics.length >= 3 && metrics[2] > 0) ? metrics[2] : 0;
    }

    @Override
    public void applyDisplayOrientation(int displayId, int orientationMode) {
        applyOrientationCommands(displayId, orientationMode);
    }

    /**
     * Reads the live rotation of one managed VirtualDisplay. {@code DisplayInfo} is a cached read, so
     * polling it from a timer is cheap — and necessary, because layout only runs for windows that are
     * actually being drawn (a static or occluded window would otherwise never notice the app's
     * rotation request and its picture would stay stretched).
     */
    @Override
    public int pollDisplayRotation(int displayId) {
        VirtualDisplay vd = virtualDisplaysById.get(displayId);
        Display disp = (vd != null) ? vd.getDisplay() : null;
        if (disp == null) return -1;
        try {
            return DisplayGeometryUtil.normalizeRotation(disp.getRotation());
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    /**
     * Reads the live power state of one managed VirtualDisplay for the {@code OPALDESK_BG} dump. Read only:
     * the compositor never writes a display's power ({@code AndroidDisplayPowerHelper} addresses the built-in
     * panel exclusively), so a hosted App that stopped because the panel slept can be told apart from one the
     * pool hibernated.
     */
    @Override
    public String describeDisplayPower(int displayId) {
        VirtualDisplay vd = virtualDisplaysById.get(displayId);
        Display disp = (vd != null) ? vd.getDisplay() : null;
        if (disp == null) return "gone";
        try {
            int state = disp.getState();
            if (state == Display.STATE_ON) return "on";
            if (state == Display.STATE_OFF) return "off";
            return "state" + state;
        } catch (RuntimeException unavailable) {
            return "unknown";
        }
    }

    @Override
    public int[] getHostDisplaySize() {
        int[] metrics = services.getPrimaryDisplayMetrics();
        if (metrics == null || metrics.length < 2 || metrics[0] <= 0 || metrics[1] <= 0) return null;
        return new int[]{metrics[0], metrics[1]};
    }

    /**
     * Largest pixel count over every attached presentation display (issue #7 follow-up).
     *
     * <p>The primary panel is only the budget for the local {@code TextureView}: the same buffers are
     * also presented on an HDMI/USB-C host or an OpalCast client, which are routinely larger than the
     * phone. Our own {@code OpalWin-*} VirtualDisplays are excluded — their size is exactly what the
     * caller is about to clamp, so counting them would make the budget self-referential and let a
     * single oversized window lift its own ceiling.
     *
     * <p>Cached for {@link #PRESENTATION_BUDGET_TTL_MS} because the layout path runs once per drag
     * frame: a display hotplug cheaper than that changes nothing about a buffer that already exists.
     */
    @Override
    public long getPresentationPixelBudgetPx() {
        DisplayManager displayManager = services.displayManager;
        if (displayManager == null) return 0L;
        long now = SystemClock.uptimeMillis();
        long cachedAt = presentationBudgetAtMs;
        if (cachedAt != 0L && now >= cachedAt && (now - cachedAt) < PRESENTATION_BUDGET_TTL_MS) {
            return presentationBudgetPx;
        }
        long max = 0L;
        try {
            for (Display display : displayManager.getDisplays()) {
                if (display == null) continue;
                int displayId = display.getDisplayId();
                if (virtualDisplaysById.containsKey(displayId) || ownedDisplayWidths.containsKey(displayId)) {
                    continue;
                }
                android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
                display.getRealMetrics(metrics);
                long pixels = (long) metrics.widthPixels * (long) metrics.heightPixels;
                if (pixels > max) max = pixels;
            }
        } catch (RuntimeException unavailable) {
            max = 0L;
        }
        presentationBudgetPx = max;
        presentationBudgetAtMs = now;
        return max;
    }

    private static final class ResolvedLaunchIntent {
        final Intent intent;
        final boolean isExplicitSubActivity;

        ResolvedLaunchIntent(Intent intent, boolean isExplicitSubActivity) {
            this.intent = intent;
            this.isExplicitSubActivity = isExplicitSubActivity;
        }
    }

    private Intent resolveSafeLaunchIntent(String pkg, String cls, int userId) {
        ResolvedLaunchIntent info = resolveLaunchIntentInfo(pkg, cls, userId);
        return (info != null) ? info.intent : null;
    }

    private ResolvedLaunchIntent resolveLaunchIntentInfo(String pkg, String cls, int userId) {
        if (services.context == null || !PackagePolicy.isValidPackageName(pkg)) return null;
        int safeUserId = Math.max(0, userId);
        ComponentName launcherComp = services.resolveLaunchComponentForUser(pkg, safeUserId);
        Intent launcher = (launcherComp != null)
                ? new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(launcherComp)
                : services.context.getPackageManager().getLaunchIntentForPackage(pkg);
        if (cls != null && PackagePolicy.isValidClassName(cls)) {
            boolean isMainLauncher = launcherComp != null && cls.equals(launcherComp.getClassName());
            Intent explicit = isMainLauncher
                    ? new Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setComponent(new ComponentName(pkg, cls))
                    : new Intent(Intent.ACTION_MAIN)
                            .setComponent(new ComponentName(pkg, cls));
            if (services.canResolveActivityForUser(explicit, safeUserId)) {
                return new ResolvedLaunchIntent(explicit, !isMainLauncher);
            }
            if (safeUserId > 0) {
                // Allow explicit component launch in secondary profile even if ROM hides queryIntentActivities.
                return new ResolvedLaunchIntent(
                        new Intent(Intent.ACTION_MAIN)
                                .addCategory(Intent.CATEGORY_LAUNCHER)
                                .setComponent(new ComponentName(pkg, cls)),
                        false);
            }
        }
        return (launcher != null) ? new ResolvedLaunchIntent(launcher, false) : null;
    }
}
