package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DaemonConfig.PackagePolicy;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil.IntRect;
import io.github.lengsukq.opaldesk.daemon.WindowSnapGeometry;
import io.github.lengsukq.opaldesk.daemon.WindowSnapshot;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.DisplayOrientationPolicy;
import io.github.lengsukq.opaldesk.daemon.platform.OrientationRescuePolicy;
import io.github.lengsukq.opaldesk.daemon.platform.UserProfileAppPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * Core Wayland-style Universal Window Compositor Engine.
 *
 * <p>Delegates layout/Z-order mutations to {@link CompositorLayoutManager}, task reconciliation
 * and live display migration to {@link CompositorTaskReconciler}, and scene JSON serialization to
 * {@link CompositorSceneSerializer}, remaining 100% pure JVM unit-testable.
 */
public final class CompositorEngine {
    /** Both launch paths rejected a fresh task; unlike -1, this is not an unverified task lookup. */
    public static final int LAUNCH_REJECTED = -2;
    static final long WIDGET_ACTION_WAIT_MS = 6000L;

    /** Immutable {@code (pkg, userId)} pair identifying a managed window's app instance. */
    public static final class WindowAppTarget {
        public final String pkg;
        public final int userId;

        public WindowAppTarget(String pkg, int userId) {
            this.pkg = (pkg != null) ? pkg : "";
            this.userId = Math.max(0, userId);
        }

        public String appKey() {
            return UserProfileAppPolicy.formatAppKey(pkg, userId);
        }
    }

