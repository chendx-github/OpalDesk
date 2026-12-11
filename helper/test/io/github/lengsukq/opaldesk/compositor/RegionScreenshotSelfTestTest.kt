package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the seven-ring `Ctrl+Alt+Q` self-test table
 * (`am broadcast -a io.github.lengsukq.opaldesk.REGION_SCREENSHOT_SELFTEST`).
 *
 * Each ring is asserted in both directions plus its reason token, because the whole value of the
 * broadcast is that a user on a real device can tell *which* link is silent from one command: a
 * wrong verdict is worse than no verdict.
 */
class RegionScreenshotSelfTestTest {

    private fun healthy() = RegionSelfTestSnapshot(
        hostMounted = true,
        hostCount = 1,
        hostDisplayId = 0,
        hostWindowFocusable = true,
        canvasWidthPx = 1080,
        canvasHeightPx = 2400,
        guestFocusedDisplayId = 0,
        globalShortcutsEnabled = true,
        regionScreenshotDisabled = false,
        catalogResolves = true,
        shadowingBindingAction = null,
        selecting = false,
        captureInFlight = false,
        lastHostKeyCode = 45,
        lastHostKeyAgeMs = 1_200L,
        lastRequestSource = "hotkey_ctrl_alt_q",
        lastRequestAgeMs = 900L,
        evdevPrefEnabled = true,
        keyMappingToAppEnabled = false,
        daemonConnected = true,
        evdevDaemonRequested = true,
        evdevDaemonWatching = true,
        daemonHotkey = DaemonHotkeyState(
            watchArmed = true,
            node = "/dev/input/event3",
            nodeOpen = true,
            source = "/proc/bus/input/devices",
        ),
        captureProbe = RegionSelfTestCaptureProbe(1080, 2400, null),
    )

    private fun ring(
        snapshot: RegionSelfTestSnapshot,
        ring: RegionSelfTestRing,
    ): RegionSelfTestRingResult = RegionScreenshotSelfTest.evaluate(snapshot).first { it.ring == ring }

    @Test
    fun `a fully wired device reports seven ok lines`() {
        val results = RegionScreenshotSelfTest.evaluate(healthy())
        assertEquals(RegionSelfTestRing.entries, results.map { it.ring })
        assertTrue(results.all { it.ok })
        assertEquals(
            listOf(
                "regionshot selftest host_key=ok reason=ok,host-display=0",
                "regionshot selftest dispatch=ok reason=ok,hosts=1,key-age=1200ms",
                "regionshot selftest resolve=ok reason=ok,chord=ctrl+alt+q",
                "regionshot selftest prefs=ok reason=ok,global=on,region_screenshot=on",
                "regionshot selftest request=ok reason=ok,canvas=1080x2400," +
                    "last-request=hotkey_ctrl_alt_q,age=900ms",
                "regionshot selftest capture=ok reason=ok,frame=1080x2400",
                "regionshot selftest evdev=ok reason=ok,node=/dev/input/event3",
            ),
            results.map { it.format() },
        )
        assertEquals("regionshot selftest result=ok rings=7", RegionScreenshotSelfTest.summaryLine(results))
    }

    @Test
    fun `ring 1 names the guest display that stole the keyboard`() {
        val guest = ring(healthy().copy(guestFocusedDisplayId = 2), RegionSelfTestRing.HOST_KEY)
        assertFalse(guest.ok)
        assertEquals("fail reason=guest-display=2-owns-keyboard",
            guest.format().substringAfter("host_key="))

        val unfocusable = ring(healthy().copy(hostWindowFocusable = false), RegionSelfTestRing.HOST_KEY)
        assertFalse(unfocusable.ok)
        assertEquals("host-window-not-focusable", unfocusable.reason)

        // A guest window living on the host's own display does not steal the chord.
        assertTrue(
            ring(healthy().copy(guestFocusedDisplayId = 0), RegionSelfTestRing.HOST_KEY).ok,
        )
        assertTrue(ring(healthy().copy(hostDisplayId = 3, guestFocusedDisplayId = 3), RegionSelfTestRing.HOST_KEY).ok)
        assertEquals("no-host-mounted", ring(healthy().copy(hostMounted = false), RegionSelfTestRing.HOST_KEY).reason)
    }

