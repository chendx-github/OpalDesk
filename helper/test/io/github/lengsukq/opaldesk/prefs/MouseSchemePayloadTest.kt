package io.github.lengsukq.opaldesk.prefs

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The durable half of the mouse semantics feature: the `pkg=wire` payload the helper pushes to the
 * daemon on connect and the normalization of stored grades.
 */
class MouseSchemePayloadTest {

    @Test
    fun `payload is sorted, line separated and normalizes unknown grades`() {
        val payload = DisplayAndInputPrefs.formatAppMouseSchemes(
            mapOf(
                "com.example.b" to BridgeProtocol.MouseScheme.SCRCPY_TOUCH,
                "com.example.a" to BridgeProtocol.MouseScheme.TOUCH_ONLY,
                "com.example.c" to 99,
                "" to BridgeProtocol.MouseScheme.TOUCH_ONLY,
            ),
        )
        assertEquals(
            "com.example.a=2\ncom.example.b=1\ncom.example.c=0",
            payload,
        )
    }

    @Test
    fun `payload round trips and drops malformed lines`() {
        val parsed = DisplayAndInputPrefs.parseAppMouseSchemes(
            "com.example.a=1\n\nbroken\ncom.example.b=x\n=3\ncom.example.c=2",
        )
        assertEquals(
            mapOf(
                "com.example.a" to BridgeProtocol.MouseScheme.SCRCPY_TOUCH,
                "com.example.c" to BridgeProtocol.MouseScheme.TOUCH_ONLY,
            ),
            parsed,
        )
        assertEquals(parsed, DisplayAndInputPrefs.parseAppMouseSchemes(
            DisplayAndInputPrefs.formatAppMouseSchemes(parsed),
        ))
    }

    @Test
    fun `missing pref means real mouse and never an exception`() {
        assertTrue(DisplayAndInputPrefs.parseAppMouseSchemes(null).isEmpty())
        assertTrue(DisplayAndInputPrefs.parseAppMouseSchemes("").isEmpty())
        assertEquals("", DisplayAndInputPrefs.formatAppMouseSchemes(emptyMap()))
    }

    @Test
    fun `grades normalize to the three wire codes`() {
        assertEquals(BridgeProtocol.MouseScheme.REAL_MOUSE, BridgeProtocol.MouseScheme.normalize(-5))
        assertEquals(BridgeProtocol.MouseScheme.REAL_MOUSE, BridgeProtocol.MouseScheme.normalize(0))
        assertEquals(BridgeProtocol.MouseScheme.SCRCPY_TOUCH, BridgeProtocol.MouseScheme.normalize(1))
        assertEquals(BridgeProtocol.MouseScheme.TOUCH_ONLY, BridgeProtocol.MouseScheme.normalize(2))
        assertEquals(BridgeProtocol.MouseScheme.REAL_MOUSE, BridgeProtocol.MouseScheme.normalize(7))
    }

    @Test
    fun `wire codes match the daemon protocol constants`() {
        // BridgeProtocol.MOUSE_SCHEME_* on the bridge side must stay in lockstep with these.
        assertEquals(0, BridgeProtocol.MouseScheme.REAL_MOUSE)
        assertEquals(1, BridgeProtocol.MouseScheme.SCRCPY_TOUCH)
        assertEquals(2, BridgeProtocol.MouseScheme.TOUCH_ONLY)
        // 111: the fork's transactions moved to 106..112 when upstream took 68/69 for
        // OPEN_WINDOW / OPEN_INDEPENDENT_WINDOW. The whole table (and the daemon's copy) is pinned by
        // BridgeProtocolTxParityTest; this assertion keeps the mouse scheme pinned on its own so a
        // renumbering has to touch this file deliberately.
        assertEquals(111, BridgeProtocol.Tx.SET_MOUSE_SCHEME)
    }
}
