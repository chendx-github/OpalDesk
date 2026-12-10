package io.github.lengsukq.opaldesk.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The global default resolution of new windows inside a slot: it round-trips through the slot JSON, and
 * an older file without the keys decodes to "follow the profile tier" (the legacy behavior).
 */
class DefaultWindowSpecCodecTest {

    @Test
    fun `default resolution survives a json round trip`() {
        val slots = ProfileConfigStore.defaultSlots().toMutableList()
        slots[2] = slots[2].copy(defaultWindowWidth = 1280, defaultWindowHeight = 800)
        val encoded = ProfileConfigCodec.toJson(
            ProfileStoreState(activeSlotId = 2, slots = slots, workingConfig = slots[2]),
        )
        val decoded = ProfileConfigCodec.fromJson(encoded)!!
        assertEquals(1280, decoded.slots[2].defaultWindowWidth)
        assertEquals(800, decoded.slots[2].defaultWindowHeight)
        assertEquals(0, decoded.slots[0].defaultWindowWidth)
    }

    @Test
    fun `older slot json without the keys follows the profile tier`() {
        val legacy = """{"version":3,"activeProfileId":0,"autoMatchTargetSlot":true,
            "migratedLegacyResolution":true,"profiles":[{"id":0,"name":"Local","globalCustomDpi":240}]}"""
        val decoded = ProfileConfigCodec.fromJson(legacy)!!
        assertEquals(0, decoded.slots[0].defaultWindowWidth)
        assertEquals(0, decoded.slots[0].defaultWindowHeight)
        assertTrue(decoded.slots.all { it.defaultWindowWidth == 0 && it.defaultWindowHeight == 0 })
    }

    @Test
    fun `an incomplete or malformed pair falls back to following the profile`() {
        assertEquals(0 to 0, ProfileConfigStore.clampDefaultWindowSpec(1280, 0))
        assertEquals(0 to 0, ProfileConfigStore.clampDefaultWindowSpec(0, 800))
        assertEquals(0 to 0, ProfileConfigStore.clampDefaultWindowSpec(-10, -10))
    }

    @Test
    fun `the stored pair is clamped to the supported window edges and even aligned`() {
        assertEquals(
            ProfileConfigStore.MAX_DEFAULT_WINDOW_EDGE to ProfileConfigStore.MAX_DEFAULT_WINDOW_EDGE,
            ProfileConfigStore.clampDefaultWindowSpec(9999, 9999),
        )
        val (w, h) = ProfileConfigStore.clampDefaultWindowSpec(1281, 801)
        assertEquals(1280, w)
        assertEquals(800, h)
        assertFalse("an empty pair means follow the profile", w == 0 && h == 0)
    }

    @Test
    fun `the working default resolution is clamped before it reaches the daemon`() {
        val updated = ProfileConfigStore.setWorkingDefaultWindowSpec(1281, 801)
        assertEquals(1280, updated.defaultWindowWidth)
        assertEquals(800, updated.defaultWindowHeight)

        val cleared = ProfileConfigStore.setWorkingDefaultWindowSpec(0, 0)
        assertEquals(0, cleared.defaultWindowWidth)
        assertEquals(0, cleared.defaultWindowHeight)
    }
}
