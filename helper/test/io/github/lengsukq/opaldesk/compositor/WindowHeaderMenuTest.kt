package io.github.lengsukq.opaldesk.compositor

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.*
import org.junit.Test

class WindowHeaderMenuTest {
    @Test fun narrowWindowsMoveDpiIntoMenu() {
        assertFalse(WindowHeaderPolicy.showInlineDpi(299f))
        assertTrue(WindowHeaderPolicy.showInlineDpi(300f))
        assertTrue(WindowHeaderPolicy.showInlineDpi(540f))
        assertFalse(WindowHeaderPolicy.showTitle(249f))
        assertTrue(WindowHeaderPolicy.showTitle(250f))
    }

    @Test fun dismissingHeaderMenuPreservesSettingsWindow() {
        val ui = WorkspaceUiState(0L)
        ui.showDexSettings = true
        ui.windowHeaderMenu = WindowHeaderMenuRequest(1, Offset.Zero, emptyList())
        assertTrue(ui.localOverlayNeedsFocus(false))
        assertTrue(ui.dismissAnyOpenOverlay())
        assertNull(ui.windowHeaderMenu)
        assertTrue(ui.showDexSettings)
    }

    @Test fun dismissingAppDpiOnlyClosesItsOwnEditor() {
        val ui = WorkspaceUiState(0L)
        ui.showDexSettings = true
        ui.editingAppDpiTarget = "example.app" to "Example"
        assertTrue(ui.dismissAnyOpenOverlay())
        assertNull(ui.editingAppDpiTarget)
        assertTrue(ui.showDexSettings)
    }

    @Test fun escapeClosesOneOverlayAtATimeAndKeepsSettings() {
        val ui = WorkspaceUiState(0L)
        ui.showDexSettings = true
        ui.dexSettingsFocused = true
        ui.showControlCenter = true
        ui.showWidgetStore = true
        assertTrue(ui.dismissAnyOpenOverlay())
        assertFalse(ui.showWidgetStore)
        assertTrue(ui.showControlCenter)
        assertTrue(ui.showDexSettings)
        assertTrue(ui.dismissAnyOpenOverlay())
        assertFalse(ui.showControlCenter)
        assertTrue(ui.showDexSettings)
        assertTrue(ui.dismissAnyOpenOverlay())
        assertFalse(ui.showDexSettings)
    }

    @Test fun cropPreviewIsScopedToTargetAndClearedOnDismissal() {
        val ui = WorkspaceUiState(0L)
        ui.editingAppDpiTarget = "example.app" to "Example"
        ui.previewAppTopCrop("example.app", 28)
        assertEquals(28, ui.appTopCropPreviewFor("example.app"))
        assertNull(ui.appTopCropPreviewFor("other.app"))
        ui.previewAppTopCrop("other.app", 16)
        assertEquals(28, ui.appTopCropPreviewFor("example.app"))
        ui.previewAppTopCrop("example.app", 999)
        assertEquals(48, ui.appTopCropPreviewFor("example.app"))
        assertTrue(ui.dismissAnyOpenOverlay())
        assertNull(ui.appTopCropPreviewFor("example.app"))
        ui.editingAppDpiTarget = "example.app" to "Example"
        assertNull(ui.appTopCropPreviewFor("example.app"))
    }
}