    /**
     * Refits direction-managed maximized/fullscreen windows when the host canvas rotates.
     *
     * <p>The per-app orientation mode ({@link BridgeProtocol#ORIENTATION_*}) is the decision layer: an app
     * on the default {@code ORIENTATION_IGNORE} is never refitted by an app request, which is what keeps
     * a window from changing shape behind the user's back. The global follow-app toggle stays a user veto
     * on top of it.
     */
    public void refitAppOrientationWindows() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (BridgeProtocol.PRES_FLOATING.equals(ws.presentation) || !layoutManager.canFollowOrientationLocked(ws)) continue;
                if (!followsAppOrientation(ws)) continue;
                int direction = config.isFollowAppOrientation() && !ws.manualOrientationOverride
                        && ws.orientationRequest != Integer.MIN_VALUE
                        ? AppOrientationPolicy.direction(ws.orientationRequest) : AppOrientationPolicy.FREE;
                layoutManager.applyAppOrientationLocked(ws, direction == AppOrientationPolicy.KEEP ? AppOrientationPolicy.FREE : direction,
                        System.currentTimeMillis(), pending);
            }
            if (pending.isEmpty()) return;
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
    }

    /**
     * {@code true} when this window's per-app mode is "follow the app", i.e. when an app-driven direction
     * request may reshape it. The default mode ({@code ORIENTATION_IGNORE}) keeps every window pinned to
     * the direction the user gave it.
     */
    private boolean followsAppOrientation(WindowSession ws) {
        return ws != null && ws.orientationMode == BridgeProtocol.ORIENTATION_FOLLOW_APP;
    }

    /**
     * Re-lays out every open window after the host canvas changed size (device rotation).
     *
     * <p>Deliberately separate from {@link #refitAppOrientationWindows()}: that path is the app-direction
     * layer, which skips floating windows and every {@code ORIENTATION_IGNORE} app on purpose. Rotation
     * also changes the canvas the frames live on, which is a compositing-layer fact and not an app
     * request — without this path a window keeps its old portrait rectangle on a landscape canvas and
     * hangs off the screen entirely.
     *
     * @param previousWidth  canvas width before the config update
     * @param previousHeight canvas height before the config update
     * @return {@code true} when at least one window frame moved or was resized. A call with an
     *         unchanged canvas is a no-op for both the windows and the state sequence.
     */
    public boolean refitWindowsForCanvasChange(int previousWidth, int previousHeight) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        int moved;
        synchronized (lock) {
            int canvasW = config.getCanvasWidth();
            int canvasH = config.getCanvasHeight();
            if (previousWidth <= 0 || previousHeight <= 0
                    || (previousWidth == canvasW && previousHeight == canvasH)) return false;
            moved = layoutManager.refitWindowsForCanvasChangeLocked(sessionsById.values(), pending);
            changed = moved > 0;
            if (changed) stateSeq.incrementAndGet();
            System.out.println("OPALDESK_CANVAS_REFIT prev=" + previousWidth + "x" + previousHeight
                    + " now=" + canvasW + "x" + canvasH
                    + " changed=" + (changed ? 1 : 0) + " resizes=" + pending.size()
                    + " windows=" + moved);
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
        return changed;
    }

    /** Platform bridge for launching/moving/removing fullscreen Android tasks on a displayId. */
    public interface AppRuntimeBridge {
        String resolveAppLabel(String pkg);
        default String resolveAppLabel(String pkg, int userId) { return resolveAppLabel(pkg); }
        default String resolveProfileType(int userId) { return UserProfileAppPolicy.classifyProfileType(userId, "", 0, ""); }
        int launchOrMoveFullscreenApp(String pkg, String cls, int displayId, int existingTaskId);
        default int launchOrMoveFullscreenApp(String pkg, String cls, int userId, int displayId, int existingTaskId) {
            return launchOrMoveFullscreenApp(pkg, cls, displayId, existingTaskId);
        }
        default int launchIndependentFullscreenApp(String pkg, String cls, int userId, int displayId, int ownedTaskId) {
            return LAUNCH_REJECTED;
        }
        default boolean supportsIndependentLaunch(String pkg, String cls, int userId) { return false; }
        default int findOwnedVisibleTask(int displayId, String pkg, int userId, int ownedTaskId) { return -1; }
        default boolean taskIdentityMatches(int taskId, String pkg, int userId) { return false; }
        default int relaunchFreshFullscreenApp(String pkg, String cls, int displayId) {
            return launchOrMoveFullscreenApp(pkg, cls, displayId, -1);
        }
        default int relaunchFreshFullscreenApp(String pkg, String cls, int userId, int displayId) {
            return relaunchFreshFullscreenApp(pkg, cls, displayId);
        }
        int findTopTaskIdOnDisplay(int displayId, String expectedPkg);
        default int findTopTaskIdOnDisplay(int displayId, String expectedPkg, int userId) {
            return findTopTaskIdOnDisplay(displayId, expectedPkg);
        }
        default List<Integer> findAllTaskIdsOnDisplay(int displayId) { return Collections.emptyList(); }
        default int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg) {
            return findTopTaskIdOnDisplay(displayId, expectedPkg);
        }
        default int findTopVisibleTaskIdOnDisplay(int displayId, String expectedPkg, int userId) {
            return findTopVisibleTaskIdOnDisplay(displayId, expectedPkg);
        }
        default boolean isTaskRunningWithActivities(int taskId, int displayId) {
            Set<Integer> alive = collectAliveTaskIds();
            return alive != null && alive.contains(taskId);
        }
        Set<Integer> collectAliveTaskIds();
        void removeTask(int taskId);
        void forceStopPackage(String pkg);
        default void forceStopPackage(String pkg, int userId) { forceStopPackage(pkg); }
        default void focusDisplay(int displayId) {}
        default int launchExplicitActivityOnDisplay(String pkg, String cls, int displayId) {
            return launchOrMoveFullscreenApp(pkg, cls, displayId, -1);
        }
        default int launchExplicitActivityOnDisplay(String pkg, String cls, int userId, int displayId) {
            return launchExplicitActivityOnDisplay(pkg, cls, displayId);
        }
        default void onAllClientSurfacesDetached() {}
        void onDisplayReleased(int displayId);
        void releaseSurfaceHandle(Object surface);
        default int getHostDisplayDpi() { return 0; }
        /** Primary panel {@code [width, height]} in real pixels, or {@code null} when unknown. */
        default int[] getHostDisplaySize() { return null; }
        /**
         * Largest pixel count any attached presentation surface can show, or {@code 0} when unknown.
         *
         * <p>Compositor buffers are presented on Display 0 <em>and</em> on external HDMI/USB-C hosts and
         * OpalCast clients, so this is a budget over every attached display rather than over the phone
         * panel: a panel-sized cap would downgrade a 4K external workstation for nothing. Callers fall
         * back to {@link #getHostDisplaySize()} when this returns {@code 0}.
         */
        default long getPresentationPixelBudgetPx() { return 0L; }
        /** Pins/releases this display's direction via {@code cmd window ...}; no-op by default. */
        default void applyDisplayOrientation(int displayId, int orientationMode) {}
        /** Live {@code Display.getRotation()} of {@code displayId}, or {@code -1} when unknown. */
        default int pollDisplayRotation(int displayId) { return -1; }
        /**
         * Live power of {@code displayId} as a one-word name ({@code on} / {@code off} / {@code doze} /
         * {@code unknown} / {@code gone}). Read only: the compositor never writes a display's power, and
         * the {@code OPALDESK_BG} dump prints this so one log line proves a hosted App was not put to sleep.
         */
        default String describeDisplayPower(int displayId) { return "unknown"; }
        /**
         * Installs the {@code platform_compat} orientation set matching {@code orientationMode} for
         * {@code pkg}; no-op by default.
         */
        default void applyAppOrientationCompat(String pkg, int orientationMode) {}
        /**
         * The app's own orientation request as a {@code Surface.ROTATION_*} quarter turn, or {@code -1}
         * when unknown. Read only by the rescue probe, never to drive the display.
         */
        default int probeAppRequestedRotation(String pkg, String cls, int userId) { return -1; }
        /** {@code true} only when the opt-in restart-the-app rescue path is armed. */
        default boolean isOrientationRescueEnabled() { return false; }
    }

    public static final long EMPTY_DISPLAY_SETTLE_MS = 900L;
    public static final long RESIZE_RECONCILE_GRACE_MS = 2_500L;
    /**
     * How long the UI client may stay away after its Binder died before its displays are handed back.
     * Deliberately independent of the helper's own keep-alive/daemon-loss timers: nothing is released
     * before this deadline, so a killed Helper that comes straight back re-attaches to the windows, tasks
     * and {@code VirtualDisplay}s it already had instead of reopening them.
     */
    public static final long HELPER_ABSENT_RELEASE_MS_DEFAULT = 60_000L;
    /**
     * Grace between switching a window to "follow the app" and probing whether the platform actually
     * honoured the app's request: the app only calls {@code setRequestedOrientation} when its page
     * changes, so the rotation can show up a moment after the user flipped the mode.
     */
    public static final long ORIENTATION_RESCUE_GRACE_MS = 1_500L;
    /**
     * How long a reported {@code ROTATION_0} counts as "the platform has not applied the app's direction
     * yet" after the window was woken, re-attached or resized, instead of "this app is portrait". Bounded
     * on purpose: a real switch back to portrait is delayed by at most this much, while the rotation poll
     * runs every {@code 250ms} and clears the mark the moment it sees a quarter turn again.
     */
    public static final long ROTATION_SETTLE_HOLD_MS = 1_200L;

    private final Object lock = new Object();
    private final DaemonConfig config;
    private final VirtualDisplayPool vdPool;
    private final AppRuntimeBridge runtimeBridge;
    private final Runnable onSceneDirty;
    private final CompositorLayoutManager layoutManager;
    private final CompositorTaskReconciler taskReconciler;

    private final Map<Integer, WindowSession> sessionsById = new LinkedHashMap<>();
    private final Map<Integer, Object> attachedSurfaces = new LinkedHashMap<>();
    /** Window id → {@code System.currentTimeMillis()} when the rescue probe was armed. */
    private final Map<Integer, Long> orientationRescueArmedAtMs = new LinkedHashMap<>();
    /**
     * Window id → deadline until which a reported {@code ROTATION_0} is treated as unknown and the last
     * observed rotation keeps being presented ({@link #shouldHoldUnrotatedRotation}). Guarded by
     * {@link #lock}.
     */
    private final Map<Integer, Long> rotationSettleUntilMs = new LinkedHashMap<>();
    /** Windows already rescued once: a second restart would cost state for nothing. */
    private final Set<Integer> orientationRescueDone = new LinkedHashSet<>();
    private final AtomicInteger nextWindowId = new AtomicInteger(1);
    private final AtomicLong stateSeq = new AtomicLong(1L);
    private volatile IntConsumer backReconcileScheduler;
    private volatile java.util.function.BooleanSupplier comboKeyboardOuterSupplier;
    /** Whether the UI client's Binder is currently registered; guarded by {@link #lock}. */
    private boolean helperConnected;
    /** Wall clock of the disconnect that started the current absence, {@code 0} when connected. */
    private long helperAbsentSinceMs;
    private volatile long helperAbsentReleaseMs = HELPER_ABSENT_RELEASE_MS_DEFAULT;
    /**
     * Whether a desktop UI is currently mounting client {@code Surface}s. This is the <em>host's</em>
     * visibility, never a hosted App's state: it only decides what {@link CompositorTaskReconciler} is
     * allowed to conclude from a display that renders to nobody. Guarded by {@link #lock}.
     */
    private boolean hostForeground = true;
    /** Opt-in power saving; {@code false} (default) keeps every hosted App running while the host hides. */
    private boolean hostSuspendWhenHidden;
    /** Wall clock of the edge that hid the desktop UI, {@code 0} while it is visible. */
    private long hostHiddenSinceMs;

    public CompositorEngine(
            DaemonConfig config,
            VirtualDisplayPool vdPool,
            AppRuntimeBridge runtimeBridge,
            Runnable onSceneDirty) {
        this.config = config;
        this.vdPool = vdPool;
        this.runtimeBridge = runtimeBridge;
        this.onSceneDirty = onSceneDirty;
        this.layoutManager = new CompositorLayoutManager(config, runtimeBridge);
        this.taskReconciler = new CompositorTaskReconciler(
                lock, config, vdPool, runtimeBridge, sessionsById, attachedSurfaces,
                new CompositorTaskReconciler.ActionDispatcher() {
                    @Override public void markDirtyAndNotifyLocked() { CompositorEngine.this.markDirtyAndNotifyLocked(); }
                    @Override public void performAction(int windowId, int action, boolean forceStopOnClose) {
                        performWindowActionInternal(windowId, action, null, forceStopOnClose);
                    }
                    @Override public boolean performGuardedAction(int windowId, int action, boolean forceStopOnClose,
                            java.util.function.Predicate<WindowSession> guard) {
                        return performWindowActionInternal(windowId, action, null, forceStopOnClose, null, guard);
                    }
                });
    }

    public void setBackReconcileScheduler(IntConsumer scheduler) { this.backReconcileScheduler = scheduler; }
    public void setComboKeyboardOuterSupplier(java.util.function.BooleanSupplier supplier) { this.comboKeyboardOuterSupplier = supplier; }

    public void notifyBackSent(int windowId) {
        IntConsumer sched = this.backReconcileScheduler;
        if (sched != null && windowId > 0) sched.accept(windowId);
    }

    public long getStateSeq() { return stateSeq.get(); }
    public int getActiveDisplayCount() { return vdPool.getActiveCount(); }
    public int getEffectiveMaxDisplays() { return vdPool.getEffectiveMaxDisplays(); }
    public void setConfiguredMaxDisplays(int maxDisplays) { vdPool.setConfiguredMaxDisplays(maxDisplays); }
    private boolean lastReportedProtection;
    public void updateMemoryPressure(long availableKb, long totalKb, boolean protectActivity) {
        synchronized (lock) {
            vdPool.setProtectedActivity(protectActivity);
            boolean currentProtection = vdPool.isProtectedActivity();
            boolean changed = currentProtection != lastReportedProtection;
            lastReportedProtection = currentProtection;
            changed |= vdPool.updateMemoryPressure(availableKb, totalKb);
            if (availableKb >= 0 && totalKb > 0)
                changed |= vdPool.reclaimUnderPressure(sessionsById.values(), this::handleWindowEvictedLocked);
            if (changed) markDirtyAndNotifyLocked();
        }
    }
    public void holdResourceReclaim(int durationMs) {
        synchronized (lock) {
            vdPool.holdProtectedActivity(durationMs);
            boolean protectedNow = vdPool.isProtectedActivity();
            if (lastReportedProtection != protectedNow) {
                lastReportedProtection = protectedNow;
                markDirtyAndNotifyLocked();
            }
        }
    }
    public void setResourceMode(int mode) {
        synchronized (lock) {
            vdPool.setResourceMode(mode);
            markDirtyAndNotifyLocked();
        }
    }

    public void reapplyWindowDpiScale() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.reapplyWindowDpiScaleLocked(sessionsById.values(), pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
    }

    public void reapplyAppDpi(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.reapplyAppDpiLocked(sessionsById.values(), pkg, pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
    }

    /**
     * Re-resolves geometry for every window of {@code pkg} after its locked-resolution flag flipped.
     * Toggling the flag rides the same atomic {@code VirtualDisplay.resize(w, h, dpi)} path as any
     * other geometry change: never {@code release()} + re-create, which would migrate the task back
     * onto Display 0.
     */
    public void reapplyAppResolutionLock(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.reapplyAppResolutionLockLocked(sessionsById.values(), pkg, pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
    }

    /**
     * Re-applies a per-app orientation mode to every open window of {@code pkg}.
     *
     * <p>A mode switch is a pure runtime change: the display was created rotation-capable, so the only
     * things to flip are {@code ignoreOrientationRequest}, the {@code cmd window} pins and the
     * {@code platform_compat} set of the package. No VirtualDisplay is recreated — that would migrate
     * the task back onto Display 0.
     *
     * <p>Every link of the chain is driven from here so the switch takes effect immediately instead of
     * on some later tick: platform policy → session state → the rotation poll for these windows → the
     * scene push the client needs to re-derive its draw and pointer matrices.
     */
    public void reapplyAppOrientationMode(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        int mode = config.resolveEffectiveOrientationMode(pkg);
        boolean changed = false;
        long nowMs = System.currentTimeMillis();
        List<int[]> displays = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (!pkg.equals(ws.pkg)) continue;
                if (ws.orientationMode != mode) {
                    ws.orientationMode = mode;
                    // The client only corrects for a rotation while following the app, so a stale turn
                    // would leave the next mode drawing the old landscape buffer sideways.
                    ws.displayRotation = 0;
                    // The window shape only follows the app while it is being followed: give the user's
                    // upright box back instead of leaving a landscape window around an upright app.
                    layoutManager.clearRotationShapeLocked(ws);
                    changed = true;
                }
                if (ws.displayId > 0) {
                    displays.add(new int[]{ws.windowId, ws.displayId});
                    // Only a live display can be probed; a hibernated window gets a fresh, already
                    // rotation-capable display when it wakes and needs no rescue for this switch.
                    if (mode == BridgeProtocol.ORIENTATION_FOLLOW_APP) {
                        orientationRescueArmedAtMs.put(ws.windowId, nowMs);
                    }
                }
                if (mode != BridgeProtocol.ORIENTATION_FOLLOW_APP) {
                    orientationRescueArmedAtMs.remove(ws.windowId);
                }
            }
        }
        for (int[] entry : displays) {
            runtimeBridge.applyDisplayOrientation(entry[1], mode);
        }
        runtimeBridge.applyAppOrientationCompat(pkg, mode);
        if (changed) {
            synchronized (lock) {
                stateSeq.incrementAndGet();
            }
            notifySceneDirty();
        }
        // Poll right now rather than waiting for the next 250 ms tick: the mode switch is the moment
        // the platform's answer becomes meaningful, and the log must show it in the same burst.
        pollDisplayRotations();
        System.out.println("OPALDESK_APP_ORIENTATION_REAPPLIED pkg=" + pkg
                + " mode=" + mode + " windows=" + displays.size());
    }

    /**
     * Polls the platform rotation of every "follow the app" window. Independent of drawing: a static
     * or occluded window still has to notice that the app rotated its own display.
     */
    public void pollDisplayRotations() {
        List<int[]> targets = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws.orientationMode != BridgeProtocol.ORIENTATION_FOLLOW_APP) continue;
                if (ws.displayId <= 0) continue;
                targets.add(new int[]{ws.windowId, ws.displayId});
            }
        }
        java.util.Set<Integer> rotatedWindows = new java.util.LinkedHashSet<>();
        List<int[]> rescueCandidates = new ArrayList<>();
        long nowMs = System.currentTimeMillis();
        for (int[] target : targets) {
            int rotation = runtimeBridge.pollDisplayRotation(target[1]);
            // -1 means "no answer": keep presenting the last known rotation, exactly as this method's
            // 0-answer rule below does. Never fall back to 0 for a window that was observed rotated.
            if (rotation < 0) continue;
            boolean rescueDue = false;
            boolean rotationChanged = false;
            boolean held = false;
            String rotationLog = null;
            String holdLog = null;
            synchronized (lock) {
                WindowSession ws = sessionsById.get(target[0]);
                if (ws == null || ws.displayId != target[1]) continue;
                Long settleUntilMs = rotationSettleUntilMs.get(target[0]);
                if (settleUntilMs != null && nowMs >= settleUntilMs) {
                    // The window has had time to re-apply its direction: from here 0 is a real answer.
                    rotationSettleUntilMs.remove(target[0]);
                    settleUntilMs = null;
                }
                held = shouldHoldUnrotatedRotation(
                        ws.displayRotation, rotation, settleUntilMs, nowMs);
                if (held) {
                    holdLog = "OPALDESK_ROT_HOLD wid=" + ws.windowId + " pkg=" + ws.pkg
                            + " held=" + ws.displayRotation + " reported=0"
                            + " settleLeftMs=" + (settleUntilMs - nowMs);
                } else {
                    rescueDue = orientationRescueDueLocked(ws, rotation, nowMs);
                    rotationChanged = ws.displayRotation != rotation;
                    if (rotationChanged) {
                        ws.displayRotation = rotation;
                        rotatedWindows.add(ws.windowId);
                        rotationLog = "OPALDESK_VD_ROTATION wid=" + ws.windowId + " pkg=" + ws.pkg
                                + " displayId=" + ws.displayId + " rotation=" + rotation
                                + " freeze=" + (DisplayOrientationPolicy.shouldFreezeGeometry(
                                        ws.orientationMode, rotation) ? 1 : 0);
                    }
                }
            }
            if (rotationChanged) System.out.println(rotationLog);
            if (holdLog != null) System.out.println(holdLog);
            // A held reading is "not known yet", so it must not spend the one-shot rescue either.
            if (!held && rescueDue) rescueCandidates.add(new int[]{target[0], rotation});
        }
        boolean changed = false;
        if (!rotatedWindows.isEmpty()) {
            List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
            synchronized (lock) {
                changed = layoutManager.reapplyRotationGeometryLocked(
                        sessionsById.values(), rotatedWindows, pending);
                stateSeq.incrementAndGet();
            }
            flushPendingResizes(pending);
            logAppliedRotation(rotatedWindows);
        }
        if (changed || !rotatedWindows.isEmpty()) notifySceneDirty();
        for (int[] candidate : rescueCandidates) {
            rescueOrientationIfIgnored(candidate[0], candidate[1]);
        }
    }

    /**
     * True while a window's direction is being re-established and the platform therefore answers
     * {@code ROTATION_0} for a display the app is holding sideways: waking (fresh or re-bound
     * {@code VirtualDisplay}) and {@code VirtualDisplay.resize()} both make the hosted app re-apply its
     * own orientation request a moment later. Adopting that 0 would swap the window back into its
     * portrait box and resize the display again, which is the "闪一下竖屏" the user reports; the last
     * known rotation is held until the settle window ends or a non-zero turn is observed.
     *
     * <p>Kept free of Android and of the engine's state so the rule itself is unit-testable.
     */
    static boolean shouldHoldUnrotatedRotation(
            int lastKnownRotation, int reportedRotation, Long settleUntilMs, long nowMs) {
        return reportedRotation == 0 && lastKnownRotation != 0
                && settleUntilMs != null && nowMs < settleUntilMs;
    }

    /** Lock held. Starts (or restarts) the "the direction is being re-established" window. */
    private void armRotationSettleLocked(int windowId) {
        rotationSettleUntilMs.put(windowId, System.currentTimeMillis() + ROTATION_SETTLE_HOLD_MS);
    }

    /**
     * A window came back to the user. Push the (state, rotation, frame) triple the client is about to
     * draw, then poll the platform direction immediately instead of letting the client wait up to
     * {@code ROTATION_POLL_TICK_MS} for the scene that carries it — the first frame of a restore has to
     * be the final shape, not a half-updated one.
     */
    private void probeRotationAfterRestore(int windowId, String reason) {
        String anchor;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return;
            anchor = "OPALDESK_VIS restore win=" + windowId + " reason=" + reason
                    + " state=" + ws.state
                    + " rot=" + ws.displayRotation
                    + " frame=" + ws.frame.width() + "x" + ws.frame.height()
                    + " display=" + ws.displayId
                    + " spec=" + ws.contentWidth + "x" + ws.contentHeight + "@" + ws.contentDpi
                    + " landscape=" + (ws.rotationLandscape ? 1 : 0);
        }
        System.out.println(anchor);
        if (hasFollowOrientationWindows()) pollDisplayRotations();
    }

    /**
     * The {@code OPALDESK_ORIENT} correlation line: what the app asked for, what the platform reports,
     * and the value the scene now carries (which is what the client turns its matrices by).
     */
    private void logAppliedRotation(Set<Integer> windowIds) {
        for (int windowId : windowIds) {
            String pkg;
            String cls;
            int userId;
            int applied;
            synchronized (lock) {
                WindowSession ws = sessionsById.get(windowId);
                if (ws == null) continue;
                pkg = ws.pkg;
                cls = ws.activityClass;
                userId = ws.userId;
                applied = ws.displayRotation;
            }
            int requested = runtimeBridge.probeAppRequestedRotation(pkg, cls, userId);
            System.out.println("OPALDESK_ORIENT req=" + requested + " polled=" + applied
                    + " applied=" + applied + " wid=" + windowId + " pkg=" + pkg);
        }
    }

    /**
     * True once per armed window, after the grace window, while the platform still reports rotation 0
     * for a followed display — the only state in which the rescue probe is worth a package-manager call.
     */
    private boolean orientationRescueDueLocked(WindowSession ws, int rotation, long nowMs) {
        if (rotation != 0) return false;
        if (orientationRescueDone.contains(ws.windowId)) return false;
        Long armedAt = orientationRescueArmedAtMs.get(ws.windowId);
        if (armedAt == null) return false;
        return (nowMs - armedAt) >= ORIENTATION_RESCUE_GRACE_MS;
    }

    /**
     * Last-resort rescue for a ROM that ignores the app's orientation request even though the display
     * was created rotation-capable: force-stop the app, hand it a freshly created VirtualDisplay and
     * relaunch it there. Opt-in ({@link AppRuntimeBridge#isOrientationRescueEnabled}) because it costs
     * the app's state, and at most once per window.
     */
    private void rescueOrientationIfIgnored(int windowId, int observedRotation) {
        String pkg;
        String cls;
        int userId;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null || ws.displayId <= 0 || orientationRescueDone.contains(windowId)) return;
            pkg = ws.pkg;
            cls = ws.activityClass;
            userId = ws.userId;
        }
        if (!runtimeBridge.isOrientationRescueEnabled()) return;
        int requested = runtimeBridge.probeAppRequestedRotation(pkg, cls, userId);
        String reason = OrientationRescuePolicy.rescueReason(
                BridgeProtocol.ORIENTATION_FOLLOW_APP, requested, observedRotation);
        if (reason == null) return;
        synchronized (lock) {
            orientationRescueDone.add(windowId);
            orientationRescueArmedAtMs.remove(windowId);
        }
        System.out.println("OPALDESK_ORIENT rescue=" + reason + " wid=" + windowId
                + " pkg=" + pkg + " req=" + requested + " polled=" + observedRotation);
        runtimeBridge.forceStopPackage(pkg, userId);
        if (!taskReconciler.rescueWindowOrientation(windowId, reason)) {
            System.err.println("OPALDESK_ORIENT rescue=rebind-failed wid=" + windowId + " pkg=" + pkg);
            return;
        }
        synchronized (lock) {
            stateSeq.incrementAndGet();
        }
        notifySceneDirty();
    }

    /** Re-applies orientation for every open window after a helper full-sync replaced the map. */
    public void reapplyAllAppOrientationModes() {
        List<String> packages = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws.pkg != null && !ws.pkg.isEmpty() && !packages.contains(ws.pkg)) packages.add(ws.pkg);
            }
        }
        for (String pkg : packages) reapplyAppOrientationMode(pkg);
    }

    /** {@code true} when at least one open window follows its app's orientation requests. */
    public boolean hasFollowOrientationWindows() {
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws.orientationMode == BridgeProtocol.ORIENTATION_FOLLOW_APP && ws.displayId > 0) return true;
            }
        }
        return false;
    }

    /** Re-resolves every open window after a helper full-sync replaced the whole lock set. */
    public void reapplyAllAppResolutionLocks() {
        List<String> packages = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws.pkg != null && !ws.pkg.isEmpty() && !packages.contains(ws.pkg)) packages.add(ws.pkg);
            }
        }
        for (String pkg : packages) reapplyAppResolutionLock(pkg);
    }

    /**
     * Re-resolves every open window of {@code pkg} after its per-app display override changed (pinned
     * pixels and/or density). Same atomic {@code VirtualDisplay.resize(w, h, dpi)} path as any other
     * geometry change: never {@code release()} + re-create, which would migrate the task to Display 0.
     */
    public void reapplyAppDisplayOverride(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.reapplyAppResolutionLockLocked(sessionsById.values(), pkg, pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
        DaemonConfig.DisplayOverride override = config.getAppDisplayOverride(pkg);
        System.out.println("OPALDESK_APP_DISPLAY_REAPPLIED pkg=" + pkg
                + " pixels=" + (override != null && override.hasPixels()
                        ? override.width + "x" + override.height : "follow")
                + " dpi=" + (override != null && override.hasDpi() ? String.valueOf(override.dpi) : "follow")
                + " lock=" + (config.isAppResolutionLocked(pkg) ? 1 : 0)
                + " vdSrc=" + config.describeWindowSpecSource(pkg));
    }

    /** Re-resolves every open window after a helper full-sync replaced the whole override map. */
    public void reapplyAllAppDisplayOverrides() {
        List<String> packages = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws.pkg != null && !ws.pkg.isEmpty() && !packages.contains(ws.pkg)) packages.add(ws.pkg);
            }
        }
        for (String pkg : packages) reapplyAppDisplayOverride(pkg);
    }

    public void reapplyTargetFps(float autoFallbackFps) {
        synchronized (lock) {
            int cfgFps = config.getTargetFps();
            float effFps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : autoFallbackFps, 60f);
            for (WindowSession ws : sessionsById.values()) {
                Object surf = attachedSurfaces.get(ws.windowId);
                if (surf != null && ws.isLive()) {
                    vdPool.updateSurfaceFrameRateIfActive(ws.windowId, surf, effFps);
                }
            }
            System.out.println("OPALDESK_WINDOW_FPS_REAPPLIED cfgFps=" + cfgFps + " effFps=" + effFps);
        }
    }

    public int getWindowCount() { synchronized (lock) { return sessionsById.size(); } }
    public Set<String> getOpenWindowPackages() { synchronized (lock) { return CompositorSceneSerializer.getOpenWindowPackages(sessionsById.values()); } }
    public List<WindowAppTarget> getOpenWindowAppTargets() { synchronized (lock) { return CompositorSceneSerializer.getOpenWindowAppTargets(sessionsById.values()); } }
    public WindowSession getWindowSnapshot(int windowId) { synchronized (lock) { return sessionsById.get(windowId); } }
    public WindowSession getFocusedLiveWindow() { synchronized (lock) { return CompositorSceneSerializer.getFocusedLiveWindow(sessionsById.values()); } }

    /**
     * App key ({@code pkg} / {@code pkg#u<id>}) of the live window whose VirtualDisplay is
     * {@code displayId}, or {@code null} when no managed window owns that display (mirror, host
     * display, evicted or already closed window). Input routing uses it to pick the app's own input
     * binding rules and falls back to the global ones on {@code null}.
     */
    public String appKeyForDisplay(int displayId) {
        if (displayId <= 0) return null;
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws.displayId == displayId && ws.isLive()) return ws.appKey();
            }
        }
        return null;
    }

    public int openOrFocusWindow(
            String pkg, String activityClass,
            int reqLeft, int reqTop, int reqRight, int reqBottom) {
        return openOrFocusWindow(pkg, activityClass, UserProfileAppPolicy.PRIMARY_USER_ID,
                reqLeft, reqTop, reqRight, reqBottom);
    }

    public int openOrFocusWindow(
            String pkg, String activityClass, int userId,
            int reqLeft, int reqTop, int reqRight, int reqBottom) {
        return openOrFocusWindow(pkg, activityClass, userId, reqLeft, reqTop, reqRight, reqBottom, false);
    }

    public int openOrFocusWindow(
            String pkg, String activityClass, int userId,
            int reqLeft, int reqTop, int reqRight, int reqBottom, boolean independent) {
        return openOrFocusWindow(pkg, activityClass, userId, reqLeft, reqTop, reqRight, reqBottom, independent, false);
    }

    /** Allocate/focus a normal managed window, but let the original widget action start its task. */
    public int prepareWidgetActionWindow(String pkg, int userId) {
        return openOrFocusWindow(pkg, "", userId, 0, 0, 0, 0, false, true);
    }

    private int openOrFocusWindow(
            String pkg, String activityClass, int userId,
            int reqLeft, int reqTop, int reqRight, int reqBottom, boolean independent, boolean widgetAction) {
        if (PackagePolicy.isBlockedWindowPkg(pkg)) return -1;
        int safeUserId = Math.max(0, userId);
        String safeCls = PackagePolicy.isValidClassName(activityClass) ? activityClass : "";
        if (independent && !runtimeBridge.supportsIndependentLaunch(pkg, safeCls, safeUserId)) return LAUNCH_REJECTED;
        long now = System.currentTimeMillis();

        int existingWinId = -1;
        int liveSwitchDisplayId = -1;
        /** Set when this call brings a minimized / hibernated window back to the user. */
        boolean restoredFromHide = false;
        synchronized (lock) {
            WindowSession existing = independent ? null : findByPackageAndUserLocked(pkg, safeUserId);
            if (existing != null) {
                if (widgetAction) {
                    existing.widgetActionUntilMs = now + WIDGET_ACTION_WAIT_MS;
                    existing.lastLaunchAtMs = now;
                    existing.emptyDisplayTicks = 0;
                    existing.emptySinceMs = 0L;
                }
                boolean wasHidden = existing.isMinimized() || existing.isHibernated();
                boolean clsChanged = !safeCls.isEmpty() && !safeCls.equals(existing.activityClass);
                if (clsChanged) {
                    existing.activityClass = safeCls;
                    existing.pendingActivitySwitch = true;
                }
                if (wasHidden) {
                    existing.state = BridgeProtocol.STATE_LIVE;
                    existing.minimizedAtMs = 0L;
                    armRotationSettleLocked(existing.windowId);
                    restoredFromHide = true;
                } else if (clsChanged && existing.isLive() && existing.displayId > 0) {
                    liveSwitchDisplayId = existing.displayId;
                    existing.pendingActivitySwitch = false;
                    existing.lastLaunchAtMs = now;
                }
                layoutManager.focusWindowLocked(sessionsById.values(), existing, now);
                stateSeq.incrementAndGet();
                existingWinId = existing.windowId;
            }
        }
        if (existingWinId > 0) {
            notifySceneDirty();
            if (liveSwitchDisplayId > 0) {
                int tid = runtimeBridge.launchExplicitActivityOnDisplay(pkg, safeCls, safeUserId, liveSwitchDisplayId);
                synchronized (lock) {
                    WindowSession cur = sessionsById.get(existingWinId);
                    if (cur != null && tid > 0) cur.taskId = tid;
                }
            }
            if (restoredFromHide) probeRotationAfterRestore(existingWinId, "open-or-focus");
            return existingWinId;
        }

        synchronized (lock) {
            int canvasW = config.getCanvasWidth();
            int canvasH = config.getCanvasHeight();
            int canvasDpi = config.getCanvasDpi();

            boolean hasSiblingSamePkg = hasAnyWindowForPackageLocked(pkg);
            IntRect initialFrame;
            String initialPres = BridgeProtocol.PRES_FLOATING;
            DaemonConfig.SavedWindowBounds remembered = null;
            int dockInsetDp = config.getDockReservedBottomDp();
            int topBarInsetDp = config.getTopBarReservedDp();
            if (reqRight - reqLeft >= DisplayGeometryUtil.MIN_WINDOW_EDGE_PX
                    && reqBottom - reqTop >= DisplayGeometryUtil.MIN_WINDOW_EDGE_PX) {
                initialFrame = WindowSnapGeometry.clampWindowFrame(
                        new IntRect(reqLeft, reqTop, reqRight, reqBottom), canvasW, canvasH, canvasDpi, topBarInsetDp);
            } else if (!hasSiblingSamePkg) {
                remembered = rememberedBoundsLocked(pkg, safeUserId);
                if (remembered != null) {
                    initialPres = remembered.presentation;
                    if (!BridgeProtocol.PRES_FLOATING.equals(initialPres)
                            && !BridgeProtocol.PRES_FULLSCREEN.equals(initialPres)) {
                        initialFrame = WindowSnapGeometry.computeSnapFrame(
                                initialPres, canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                                config.getDockReservedLeftDp(), config.getDockReservedRightDp());
                    } else {
                        initialPres = BridgeProtocol.PRES_FLOATING;
                        initialFrame = remembered.toCanvasRect(canvasW, canvasH, canvasDpi, topBarInsetDp);
                    }
                } else {
                    initialFrame = WindowSnapGeometry.computeInitialWindowFrame(
                            sessionsById.size(), canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                            config.getDockReservedLeftDp(), config.getDockReservedRightDp(), config.getDefaultWindowPreset());
                }
            } else {
                initialFrame = WindowSnapGeometry.computeInitialWindowFrame(
                        sessionsById.size(), canvasW, canvasH, canvasDpi, dockInsetDp, topBarInsetDp,
                        config.getDockReservedLeftDp(), config.getDockReservedRightDp(), config.getDefaultWindowPreset());
            }

            int[] spec = layoutManager.computeWindowSpecLocked(initialFrame, false, pkg);
            int winId = nextWindowId.getAndIncrement();
            String label = runtimeBridge.resolveAppLabel(pkg, safeUserId);
            String profileType = (safeUserId > 0)
                    ? runtimeBridge.resolveProfileType(safeUserId)
                    : UserProfileAppPolicy.PROFILE_PRIMARY;

            WindowSession created = new WindowSession(
                    winId, pkg, safeUserId, profileType, safeCls, label, initialFrame,
                    spec[0], spec[1], spec[2], now);
            created.resolutionLocked = config.isAppResolutionLocked(pkg);
            created.orientationMode = config.resolveEffectiveOrientationMode(pkg);
            created.presentation = initialPres;
            created.independentTask = independent;
            if (widgetAction) {
                created.widgetActionUntilMs = now + WIDGET_ACTION_WAIT_MS;
                created.widgetActionOnly = true;
            }
            if (independent) {
                for (WindowSession sibling : sessionsById.values()) {
                    if (sibling.matchesApp(pkg, safeUserId)) sibling.independentTask = true;
                }
            }
            if (!BridgeProtocol.PRES_FLOATING.equals(initialPres)) {
                if (remembered != null) created.restoreFrame = remembered.toCanvasRect(canvasW, canvasH, canvasDpi, topBarInsetDp);
            }
            sessionsById.put(winId, created);
            layoutManager.focusWindowLocked(sessionsById.values(), created, now);
            config.recordAppLaunch(pkg);
            markDirtyAndNotifyLocked();
            return winId;
        }
    }

    public int attachWindowSurface(
            int windowId, Object surface, int reqContentW, int reqContentH, int reqDpi, float fps) {
        if (surface == null) return -1;
        String pkgToLaunch, clsToLaunch;
        int userIdToLaunch, prevTaskId, assignedDisplayId, modeToLaunch;
        boolean reusedExistingLease, forceExplicitLaunch, independentTask, waitForWidgetAction, awaitingReattach;
        boolean revivingAtAttach;

        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) {
                runtimeBridge.releaseSurfaceHandle(surface);
                return -1;
            }
            int cw = DisplayGeometryUtil.alignEven(
                    reqContentW > 0 ? reqContentW : ws.contentWidth, 240, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            int ch = DisplayGeometryUtil.alignEven(
                    reqContentH > 0 ? reqContentH : ws.contentHeight, 200, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            int customDpi = config.resolveEffectiveCustomDpi(ws.pkg);
            boolean useCommittedGeometry = reqContentW <= 0 && reqContentH <= 0 && reqDpi <= 0;
            int dpi = (reqDpi > 0) ? DisplayGeometryUtil.clampDpi(reqDpi)
                    : (useCommittedGeometry && ws.contentDpi > 0 ? DisplayGeometryUtil.clampDpi(ws.contentDpi)
                    : (customDpi > 0 ? customDpi : io.github.lengsukq.opaldesk.input.DisplayTuningBounds.resolveResponsiveDpi(
                            layoutManager.responsiveWorkspaceDpiLocked(), config.resolveEffectiveWindowScalePct(ws.pkg))));
            if (config.isAppResolutionLocked(ws.pkg)) {
                // Locked resolution owns the VirtualDisplay spec; any host-reported size is ignored. The
                // real presentation is passed so the one resolver is never fed a synthetic "floating".
                int[] lockedSpec = layoutManager.computeWindowSpecLocked(
                        ws.frame, BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation), ws.pkg);
                cw = lockedSpec[0];
                ch = lockedSpec[1];
                dpi = lockedSpec[2];
            }
            int cfgFps = config.getTargetFps();
            float effFps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : fps, 60f);

            reusedExistingLease = vdPool.getLease(windowId) != null;
            VirtualDisplayPool.Lease lease = vdPool.acquireOrBind(
                    ws, surface, cw, ch, dpi, effFps, sessionsById.values(), this::handleWindowEvictedLocked);
            if (lease == null) {
                System.err.println("OPALDESK_ATTACH_VD_FAIL wid=" + windowId + " pkg=" + ws.pkg
                        + " user=" + ws.userId + " size=" + cw + "x" + ch + "@" + dpi + "dpi");
                runtimeBridge.releaseSurfaceHandle(surface);
                return -1;
            }
            Object prevSurf = attachedSurfaces.put(windowId, surface);
            if (prevSurf != null && prevSurf != surface) runtimeBridge.releaseSurfaceHandle(prevSurf);

            ws.contentWidth = cw;
            ws.contentHeight = ch;
            ws.contentDpi = dpi;
            if (ws.displayId != lease.displayId) {
                ws.taskConfirmedDisplayId = -1;
                ws.orientationActivityKey = "";
                ws.orientationRequest = Integer.MIN_VALUE;
            }
            ws.displayId = lease.displayId;
            ws.vdUniqueId = lease.uniqueId;
            // Whether this attach is a restore for the user: the window was hidden (minimized,
            // hibernated) or had lost its Surface with the UI process. Its direction is being
            // re-established, so the platform's first answer cannot be trusted and the client must not
            // wait a whole poll tick for the scene that carries it.
            revivingAtAttach = ws.isMinimized() || ws.isHibernated() || ws.awaitingHelperReattach;
            if (revivingAtAttach) armRotationSettleLocked(windowId);
            ws.state = BridgeProtocol.STATE_LIVE;
            long nowMs = System.currentTimeMillis();
            ws.lastActiveAtMs = nowMs;
            ws.lastLaunchAtMs = nowMs;
            ws.minimizedAtMs = 0L;
            ws.emptyDisplayTicks = 0;
            ws.emptySinceMs = 0L;

            pkgToLaunch = ws.pkg;
            clsToLaunch = ws.activityClass;
            userIdToLaunch = ws.userId;
            modeToLaunch = ws.orientationMode;
            prevTaskId = ws.taskId;
            assignedDisplayId = lease.displayId;
            independentTask = ws.independentTask;
            forceExplicitLaunch = ws.pendingActivitySwitch;
            ws.pendingActivitySwitch = false;
            awaitingReattach = ws.awaitingHelperReattach;
            // The window is back under a client surface either way; the reuse decision below is a
            // one-shot so a later attach (a real relaunch, a geometry change) follows the normal path.
            ws.awaitingHelperReattach = false;
            waitForWidgetAction = ws.widgetActionOnly || ws.widgetActionUntilMs > nowMs;
            // A Surface is mounted again, so the desktop UI is drawing windows: this is the visibility edge
            // that releases the hidden-host reclaim hold. It runs after the capture above on purpose - this
            // window still owes the re-mount fast path, and the policy must not disarm it first.
            if (!hostForeground) applyHostVisibilityLocked(true, "surface_mounted", nowMs);
            markDirtyAndNotifyLocked();
        }

        // Never pre-launch an app homepage or force-stop a package for a widget click:
        // either operation could invalidate the original PendingIntent.
        if (waitForWidgetAction) return assignedDisplayId;

        // The compat set has to match the window's mode *before* the app is started: the two
        // request-suppressing platform_compat changes are exactly what would stop a followed app from
        // ever rotating its display, whatever flags the display was created with.
        runtimeBridge.applyAppOrientationCompat(pkgToLaunch, modeToLaunch);

        int existingTopTid = (reusedExistingLease && !forceExplicitLaunch)
                ? runtimeBridge.findTopVisibleTaskIdOnDisplay(assignedDisplayId, pkgToLaunch, userIdToLaunch) : -1;

        // A returning client re-mounts the surface of a display the daemon never released. If its task is
        // still on that display - present but not reported visible is the normal outcome, since nothing
        // drew to the display while the client was away - focusing it is the whole operation: no
        // VirtualDisplay was created, no task removed, no Activity started, so the App never reloads.
        if (awaitingReattach && reusedExistingLease && !forceExplicitLaunch && prevTaskId > 0) {
            boolean stillOnDisplay = existingTopTid == prevTaskId
                    || runtimeBridge.findTopTaskIdOnDisplay(assignedDisplayId, pkgToLaunch, userIdToLaunch)
                            == prevTaskId;
            if (stillOnDisplay) {
                runtimeBridge.focusDisplay(assignedDisplayId);
                synchronized (lock) {
                    WindowSession cur = sessionsById.get(windowId);
                    if (cur != null && cur.displayId == assignedDisplayId && cur.taskId == prevTaskId) {
                        cur.taskConfirmedDisplayId = assignedDisplayId;
                        markDirtyAndNotifyLocked();
                    }
                }
                System.out.println("OPALDESK_REATTACH reused=1 display=" + assignedDisplayId
                        + " task=" + prevTaskId
                        + " wid=" + windowId
                        + " pkg=" + pkgToLaunch
                        + " user=" + userIdToLaunch
                        + " vdCreate=0 launch=0 removeTask=0 forceStop=0");
                probeRotationAfterRestore(windowId, "reattach");
                return assignedDisplayId;
            }
            // The task left the display: either it was reparented elsewhere (a move re-surfaces it with
            // its state) or the system reclaimed it (the one case that has to start the App again).
            boolean taskAlive = runtimeBridge.isTaskRunningWithActivities(prevTaskId, -1);
            System.out.println("OPALDESK_REATTACH reused=0 display=" + assignedDisplayId
                    + " task=" + prevTaskId
                    + " wid=" + windowId
                    + " pkg=" + pkgToLaunch
                    + " user=" + userIdToLaunch
                    + (taskAlive ? " reason=task_moved action=move_once" : " reason=task_lost action=launch_once"));
        }

        int launchedTid;
        if (independentTask) {
            launchedTid = runtimeBridge.launchIndependentFullscreenApp(pkgToLaunch, clsToLaunch, userIdToLaunch, assignedDisplayId, prevTaskId);
            synchronized (lock) {
                if (launchedTid > 0) {
                    for (WindowSession sibling : sessionsById.values()) {
                        if (sibling.windowId != windowId && sibling.taskId == launchedTid) {
                            launchedTid = LAUNCH_REJECTED;
                            break;
                        }
                    }
                }
            }
        } else if (forceExplicitLaunch && !clsToLaunch.isEmpty()) {
            launchedTid = runtimeBridge.launchExplicitActivityOnDisplay(pkgToLaunch, clsToLaunch, userIdToLaunch, assignedDisplayId);
        } else if (existingTopTid > 0) {
            runtimeBridge.focusDisplay(assignedDisplayId);
            launchedTid = existingTopTid;
        } else {
            launchedTid = runtimeBridge.launchOrMoveFullscreenApp(pkgToLaunch, clsToLaunch, userIdToLaunch, assignedDisplayId, prevTaskId);
        }
        if (launchedTid > 0) {
            synchronized (lock) {
                WindowSession ws = sessionsById.get(windowId);
                if (ws != null && ws.displayId == assignedDisplayId) {
                    boolean changed = ws.taskId != launchedTid;
                    ws.taskId = launchedTid;
                    if (existingTopTid == launchedTid && ws.taskConfirmedDisplayId != assignedDisplayId) {
                        ws.taskConfirmedDisplayId = assignedDisplayId;
                        changed = true;
                    }
                    if (changed) markDirtyAndNotifyLocked();
                }
            }
        } else if (launchedTid == LAUNCH_REJECTED && prevTaskId <= 0 && !reusedExistingLease) {
            // Never close a replaced surface or a window that acquired a task in the meantime.
            if (performWindowActionInternal(windowId, BridgeProtocol.WIN_ACTION_CLOSE, null, false, surface)) {
                System.err.println("OPALDESK_ATTACH_LAUNCH_REJECTED wid=" + windowId + " pkg=" + pkgToLaunch
                        + " displayId=" + assignedDisplayId);
                return -1;
            }
        } else {
            System.out.println("OPALDESK_ATTACH_TASK_PENDING wid=" + windowId + " displayId=" + assignedDisplayId);
        }
        if (revivingAtAttach) {
            probeRotationAfterRestore(
                    windowId, reusedExistingLease ? "attach-reattach" : "attach-fresh-display");
        }
        return assignedDisplayId;
    }

    public int migrateLiveWindowsToCurrentDisplayDriver() {
        return taskReconciler.migrateLiveWindowsToCurrentDisplayDriver();
    }

    public boolean detachWindowSurface(int windowId, boolean releaseDisplay) {
        int releasedDisplayId = -1;
        boolean becameZeroAttachedSurfaces;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return true;
            if (!releaseDisplay && !vdPool.detachSurfaceOnly(windowId)) return false;
            boolean hadSurfaces = !attachedSurfaces.isEmpty();
            Object surf = attachedSurfaces.remove(windowId);
            if (releaseDisplay && ws.displayId > 0) {
                releasedDisplayId = ws.displayId;
                vdPool.releaseLease(windowId);
                ws.displayId = -1;
                ws.taskConfirmedDisplayId = -1;
                ws.vdUniqueId = "";
                ws.awaitingHelperReattach = false;
                if (!ws.isMinimized()) ws.state = BridgeProtocol.STATE_HIBERNATED;
            }
            if (surf != null) runtimeBridge.releaseSurfaceHandle(surf);
            becameZeroAttachedSurfaces = hadSurfaces && attachedSurfaces.isEmpty();
            // Nobody is drawing any window any more: the desktop hid itself (or closed its last preview),
            // which is a host-visibility edge, not a reason to start tearing windows down.
            if (becameZeroAttachedSurfaces && helperConnected) {
                applyHostVisibilityLocked(false, "last_surface_detached", System.currentTimeMillis());
            }
            markDirtyAndNotifyLocked();
        }
        if (releasedDisplayId > 0) {
            System.out.println("OPALDESK_RELEASE reason=user display=" + releasedDisplayId
                    + " wid=" + windowId + " releaseDisplay=1");
            runtimeBridge.onDisplayReleased(releasedDisplayId);
        }
        if (becameZeroAttachedSurfaces) runtimeBridge.onAllClientSurfacesDetached();
        return true;
    }

    /** Apply only to a confirmed live task belonging to an OpalDesk window. */
    public boolean onAppOrientationRequested(int taskId, int displayId, String activityKey, int request, boolean runtimeRequest) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(1);
        synchronized (lock) {
            if (!config.isFollowAppOrientation() || taskId <= 0 || displayId <= 0) return false;
            WindowSession target = null;
            for (WindowSession ws : sessionsById.values()) {
                if (!ws.isLive() || ws.taskId != taskId || ws.displayId != displayId
                        || ws.taskConfirmedDisplayId != displayId) continue;
                if (target != null) return false;
                target = ws;
            }
            if (target == null || target.manualOrientationOverride || activityKey == null
                    || !activityKey.startsWith(target.pkg + "/")) return false;
            // The per-app mode is the decision layer: "ignore" (the default) must not let an app request
            // reshape the window, exactly as before the follow-app lane existed.
            if (!followsAppOrientation(target)) return false;
            if (!layoutManager.canFollowOrientationLocked(target)) {
                System.out.println("OPALDESK_ORIENTATION_DEFER wid=" + target.windowId + " presentation=" + target.presentation);
                return false;
            }
            // Manifest fallback only applies when the top Activity changes. Repeated
            // task-stack callbacks must never override a dynamic orientation request.
            if (!runtimeRequest && activityKey.equals(target.orientationActivityKey)) return false;
            int direction = AppOrientationPolicy.direction(request);
            if (activityKey.equals(target.orientationActivityKey) && target.orientationRequest == request) return false;
            target.orientationActivityKey = activityKey;
            target.orientationRequest = request;
            boolean resized = layoutManager.applyAppOrientationLocked(target, direction, System.currentTimeMillis(), pending);
            System.out.println("OPALDESK_ORIENTATION_REQUEST wid=" + target.windowId + " task=" + taskId
                    + " display=" + displayId + " request=" + request + " source=" + (runtimeRequest ? "runtime" : "manifest")
                    + " presentation=" + target.presentation + " resized=" + resized
                    + " buffer=" + target.contentWidth + "x" + target.contentHeight);
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
        return true;
    }

    public void restoreAutomaticOrientationWindows() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (!ws.manualOrientationOverride && (ws.orientationRequest != Integer.MIN_VALUE || ws.preAutoOrientationFrame != null)) {
                    layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, System.currentTimeMillis(), pending);
                }
                ws.orientationActivityKey = "";
                ws.orientationRequest = Integer.MIN_VALUE;
            }
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
    }

    /**
     * Releases every client {@code Surface} without ending the session. Losing the last Surface is a host
     * visibility edge, so the windows are parked exactly as they are for a dead UI process: the reconciler
     * stops judging displays that render to nobody and the pool stops hibernating them. A dead process
     * still uses {@link #markHelperDisconnected(String, long)}, which additionally arms the absence clock.
     */
    public void detachAllClientSurfaces() {
        List<Object> surfacesToRelease = new ArrayList<>();
        boolean hadAny;
        boolean failed = false;
        synchronized (lock) {
            hadAny = !attachedSurfaces.isEmpty() || !sessionsById.isEmpty();
            for (int windowId : new ArrayList<>(attachedSurfaces.keySet())) {
                if (!vdPool.detachSurfaceOnly(windowId)) {
                    failed = true;
                    continue;
                }
                Object surface = attachedSurfaces.remove(windowId);
                if (surface != null) surfacesToRelease.add(surface);
            }
            // A Surface whose detach the platform did not confirm keeps its handle (only the confirmed
            // ones are released here); the caller retries, so dropping the map entry would leak the
            // buffer of a display that still renders into it.
            if (!failed && helperConnected) {
                applyHostVisibilityLocked(false, "all_surfaces_released", System.currentTimeMillis());
            }
        }
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        if (failed) throw new IllegalStateException("Client Surface detach unconfirmed");
        if (hadAny) runtimeBridge.onAllClientSurfacesDetached();
    }

    /**
     * Overrides the absent-client display deadline. {@code 0} or less disables it, which keeps every
     * {@code VirtualDisplay} leased until the user closes the window.
     */
    public void setHelperAbsentReleaseMs(long releaseMs) {
        this.helperAbsentReleaseMs = releaseMs;
    }

    /** True while the UI client's Binder is registered with the daemon. */
    public boolean isHelperConnected() {
        synchronized (lock) {
            return helperConnected;
        }
    }

    /** True when at least one client {@code Surface} is mounted, i.e. a desktop UI is drawing windows. */
    public boolean hasAttachedClientSurfaces() {
        synchronized (lock) {
            return !attachedSurfaces.isEmpty();
        }
    }

    /**
     * The UI client handed its Binder over again. Only the absence clock moves: windows keep waiting for
     * their {@code attachWindowSurface} call, which is where the display is actually re-bound.
     */
    public void markHelperConnected(long nowMs) {
        synchronized (lock) {
            if (helperConnected) return;
            helperConnected = true;
            long absentMs = (helperAbsentSinceMs > 0L) ? Math.max(0L, nowMs - helperAbsentSinceMs) : 0L;
            helperAbsentSinceMs = 0L;
            int awaiting = 0;
            for (WindowSession ws : sessionsById.values()) {
                if (ws.awaitingHelperReattach) awaiting++;
            }
            System.out.println("OPALDESK_HELPER_RECONNECT absentMs=" + absentMs + " displaysAwaiting=" + awaiting);
        }
    }

    /**
     * The UI process is gone (killed, crashed, or reclaimed). Detaches the client Surfaces and marks every
     * window that still owns a display, and nothing else: the {@code VirtualDisplay} stays leased, the task
     * is neither removed nor relaunched, no package is force-stopped, and the window keeps its geometry,
     * spec, direction and presentation. {@link CompositorTaskReconciler} skips marked windows so a display
     * that renders to nobody is never mistaken for a window the user abandoned.
     */
    public void markHelperDisconnected(String reason, long nowMs) {
        List<Object> surfacesToRelease;
        List<WindowSession> detached;
        synchronized (lock) {
            helperConnected = false;
            if (helperAbsentSinceMs <= 0L) helperAbsentSinceMs = nowMs;
            surfacesToRelease = new ArrayList<>(attachedSurfaces.values());
            attachedSurfaces.clear();
            detached = new ArrayList<>();
            for (WindowSession ws : sessionsById.values()) {
                if (ws.displayId <= 0) continue;
                vdPool.detachSurfaceOnly(ws.windowId);
                ws.awaitingHelperReattach = true;
                detached.add(ws);
            }
            if (!detached.isEmpty()) markDirtyAndNotifyLocked();
            applyHostVisibilityLocked(false, "helper_" + reason, nowMs);
        }
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        for (WindowSession ws : detached) {
            System.out.println("OPALDESK_DETACH reason=" + reason
                    + " display=" + ws.displayId
                    + " wid=" + ws.windowId
                    + " pkg=" + ws.pkg
                    + " user=" + ws.userId
                    + " task=" + ws.taskId
                    + " state=" + ws.state);
        }
        if (!detached.isEmpty() || !surfacesToRelease.isEmpty()) runtimeBridge.onAllClientSurfacesDetached();
    }

    /**
     * Hands the displays of an absent client back after {@link #setHelperAbsentReleaseMs(long)}. Only the
     * {@code VirtualDisplay} is released: the window session, its task and every stored parameter survive,
     * exactly like the minimized idle release, so a late return wakes with a snapshot card and the App that
     * is still running underneath it.
     */
    public void expireHelperAbsence(long nowMs) {
        long releaseMs = helperAbsentReleaseMs;
        List<Integer> expiredDisplays = new ArrayList<>();
        List<String> expiredLog = new ArrayList<>();
        synchronized (lock) {
            if (helperConnected || helperAbsentSinceMs <= 0L || releaseMs <= 0L) return;
            if (nowMs - helperAbsentSinceMs < releaseMs) return;
            for (WindowSession ws : sessionsById.values()) {
                if (!ws.awaitingHelperReattach || ws.displayId <= 0) continue;
                int releasedDisplayId = ws.displayId;
                if (ws.taskId > 0 && (ws.hibernatedSnapshotBytes == null || ws.hibernatedSnapshotBytes.length == 0)) {
                    byte[] snap = vdPool.captureSnapshotIfPossible(ws.taskId);
                    if (snap != null && snap.length > 0) {
                        ws.hibernatedSnapshotBytes = snap;
                        ws.snapshotVersion++;
                    }
                }
                vdPool.releaseLease(ws.windowId);
                ws.displayId = -1;
                ws.taskConfirmedDisplayId = -1;
                ws.vdUniqueId = "";
                ws.displayRotation = 0;
                ws.awaitingHelperReattach = false;
                if (!ws.isMinimized()) ws.state = BridgeProtocol.STATE_HIBERNATED;
                expiredDisplays.add(releasedDisplayId);
                expiredLog.add("OPALDESK_RELEASE reason=threshold display=" + releasedDisplayId
                        + " wid=" + ws.windowId + " pkg=" + ws.pkg + " user=" + ws.userId + " task=" + ws.taskId);
            }
            if (!expiredDisplays.isEmpty()) {
                helperAbsentSinceMs = 0L;
                markDirtyAndNotifyLocked();
            }
        }
        for (int i = 0; i < expiredDisplays.size(); i++) {
            System.out.println(expiredLog.get(i));
            runtimeBridge.onDisplayReleased(expiredDisplays.get(i));
        }
    }

    /**
     * Reports a desktop UI visibility edge, the one input the macdesk semantic hinges on: hiding the
     * desktop must never pause, minimize or quit a hosted App. While the UI is not drawing, every display
     * it left behind is parked so {@link CompositorTaskReconciler} stops reading "this display renders to
     * nobody" as "the user abandoned this window", and soft reclaim is held. Nothing else happens: no
     * window state, lease, task, geometry, {@code am start} or display power changes, so coming back is the
     * plain Surface re-mount in {@link #attachWindowSurface} ({@code OPALDESK_REATTACH reused=1}).
     *
     * @param suspendWhenHidden the explicit power-save opt-in, off by default. On, the compositor keeps the
     *     pre-fix behavior: the reconciler may minimize what it cannot see, a minimized display is released
     *     after {@link CompositorTaskReconciler#MINIMIZED_VD_IDLE_RELEASE_MS}, and memory pressure may
     *     hibernate it.
     * @param reason who reported the edge, for the {@code OPALDESK_BG} anchor
     */
    public void setHostForeground(boolean foreground, boolean suspendWhenHidden, String reason, long nowMs) {
        synchronized (lock) {
            applyHostSuspendPolicyLocked(suspendWhenHidden);
            applyHostVisibilityLocked(foreground, reason, nowMs);
        }
    }

    /** Whether a desktop UI is drawing windows right now (see {@link #setHostForeground}). */
    public boolean isHostForeground() {
        synchronized (lock) {
            return hostForeground;
        }
    }

    /** The current "suspend windows while the desktop is hidden" opt-in. */
    public boolean isHostSuspendWhenHidden() {
        synchronized (lock) {
            return hostSuspendWhenHidden;
        }
    }

    /**
     * One line per window: its state, its display and that display's power, so a single grep answers
     * "is the window still LIVE and is its screen still awake after minimizing?".
     */
    public String describeGuestStates() {
        synchronized (lock) {
            StringBuilder sb = new StringBuilder();
            for (WindowSession ws : sessionsById.values()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(HostBackgroundPolicy.windowLine(
                        ws,
                        attachedSurfaces.containsKey(ws.windowId),
                        ws.displayId > 0 ? runtimeBridge.describeDisplayPower(ws.displayId) : "none"));
            }
            return sb.toString();
        }
    }

    /**
     * Routes the power-save opt-in to the two places that would otherwise tear a hosted App down: the
     * minimized-display idle grace and the hidden-host hold on soft reclaim.
     */
    private void applyHostSuspendPolicyLocked(boolean suspendWhenHidden) {
        if (hostSuspendWhenHidden == suspendWhenHidden) return;
        hostSuspendWhenHidden = suspendWhenHidden;
        taskReconciler.setMinimizedIdleReleaseMs(HostBackgroundPolicy.minimizedIdleReleaseMs(suspendWhenHidden));
        vdPool.setHostHiddenHold(HostBackgroundPolicy.holdsReclaimWhileHidden(hostForeground, suspendWhenHidden));
        System.out.println("OPALDESK_BG policy suspend=" + (suspendWhenHidden ? 1 : 0)
                + " minimizedIdleGraceMs=" + taskReconciler.getMinimizedIdleReleaseMs()
                + " reclaimHold=" + (vdPool.isHostHiddenHold() ? 1 : 0)
                + " action=" + (suspendWhenHidden ? "power-save" : "none"));
    }

    /**
     * Applies a visibility edge. Parking is per window and per display, exactly like a dead UI client
     * (see {@link #markHelperDisconnected}): a window whose client {@code Surface} is still mounted is
     * being drawn by somebody and keeps being reconciled normally, and a window the UI is deliberately not
     * drawing is cleared again by its own re-{@code attachWindowSurface}.
     */
    private void applyHostVisibilityLocked(boolean foreground, String reason, long nowMs) {
        boolean changed = hostForeground != foreground;
        hostForeground = foreground;
        long hiddenMs = 0L;
        if (foreground) {
            hiddenMs = (hostHiddenSinceMs > 0L) ? Math.max(0L, nowMs - hostHiddenSinceMs) : 0L;
            hostHiddenSinceMs = 0L;
        } else if (hostHiddenSinceMs <= 0L) {
            hostHiddenSinceMs = nowMs;
        }
        vdPool.setHostHiddenHold(HostBackgroundPolicy.holdsReclaimWhileHidden(foreground, hostSuspendWhenHidden));

        int parked = 0;
        int resumed = 0;
        for (WindowSession ws : sessionsById.values()) {
            if (ws.displayId <= 0) continue;
            boolean mounted = attachedSurfaces.containsKey(ws.windowId);
            if (foreground) {
                if (ws.awaitingHelperReattach && mounted) {
                    ws.awaitingHelperReattach = false;
                    resumed++;
                }
            } else if (ws.isLive() && HostBackgroundPolicy.parksWindowsWhileHidden(hostSuspendWhenHidden)
                    && !mounted && !ws.awaitingHelperReattach) {
                // Only windows that were being drawn are parked. A minimized window is already the state the
                // user asked for, and its resume path must keep re-surfacing the task (a window whose app
                // moved itself to the back has to be brought forward, not merely re-attached).
                ws.awaitingHelperReattach = true;
                parked++;
            }
        }
        // Every detach of the last Surface is the same edge; only the first one is worth a log line.
        if (!changed && parked == 0 && resumed == 0) return;

        int sleeping = 0;
        for (WindowSession ws : sessionsById.values()) {
            if (ws.displayId > 0 && !isDisplayAwakeLocked(ws.displayId)) sleeping++;
        }
        System.out.println(HostBackgroundPolicy.anchor(
                foreground,
                vdPool.isHostHiddenHold(),
                sleeping,
                sessionsById.size(),
                vdPool.getActiveCount(),
                parked,
                resumed,
                hostSuspendWhenHidden,
                reason,
                foreground ? hiddenMs : 0L));
        String states = describeGuestStates();
        if (!states.isEmpty()) System.out.println(states);
    }

    /** True unless the platform reports this hosted display powered down; unknown counts as awake. */
    private boolean isDisplayAwakeLocked(int displayId) {
        String power = runtimeBridge.describeDisplayPower(displayId);
        return power == null || !"off".equals(power);
    }

    public boolean updateWindowFrame(int windowId, int left, int top, int right, int bottom, String presentation) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(1);
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return false;
            boolean stage = BridgeProtocol.PRES_STAGE_AREA.equals(presentation)
                    || BridgeProtocol.PRES_STAGE_RESTORE.equals(presentation);
            if (stage) {
                layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, System.currentTimeMillis(), pending);
            } else if (ws.frame.left != left || ws.frame.top != top || ws.frame.right != right
                    || ws.frame.bottom != bottom || (presentation != null && !presentation.equals(ws.presentation))) {
                ws.preAutoOrientationFrame = null;
            }
            layoutManager.applyFrameUpdateLocked(
                    sessionsById.values(), ws, left, top, right, bottom, presentation, pending);
            if (!stage && config.isFollowAppOrientation() && !ws.manualOrientationOverride
                    && ws.orientationRequest != Integer.MIN_VALUE
                    && !BridgeProtocol.PRES_FLOATING.equals(ws.presentation)) {
                layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.direction(ws.orientationRequest),
                        System.currentTimeMillis(), pending);
            }
            stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        notifySceneDirty();
        return true;
    }

    public boolean resizeWindowDisplay(int windowId, int contentW, int contentH, int reqDpi) {
        int cw, ch, dpi;
        boolean needResize;
        VirtualDisplayPool.ResizeRequest request = null;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return false;
            cw = DisplayGeometryUtil.alignEven(contentW, 240, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            ch = DisplayGeometryUtil.alignEven(contentH, 200, DisplayGeometryUtil.MAX_WINDOW_EDGE_PX);
            int customDpi = config.resolveEffectiveCustomDpi(ws.pkg);
            dpi = (reqDpi > 0) ? DisplayGeometryUtil.clampDpi(reqDpi)
                    : (customDpi > 0 ? customDpi : io.github.lengsukq.opaldesk.input.DisplayTuningBounds.resolveResponsiveDpi(
                            layoutManager.responsiveWorkspaceDpiLocked(), config.resolveEffectiveWindowScalePct(ws.pkg)));
            if (config.isAppResolutionLocked(ws.pkg)) {
                // Same rule as an attach: the locked spec wins over anything the host reports, and it is
                // resolved with the window's real presentation.
                int[] lockedSpec = layoutManager.computeWindowSpecLocked(
                        ws.frame, BridgeProtocol.PRES_FULLSCREEN.equals(ws.presentation), ws.pkg);
                cw = lockedSpec[0];
                ch = lockedSpec[1];
                dpi = lockedSpec[2];
            }
            needResize = (cw != ws.contentWidth || ch != ws.contentHeight || dpi != ws.contentDpi);
            if (needResize || vdPool.hasUnconfirmedResize(windowId)) {
                ws.contentWidth = cw;
                ws.contentHeight = ch;
                ws.contentDpi = dpi;
                ws.markResized(System.currentTimeMillis());
                request = vdPool.reserveResize(windowId, cw, ch, dpi);
                // This commit reaches the platform without the layout manager's rotation freeze, so the
                // hosted app does re-lay out and re-applies its orientation request a moment later. Until
                // it does, the platform answers ROTATION_0 for a display the app holds sideways; without
                // this mark the commit would flip the window back to its portrait box ("拖完尺寸刷一下").
                armRotationSettleLocked(windowId);
            }
        }
        if (request != null) {
            vdPool.applyResize(request);
        }
        return true;
    }

    public boolean performWindowAction(int windowId, int action, byte[] optionalPreMinimizeSnapshot) {
        return performWindowActionInternal(windowId, action, optionalPreMinimizeSnapshot, true);
    }

    private boolean performWindowActionInternal(
            int windowId, int action, byte[] optionalPreMinimizeSnapshot, boolean forceStopOnClose) {
        return performWindowActionInternal(windowId, action, optionalPreMinimizeSnapshot, forceStopOnClose, null);
    }

    private boolean performWindowActionInternal(
            int windowId, int action, byte[] optionalPreMinimizeSnapshot, boolean forceStopOnClose, Object rejectedSurface) {
        return performWindowActionInternal(windowId, action, optionalPreMinimizeSnapshot, forceStopOnClose, rejectedSurface, null);
    }

    private boolean performWindowActionInternal(
            int windowId, int action, byte[] optionalPreMinimizeSnapshot, boolean forceStopOnClose,
            Object rejectedSurface, java.util.function.Predicate<WindowSession> guard) {
        int taskToRemove = -1, displayToRelease = -1, closeUserId = 0;
        String pkgToClose = null, pkgToReload = null, reloadCls = "";
        /** The user just brought a hidden window back; its direction is probed outside the scene lock. */
        boolean restoreRotationProbe = false;
        int reloadUserId = 0, reloadOldTaskId = -1, reloadDisplayId = -1;
        boolean shouldForceStopPkg = false, allSurfacesNowDetached = false, independentReload = false;
        boolean notifyDirtyAfterResize = false;
        List<CompositorLayoutManager.PendingDisplayResize> pendingResizes = new ArrayList<>(1);

        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null) return false;
            if (guard != null && !guard.test(ws)) return false;
            if (rejectedSurface != null && (attachedSurfaces.get(windowId) != rejectedSurface
                    || ws.taskId > 0 || !ws.isLive())) return false;
            long now = System.currentTimeMillis();
            switch (action) {
                case BridgeProtocol.WIN_ACTION_FOCUS:
                case BridgeProtocol.WIN_ACTION_WAKE: {
                    boolean wasHidden = ws.isMinimized() || ws.isHibernated();
                    if (wasHidden) {
                        ws.state = BridgeProtocol.STATE_LIVE;
                        ws.minimizedAtMs = 0L;
                        // Waking is where "(landscape box + rotation 0)" would otherwise be published:
                        // the client's first frame has to carry the real direction.
                        armRotationSettleLocked(windowId);
                    }
                    layoutManager.focusWindowLocked(sessionsById.values(), ws, now);
                    markDirtyAndNotifyLocked();
                    if (wasHidden) restoreRotationProbe = true;
                    break;
                }
                case BridgeProtocol.WIN_ACTION_MINIMIZE:
                    if (optionalPreMinimizeSnapshot != null && optionalPreMinimizeSnapshot.length > 0) {
                        ws.hibernatedSnapshotBytes = optionalPreMinimizeSnapshot;
                        ws.snapshotVersion++;
                    }
                    if (ws.displayId > 0) vdPool.detachSurfaceOnly(windowId);
                    Object minSurf = attachedSurfaces.remove(windowId);
                    if (minSurf != null) runtimeBridge.releaseSurfaceHandle(minSurf);
                    layoutManager.restoreFullscreenBeforeMinimizeLocked(ws);
                    ws.state = BridgeProtocol.STATE_MINIMIZED;
                    ws.minimizedAtMs = now;
                    ws.focused = false;
                    layoutManager.promoteTopVisibleFocusLocked(sessionsById.values(), now);
                    allSurfacesNowDetached = attachedSurfaces.isEmpty();
                    markDirtyAndNotifyLocked();
                    break;
                case BridgeProtocol.WIN_ACTION_TOGGLE_MAXIMIZE:
                    layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, now, pendingResizes);
                    layoutManager.applyToggleMaximizeLocked(sessionsById.values(), ws, now, pendingResizes);
                    if (config.isFollowAppOrientation() && !ws.manualOrientationOverride && ws.orientationRequest != Integer.MIN_VALUE)
                        layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.direction(ws.orientationRequest), now, pendingResizes);
                    stateSeq.incrementAndGet();
                    notifyDirtyAfterResize = true;
                    break;
                case BridgeProtocol.WIN_ACTION_TOGGLE_FULLSCREEN:
                    layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.FREE, now, pendingResizes);
                    layoutManager.applyToggleFullscreenLocked(sessionsById.values(), ws, now, pendingResizes);
                    if (config.isFollowAppOrientation() && !ws.manualOrientationOverride && ws.orientationRequest != Integer.MIN_VALUE)
                        layoutManager.applyAppOrientationLocked(ws, AppOrientationPolicy.direction(ws.orientationRequest), now, pendingResizes);
                    stateSeq.incrementAndGet();
                    notifyDirtyAfterResize = true;
                    break;
                case BridgeProtocol.WIN_ACTION_CLOSE:
                    layoutManager.rememberWindowBoundsLocked(ws);
                    sessionsById.remove(windowId);
                    orientationRescueArmedAtMs.remove(windowId);
                    orientationRescueDone.remove(windowId);
                    rotationSettleUntilMs.remove(windowId);
                    Object closeSurf = attachedSurfaces.remove(windowId);
                    if (closeSurf != null) runtimeBridge.releaseSurfaceHandle(closeSurf);
                    if (ws.displayId > 0) {
                        vdPool.detachSurfaceOnly(windowId);
                        displayToRelease = ws.displayId;
                        pkgToClose = ws.pkg;
                        closeUserId = ws.userId;
                    }
                    if (forceStopOnClose && !ws.widgetActionOnly && !ws.independentTask && ws.pkg != null && !ws.pkg.isEmpty()
                            && !PackagePolicy.shouldSkipForceStopOnClose(ws.pkg)) {
                        boolean hasOther = false;
                        for (WindowSession other : sessionsById.values()) {
                            if (ws.pkg.equals(other.pkg) && ws.userId == other.userId) { hasOther = true; break; }
                        }
                        if (!hasOther) { pkgToClose = ws.pkg; closeUserId = ws.userId; shouldForceStopPkg = true; }
                    }
                    taskToRemove = ws.taskId;
                    layoutManager.promoteTopVisibleFocusLocked(sessionsById.values(), now);
                    allSurfacesNowDetached = attachedSurfaces.isEmpty();
                    markDirtyAndNotifyLocked();
                    break;
                case BridgeProtocol.WIN_ACTION_TOGGLE_ORIENTATION:
                    ws.manualOrientationOverride = true;
                    ws.preAutoOrientationFrame = null;
                    layoutManager.applyToggleOrientationLocked(sessionsById.values(), ws, now, pendingResizes);
                    stateSeq.incrementAndGet();
                    notifyDirtyAfterResize = true;
                    break;
                case BridgeProtocol.WIN_ACTION_RELOAD_APP:
                    independentReload = ws.independentTask || hasOtherWindowForSameAppLocked(ws);
                    if (independentReload && (ws.displayId <= 0 ||
                            !runtimeBridge.supportsIndependentLaunch(ws.pkg, ws.activityClass, ws.userId))) return false;
                    if (ws.taskId > 0) {
                        for (WindowSession sibling : sessionsById.values()) {
                            if (sibling.windowId != windowId && sibling.taskId == ws.taskId) return false;
                        }
                        if (independentReload && !runtimeBridge.taskIdentityMatches(ws.taskId, ws.pkg, ws.userId)) return false;
                    }
                    pkgToReload = ws.pkg; reloadUserId = ws.userId; reloadCls = ws.activityClass;
                    reloadDisplayId = ws.displayId; reloadOldTaskId = ws.taskId;
                    ws.taskId = -1; ws.taskConfirmedDisplayId = -1; ws.lastLaunchAtMs = now; ws.lastActiveAtMs = now;
                    ws.orientationActivityKey = "";
                    ws.orientationRequest = Integer.MIN_VALUE;
                    ws.emptyDisplayTicks = 0; ws.emptySinceMs = 0L;
                    layoutManager.focusWindowLocked(sessionsById.values(), ws, now);
                    markDirtyAndNotifyLocked();
                    break;
                default:
                    return false;
            }
        }

        if (restoreRotationProbe) {
            // Outside the lock: the poll re-resolves geometry and pushes the scene the client needs for
            // the very first frame of the restore, instead of one 250ms tick later.
            probeRotationAfterRestore(windowId, "wake");
            return true;
        }

        if (!pendingResizes.isEmpty()) {
            flushPendingResizes(pendingResizes);
        }
        if (notifyDirtyAfterResize) {
            notifySceneDirty();
            return true;
        }

        Set<Integer> tasksToRemoveOnClose = new LinkedHashSet<>();
        if (taskToRemove > 0) tasksToRemoveOnClose.add(taskToRemove);
        if (displayToRelease > 0) {
            List<Integer> displayTasks = runtimeBridge.findAllTaskIdsOnDisplay(displayToRelease);
            if (displayTasks != null) {
                for (Integer tid : displayTasks) { if (tid != null && tid > 0) tasksToRemoveOnClose.add(tid); }
            }
            if (tasksToRemoveOnClose.isEmpty() && pkgToClose != null) {
                int fallbackTid = runtimeBridge.findTopTaskIdOnDisplay(displayToRelease, pkgToClose, closeUserId);
                if (fallbackTid > 0) tasksToRemoveOnClose.add(fallbackTid);
            }
        }
        synchronized (lock) {
            for (WindowSession sibling : sessionsById.values()) tasksToRemoveOnClose.remove(sibling.taskId);
        }
        for (int tid : tasksToRemoveOnClose) runtimeBridge.removeTask(tid);
        if (displayToRelease > 0) {
            System.out.println("OPALDESK_RELEASE reason=user display=" + displayToRelease
                    + " wid=" + windowId + " pkg=" + pkgToClose + " user=" + closeUserId + " action=close");
            vdPool.releaseLease(windowId);
            runtimeBridge.onDisplayReleased(displayToRelease);
        }
        if (shouldForceStopPkg && pkgToClose != null && !pkgToClose.isEmpty()) {
            runtimeBridge.forceStopPackage(pkgToClose, closeUserId);
        }
        if (allSurfacesNowDetached) runtimeBridge.onAllClientSurfacesDetached();
        if (pkgToReload != null && !pkgToReload.isEmpty()) {
            if (reloadOldTaskId > 0) runtimeBridge.removeTask(reloadOldTaskId);
            if (!independentReload) runtimeBridge.forceStopPackage(pkgToReload, reloadUserId);
            if (reloadDisplayId > 0) {
                int newTid = independentReload
                        ? runtimeBridge.launchIndependentFullscreenApp(pkgToReload, reloadCls, reloadUserId, reloadDisplayId, -1)
                        : runtimeBridge.relaunchFreshFullscreenApp(pkgToReload, reloadCls, reloadUserId, reloadDisplayId);
                long relaunchedAt = System.currentTimeMillis();
                synchronized (lock) {
                    WindowSession ws = sessionsById.get(windowId);
                    if (ws != null) {
                        ws.lastLaunchAtMs = relaunchedAt; ws.lastActiveAtMs = relaunchedAt;
                        ws.emptyDisplayTicks = 0; ws.emptySinceMs = 0L;
                        if (newTid > 0) {
                            for (WindowSession sibling : sessionsById.values()) {
                                if (sibling.windowId != windowId && sibling.taskId == newTid) { newTid = LAUNCH_REJECTED; break; }
                            }
                        }
                        if (newTid > 0 && ws.displayId == reloadDisplayId) ws.taskId = newTid;
                        else newTid = LAUNCH_REJECTED;
                        markDirtyAndNotifyLocked();
                    } else newTid = LAUNCH_REJECTED;
                }
                if (independentReload && newTid <= 0) return false;
            }
        }
        return true;
    }

    public byte[] getHibernatedSnapshotBytes(int windowId) {
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            return (ws != null) ? ws.hibernatedSnapshotBytes : null;
        }
    }

    public void updateCachedSnapshot(int windowId, byte[] bytes) {
        if (bytes == null || bytes.length == 0) return;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws != null) { ws.hibernatedSnapshotBytes = bytes; ws.snapshotVersion++; }
        }
    }

    public boolean reconcileWindowAfterBack(int windowId) { return taskReconciler.reconcileWindowAfterBack(windowId); }
    public void reconcileWithSystemTasks() { taskReconciler.reconcileWithSystemTasks(System.currentTimeMillis()); }
    public void reconcileWithSystemTasks(long now) { taskReconciler.reconcileWithSystemTasks(now); }

    public String getFullscreenWindowTitle() {
        synchronized (lock) { return CompositorSceneSerializer.getFullscreenWindowTitle(sessionsById.values()); }
    }

    public boolean exitFullscreenIfActive() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>();
        boolean restored;
        synchronized (lock) {
            restored = layoutManager.exitFullscreenIfActiveLocked(sessionsById.values(), pending);
            if (restored) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (restored) notifySceneDirty();
        return restored;
    }

    public boolean snapFocusedWindow(boolean leftHalf) {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(1);
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.snapFocusedWindowLocked(
                    sessionsById.values(), leftHalf, System.currentTimeMillis(), pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
        return changed;
    }

    public boolean applyQuickSplitTwo() {
        List<CompositorLayoutManager.PendingDisplayResize> pending = new ArrayList<>(2);
        boolean changed;
        synchronized (lock) {
            changed = layoutManager.applyQuickSplitTwoLocked(
                    sessionsById.values(), System.currentTimeMillis(), pending);
            if (changed) stateSeq.incrementAndGet();
        }
        flushPendingResizes(pending);
        if (changed) notifySceneDirty();
        return changed;
    }

    public boolean switchNextWindow() {
        synchronized (lock) {
            boolean changed = layoutManager.switchNextWindowLocked(
                    sessionsById.values(), System.currentTimeMillis());
            if (changed) markDirtyAndNotifyLocked();
            return changed;
        }
    }

    public void minimizeAllWindows() {
        List<Object> surfacesToRelease = new ArrayList<>();
        long now = System.currentTimeMillis();
        synchronized (lock) {
            boolean changed = false;
            for (WindowSession ws : sessionsById.values()) {
                if (ws.isMinimized()) continue;
                if (ws.displayId > 0) vdPool.detachSurfaceOnly(ws.windowId);
                Object surf = attachedSurfaces.remove(ws.windowId);
                if (surf != null) surfacesToRelease.add(surf);
                layoutManager.restoreFullscreenBeforeMinimizeLocked(ws);
                ws.state = BridgeProtocol.STATE_MINIMIZED;
                ws.minimizedAtMs = now;
                ws.focused = false;
                changed = true;
            }
            if (changed) markDirtyAndNotifyLocked();
        }
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        runtimeBridge.onAllClientSurfacesDetached();
    }

    public void closeAllWindows(boolean removeUnderlyingTasks) {
        closeAllWindows(removeUnderlyingTasks, "user");
    }

    /**
     * Closes every window. {@code releaseReason} names who asked ({@code user} for "exit desktop", a Dock
     * or cast close, {@code shutdown} for the daemon teardown) so one log anchor explains every
     * {@code VirtualDisplay} the compositor gives up.
     */
    public void closeAllWindows(boolean removeUnderlyingTasks, String releaseReason) {
        List<Integer> tasksToRemove = new ArrayList<>();
        List<Integer> displaysToClean = new ArrayList<>();
        List<Object> surfacesToRelease = new ArrayList<>();
        List<String> releaseLog = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                layoutManager.rememberWindowBoundsLocked(ws);
                if (ws.displayId > 0) {
                    vdPool.detachSurfaceOnly(ws.windowId);
                    displaysToClean.add(ws.displayId);
                    releaseLog.add("OPALDESK_RELEASE reason=" + releaseReason + " display=" + ws.displayId
                            + " wid=" + ws.windowId + " pkg=" + ws.pkg + " user=" + ws.userId);
                }
                if (removeUnderlyingTasks && ws.taskId > 0) tasksToRemove.add(ws.taskId);
            }
            surfacesToRelease.addAll(attachedSurfaces.values());
            attachedSurfaces.clear();
            sessionsById.clear();
            markDirtyAndNotifyLocked();
        }
        for (String line : releaseLog) System.out.println(line);
        for (Object s : surfacesToRelease) runtimeBridge.releaseSurfaceHandle(s);
        if (removeUnderlyingTasks) {
            Set<Integer> allTasksToRemove = new LinkedHashSet<>(tasksToRemove);
            for (int d : displaysToClean) {
                List<Integer> displayTasks = runtimeBridge.findAllTaskIdsOnDisplay(d);
                if (displayTasks != null) {
                    for (Integer tid : displayTasks) { if (tid != null && tid > 0) allTasksToRemove.add(tid); }
                }
            }
            for (int t : allTasksToRemove) runtimeBridge.removeTask(t);
        }
        vdPool.releaseAll();
        for (int d : displaysToClean) runtimeBridge.onDisplayReleased(d);
        runtimeBridge.onAllClientSurfacesDetached();
    }

    public String toSceneJson() {
        synchronized (lock) {
            java.util.function.BooleanSupplier comboSup = this.comboKeyboardOuterSupplier;
            boolean comboKbdOuter = comboSup != null && comboSup.getAsBoolean();
            return CompositorSceneSerializer.toSceneJson(
                    sessionsById.values(), stateSeq.get(), config, vdPool, comboKbdOuter);
        }
    }

    private void handleWindowEvictedLocked(WindowSession victim, byte[] snapshotBytes) {
        int oldDisplayId = victim.displayId;
        victim.displayId = -1;
        victim.taskConfirmedDisplayId = -1;
        victim.vdUniqueId = "";
        // The display it was waiting to re-attach to is gone; the wake from here is a fresh lease.
        victim.awaitingHelperReattach = false;
        // A hibernated window wakes on a freshly created display, so the rescue probe has to re-arm.
        orientationRescueArmedAtMs.remove(victim.windowId);
        orientationRescueDone.remove(victim.windowId);
        // S1: the last observed rotation is deliberately kept. `rotationLandscape` and the landscape box
        // survive hibernation too, so publishing rotation 0 here is exactly the half-updated state
        // "(landscape frame + rot=0)" that shows the picture portrait for a moment; the wake polls the
        // platform immediately, and the settle mark below covers the fresh display's not-yet-applied 0.
        armRotationSettleLocked(victim.windowId);
        if (!victim.isMinimized()) victim.state = BridgeProtocol.STATE_HIBERNATED;
        victim.focused = false;
        if (snapshotBytes != null && snapshotBytes.length > 0) {
            victim.hibernatedSnapshotBytes = snapshotBytes;
            victim.snapshotVersion++;
        }
        Object surf = attachedSurfaces.remove(victim.windowId);
        if (surf != null) runtimeBridge.releaseSurfaceHandle(surf);
        if (oldDisplayId > 0) runtimeBridge.onDisplayReleased(oldDisplayId);
    }

    private WindowSession findByPackageAndUserLocked(String pkg, int userId) {
        int safeUserId = Math.max(0, userId);
        for (WindowSession ws : sessionsById.values()) {
            if (ws.matchesApp(pkg, safeUserId)) return ws;
        }
        return null;
    }

    /**
     * The remembered geometry of exactly one App instance, so an app clone ({@code pkg@userId}) reopens
     * where it was left instead of borrowing the primary user's window position.
     *
     * <p>The unified snapshot is the only per-{@code (pkg, userId)} record, so it is consulted first and
     * only the primary user falls back to the legacy per-package bounds file. A clone without a record of
     * its own takes the initial cascade: no geometry at all beats the wrong window's geometry.
     *
     * <p>Like the bounds lookup it replaces, a rect that does not fit the current workspace is clamped
     * into it and written back as the new baseline - for this App instance only.
     */
    private DaemonConfig.SavedWindowBounds rememberedBoundsLocked(String pkg, int userId) {
        WindowSnapshot record = config.getAllWindowSnapshots().get(WindowSnapshot.key(pkg, userId));
        if (record == null) {
            return (userId == UserProfileAppPolicy.PRIMARY_USER_ID) ? config.getSavedWindowBounds(pkg) : null;
        }
        int canvasW = config.getCanvasWidth();
        int canvasH = config.getCanvasHeight();
        int canvasDpi = config.getCanvasDpi();
        int topBarInsetDp = config.getTopBarReservedDp();
        DaemonConfig.SavedWindowBounds restored = record.toBounds();
        IntRect applied = restored.toCanvasRect(canvasW, canvasH, canvasDpi, topBarInsetDp);
        IntRect remembered = new IntRect(
                Math.round(restored.leftRatio * Math.max(360, canvasW)),
                Math.round(restored.topRatio * Math.max(360, canvasH)),
                Math.round(restored.rightRatio * Math.max(360, canvasW)),
                Math.round(restored.bottomRatio * Math.max(360, canvasH)));
        boolean moved = !applied.equals(remembered);
        System.out.println("OPALDESK_APP_GEOMETRY_RESTORE pkg=" + WindowSnapshot.key(pkg, userId)
                + " pres=" + restored.presentation
                + " canvas=" + canvasW + "x" + canvasH
                + " remembered=" + remembered.left + "," + remembered.top
                + " applied=" + applied.left + "," + applied.top
                + " size=" + applied.width() + "x" + applied.height()
                + (moved ? " moved=1" : " moved=0"));
        if (moved) {
            config.rememberWindowBounds(pkg, userId, applied, canvasW, canvasH, restored.presentation);
        }
        return restored;
    }

    private boolean hasAnyWindowForPackageLocked(String pkg) {
        for (WindowSession ws : sessionsById.values()) {
            if (pkg.equals(ws.pkg)) return true;
        }
        return false;
    }

    private boolean hasOtherWindowForSameAppLocked(WindowSession target) {
        if (target == null || target.pkg == null || target.pkg.isEmpty()) return false;
        for (WindowSession other : sessionsById.values()) {
            if (other != target && target.pkg.equals(other.pkg) && target.userId == other.userId) {
                return true;
            }
        }
        return false;
    }

    private void flushPendingResizes(List<CompositorLayoutManager.PendingDisplayResize> pending) {
        if (pending == null || pending.isEmpty()) return;
        for (CompositorLayoutManager.PendingDisplayResize req : pending) {
            VirtualDisplayPool.ResizeRequest request;
            synchronized (lock) {
                WindowSession ws = sessionsById.get(req.windowId);
                if (ws == null || ws.contentWidth != req.width
                        || ws.contentHeight != req.height || ws.contentDpi != req.dpi) continue;
                // A presentation change that re-resolved the exact same spec (a resolution-locked or
                // pixel-pinned window entering / leaving fullscreen) must not reach the platform at all:
                // `resize()` to the current size still costs a Display change the hosted app re-lays out
                // for. A resize the driver never confirmed is the one case that has to be retried.
                if (!req.specChanged && !vdPool.hasUnconfirmedResize(req.windowId)) continue;
                request = vdPool.reserveResize(req.windowId, req.width, req.height, req.dpi);
            }
            vdPool.applyResize(request);
        }
    }

    private void notifySceneDirty() {
        if (onSceneDirty != null) onSceneDirty.run();
    }

    private void markDirtyAndNotifyLocked() {
        stateSeq.incrementAndGet();
        if (onSceneDirty != null) onSceneDirty.run();
    }
}