    @Test
    fun `ring 2 reports the mounted dispatchers and the last key age`() {
        val none = ring(healthy().copy(lastHostKeyAgeMs = -1L), RegionSelfTestRing.DISPATCH)
        assertTrue(none.ok)
        assertEquals("ok,hosts=1,key-age=none", none.reason)
        val detached = ring(healthy().copy(hostMounted = false, hostCount = 0), RegionSelfTestRing.DISPATCH)
        assertFalse(detached.ok)
        assertEquals("no-dispatcher-mounted,hosts=0", detached.reason)
    }

    @Test
    fun `ring 3 distinguishes the switches from a shadowing input binding`() {
        assertEquals("master-switch-off", ring(healthy().copy(globalShortcutsEnabled = false), RegionSelfTestRing.RESOLVE).reason)
        assertEquals("item-disabled", ring(healthy().copy(regionScreenshotDisabled = true), RegionSelfTestRing.RESOLVE).reason)
        // A user binding on Ctrl+Alt+Q wins over the catalog inside handleGlobalShortcut.
        val shadowed = ring(
            healthy().copy(shadowingBindingAction = "close_window"),
            RegionSelfTestRing.RESOLVE,
        )
        assertFalse(shadowed.ok)
        assertEquals("shadowed-by-input-binding=close_window", shadowed.reason)
        assertEquals("catalog-null", ring(healthy().copy(catalogResolves = false), RegionSelfTestRing.RESOLVE).reason)
    }

    @Test
    fun `ring 4 tracks both persisted switches`() {
        assertTrue(ring(healthy(), RegionSelfTestRing.PREFS).ok)
        assertFalse(ring(healthy().copy(globalShortcutsEnabled = false), RegionSelfTestRing.PREFS).ok)
        assertFalse(ring(healthy().copy(regionScreenshotDisabled = true), RegionSelfTestRing.PREFS).ok)
    }

    @Test
    fun `ring 5 refuses the request states that would swallow the marquee`() {
        assertEquals("canvas-not-ready", ring(healthy().copy(canvasWidthPx = 0), RegionSelfTestRing.REQUEST).reason)
        assertEquals("already-selecting", ring(healthy().copy(selecting = true), RegionSelfTestRing.REQUEST).reason)
        assertEquals("capture-in-flight", ring(healthy().copy(captureInFlight = true), RegionSelfTestRing.REQUEST).reason)
        assertEquals("no-host-mounted", ring(healthy().copy(hostMounted = false), RegionSelfTestRing.REQUEST).reason)
        assertEquals(
            "ok,canvas=1080x2400,last-request=none,age=none",
            ring(healthy().copy(lastRequestSource = null, lastRequestAgeMs = -1L), RegionSelfTestRing.REQUEST).reason,
        )
    }

    @Test
    fun `ring 6 reports the dry run PixelCopy verdict`() {
        assertEquals("not-probed", ring(healthy().copy(captureProbe = null), RegionSelfTestRing.CAPTURE).reason)
        val failed = ring(
            healthy().copy(captureProbe = RegionSelfTestCaptureProbe(0, 0, "pixelcopy=3")),
            RegionSelfTestRing.CAPTURE,
        )
        assertFalse(failed.ok)
        assertEquals("freeze-failed=pixelcopy=3", failed.reason)
        assertFalse(ring(healthy().copy(captureProbe = RegionSelfTestCaptureProbe(1080, 2400, "no-window")), RegionSelfTestRing.CAPTURE).ok)
    }

