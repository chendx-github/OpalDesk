package io.github.lengsukq.opaldesk.input

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the `Esc` `Esc` escape hatch — the keyboard-only way out of "keys belong to the
 * app" (macdesk's `guestKeyGrab`, `DesktopView.java:624`).
 *
 * The state is a process-wide singleton, so every test resets it first and asserts the whole shape of
 * the gesture: two presses inside [KeyMappingEscapeHatch.DEFAULT_DOUBLE_TAP_MS] swap to the desktop,
 * the override expires on its own, the release of the swallowed `Esc` is eaten exactly once, and a
 * late second press merely re-arms instead of firing.
 */
class KeyMappingEscapeHatchTest {

    @After
    fun tearDown() {
        KeyMappingEscapeHatch.reset()
    }

    private fun setup() {
        KeyMappingEscapeHatch.reset()
    }

    @Test
    fun `double escape inside the window swaps to the desktop`() {
        setup()
        assertEquals(
            KeyMappingEscapeHatch.EscapeOutcome.FIRST_PRESS,
            KeyMappingEscapeHatch.onEscapeDown(nowMs = 1_000L),
        )
        assertFalse(KeyMappingEscapeHatch.isDesktopOverrideActive(1_000L))
        assertEquals(
            KeyMappingEscapeHatch.EscapeOutcome.SWAPPED_TO_DESKTOP,
            KeyMappingEscapeHatch.onEscapeDown(nowMs = 1_000L + KeyMappingEscapeHatch.DEFAULT_DOUBLE_TAP_MS),
        )
        assertTrue(KeyMappingEscapeHatch.isDesktopOverrideActive(1_500L))
    }

    @Test
    fun `two presses further apart than the window do not escape`() {
        setup()
        assertEquals(
            KeyMappingEscapeHatch.EscapeOutcome.FIRST_PRESS,
            KeyMappingEscapeHatch.onEscapeDown(nowMs = 1_000L),
        )
        // Too late: it re-arms instead of firing, so "Esc … Esc … Esc" still escapes on the third press.
        assertEquals(
            KeyMappingEscapeHatch.EscapeOutcome.FIRST_PRESS,
            KeyMappingEscapeHatch.onEscapeDown(nowMs = 1_000L + KeyMappingEscapeHatch.DEFAULT_DOUBLE_TAP_MS + 1L),
        )
        assertFalse(KeyMappingEscapeHatch.isDesktopOverrideActive(2_000L))
    }

    @Test
    fun `the release of the swallowed escape is eaten exactly once`() {
        setup()
        KeyMappingEscapeHatch.onEscapeDown(1_000L)
        KeyMappingEscapeHatch.onEscapeDown(1_100L)
        assertTrue(KeyMappingEscapeHatch.swallowEscapeUp(1_150L))
        assertFalse(KeyMappingEscapeHatch.swallowEscapeUp(1_200L))
    }

    @Test
    fun `the override expires on its own and reports the return to app mode once`() {
        setup()
        KeyMappingEscapeHatch.onEscapeDown(1_000L)
        KeyMappingEscapeHatch.onEscapeDown(1_100L)
        val duringOverride = 1_100L + KeyMappingEscapeHatch.DEFAULT_DESKTOP_OVERRIDE_MS - 1L
        assertTrue(KeyMappingEscapeHatch.isDesktopOverrideActive(duringOverride))
        assertTrue(KeyMappingEscapeHatch.desktopOverrideRemainingMs(duringOverride) > 0L)
        // Not expired yet: nothing to report.
        assertFalse(KeyMappingEscapeHatch.consumeExpired(duringOverride))
        val afterOverride = 1_100L + KeyMappingEscapeHatch.DEFAULT_DESKTOP_OVERRIDE_MS
        assertFalse(KeyMappingEscapeHatch.isDesktopOverrideActive(afterOverride))
        assertEquals(0L, KeyMappingEscapeHatch.desktopOverrideRemainingMs(afterOverride))
        assertTrue(KeyMappingEscapeHatch.consumeExpired(afterOverride))
        // Reported once, so the app-mode anchor is written once.
        assertFalse(KeyMappingEscapeHatch.consumeExpired(afterOverride))
    }

    @Test
    fun `reset drops both the armed press and a live override`() {
        setup()
        KeyMappingEscapeHatch.onEscapeDown(1_000L)
        KeyMappingEscapeHatch.onEscapeDown(1_050L)
        assertTrue(KeyMappingEscapeHatch.isDesktopOverrideActive(1_060L))
        KeyMappingEscapeHatch.reset()
        assertFalse(KeyMappingEscapeHatch.isDesktopOverrideActive(1_060L))
        // After the reset the next press is a first press again, not a half-finished double tap.
        assertEquals(
            KeyMappingEscapeHatch.EscapeOutcome.FIRST_PRESS,
            KeyMappingEscapeHatch.onEscapeDown(1_070L),
        )
    }

    @Test
    fun `snapshot exposes the thresholds the settings text and the self test quote`() {
        setup()
        val snapshot = KeyMappingEscapeHatch.snapshot(5_000L)
        assertEquals(KeyMappingEscapeHatch.DEFAULT_DOUBLE_TAP_MS, snapshot.doubleTapMs)
        assertEquals(KeyMappingEscapeHatch.DEFAULT_DESKTOP_OVERRIDE_MS, snapshot.overrideDurationMs)
        assertFalse(snapshot.desktopOverrideActive)
        assertEquals(0L, snapshot.desktopOverrideRemainingMs)
        assertEquals(-1L, snapshot.lastEscapeDownAgeMs)
    }

    @Test
    fun `custom thresholds are honoured`() {
        setup()
        KeyMappingEscapeHatch.onEscapeDown(nowMs = 10L, doubleTapMs = 100L, overrideMs = 250L)
        assertEquals(
            KeyMappingEscapeHatch.EscapeOutcome.SWAPPED_TO_DESKTOP,
            KeyMappingEscapeHatch.onEscapeDown(nowMs = 110L, doubleTapMs = 100L, overrideMs = 250L),
        )
        assertTrue(KeyMappingEscapeHatch.isDesktopOverrideActive(120L))
        assertFalse(KeyMappingEscapeHatch.isDesktopOverrideActive(110L + 250L))
    }
}
