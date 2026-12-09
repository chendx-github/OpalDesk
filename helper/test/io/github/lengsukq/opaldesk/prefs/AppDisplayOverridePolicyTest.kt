package io.github.lengsukq.opaldesk.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure logic behind the per-app display editor: the `像素 × DPI = 逻辑尺寸` readout, the preset chips,
 * and the in-place clamp explanation (the editor must never silently rewrite what the user typed).
 */
class AppDisplayOverridePolicyTest {

    @Test
    fun `pixels convert to logical dp with the density`() {
        assertEquals(960, AppDisplayOverridePolicy.dpWidth(1920, 320))
        assertEquals(540, AppDisplayOverridePolicy.dpHeight(1080, 320))
        // Same pixels at double the density = half the logical size: this is what makes the two
        // dimensions visibly independent in the editor.
        assertEquals(1920, AppDisplayOverridePolicy.dpWidth(1920, 160))
        assertEquals(0, AppDisplayOverridePolicy.dpWidth(0, 320))
        // An out-of-range density is clamped before the conversion, never used raw.
        assertEquals(
            AppDisplayOverridePolicy.dpWidth(1920, AppDisplayOverridePolicy.MAX_DPI),
            AppDisplayOverridePolicy.dpWidth(1920, 9000),
        )
    }

    @Test
    fun `the dp readout for a preset chip matches the chip label`() {
        val preset = AppDisplayOverridePolicy.RESOLUTION_PRESETS.first { it == 1920 to 1080 }
        assertEquals(960, AppDisplayOverridePolicy.dpWidth(preset.first, 320))
        assertEquals(540, AppDisplayOverridePolicy.dpHeight(preset.second, 320))
    }

    @Test
    fun `resolution presets are the documented set and stay inside the daemon limits`() {
        assertEquals(
            listOf(
                1080 to 1920,
                1280 to 800,
                1600 to 900,
                1920 to 1080,
                1920 to 1200,
                2560 to 1600,
            ),
            AppDisplayOverridePolicy.RESOLUTION_PRESETS,
        )
        AppDisplayOverridePolicy.RESOLUTION_PRESETS.forEach { (width, height) ->
            assertTrue("$width x $height must be even", width % 2 == 0 && height % 2 == 0)
            assertTrue(width <= AppDisplayOverridePolicy.MAX_EDGE_PX)
            assertTrue(height <= AppDisplayOverridePolicy.MAX_EDGE_PX)
            assertFalse("a preset must never need a clamp", AppDisplayOverridePolicy.preview(width, height, 320).clamped)
        }
    }

    @Test
    fun `a value inside every rule is previewed verbatim`() {
        val preview = AppDisplayOverridePolicy.preview(1280, 800, 320)
        assertEquals(1280, preview.width)
        assertEquals(800, preview.height)
        assertEquals(320, preview.dpi)
        assertFalse(preview.clamped)
    }

    @Test
    fun `a too small short edge is explained with the dp floor`() {
        val preview = AppDisplayOverridePolicy.preview(320, 200, 320)
        // 220dp at 320dpi = 440px short edge, aspect preserved.
        assertEquals(704, preview.width)
        assertEquals(440, preview.height)
        assertTrue(preview.clamped)
        assertEquals(
            220,
            Math.round(preview.height * 160f / preview.dpi),
        )
    }

    @Test
    fun `the preview reproduces the edge cap and the even alignment`() {
        val capped = AppDisplayOverridePolicy.preview(5003, 3000, 240)
        assertEquals(AppDisplayOverridePolicy.MAX_EDGE_PX, capped.width)
        assertTrue(capped.clamped)

        val odd = AppDisplayOverridePolicy.preview(1281, 801, 240)
        assertEquals(1280, odd.width)
        assertEquals(800, odd.height)
        assertTrue(odd.clamped)
    }

    @Test
    fun `an out of range density is clamped and reported instead of applied silently`() {
        assertTrue(AppDisplayOverridePolicy.dpiNeedsClamp(60))
        assertTrue(AppDisplayOverridePolicy.dpiNeedsClamp(900))
        assertFalse(AppDisplayOverridePolicy.dpiNeedsClamp(AppDisplayOverridePolicy.DEFAULT_DPI))
        assertEquals(AppDisplayOverridePolicy.MIN_DPI, AppDisplayOverridePolicy.clampDpi(60))
        assertEquals(AppDisplayOverridePolicy.MAX_DPI, AppDisplayOverridePolicy.clampDpi(900))
        assertEquals(AppDisplayOverridePolicy.MAX_DPI, AppDisplayOverridePolicy.preview(1280, 800, 900).dpi)
    }

    @Test
    fun `no typed pixels means no preview`() {
        val preview = AppDisplayOverridePolicy.preview(0, 0, 320)
        assertEquals(0, preview.width)
        assertEquals(0, preview.height)
        assertFalse(preview.clamped)
    }

    @Test
    fun `override records keep the two dimensions independent`() {
        val pixelsOnly = AppDisplayOverride(width = 1280, height = 800)
        assertTrue(pixelsOnly.hasPixels)
        assertFalse(pixelsOnly.hasDpi)

        val dpiOnly = AppDisplayOverride(dpi = 420)
        assertFalse(dpiOnly.hasPixels)
        assertTrue(dpiOnly.hasDpi)
        assertEquals(420, dpiOnly.copy(width = 1280, height = 800).dpi)

        assertEquals("1280,800,", pixelsOnly.toDaemonValue())
        assertEquals(",,420", dpiOnly.toDaemonValue())
        assertEquals("1280,800,420", AppDisplayOverride(1280, 800, 420).toDaemonValue())
        assertTrue(AppDisplayOverride().isEmpty)

        assertEquals(AppDisplayOverride(1280, 800, 420), AppDisplayOverride.parse("1280,800,420"))
        assertEquals(AppDisplayOverride(dpi = 420), AppDisplayOverride.parse(",,420"))
        assertNull(AppDisplayOverride.parse("1,2"))
        assertNull(AppDisplayOverride.parse(""))
    }
}