    @Test
    fun `ring 7 walks the evdev failure ladder down to a denied node`() {
        assertEquals("switch-off", ring(healthy().copy(evdevPrefEnabled = false), RegionSelfTestRing.EVDEV).reason)
        assertEquals("master-switch-off", ring(healthy().copy(globalShortcutsEnabled = false), RegionSelfTestRing.EVDEV).reason)
        assertEquals("item-disabled", ring(healthy().copy(regionScreenshotDisabled = true), RegionSelfTestRing.EVDEV).reason)
        assertEquals("daemon-not-connected", ring(healthy().copy(daemonConnected = false), RegionSelfTestRing.EVDEV).reason)
        assertEquals(
            "node-permission-denied,denied=1,reason=FileNotFoundException",
            ring(
                healthy().copy(
                    daemonHotkey = DaemonHotkeyState(
                        watchArmed = true,
                        nodeOpen = false,
                        deniedNodes = 1,
                        nodeFailureReason = "FileNotFoundException",
                    ),
                ),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        assertEquals(
            "node-open-failed,denied=1,reason=eof",
            ring(
                healthy().copy(
                    daemonHotkey = DaemonHotkeyState(
                        watchArmed = true,
                        nodeOpen = false,
                        deniedNodes = 1,
                        nodeFailureReason = "eof",
                    ),
                ),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        assertEquals(
            "no-keyboard-node,source=none",
            ring(
                healthy().copy(daemonHotkey = DaemonHotkeyState(watchArmed = true, noKeyboardNode = true)),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        assertEquals(
            "watch-unconfirmed,reason=daemon-log-quiet",
            ring(healthy().copy(daemonHotkey = DaemonHotkeyState.EMPTY), RegionSelfTestRing.EVDEV).reason,
        )
        assertEquals(
            "node-unknown,source=/system/bin/getevent -pl",
            ring(
                healthy().copy(
                    daemonHotkey = DaemonHotkeyState(watchArmed = true, source = "/system/bin/getevent -pl"),
                ),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
    }

    @Test
    fun `ring 7 separates not-requested from requested-but-not-armed`() {
        // The helper's policy was off, so the daemon never received a watch request at all.
        assertEquals(
            "watch-not-requested,reason=policy-off",
            ring(
                healthy().copy(evdevDaemonRequested = false, evdevDaemonWatching = false),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        // "Map the keyboard to the app" is the deliberate reason the side-channel is not armed;
        // blaming the daemon here would send the user hunting the wrong switch.
        assertEquals(
            "watch-not-requested,reason=key-mapping-to-app",
            ring(
                healthy().copy(
                    keyMappingToAppEnabled = true,
                    evdevDaemonRequested = false,
                    evdevDaemonWatching = false,
                ),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        // The helper asked for a watch, the daemon answered off: report the daemon's own stop reason.
        assertEquals(
            "watch-requested-not-armed,reason=watch-off,last=shutdown",
            ring(
                healthy().copy(
                    evdevDaemonWatching = false,
                    daemonHotkey = DaemonHotkeyState(watchOffReason = "shutdown"),
                ),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        assertEquals(
            "watch-requested-not-armed,reason=no-keyboard-node,source=/proc/bus/input/devices",
            ring(
                healthy().copy(
                    evdevDaemonWatching = false,
                    daemonHotkey = DaemonHotkeyState(
                        noKeyboardNode = true,
                        source = "/proc/bus/input/devices",
                    ),
                ),
                RegionSelfTestRing.EVDEV,
            ).reason,
        )
        // No reply at all while the Binder is connected can only mean the transaction was lost.
        assertEquals(
            "watch-request-unconfirmed,reason=no-reply",
            ring(healthy().copy(evdevDaemonWatching = null), RegionSelfTestRing.EVDEV).reason,
        )
        // And a helper that never attempted a connect push is its own bug signal.
        assertEquals(
            "watch-request-unconfirmed,reason=no-connect-push",
            ring(healthy().copy(evdevDaemonRequested = null, evdevDaemonWatching = null), RegionSelfTestRing.EVDEV).reason,
        )
    }

    @Test
    fun `summary counts only the failed rings`() {
        val results = RegionScreenshotSelfTest.evaluate(
            healthy().copy(guestFocusedDisplayId = 2, captureProbe = null),
        )
        assertEquals(
            "regionshot selftest result=fail failed=2/7 rings=host_key,capture",
            RegionScreenshotSelfTest.summaryLine(results),
        )
    }

    @Test
    fun `daemon log parser reads the watcher anchors the ring 7 verdict depends on`() {
        val emulatorLog = """
            OPALDESK_UNIVERSAL_COMPOSITOR_DAEMON_STARTED uid=2000 api=36
            hotkey: watch=on uid=2000 source=/proc/bus/input/devices
            OPALDESK_HOTKEY_WATCH enabled=true watching=true
            hotkey: node-scan source=/system/bin/getevent -pl nodes=1 [/dev/input/event1=AT Translated Set 2 keyboard]
            hotkey: node=/dev/input/event1 name=AT Translated Set 2 keyboard ok=true fmt=24B uid=2000
            hotkey: chord=screenshot keys=ctrl+alt+q node=/dev/input/event1 dev=AT Translated Set 2 keyboard uid=2000
        """.trimIndent()
        val parsed = RegionScreenshotSelfTest.parseDaemonHotkeyLog(emulatorLog)
        assertTrue(parsed.watchArmed)
        assertTrue(parsed.nodeOpen)
        assertEquals("/dev/input/event1", parsed.node)
        assertEquals("/system/bin/getevent -pl", parsed.source)
        assertFalse(parsed.noKeyboardNode)
        assertEquals(0, parsed.deniedNodes)

        // ROM denied the node: the watcher keeps watching but can never deliver.
        val denied = RegionScreenshotSelfTest.parseDaemonHotkeyLog(
            """
            hotkey: watch=on uid=2000 source=/proc/bus/input/devices
            hotkey: node=/dev/input/event3 name=gpio-keys ok=false reason=FileNotFoundException
            hotkey: watch=off reason=disabled
            """.trimIndent(),
        )
        assertFalse(denied.watchArmed)
        assertFalse(denied.nodeOpen)
        assertEquals(1, denied.deniedNodes)
        assertEquals("FileNotFoundException", denied.nodeFailureReason)
        assertEquals("disabled", denied.watchOffReason)

        val noNode = RegionScreenshotSelfTest.parseDaemonHotkeyLog(
            "hotkey: watch=on uid=2000 source=/proc/bus/input/devices\n" +
                "hotkey: node=- ok=false reason=no-keyboard-node source=/proc/bus/input/devices unreachable=1",
        )
        assertTrue(noNode.noKeyboardNode)
        assertFalse(noNode.nodeOpen)

        // A later successful open clears an earlier denial for the verdict.
        val recovered = RegionScreenshotSelfTest.parseDaemonHotkeyLog(
            """
            hotkey: node=/dev/input/event3 name=kbd ok=false reason=FileNotFoundException
            hotkey: node=- ok=false reason=no-keyboard-node source=/proc/bus/input/devices
            hotkey: node=/dev/input/event3 name=kbd ok=true fmt=24B uid=2000
            """.trimIndent(),
        )
        assertTrue(recovered.nodeOpen)
        assertFalse(recovered.noKeyboardNode)
        assertEquals("/dev/input/event3", recovered.node)

        val empty = RegionScreenshotSelfTest.parseDaemonHotkeyLog(null)
        assertFalse(empty.watchArmed)
        assertEquals(DaemonHotkeyState.EMPTY, RegionScreenshotSelfTest.parseDaemonHotkeyLog("  \n "))
    }
}
