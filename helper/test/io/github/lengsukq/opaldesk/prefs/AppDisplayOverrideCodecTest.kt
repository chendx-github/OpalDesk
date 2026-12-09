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
    fun `pinned pixels and density survive a json round trip`() {
        val base = ProfileConfigStore.defaultSlots().toMutableList()
        base[0] = base[0].copy(
            appDisplayOverrides = mapOf(
                "com.example.notes" to AppDisplayOverride(width = 1280, height = 800, dpi = 320),
                "com.example.reader" to AppDisplayOverride(dpi = 420),
                "com.example.video" to AppDisplayOverride(width = 1920, height = 1080),
            ),
        )
        val encoded = ProfileConfigCodec.toJson(
            ProfileStoreState(activeSlotId = 0, slots = base, workingConfig = base[0]),
        )
        val decoded = ProfileConfigCodec.fromJson(encoded)!!
        val overrides = decoded.slots[0].appDisplayOverrides
        assertEquals(AppDisplayOverride(1280, 800, 320), overrides["com.example.notes"])
        assertEquals(AppDisplayOverride(dpi = 420), overrides["com.example.reader"])
        assertEquals(AppDisplayOverride(1920, 1080), overrides["com.example.video"])
    }

    @Test
    fun `a legacy absolute per-app dpi moves into the override record`() {
        val legacy = """
            {"version":2,"activeProfileId":0,"profiles":[
              {"id":0,"appCustomDpis":{"com.example.notes":320,"com.example.scaled":1125},
               "appDisplayOverrides":{"com.example.notes":{"w":1280,"h":800,"d":480}}}
            ]}
        """.trimIndent()
        val decoded = ProfileConfigCodec.fromJson(legacy)!!
        val slot = decoded.slots[0]
        // The record already carried a density: it wins, and the legacy value is not duplicated.
        assertEquals(AppDisplayOverride(1280, 800, 480), slot.appDisplayOverrides["com.example.notes"])
        assertEquals("a scale percentage is not a density", 1125, slot.appCustomDpis["com.example.scaled"])
        assertTrue("an absolute density must not stay in the scale map", slot.appCustomDpis.keys.none { it == "com.example.notes" })
    }

    @Test
    fun `a legacy slot without the override key still migrates its densities`() {
        val legacy = """
            {"version":2,"activeProfileId":0,"profiles":[
              {"id":0,"appCustomDpis":{"com.example.notes":320}}
            ]}
        """.trimIndent()
        val slot = ProfileConfigCodec.fromJson(legacy)!!.slots[0]
        assertEquals(AppDisplayOverride(dpi = 320), slot.appDisplayOverrides["com.example.notes"])
        assertTrue(slot.appCustomDpis.isEmpty())
    }

    @Test
    fun `override payload for the daemon uses the pkg equals W,H,DPI form`() {
        val config = ProfileConfigStore.defaultSlots().first().copy(
            appDisplayOverrides = mapOf(
                "com.example.notes" to AppDisplayOverride(1280, 800, 320),
                "com.example.reader" to AppDisplayOverride(dpi = 420),
                "com.example.empty" to AppDisplayOverride(),
            ),
        )
        assertEquals(
            "com.example.notes=1280,800,320\ncom.example.reader=,,420",
            config.formatAppDisplayOverridesForDaemon(),
        )
    }

    @Test
    fun `unknown orientation codes normalize to the legacy ignore mode`() {
        assertEquals(BridgeProtocol.Orientation.IGNORE, BridgeProtocol.Orientation.normalize(42))
        assertEquals(BridgeProtocol.Orientation.FOLLOW_APP, BridgeProtocol.Orientation.normalize(1))
        assertTrue(BridgeProtocol.Orientation.normalize(BridgeProtocol.Orientation.PORTRAIT) != BridgeProtocol.Orientation.IGNORE)
        assertFalse(BridgeProtocol.Orientation.normalize(-1) != BridgeProtocol.Orientation.IGNORE)
    }
}
