package io.github.lengsukq.opaldesk.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "后台保持窗口" decision table: minimizing or swiping the desktop away must not end the window
 * session, while an explicit exit, an empty workspace, a dead daemon, or a user who turned the switch off
 * must behave exactly like before. Pure criteria only - no service is started here.
 */
class DesktopKeepAlivePolicyTest {

    private fun hold(
        enabled: Boolean = true,
        stopping: Boolean = false,
        windows: Int = 2,
        daemonConnected: Boolean = true,
    ) = DesktopKeepAlivePolicy.shouldHoldDesktopSession(
        userEnabled = enabled,
        userStopping = stopping,
        liveWindowCount = windows,
        daemonConnected = daemonConnected,
    )

    /** The user-reported case: the desktop is minimized with windows still open. */
    @Test
    fun aDesktopWithWindowsIsHeldAfterTheUiIsGone() {
        assertTrue(hold())
        assertTrue(
            DesktopKeepAlivePolicy.shouldKeepServiceOnTaskRemoved(
                userEnabled = true,
                userStopping = false,
                liveWindowCount = 2,
                daemonConnected = true,
                hasPhysicalExternalDisplay = false,
                hasRemoteCast = false,
            ),
        )
        assertFalse(
            "the foreground service keeps running, so the process and its windows survive",
            BridgeServiceLifecyclePolicy.shouldStopSelfOnTaskRemoved(
                hasPhysicalExternal = false,
                hasRemoteCast = false,
                desktopKeepAlive = true,
            ),
        )
    }

    /** Switching the setting off has to give back today's behavior, not a new one of its own. */
    @Test
    fun turningTheSwitchOffBehavesExactlyLikeBefore() {
        assertFalse(hold(enabled = false))
        assertFalse(
            DesktopKeepAlivePolicy.shouldKeepServiceOnTaskRemoved(
                userEnabled = false,
                userStopping = false,
                liveWindowCount = 3,
                daemonConnected = true,
                hasPhysicalExternalDisplay = false,
                hasRemoteCast = false,
            ),
        )
        assertTrue(
            BridgeServiceLifecyclePolicy.shouldStopSelfOnTaskRemoved(
                hasPhysicalExternal = false,
                hasRemoteCast = false,
                desktopKeepAlive = false,
            ),
        )
    }

    /** Every "nothing to keep" criterion releases the hold: exit, empty workspace, dead daemon. */
    @Test
    fun anExitAnEmptyWorkspaceAndADeadDaemonAllReleaseTheHold() {
        assertFalse(hold(stopping = true))
        assertFalse(hold(windows = 0))
        assertFalse(hold(daemonConnected = false))
    }

    /** The pre-existing reasons still win on their own, with the setting off. */
    @Test
    fun externalDisplayAndCastKeepTheServiceWithoutTheSetting() {
        assertTrue(
            DesktopKeepAlivePolicy.shouldKeepServiceOnTaskRemoved(
                userEnabled = false,
                userStopping = false,
                liveWindowCount = 0,
                daemonConnected = false,
                hasPhysicalExternalDisplay = true,
                hasRemoteCast = false,
            ),
        )
        assertTrue(
            DesktopKeepAlivePolicy.shouldKeepServiceOnTaskRemoved(
                userEnabled = false,
                userStopping = false,
                liveWindowCount = 0,
                daemonConnected = false,
                hasPhysicalExternalDisplay = false,
                hasRemoteCast = true,
            ),
        )
    }

    /** The log anchor names the criterion that released the hold, so a stop is never unexplainable. */
    @Test
    fun theReasonNamesWhyTheSessionIsHeldOrReleased() {
        assertEquals(
            "desktop-active",
            DesktopKeepAlivePolicy.describeReason(
                userEnabled = true, userStopping = false, liveWindowCount = 1,
                daemonConnected = true, hasPhysicalExternalDisplay = false, hasRemoteCast = false,
            ),
        )
        assertEquals(
            "disabled-by-user",
            DesktopKeepAlivePolicy.describeReason(
                userEnabled = false, userStopping = false, liveWindowCount = 4,
                daemonConnected = true, hasPhysicalExternalDisplay = false, hasRemoteCast = false,
            ),
        )
        assertEquals(
            "user-stopping,no-windows,daemon-down",
            DesktopKeepAlivePolicy.describeReason(
                userEnabled = true, userStopping = true, liveWindowCount = 0,
                daemonConnected = false, hasPhysicalExternalDisplay = false, hasRemoteCast = false,
            ),
        )
        assertEquals(
            "external-display,remote-cast",
            DesktopKeepAlivePolicy.describeReason(
                userEnabled = true, userStopping = false, liveWindowCount = 2,
                daemonConnected = true, hasPhysicalExternalDisplay = true, hasRemoteCast = true,
            ),
        )
    }
}
