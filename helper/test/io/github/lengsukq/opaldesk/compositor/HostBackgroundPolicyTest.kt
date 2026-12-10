package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The default that fixes the reported bug: hiding the desktop suspends nothing. Also pins the aggregate
 * visibility rule, because the phone desktop and the external-desktop Activity are two hosts of one session
 * and one of them going away must not hide the other one's windows.
 */
class HostBackgroundPolicyTest {

    @Test
    fun suspendWhenHiddenIsOffByDefaultAndThatMeansNothingIsReleased() {
        assertFalse(HostBackgroundPolicy.DEFAULT_SUSPEND_WHEN_HIDDEN)
        assertEquals(
            "The macdesk default keeps a minimized display leased forever",
            0L,
            HostBackgroundPolicy.minimizedIdleReleaseMs(HostBackgroundPolicy.DEFAULT_SUSPEND_WHEN_HIDDEN),
        )
        assertTrue(
            "Reclaim has to be held while the host is hidden",
            HostBackgroundPolicy.holdsReclaimWhileHidden(HostBackgroundPolicy.DEFAULT_SUSPEND_WHEN_HIDDEN),
        )
        assertEquals(
            "action=none is the macdesk semantic",
            "none",
            HostBackgroundPolicy.describeAction(HostBackgroundPolicy.DEFAULT_SUSPEND_WHEN_HIDDEN),
        )
    }

    @Test
    fun theOptInRestoresTheLegacyTeardownValues() {
        assertEquals(45_000L, HostBackgroundPolicy.minimizedIdleReleaseMs(suspendWhenHidden = true))
        assertFalse(HostBackgroundPolicy.holdsReclaimWhileHidden(suspendWhenHidden = true))
        assertEquals("power-save", HostBackgroundPolicy.describeAction(suspendWhenHidden = true))
        assertEquals(1, HostBackgroundPolicy.encodeSuspendWhenHidden(true))
        assertEquals(0, HostBackgroundPolicy.encodeSuspendWhenHidden(false))
    }

    @Test
    fun theAnchorNamesTheHostEdgeAndSaysWhyNothingWasPaused() {
        val stop = HostBackgroundPolicy.describeAnchor(
            host = "local_desktop",
            foreground = false,
            suspendWhenHidden = false,
            windows = 3,
        )
        assertTrue(stop, stop.startsWith("OPALDESK_BG host=stop reclaim=held sleep=0 windows=3 action=none"))
        assertTrue(stop, stop.contains("reason=local_desktop"))
        assertTrue(stop, stop.contains("host-visibility-is-not-a-window-state-lease-task-or-display-power-change"))

        val start = HostBackgroundPolicy.describeAnchor(
            host = "local_desktop",
            foreground = true,
            suspendWhenHidden = false,
            windows = 3,
        )
        assertTrue(start, start.startsWith("OPALDESK_BG host=start reclaim=free sleep=0 windows=3 action=none"))

        val powerSave = HostBackgroundPolicy.describeAnchor(
            host = "local_desktop",
            foreground = false,
            suspendWhenHidden = true,
            windows = 3,
        )
        assertTrue(powerSave, powerSave.contains("reclaim=free"))
        assertTrue(powerSave, powerSave.contains("action=power-save"))
    }

    @Test
    fun visibilityIsAggregatedOverEveryHostThatDrawsWindows() {
        val tracker = HostBackgroundPolicy.VisibleHostTracker()
        assertTrue("Nothing reported yet must not park a fresh daemon's displays", tracker.aggregateVisible())

        assertFalse(
            "A first visible report changes nothing, the session was assumed visible",
            tracker.setVisible("local_desktop", true),
        )
        assertFalse("The same host repeating itself is not", tracker.setVisible("local_desktop", true))
        assertFalse("A second visible host is not an edge", tracker.setVisible("external_desktop", true))

        assertFalse(
            "One host leaving while the other still draws is not an edge",
            tracker.setVisible("local_desktop", false),
        )
        assertTrue(tracker.aggregateVisible())
        assertTrue("The last host leaving is the edge", tracker.setVisible("external_desktop", false))
        assertFalse(tracker.aggregateVisible())

        assertTrue("Coming back is an edge too", tracker.setVisible("local_desktop", true))
        assertTrue(tracker.aggregateVisible())
    }

    @Test
    fun unknownHostsAreIgnored() {
        val tracker = HostBackgroundPolicy.VisibleHostTracker()
        assertFalse(tracker.setVisible("  ", true))
        assertFalse(tracker.setVisible("", false))
        assertTrue(tracker.aggregateVisible())
    }
}
