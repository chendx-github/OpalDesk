package io.github.lengsukq.opaldesk.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the `keymap selftest` verdict table, the acceptance anchor of this lane.
 *
 * The seven rings are what a user sees after one
 * `am broadcast -a io.github.lengsukq.opaldesk.KEYMAP_SELFTEST`: which switch is in force, whether the
 * `Esc`×2 hatch is armed, whether the three representative chords are classified for the app, whether a
 * key actually reached the gate, whether the mouse entries are still keyboard-free, and whether the
 * daemon's evdev side-channel stopped firing `Win` / `Ctrl+Alt+Q` behind the app.
 */
class KeyMappingSelfTestTest {

    private fun appSnapshot(
        persistedAppMode: Boolean = true,
        processAppMode: Boolean = true,
        desktopOverrideActive: Boolean = false,
        desktopOverrideRemainingMs: Long = 0L,
        altTabDecision: KeyMappingDecision = KeyMappingDecision.FORWARD_TO_APP,
        winTapDecision: KeyMappingDecision = KeyMappingDecision.FORWARD_TO_APP,
        regionShotDecision: KeyMappingDecision = KeyMappingDecision.FORWARD_TO_APP,
        lastKeyCode: Int = 0,
        lastKeyAgeMs: Long = -1L,
        lastDecision: KeyMappingDecision? = null,
        lastForwardOk: Boolean? = null,
        forwardedKeysSinceModeChange: Int = 0,
        daemonConnected: Boolean = true,
        evdevWatching: Boolean? = false,
    ) = KeyMappingSelfTestSnapshot(
        persistedAppMode = persistedAppMode,
        processAppMode = processAppMode,
        effectiveMode = KeyMappingMode.APP,
        desktopOverrideActive = desktopOverrideActive,
        desktopOverrideRemainingMs = desktopOverrideRemainingMs,
        altTabDecision = altTabDecision,
        winTapDecision = winTapDecision,
        regionShotDecision = regionShotDecision,
        lastKeyCode = lastKeyCode,
        lastKeyAgeMs = lastKeyAgeMs,
        lastDecision = lastDecision,
        lastForwardOk = lastForwardOk,
        forwardedKeysSinceModeChange = forwardedKeysSinceModeChange,
        daemonConnected = daemonConnected,
        evdevWatching = evdevWatching,
    )

    private fun verdictFor(results: List<KeyMappingSelfTestRingResult>, ring: KeyMappingSelfTestRing) =
        results.first { it.ring == ring }

    @Test
    fun `shipped defaults report seven green rings`() {
        val results = KeyMappingSelfTest.evaluate(KeyMappingSelfTestSnapshot())
        assertEquals(KeyMappingSelfTestRing.entries.size, results.size)
        assertTrue(results.all { it.ok })
        assertEquals(
            "keymap selftest result=ok rings=7",
            KeyMappingSelfTest.summaryLine(results),
        )
    }

    @Test
    fun `app mode with a disarmed daemon is green`() {
        val results = KeyMappingSelfTest.evaluate(appSnapshot())
        assertTrue(results.all { it.ok })
        assertEquals("ok,persisted=app,process=app", verdictFor(results, KeyMappingSelfTestRing.PREF).reason)
        assertEquals("mode=app,override=off", verdictFor(results, KeyMappingSelfTestRing.MODE).reason)
        assertEquals("ok,disarmed", verdictFor(results, KeyMappingSelfTestRing.EVDEV).reason)
        assertEquals(
            "keymap selftest result=ok rings=7",
            KeyMappingSelfTest.summaryLine(results),
        )
    }

    @Test
    fun `the daemon side channel must not fire win or ctrl alt q behind the app`() {
        val results = KeyMappingSelfTest.evaluate(appSnapshot(evdevWatching = true))
        val evdev = verdictFor(results, KeyMappingSelfTestRing.EVDEV)
        assertFalse(evdev.ok)
        assertEquals("still-armed-while-mapping-to-app", evdev.reason)
        assertEquals(
            "keymap selftest result=fail failed=1/7 rings=evdev",
            KeyMappingSelfTest.summaryLine(results),
        )
    }

    @Test
    fun `an absent daemon cannot fire a desktop chord so the ring stays green`() {
        val results = KeyMappingSelfTest.evaluate(appSnapshot(daemonConnected = false, evdevWatching = null))
        val evdev = verdictFor(results, KeyMappingSelfTestRing.EVDEV)
        assertTrue(evdev.ok)
        assertEquals("ok,daemon-not-connected", evdev.reason)
    }

