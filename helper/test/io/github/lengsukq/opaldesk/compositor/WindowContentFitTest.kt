package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Locked-resolution presentation math (issue #7): fit the picture instead of stretching it. */
class WindowContentFitTest {

    @Test
    fun unlockedWindowKeepsFillingTheContentBox() {
        assertNull(WindowContentFit.lockedAspectOrNull(false, 1080, 1920))
        assertNull(WindowContentFit.lockedAspectOrNull(true, 0, 1920))
    }

    @Test
    fun lockedWindowFitsByWidthWhenTheBoxIsWider() {
        val (w, h) = WindowContentFit.fittedSize(1600, 900, 1080f / 1920f)
        assertEquals(506, w)
        assertEquals(900, h)
    }

    @Test
    fun lockedWindowFitsByHeightWhenTheBoxIsTaller() {
        val (w, h) = WindowContentFit.fittedSize(800, 1200, 16f / 9f)
        assertEquals(800, w)
        assertEquals(450, h)
    }

    @Test
    fun fittedSizeNeverLeavesTheContentBox() {
        val aspect = 4f / 3f
        for (box in listOf(320 to 240, 1081 to 1921, 2560 to 1080, 1 to 4000)) {
            val (w, h) = WindowContentFit.fittedSize(box.first, box.second, aspect)
            assertEquals(true, w <= box.first && w >= 1)
            assertEquals(true, h <= box.second && h >= 1)
        }
    }
}
