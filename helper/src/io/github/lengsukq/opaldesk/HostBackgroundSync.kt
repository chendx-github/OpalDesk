package io.github.lengsukq.opaldesk

import android.content.Context
import io.github.lengsukq.opaldesk.compositor.HostBackgroundPolicy
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol

/**
 * Visibility reporting for the host side of the compositor, plus the "suspend windows while the desktop is
 * hidden" switch, which the helper owns durably and re-pushes on every reconnect.
 *
 * <p>Visibility is reported as an aggregate over the hosts that can draw windows (the phone desktop and the
 * external-desktop activity), because they share one session: the external desktop staying open must not be
 * hidden by the phone desktop going away. The decision table lives in [HostBackgroundPolicy]; the daemon does
 * the actual work ([BridgeProtocol.Tx.SET_HOST_FOREGROUND]) and also derives the same edge from its own
 * client-Surface bookkeeping, so a missed callback can never fall back to the old suspend behavior.
 *
 * <p>Lifecycle callbacks run on the main thread, so only the bookkeeping happens inline: the binder round
 * trip is dispatched to [BridgeClient.ioExec] and never blocks `onStop`.
 */
private val hostVisibilityTracker = HostBackgroundPolicy.VisibleHostTracker()

/** Reports one host's visibility; only the aggregate transition is sent, and it is logged either way. */
internal fun BridgeClient.setHostForegroundAsyncImpl(ctx: Context?, host: String, visible: Boolean) {
    if (!hostVisibilityTracker.setVisible(host, visible)) return
    val suspendWhenHidden = AppPrefs.isSuspendWindowsWhenHiddenEnabled(ctx)
    val windows = runCatching { sceneFlow.value.windows.size }.getOrDefault(0)
    OpalLogStore.i(
        "Compositor",
        HostBackgroundPolicy.describeAnchor(
            host = host,
            foreground = hostVisibilityTracker.aggregateVisible(),
            suspendWhenHidden = suspendWhenHidden,
            windows = windows,
        ),
    )
    val appCtx = ctx?.applicationContext
    ioExec.execute { pushHostForegroundSyncImpl(appCtx, host) }
}

/**
 * Pushes the current aggregate visibility plus the switch. Used on every binder connect (the daemon may have
 * just restarted with default state) and when the user flips the switch; the caller owns the thread.
 */
internal fun BridgeClient.pushHostForegroundSyncImpl(ctx: Context?, reason: String) {
    val svc = getService() ?: return
    val suspendWhenHidden = AppPrefs.isSuspendWindowsWhenHiddenEnabled(ctx)
    val foreground = hostVisibilityTracker.aggregateVisible()
    transact(
        svc,
        BridgeProtocol.Tx.SET_HOST_FOREGROUND,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(if (foreground) 1 else 0)
            d.writeInt(HostBackgroundPolicy.encodeSuspendWhenHidden(suspendWhenHidden))
            d.writeString(reason)
        },
    ) { it.readInt() }
}
