package io.github.lengsukq.opaldesk.settings

import io.github.lengsukq.opaldesk.prefs.DesktopThemePrefs
import io.github.lengsukq.opaldesk.prefs.DesktopThemeConfig
import io.github.lengsukq.opaldesk.prefs.DesktopAccent
import io.github.lengsukq.opaldesk.prefs.DesktopIconStyle
import io.github.lengsukq.opaldesk.compositor.StageSnapPolicy
import org.junit.Assert.*
import org.junit.Test

class DesktopPersonalizationPolicyTest {
    @Test fun existingDefaultsRemainUnchanged() {
        val config = DesktopThemeConfig()
        assertEquals(DesktopAccent.DEFAULT, config.accent)
        assertEquals(DesktopIconStyle.NATIVE, config.iconStyle)
        assertEquals(1f, config.localUiScale, 0.0001f)
        assertFalse(config.desktopGestures)
    }

    @Test fun scaleIsBoundedAndNonFiniteValuesFallBack() {
        assertEquals(.85f, DesktopThemePrefs.sanitizeScale(.1f), .0001f)
        assertEquals(1.5f, DesktopThemePrefs.sanitizeScale(10f), .0001f)
        assertEquals(1f, DesktopThemePrefs.sanitizeScale(Float.NaN), .0001f)
    }

    @Test fun settingsSearchFindsActualControlsInBothLanguages() {
        assertEquals(DexSettingsCategory.WINDOWS, DexSettingsSearchIndex.search("台前调度").first().category)
        assertEquals(DexSettingsCategory.THEME, DexSettingsSearchIndex.search("app icon style").first().category)
        assertTrue(DexSettingsSearchIndex.search("DPI").any { it.titleEn == "Window DPI Scale" })
        assertTrue(DexSettingsSearchIndex.search("无匹配设置 xyz").isEmpty())
    }

    @Test fun stageCenterSnapIsBounded() {
        assertTrue(StageSnapPolicy.isCenterTarget(500f, 300f, 1000, 600))
        assertFalse(StageSnapPolicy.isCenterTarget(200f, 300f, 1000, 600))
        assertFalse(StageSnapPolicy.isCenterTarget(500f, 20f, 1000, 600))
        assertFalse(StageSnapPolicy.isCenterTarget(0f, 0f, 0, 0))
    }
}