    @Test
    fun `persisted and in process switch have to agree`() {
        val results = KeyMappingSelfTest.evaluate(appSnapshot(processAppMode = false))
        val pref = verdictFor(results, KeyMappingSelfTestRing.PREF)
        assertFalse(pref.ok)
        assertEquals("persisted=app,process=desktop", pref.reason)
    }

    @Test
    fun `a chord that still resolves for the desktop fails the policy ring`() {
        val results = KeyMappingSelfTest.evaluate(
            appSnapshot(altTabDecision = KeyMappingDecision.DESKTOP_PIPELINE),
        )
        val policy = verdictFor(results, KeyMappingSelfTestRing.POLICY)
        assertFalse(policy.ok)
        assertTrue(policy.reason.contains("alt_tab=desktop"))
        assertEquals(
            "keymap selftest result=fail failed=1/7 rings=policy",
            KeyMappingSelfTest.summaryLine(results),
        )
    }

    @Test
    fun `a refused forward fails the dispatch ring`() {
        val results = KeyMappingSelfTest.evaluate(
            appSnapshot(
                lastKeyCode = 61,
                lastKeyAgeMs = 120L,
                lastDecision = KeyMappingDecision.FORWARD_TO_APP,
                lastForwardOk = false,
            ),
        )
        val dispatch = verdictFor(results, KeyMappingSelfTestRing.DISPATCH)
        assertFalse(dispatch.ok)
        assertEquals("forward-failed,key=61", dispatch.reason)
    }

    @Test
    fun `a refused forward on the desktop is not a failure`() {
        val results = KeyMappingSelfTest.evaluate(
            KeyMappingSelfTestSnapshot(
                lastKeyCode = 61,
                lastKeyAgeMs = 120L,
                lastDecision = KeyMappingDecision.DESKTOP_PIPELINE,
                lastForwardOk = false,
            ),
        )
        assertTrue(verdictFor(results, KeyMappingSelfTestRing.DISPATCH).ok)
    }

    @Test
    fun `local desktop text entry is reported as its own decision`() {
        val results = KeyMappingSelfTest.evaluate(
            appSnapshot(
                lastKeyCode = 61,
                lastKeyAgeMs = 40L,
                lastDecision = KeyMappingDecision.DESKTOP_UI_ONLY,
                lastForwardOk = null,
                forwardedKeysSinceModeChange = 2,
            ),
        )
        val dispatch = verdictFor(results, KeyMappingSelfTestRing.DISPATCH)
        assertTrue(dispatch.ok)
        assertTrue(dispatch.reason.contains("decision=ui-only"))
        assertTrue(dispatch.reason.contains("forwarded=2"))
    }

    @Test
    fun `the escape ring quotes the gesture and its override`() {
        val results = KeyMappingSelfTest.evaluate(
            appSnapshot(desktopOverrideActive = true, desktopOverrideRemainingMs = 25_000L),
        )
        val escape = verdictFor(results, KeyMappingSelfTestRing.ESCAPE)
        assertTrue(escape.ok)
        assertTrue(escape.reason.contains("double-tap=500ms"))
        assertTrue(escape.reason.contains("override=30000ms"))
        assertTrue(escape.reason.contains("state=override-active"))
        assertTrue(verdictFor(results, KeyMappingSelfTestRing.MODE).reason.contains("override=active"))
    }

    @Test
    fun `the mouse ring always reports the keyboard free entries`() {
        val results = KeyMappingSelfTest.evaluate(appSnapshot())
        val mouse = verdictFor(results, KeyMappingSelfTestRing.MOUSE)
        assertTrue(mouse.ok)
        assertEquals("ok,entries=dock,control-center,titlebar,marquee", mouse.reason)
        assertEquals("keymap selftest mouse=ok reason=ok,entries=dock,control-center,titlebar,marquee", mouse.format())
    }

    @Test
    fun `switch off reports the desktop as not needing the switch`() {
        val results = KeyMappingSelfTest.evaluate(KeyMappingSelfTestSnapshot())
        assertTrue(verdictFor(results, KeyMappingSelfTestRing.MODE).reason.startsWith("mode=desktop"))
        assertTrue(verdictFor(results, KeyMappingSelfTestRing.EVDEV).reason.startsWith("mode=desktop"))
    }
}
