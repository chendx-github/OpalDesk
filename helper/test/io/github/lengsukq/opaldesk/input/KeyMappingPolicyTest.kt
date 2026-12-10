package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the "按键完全映射到应用" decision table.
 *
 * The contract under test: with the switch on, the *whole* keystream belongs to the focused app — not
 * a hand-picked subset of `Alt` / `Meta` / `Q` — and with the switch off the desktop pipeline runs
 * exactly as before. Everything that must stay outside the mapping (system keys, the escape override,
 * the marquee, local desktop text entry, a missing target) is a separate row.
 */
class KeyMappingPolicyTest {

    private fun appMode(
        keyCode: Int,
        action: Int = KeyEvent.ACTION_DOWN,
        repeatCount: Int = 0,
        forwardable: Boolean = true,
        cancelled: Boolean = false,
        desktopOverrideActive: Boolean = false,
        regionMarqueeSelecting: Boolean = false,
        localComposeTextFieldFocused: Boolean = false,
        localOverlayActive: Boolean = false,
        hasFocusedLiveWindow: Boolean = true,
    ) = KeyMappingPolicy.decide(
        KeyMappingRequest(
            mode = KeyMappingMode.APP,
            action = action,
            keyCode = keyCode,
            repeatCount = repeatCount,
            forwardable = forwardable,
            cancelled = cancelled,
            desktopOverrideActive = desktopOverrideActive,
            regionMarqueeSelecting = regionMarqueeSelecting,
            localComposeTextFieldFocused = localComposeTextFieldFocused,
            localOverlayActive = localOverlayActive,
            hasFocusedLiveWindow = hasFocusedLiveWindow,
        ),
    )

    /** Every key this lane must hand over: chords (`Alt+Tab`, `Ctrl+Alt+Q`, tiling), bare keys, IME. */
    private val mappedKeys = listOf(
        KeyEvent.KEYCODE_TAB,          // Alt+Tab → window switcher
        KeyEvent.KEYCODE_META_LEFT,    // bare Win tap → software search
        KeyEvent.KEYCODE_META_RIGHT,
        KeyEvent.KEYCODE_Q,            // Ctrl+Alt+Q → region screenshot
        KeyEvent.KEYCODE_W,            // Ctrl+W → close window
        KeyEvent.KEYCODE_ENTER,        // Alt+Enter → fullscreen
        KeyEvent.KEYCODE_2,            // Alt+2/3/4/5/6/8/G → tiling
        KeyEvent.KEYCODE_G,
        KeyEvent.KEYCODE_K,            // Ctrl+K / Meta+K → spotlight
        KeyEvent.KEYCODE_SPACE,        // Alt+Space spotlight, Ctrl/Shift+Space IME switch
        KeyEvent.KEYCODE_LANGUAGE_SWITCH,
        KeyEvent.KEYCODE_ESCAPE,
        KeyEvent.KEYCODE_BACK,
        KeyEvent.KEYCODE_A,
    )

    @Test
    fun `app mode hands every key to the app, not just alt meta and q`() {
        for (keyCode in mappedKeys) {
            assertEquals(
                "key $keyCode must belong to the app",
                KeyMappingDecision.FORWARD_TO_APP,
                appMode(keyCode),
            )
        }
    }

    @Test
    fun `switch off is exactly today's desktop pipeline for every key`() {
        for (keyCode in mappedKeys) {
            assertEquals(
                KeyMappingDecision.DESKTOP_PIPELINE,
                KeyMappingPolicy.decide(
                    KeyMappingRequest(
                        mode = KeyMappingMode.DESKTOP,
                        action = KeyEvent.ACTION_DOWN,
                        keyCode = keyCode,
                        hasFocusedLiveWindow = true,
                    ),
                ),
            )
        }
    }

    @Test
    fun `escape override puts the desktop back in charge without touching the switch`() {
        assertEquals(KeyMappingDecision.DESKTOP_PIPELINE, appMode(KeyEvent.KEYCODE_TAB, desktopOverrideActive = true))
        // …and it is the override, not the switch: the request still says mode = APP.
        assertTrue(KeyMappingMode.APP.mapsToApp)
    }

