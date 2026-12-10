package io.github.lengsukq.opaldesk.compositor

/**
 * Pure-JVM decision table for "the desktop UI stopped drawing".
 *
 * <p>The reported bug: minimizing the desktop, or simply leaving it, paused or quit the hosted Apps. The
 * reference behavior is macdesk's - minimizing is desktop bookkeeping, the guest keeps its display, its task
 * and its frame production, and coming back re-attaches the picture instead of starting the App again.
 *
 * <p>Two questions live here, and both are answered without touching Android:
 *  - which value the daemon's "suspend while hidden" opt-in has (`false` by default, i.e. never suspend),
 *  - whether a lifecycle callback is a real aggregate visibility change, because the phone desktop and the
 *    external-desktop activity each report their own visibility and one of them going away must not hide the
 *    session the other one is still drawing.
 *
 * The daemon owns the actual decisions ([io.github.lengsukq.opaldesk.protocol.BridgeProtocol.Tx.SET_HOST_FOREGROUND]);
 * this only decides what to report and what that report means.
 */
object HostBackgroundPolicy {

    /**
     * Default of the explicit power-saving switch. Off = macdesk semantics: a hidden desktop changes no
     * window state, releases no display and holds the pool's soft reclaim.
     */
    const val DEFAULT_SUSPEND_WHEN_HIDDEN = false

    /**
     * The pre-fix teardown grace a minimized window used to get before its VirtualDisplay was handed back.
     * Only reachable with the power-saving switch on; releasing the display is what reparents the task and
     * stops the App, so it must never be the default.
     */
    const val LEGACY_MINIMIZED_VD_IDLE_RELEASE_MS = 45_000L

    /** Idle grace the daemon should apply to a minimized window, {@code 0} = never release it. */
    fun minimizedIdleReleaseMs(suspendWhenHidden: Boolean): Long =
        if (suspendWhenHidden) LEGACY_MINIMIZED_VD_IDLE_RELEASE_MS else 0L

    /** Whether the daemon must hold soft reclaim (memory-pressure hibernation) while the host is hidden. */
    fun holdsReclaimWhileHidden(suspendWhenHidden: Boolean): Boolean = !suspendWhenHidden

    /** The user-facing switch value round-tripped to the daemon as an int. */
    fun encodeSuspendWhenHidden(suspendWhenHidden: Boolean): Int = if (suspendWhenHidden) 1 else 0

    /**
     * Tracks the visibility of every window-hosting UI. The aggregate, not one Activity, is what the daemon
     * needs: the phone desktop and the external-desktop Activity are separate hosts of the same session.
     */
    class VisibleHostTracker {
        private val visibleHosts = LinkedHashSet<String>()
        private var reported = false

        /** @return true when the aggregate visibility changed (i.e. this edge has to be reported). */
        @Synchronized
        fun setVisible(host: String, visible: Boolean): Boolean {
            val key = host.trim()
            if (key.isEmpty()) return false
            val wasAnyVisible = aggregateVisible()
            reported = true
            if (visible) visibleHosts.add(key) else visibleHosts.remove(key)
            return wasAnyVisible != aggregateVisible()
        }

        /**
         * True while some host draws windows. Before any host reported, the session is treated as visible:
         * a freshly connected daemon must not park every display because the first callback has not run yet.
         */
        @Synchronized
        fun aggregateVisible(): Boolean = !reported || visibleHosts.isNotEmpty()

        @Synchronized
        fun reset() {
            visibleHosts.clear()
            reported = false
        }
    }

    /**
     * One-word reason for the {@code OPALDESK_BG} anchor. {@code action=none} is the macdesk default: the
     * host asked for nothing more than "I am not drawing", so nothing about a hosted App may change.
     */
    fun describeAction(suspendWhenHidden: Boolean): String = if (suspendWhenHidden) "power-save" else "none"

    /**
     * The Helper-side half of the anchor, so the in-app log shows the same conclusion the daemon prints.
     */
    fun describeAnchor(
        host: String,
        foreground: Boolean,
        suspendWhenHidden: Boolean,
        windows: Int,
    ): String {
        val reclaim = if (foreground || !holdsReclaimWhileHidden(suspendWhenHidden)) "free" else "held"
        return "OPALDESK_BG host=" + (if (foreground) "start" else "stop") +
            " reclaim=" + reclaim +
            " sleep=0 windows=" + windows +
            " action=" + describeAction(suspendWhenHidden) +
            " reason=" + host +
            " because=" + (if (suspendWhenHidden) {
                "power-save-opt-in-armed-host-may-suspend"
            } else {
                "host-visibility-is-not-a-window-state-lease-task-or-display-power-change"
            })
    }
}
