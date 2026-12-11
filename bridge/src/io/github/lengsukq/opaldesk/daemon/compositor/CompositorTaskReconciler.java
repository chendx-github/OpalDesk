package io.github.lengsukq.opaldesk.daemon.compositor;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.DisplayGeometryUtil;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure JVM task reconciliation and VirtualDisplay live-migration coordinator for {@link CompositorEngine}.
 */
final class CompositorTaskReconciler {
    /** Idle grace used only by the opt-in "suspend while the desktop is hidden" mode. */
    static final long MINIMIZED_VD_IDLE_RELEASE_MS = 45_000L;

    /**
     * Idle grace before a minimized window hands its {@code VirtualDisplay} back, {@code 0} = never. The
     * default is never, because releasing the lease destroys the display, which reparents the task onto
     * another screen and stops the App: minimizing has to stay a desktop-layer operation (macdesk keeps one
     * stable display per window). Leases are still given up where they always were - under pool pressure,
     * through {@code VirtualDisplayPool} LRU hibernation and the admission eviction in
     * {@code acquireOrBind} - so the OEM display quota is never exceeded by an idle minimized window.
     * {@link CompositorEngine} raises this to {@link #MINIMIZED_VD_IDLE_RELEASE_MS} only when the user
     * asked for the power-saving behavior.
     */
    private long minimizedIdleReleaseMs;

    interface ActionDispatcher {
        void markDirtyAndNotifyLocked();
        void performAction(int windowId, int action, boolean forceStopOnClose);
        boolean performGuardedAction(int windowId, int action, boolean forceStopOnClose,
                java.util.function.Predicate<WindowSession> guard);
    }

    private final Object lock;
    private final DaemonConfig config;
    private final VirtualDisplayPool vdPool;
    private final CompositorEngine.AppRuntimeBridge runtimeBridge;
    private final Map<Integer, WindowSession> sessionsById;
    private final Map<Integer, Object> attachedSurfaces;
    private final ActionDispatcher dispatcher;

    CompositorTaskReconciler(
            Object lock,
            DaemonConfig config,
            VirtualDisplayPool vdPool,
            CompositorEngine.AppRuntimeBridge runtimeBridge,
            Map<Integer, WindowSession> sessionsById,
            Map<Integer, Object> attachedSurfaces,
            ActionDispatcher dispatcher) {
        this.lock = lock;
        this.config = config;
        this.vdPool = vdPool;
        this.runtimeBridge = runtimeBridge;
        this.sessionsById = sessionsById;
        this.attachedSurfaces = attachedSurfaces;
        this.dispatcher = dispatcher;
    }

    void setMinimizedIdleReleaseMs(long releaseMs) {
        this.minimizedIdleReleaseMs = Math.max(0L, releaseMs);
    }

    long getMinimizedIdleReleaseMs() {
        return minimizedIdleReleaseMs;
    }

    int migrateLiveWindowsToCurrentDisplayDriver() {
        List<int[]> candidates = new ArrayList<>();
        synchronized (lock) {
            for (WindowSession ws : sessionsById.values()) {
                if (ws != null && ws.isLive() && ws.displayId > 0 && attachedSurfaces.containsKey(ws.windowId)) {
                    candidates.add(new int[]{ws.windowId, ws.contentWidth, ws.contentHeight, ws.contentDpi});
                }
            }
        }
        int migrated = 0;
        for (int[] item : candidates) {
            int winId = item[0];
            String pkg;
            int userId;
            synchronized (lock) {
                WindowSession ws = sessionsById.get(winId);
                pkg = (ws != null) ? ws.pkg : "";
                userId = (ws != null) ? ws.userId : 0;
            }
            int[] rebind = rebindWindowToFreshDisplay(winId);
            if (rebind == null) continue;
            migrated++;
            System.out.println("OPALDESK_VD_MIGRATED wid=" + winId + " pkg=" + pkg + " user=" + userId
                    + " oldDisplay=" + rebind[0] + " newDisplay=" + rebind[1]);
        }
        return migrated;
    }

    /**
     * Last-resort rescue for a ROM that ignored the app's orientation request on a display the daemon
     * created rotation-capable: the app has already been force-stopped by the caller, so this only has
     * to hand it a fresh display and start it there.
     *
     * <p>Moving onto the new display goes through {@link CompositorEngine.AppRuntimeBridge} exactly like
     * a driver migration: a cold launch when the stop released the task, {@code moveRootTaskToDisplay}
     * (the binder equivalent of {@code cmd activity display move-stack}, same root-task argument) when it
     * survived.
     */
    boolean rescueWindowOrientation(int windowId, String reason) {
        int[] rebind = rebindWindowToFreshDisplay(windowId);
        if (rebind == null) return false;
        System.out.println("OPALDESK_ORIENT rescue=" + reason + " wid=" + windowId
                + " oldDisplay=" + rebind[0] + " newDisplay=" + rebind[1]);
        return true;
    }