    @Test
    fun `region screenshot marquee keeps the keyboard`() {
        assertEquals(
            KeyMappingDecision.DESKTOP_PIPELINE,
            appMode(KeyEvent.KEYCODE_TAB, regionMarqueeSelecting = true),
        )
    }

    @Test
    fun `only real press and release edges are classified`() {
        assertEquals(
            KeyMappingDecision.DESKTOP_PIPELINE,
            appMode(KeyEvent.KEYCODE_TAB, action = KeyEvent.ACTION_MULTIPLE),
        )
        assertEquals(
            KeyMappingDecision.DESKTOP_PIPELINE,
            appMode(KeyEvent.KEYCODE_TAB, cancelled = true),
        )
    }

    @Test
    fun `a held key stays mapped so repeats reach the same app`() {
        assertEquals(KeyMappingDecision.FORWARD_TO_APP, appMode(KeyEvent.KEYCODE_TAB, repeatCount = 3))
    }

    @Test
    fun `system keys stay with the platform even in app mode`() {
        val systemKeys = listOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_SLEEP,
            KeyEvent.KEYCODE_WAKEUP,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_APP_SWITCH,
        )
        for (keyCode in systemKeys) {
            // Cross-check the host's own list: the policy is fed `isForwardableKey`, so the two must agree.
            assertTrue("$keyCode must not be forwardable", !WorkstationKeyDispatcher.isForwardableKey(keyCode))
            assertEquals(
                "system key $keyCode must stay on the desktop",
                KeyMappingDecision.DESKTOP_PIPELINE,
                appMode(keyCode, forwardable = false),
            )
        }
        assertTrue(WorkstationKeyDispatcher.isForwardableKey(KeyEvent.KEYCODE_TAB))
    }

    @Test
    fun `local desktop text entry receives the key but no chord fires behind it`() {
        assertEquals(
            KeyMappingDecision.DESKTOP_UI_ONLY,
            appMode(KeyEvent.KEYCODE_TAB, localComposeTextFieldFocused = true),
        )
        assertEquals(
            KeyMappingDecision.DESKTOP_UI_ONLY,
            appMode(KeyEvent.KEYCODE_TAB, localOverlayActive = true),
        )
        // A local text field also has to win over the "no window" rule: the field is the target.
        assertEquals(
            KeyMappingDecision.DESKTOP_UI_ONLY,
            appMode(KeyEvent.KEYCODE_TAB, localComposeTextFieldFocused = true, hasFocusedLiveWindow = false),
        )
    }

    @Test
    fun `without a live focused window the desktop keeps working`() {
        assertEquals(
            KeyMappingDecision.DESKTOP_PIPELINE,
            appMode(KeyEvent.KEYCODE_TAB, hasFocusedLiveWindow = false),
        )
        assertEquals(
            KeyMappingDecision.DESKTOP_PIPELINE,
            appMode(KeyEvent.KEYCODE_Q, hasFocusedLiveWindow = false),
        )
    }

    @Test
    fun `wire and broadcast spellings`() {
        assertEquals(KeyMappingMode.APP, KeyMappingMode.fromPref(true))
        assertEquals(KeyMappingMode.DESKTOP, KeyMappingMode.fromPref(false))
        assertEquals("app", KeyMappingMode.APP.wire)
        assertEquals("desktop", KeyMappingMode.DESKTOP.wire)
        assertEquals(1, KeyMappingMode.APP.broadcastMode())
        assertEquals(0, KeyMappingMode.DESKTOP.broadcastMode())
        assertEquals(KeyMappingMode.DESKTOP, KeyMappingMode.fromBroadcastMode(0))
        assertEquals(KeyMappingMode.APP, KeyMappingMode.fromBroadcastMode(1))
        assertEquals(null, KeyMappingMode.fromBroadcastMode(2))
        assertEquals(null, KeyMappingMode.fromBroadcastMode(null))
    }
}
