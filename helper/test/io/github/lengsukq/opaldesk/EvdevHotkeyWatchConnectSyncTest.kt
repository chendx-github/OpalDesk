package io.github.lengsukq.opaldesk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Connect-time contract of `TX_SET_GLOBAL_HOTKEY_WATCH`: a restarted daemon has no watcher and no
 * memory of the previous request, so every newly bound Binder must replay the helper's current
 * policy. The same Binder arriving twice is a duplicate handshake and must not transact again,
 * otherwise a second `setEnabled(true)` scan is started behind the user's back.
 */
class EvdevHotkeyWatchConnectSyncTest {

    @Test
    fun `each newly bound daemon binder gets exactly one watch push`() {
        val gate = EvdevHotkeyWatchConnectSync()
        val daemonBinder = Any()

        assertTrue("the first connect must push", gate.shouldPush(daemonBinder))
        assertFalse("a repeated handshake of the same binder must not push", gate.shouldPush(daemonBinder))
        assertFalse("and stays quiet on every further repeat", gate.shouldPush(daemonBinder))
    }

    @Test
    fun `a daemon restart always replays even when the resolved policy did not change`() {
        val gate = EvdevHotkeyWatchConnectSync()
        val firstDaemonProcess = Any()
        val restartedDaemonProcess = Any()

        assertTrue(gate.shouldPush(firstDaemonProcess))
        // The binder identity changes on daemon restart; the request must be replayed even though
        // the user never touched a switch, exactly like the other connect-time full syncs.
        assertTrue(gate.shouldPush(restartedDaemonProcess))
        assertFalse(gate.shouldPush(restartedDaemonProcess))
    }
}