    /**
     * Recreates {@code winId}'s {@code VirtualDisplay} and moves its task onto the new one.
     *
     * @return {@code {oldDisplayId, newDisplayId}} or {@code null} when the window has no live lease
     *     or the re-creation was rolled back
     */
    private int[] rebindWindowToFreshDisplay(int winId) {
        int cfgFps = config.getTargetFps();
        float effFps = DisplayGeometryUtil.clampFps(cfgFps > 0 ? cfgFps : 60f, 60f);
        VirtualDisplayPool.RebindResult rebind;
        String pkg, cls;
        int userId, prevTaskId, newDisplayId;
        boolean independent;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(winId);
            Object surf = attachedSurfaces.get(winId);
            if (ws == null || !ws.isLive() || surf == null) return null;
            rebind = vdPool.recreateLease(ws, surf, ws.contentWidth, ws.contentHeight, ws.contentDpi, effFps);
            if (rebind == null || rebind.newLease == null) return null;
            ws.taskConfirmedDisplayId = -1;
            ws.displayId = rebind.newLease.displayId;
            ws.vdUniqueId = rebind.newLease.uniqueId;
            ws.lastLaunchAtMs = System.currentTimeMillis();
            ws.emptyDisplayTicks = 0;
            ws.emptySinceMs = 0L;
            pkg = ws.pkg;
            cls = ws.activityClass;
            userId = ws.userId;
            prevTaskId = ws.taskId;
            independent = ws.independentTask;
            newDisplayId = rebind.newLease.displayId;
            dispatcher.markDirtyAndNotifyLocked();
        }
        try {
            int movedTid = independent ? runtimeBridge.launchIndependentFullscreenApp(pkg, cls, userId, newDisplayId, prevTaskId)
                    : runtimeBridge.launchOrMoveFullscreenApp(pkg, cls, userId, newDisplayId, prevTaskId);
            if (movedTid > 0) {
                synchronized (lock) {
                    WindowSession ws = sessionsById.get(winId);
                    if (ws != null && ws.displayId == newDisplayId && !claimedBySiblingLocked(winId, movedTid)) {
                        ws.taskId = movedTid;
                        dispatcher.markDirtyAndNotifyLocked();
                    }
                }
            }
        } finally {
            vdPool.finishReleaseOldLease(rebind.oldLease);
        }
        return new int[]{rebind.oldLease.displayId, newDisplayId};
    }

    private boolean claimedBySiblingLocked(int windowId, int taskId) {
        return taskId > 0 && sessionsById.values().stream().anyMatch(w -> w.windowId != windowId && w.taskId == taskId);
    }

    private static boolean inResizeGrace(WindowSession ws, long now) {
        return ws.lastResizeAtMs > 0L && now >= ws.lastResizeAtMs
                && now - ws.lastResizeAtMs <= CompositorEngine.RESIZE_RECONCILE_GRACE_MS;
    }

    /** Returns true only when a negative task observation must be retried after resize settles. */
    boolean reconcileWindowAfterBack(int windowId) {
        int displayId, taskId, userId;
        boolean independent;
        String pkg;
        String uniqueId;
        long resizeAt, launchAt, activeAt;
        WindowSession original;
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (ws == null || !ws.isLive() || ws.displayId <= 0) return false;
            original = ws;
            displayId = ws.displayId;
            taskId = ws.taskId;
            pkg = ws.pkg;
            userId = ws.userId;
            independent = ws.independentTask;
            uniqueId = ws.vdUniqueId;
            resizeAt = ws.lastResizeAtMs;
            launchAt = ws.lastLaunchAtMs;
            activeAt = ws.lastActiveAtMs;
        }
        java.util.function.Predicate<WindowSession> sameTarget = ws -> ws == original && ws.isLive()
                && ws.displayId == displayId && java.util.Objects.equals(ws.vdUniqueId, uniqueId)
                && ws.taskId == taskId && ws.lastLaunchAtMs == launchAt;
        int visibleTid = independent ? runtimeBridge.findOwnedVisibleTask(displayId, pkg, userId, taskId)
                : runtimeBridge.findTopVisibleTaskIdOnDisplay(displayId, pkg, userId);
        if (visibleTid > 0) {
            synchronized (lock) {
                WindowSession ws = sessionsById.get(windowId);
                if (sameTarget.test(ws) && !claimedBySiblingLocked(windowId, visibleTid)) {
                    ws.emptyDisplayTicks = 0;
                    ws.emptySinceMs = 0L;
                    if (ws.taskId != visibleTid || ws.taskConfirmedDisplayId != displayId) {
                        ws.taskId = visibleTid;
                        ws.taskConfirmedDisplayId = displayId;
                        dispatcher.markDirtyAndNotifyLocked();
                    }
                }
            }
            return false;
        }
        boolean stillRunningInBg = runtimeBridge.isTaskRunningWithActivities(taskId, displayId);
        synchronized (lock) {
            WindowSession ws = sessionsById.get(windowId);
            if (!sameTarget.test(ws)) return false;
            if (inResizeGrace(ws, System.currentTimeMillis()) || ws.lastResizeAtMs != resizeAt) {
                ws.emptyDisplayTicks = 0;
                ws.emptySinceMs = 0L;
                System.out.println("OPALDESK_BACK_DEFER_RESIZE wid=" + windowId + " pkg=" + pkg);
                return true;
            }
            if (ws.lastActiveAtMs != activeAt) return false;
        }
        boolean applied = dispatcher.performGuardedAction(windowId,
                stillRunningInBg ? BridgeProtocol.WIN_ACTION_MINIMIZE : BridgeProtocol.WIN_ACTION_CLOSE,
                stillRunningInBg,
                ws -> sameTarget.test(ws) && ws.lastResizeAtMs == resizeAt && ws.lastActiveAtMs == activeAt
                        && !inResizeGrace(ws, System.currentTimeMillis()));
        if (applied) System.out.println((stillRunningInBg ? "OPALDESK_BACK_MOVED_TO_BG_MINIMIZE" :
                "OPALDESK_BACK_EXITED_CLOSE") + " wid=" + windowId + " pkg=" + pkg);
        return false;
    }

    void reconcileWithSystemTasks(long now) {
        List<Integer> checkWindowIds = new ArrayList<>();
        List<Integer> checkDisplayIds = new ArrayList<>();
        List<Integer> checkTaskIds = new ArrayList<>();
        List<String> checkPkgs = new ArrayList<>();
        List<Integer> checkUserIds = new ArrayList<>();
        List<Boolean> independentChecks = new ArrayList<>();

        synchronized (lock) {
            if (sessionsById.isEmpty()) return;
            for (WindowSession ws : sessionsById.values()) {
                // A window whose client surface went away with the UI process is deliberately not
                // reconciled: its display renders to nobody, so every task-visibility answer would be
                // "not visible" and the window would be minimized, then idle-released, for no reason.
                if (ws.isLive() && ws.displayId > 0 && !ws.awaitingHelperReattach) {
                    checkWindowIds.add(ws.windowId);
                    checkDisplayIds.add(ws.displayId);
                    checkTaskIds.add(ws.taskId);
                    checkPkgs.add(ws.pkg);
                    checkUserIds.add(ws.userId);
                    independentChecks.add(ws.independentTask);
                }
            }
        }

        Set<Integer> aliveTids = runtimeBridge.collectAliveTaskIds();
        Map<Integer, Integer> discoveredVisibleTasks = new LinkedHashMap<>();
        Map<Integer, Boolean> stillRunningBg = new LinkedHashMap<>();
        Map<Integer, Integer> checkedDisplays = new LinkedHashMap<>();
        for (int i = 0; i < checkWindowIds.size(); i++) {
            int wid = checkWindowIds.get(i);
            int dId = checkDisplayIds.get(i);
            checkedDisplays.put(wid, dId);
            int topVisibleTid = independentChecks.get(i)
                    ? runtimeBridge.findOwnedVisibleTask(dId, checkPkgs.get(i), checkUserIds.get(i), checkTaskIds.get(i))
                    : runtimeBridge.findTopVisibleTaskIdOnDisplay(dId, checkPkgs.get(i), checkUserIds.get(i));
            if (topVisibleTid > 0) {
                discoveredVisibleTasks.put(wid, topVisibleTid);
            } else {
                stillRunningBg.put(wid, runtimeBridge.isTaskRunningWithActivities(checkTaskIds.get(i), dId));
            }
        }

        List<Integer> toMinimize = new ArrayList<>();
        List<Integer> toClose = new ArrayList<>();
        synchronized (lock) {
            boolean dirty = false;
            for (WindowSession ws : sessionsById.values()) {
                if (ws.awaitingHelperReattach) continue;
                Integer liveTid = discoveredVisibleTasks.get(ws.windowId);
                if (liveTid != null && liveTid > 0 && checkedDisplays.get(ws.windowId) == ws.displayId
                        && !claimedBySiblingLocked(ws.windowId, liveTid)) {
                    ws.widgetActionOnly = false;
                    ws.widgetActionUntilMs = 0L;
                    ws.emptyDisplayTicks = 0;
                    ws.emptySinceMs = 0L;
                    if (ws.taskId != liveTid || ws.taskConfirmedDisplayId != ws.displayId) {
                        ws.taskId = liveTid;
                        ws.taskConfirmedDisplayId = ws.displayId;
                        dirty = true;
                    }
                } else if (ws.widgetActionUntilMs > now) {
                    continue;
                } else if (ws.widgetActionOnly && ws.displayId <= 0 && ws.taskId <= 0) {
                    // No client surface arrived before the reservation expired.
                    toClose.add(ws.windowId);
                } else if (inResizeGrace(ws, now)) {
                    // Off-surface VirtualDisplay resize momentarily toggles Display.STATE_OFF and
                    // triggers Activity reconfiguration; never treat that transient as backgrounded.
                    continue;
                } else if (ws.taskId > 0
                        && aliveTids != null
                        && !aliveTids.isEmpty()
                        && !aliveTids.contains(ws.taskId)
                        && !Boolean.TRUE.equals(stillRunningBg.get(ws.windowId))
                        && (now - ws.lastActiveAtMs) > 2200L) {
                    toClose.add(ws.windowId);
                } else if (ws.isLive() && ws.displayId > 0 && (now - ws.lastLaunchAtMs) > 2500L) {
                    boolean runningBg = Boolean.TRUE.equals(stillRunningBg.get(ws.windowId));
                    if (ws.emptySinceMs <= 0L) ws.emptySinceMs = now;
                    ws.emptyDisplayTicks++;
                    long emptyDurationMs = now - ws.emptySinceMs;
                    if (emptyDurationMs >= CompositorEngine.EMPTY_DISPLAY_SETTLE_MS) {
                        if (!runningBg && ws.taskId > 0 && (now - ws.lastActiveAtMs) > 1500L) {
                            toClose.add(ws.windowId);
                        } else if (ws.emptyDisplayTicks >= 2) {
                            if (runningBg) toMinimize.add(ws.windowId);
                            else toClose.add(ws.windowId);
                        }
                    }
                }
            }
            List<WindowSession> idleMinimizedToRelease = new ArrayList<>();
            long idleReleaseMs = minimizedIdleReleaseMs;
            if (idleReleaseMs > 0L) {
                for (WindowSession ws : sessionsById.values()) {
                    if (ws.isMinimized()
                            && !ws.awaitingHelperReattach
                            && ws.displayId > 0
                            && ws.minimizedAtMs > 0L
                            && (now - ws.minimizedAtMs) >= idleReleaseMs) {
                        idleMinimizedToRelease.add(ws);
                    }
                }
            }
            if (!idleMinimizedToRelease.isEmpty()) {
                for (WindowSession ws : idleMinimizedToRelease) {
                    int oldDisplayId = ws.displayId;
                    if ((ws.hibernatedSnapshotBytes == null || ws.hibernatedSnapshotBytes.length == 0)
                            && ws.taskId > 0) {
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
                    dirty = true;
                    System.out.println("OPALDESK_VD_MINIMIZED_IDLE_RELEASE wid=" + ws.windowId
                            + " pkg=" + ws.pkg
                            + " displayId=" + oldDisplayId
                            + " graceMs=" + idleReleaseMs
                            + " idleMs=" + (now - ws.minimizedAtMs));
                    if (oldDisplayId > 0) {
                        runtimeBridge.onDisplayReleased(oldDisplayId);
                    }
                }
            }
            if (dirty) dispatcher.markDirtyAndNotifyLocked();
        }

        for (int wid : toMinimize) {
            dispatcher.performAction(wid, BridgeProtocol.WIN_ACTION_MINIMIZE, true);
        }
        for (int wid : toClose) {
            dispatcher.performAction(wid, BridgeProtocol.WIN_ACTION_CLOSE, false);
        }
    }
}
