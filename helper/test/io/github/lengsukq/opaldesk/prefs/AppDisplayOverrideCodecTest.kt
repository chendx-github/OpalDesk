package io.github.lengsukq.opaldesk.prefs

import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Per-app locked resolution and orientation mode persistence inside the workspace profile slots. */
class AppDisplayOverrideCodecTest {

    @Test
    fun `locks and orientation modes survive a json round trip`() {
        val base = ProfileConfigStore.defaultSlots().toMutableList()
        base[1] = base[1].copy(
            appResolutionLocks = setOf("com.example.notes"),
            appOrientationModes = mapOf(
                "com.example.video" to BridgeProtocol.Orientation.FOLLOW_APP,
                "com.example.reader" to BridgeProtocol.Orientation.PORTRAIT,
            ),
        )
        val encoded = ProfileConfigCodec.toJson(
            ProfileStoreState(activeSlotId = 1, slots = base, workingConfig = base[1]),
        )
        val decoded = ProfileConfigCodec.fromJson(encoded)
        assertEquals(setOf("com.example.notes"), decoded!!.slots[1].appResolutionLocks)
        assertEquals(BridgeProtocol.Orientation.FOLLOW_APP, decoded.slots[1].appOrientationModes["com.example.video"])
        assertEquals(BridgeProtocol.Orientation.PORTRAIT, decoded.slots[1].appOrientationModes["com.example.reader"])
    }

    @Test
    fun `default orientation mode is ignored and omitted from the daemon sync payload`() {
        val config = ProfileConfigStore.defaultSlots().first().copy(
            appResolutionLocks = setOf("com.example.notes"),
            appOrientationModes = mapOf(
                "com.example.video" to BridgeProtocol.Orientation.LANDSCAPE,
                "com.example.notes" to BridgeProtocol.Orientation.IGNORE,
            ),
        )
        assertEquals("com.example.notes=1", config.formatAppResolutionLocksForDaemon())
        assertEquals("com.example.video=2", config.formatAppOrientationModesForDaemon())
    }

    @Test
    fun `unknown orientation codes normalize to the legacy ignore mode`() {
        assertEquals(BridgeProtocol.Orientation.IGNORE, BridgeProtocol.Orientation.normalize(42))
        assertEquals(BridgeProtocol.Orientation.FOLLOW_APP, BridgeProtocol.Orientation.normalize(1))
        assertTrue(BridgeProtocol.Orientation.normalize(BridgeProtocol.Orientation.PORTRAIT) != BridgeProtocol.Orientation.IGNORE)
        assertFalse(BridgeProtocol.Orientation.normalize(-1) != BridgeProtocol.Orientation.IGNORE)
    }
}
