package io.github.lengsukq.opaldesk.service

/**
 * Pure-JVM decision table for "后台保持窗口" (keep the desktop session alive in the background).
 *
 * <p>The reference behavior is macdesk's: minimising the desktop does not end the session - the windows,
 * the virtual displays and the app tasks stay where they are, so reopening the desktop is instant instead
 * of a reload. On Android that only holds if the helper process stays alive, which a Recents swipe does
 * not grant by itself: [io.github.lengsukq.opaldesk.BridgeService] is a foreground service, and it used to
 * stop itself on task removal whenever no external display or remote cast was active.
 *
 * <p>The criteria are kept free of `android.*` and of every singleton so a plain JUnit test can drive the
 * whole table. Every input is supplied by the caller: whether the user left the setting on, whether the
 * user is shutting the app down, how many windows the desktop currently has, and whether the daemon (the
 * only other owner of the session) is still alive.
 */
object DesktopKeepAlivePolicy {
    /**
     * Whether the desktop session is worth keeping alive after the UI is gone.
     *
     * <p>All four have to hold: the user left the switch on, the app is not being shut down, at least one
     * window exists (an empty workspace has nothing to keep), and the daemon is connected (a helper
     * without a daemon owns neither the windows nor the tasks, so it would be a bare notification).
     */
    fun shouldHoldDesktopSession(
        userEnabled: Boolean,
        userStopping: Boolean,
        liveWindowCount: Int,
        daemonConnected: Boolean,
    ): Boolean = userEnabled && !userStopping && liveWindowCount > 0 && daemonConnected

    /**
     * Whether [io.github.lengsukq.opaldesk.BridgeService] must keep running when its task is removed.
     *
     * <p>This is the Or of the pre-existing reasons (an active physical external display or a remote cast
     * session) and the new desktop keep-alive one, so turning the setting off restores today's behavior
     * exactly. Keeping the service is what keeps the process - and therefore the attached window session -
     * alive across a Recents swipe.
     */
    fun shouldKeepServiceOnTaskRemoved(
        userEnabled: Boolean,
        userStopping: Boolean,
        liveWindowCount: Int,
        daemonConnected: Boolean,
        hasPhysicalExternalDisplay: Boolean,
        hasRemoteCast: Boolean,
    ): Boolean = hasPhysicalExternalDisplay || hasRemoteCast || shouldHoldDesktopSession(
        userEnabled = userEnabled,
        userStopping = userStopping,
        liveWindowCount = liveWindowCount,
        daemonConnected = daemonConnected,
    )

    /** Log/diagnostic anchor reason for a start or stop decision (`OPALDESK_KEEPALIVE`). */
    fun describeReason(
        userEnabled: Boolean,
        userStopping: Boolean,
        liveWindowCount: Int,
        daemonConnected: Boolean,
        hasPhysicalExternalDisplay: Boolean,
        hasRemoteCast: Boolean,
    ): String {
        val parts = mutableListOf<String>()
        if (!userEnabled) parts += "disabled-by-user"
        if (userStopping) parts += "user-stopping"
        if (liveWindowCount <= 0) parts += "no-windows"
        if (!daemonConnected) parts += "daemon-down"
        if (hasPhysicalExternalDisplay) parts += "external-display"
        if (hasRemoteCast) parts += "remote-cast"
        return if (parts.isEmpty()) "desktop-active" else parts.joinToString(",")
    }
}
