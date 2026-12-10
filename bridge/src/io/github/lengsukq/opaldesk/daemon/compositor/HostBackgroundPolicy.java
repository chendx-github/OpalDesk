package io.github.lengsukq.opaldesk.daemon.compositor;

/**
 * Pure-JVM decision table for the host's visibility: what the compositor may do to a hosted App when the
 * desktop UI stops drawing.
 *
 * <p>The reference is macdesk: minimizing the desktop is desktop-layer bookkeeping only, and macdesk's own
 * "suspend" changes nothing but the frame rate of the encoder — it never unbinds a display's output, never
 * releases a {@code VirtualDisplay} and never changes a window's state, because releasing the display is
 * what reparents the task (the App jumps to the phone screen) and unbinding then re-binding the output is
 * what leaves a permanently black window on some ROMs. The engine holds the only two knobs this table
 * exposes: {@link #minimizedIdleReleaseMs} and {@link #holdsReclaimWhileHidden}.
 *
 * <p>Host visibility is deliberately not modelled as a window state. There is no
 * {@code STATE_HIDDEN_BY_HOST}: a window keeps whatever state the user left it in, and the only effect of
 * the host disappearing is that {@link CompositorTaskReconciler} and {@link VirtualDisplayPool} are told to
 * stop judging a display nobody can see.
 */
final class HostBackgroundPolicy {
    private HostBackgroundPolicy() {}

    /**
     * Idle grace before a minimized window hands its {@code VirtualDisplay} back. {@code 0} is the default
     * and means "never": the display stays leased, the task stays on it and the App keeps running. Only the
     * explicit power-save opt-in gets the old timed teardown.
     */
    static long minimizedIdleReleaseMs(boolean suspendWhenHidden) {
        return suspendWhenHidden ? CompositorTaskReconciler.MINIMIZED_VD_IDLE_RELEASE_MS : 0L;
    }

    /**
     * Whether soft reclaim (memory-pressure LRU hibernation) is held while the host is away. Held by
     * default: evicting the display of a window the user did not close is another way of pausing the App.
     * Pool admission still evicts when a new window needs a slot, so the OEM display quota is respected.
     */
    static boolean holdsReclaimWhileHidden(boolean hostForeground, boolean suspendWhenHidden) {
        return !hostForeground && !suspendWhenHidden;
    }

    /**
     * Whether displays the host stopped drawing are parked (skipped by the visibility-driven reconcile)
     * instead of being judged as abandoned windows.
     */
    static boolean parksWindowsWhileHidden(boolean suspendWhenHidden) {
        return !suspendWhenHidden;
    }

    /** One-word conclusion appended to {@link #anchor} explaining why nothing was suspended. */
    static String whyNotPaused(boolean suspendWhenHidden) {
        return suspendWhenHidden
                ? "power-save-opt-in-armed-reconciler-may-minimize-and-release"
                : "host-visibility-changed-window-state-lease-task-and-display-power-unchanged";
    }

    /**
     * Builds the {@code OPALDESK_BG} line: one grep away from answering "why is my App still running (or
     * not) after I minimized the desktop?".
     *
     * @param action what the daemon did about the edge: {@code none} parks the displays, {@code power-save}
     *     leaves the pre-fix teardown paths armed
     * @param sleeping how many hosted displays report a power state other than {@code on}
     */
    static String anchor(
            boolean foreground,
            boolean reclaimHeld,
            int sleeping,
            int windows,
            int leasedDisplays,
            int parked,
            int resumed,
            boolean suspendWhenHidden,
            String reason,
            long hiddenMs) {
        StringBuilder sb = new StringBuilder("OPALDESK_BG host=").append(foreground ? "start" : "stop")
                .append(" reclaim=").append(reclaimHeld ? "held" : "free")
                .append(" sleep=").append(sleeping)
                .append(" windows=").append(windows)
                .append(" displays=").append(leasedDisplays)
                .append(" parked=").append(parked)
                .append(" resumed=").append(resumed)
                .append(" action=").append(suspendWhenHidden ? "power-save" : "none")
                .append(" reason=").append(reason != null && !reason.isEmpty() ? reason : "unknown");
        if (foreground && hiddenMs > 0L) sb.append(" hiddenMs=").append(hiddenMs);
        return sb.append(" because=").append(whyNotPaused(suspendWhenHidden)).toString();
    }

    /** The per-window half of the dump: state, display and that display's power for one window. */
    static String windowLine(WindowSession ws, boolean surfaceMounted, String power) {
        return "OPALDESK_BG_WINDOW wid=" + ws.windowId
                + " pkg=" + ws.pkg
                + " user=" + ws.userId
                + " state=" + ws.state
                + " display=" + ws.displayId
                + " task=" + ws.taskId
                + " surface=" + (surfaceMounted ? "mounted" : "detached")
                + " parked=" + (ws.awaitingHelperReattach ? 1 : 0)
                + " power=" + power;
    }
}
