package io.github.lengsukq.opaldesk.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Static films for small text over arbitrary wallpaper. No live app sampling or new blur pass. */
internal enum class DesktopGlassPlane { BAR, MENU, WINDOW_MENU }

internal fun desktopGlassTint(tint: Color, plane: DesktopGlassPlane, dark: Boolean, active: Boolean, transparency: Int = 100): Color {
    val floor = when (plane) {
        DesktopGlassPlane.BAR -> 0.86f
        DesktopGlassPlane.MENU -> if (dark) 0.96f else 0.91f
        DesktopGlassPlane.WINDOW_MENU -> 0.98f // Window controls must stay readable over moving content.
    }
    val base = maxOf(tint.alpha, floor)
    if (!active || transparency <= 0) return tint.copy(alpha = 1f)
    if (transparency == 100) return tint.copy(alpha = base)
    val contrastFloor = when (plane) {
        DesktopGlassPlane.BAR -> if (dark) 0.85f else 0.83f
        DesktopGlassPlane.MENU -> if (dark) 0.955f else 0.88f
        DesktopGlassPlane.WINDOW_MENU -> 0.97f
    }
    val alpha = 1f - (1f - base) * transparency.coerceIn(0, 125) / 100f
    return tint.copy(alpha = alpha.coerceIn(contrastFloor, 1f))
}

@Composable
private fun desktopGlassFilm(plane: DesktopGlassPlane): Brush {
    val c = LocalOpalColors.current
    val transparency = LocalDesktopChromeAppearance.current.glass
    val active = LocalOpalGlassBackdrop.current.active && transparency > 0
    val isBar = plane == DesktopGlassPlane.BAR
    val top = if (isBar) c.glassMenuBarTop else c.glassPopoverTop
    val bottom = if (isBar) c.glassMenuBarBottom else c.glassPopoverBottom
    return remember(top, bottom, c.isDark, active, plane, transparency) {
        Brush.verticalGradient(listOf(
            desktopGlassTint(top, plane, c.isDark, active, transparency),
            desktopGlassTint(bottom, plane, c.isDark, active, transparency),
        ))
    }
}

@Composable
internal fun Modifier.desktopMenuBarFilm(): Modifier = background(desktopGlassFilm(DesktopGlassPlane.BAR))

@Composable
internal fun Modifier.desktopMenuGlass(shape: Shape, elevation: Dp, overWindow: Boolean = false): Modifier {
    val c = LocalOpalColors.current
    val fill = desktopGlassFilm(if (overWindow) DesktopGlassPlane.WINDOW_MENU else DesktopGlassPlane.MENU)
    if (!LocalOpalGlassBackdrop.current.active || LocalDesktopChromeAppearance.current.glass == 0) {
        return clip(shape).background(fill).border(0.75.dp, c.borderSubtle, shape)
    }
    // The original surface already samples the cached backdrop. Keep its edge but temper
    // the two white highlights so the first row doesn't wash out in dark mode.
    return liquidGlassSurface(
        shape = shape, fill = fill, elevation = elevation,
        effectAlphaScale = (if (c.isDark) 0.24f else 0.52f) *
            (LocalDesktopChromeAppearance.current.glass / 100f),
    )
}

@Composable
internal fun Modifier.desktopTitleBarFilm(base: Color): Modifier {
    val solid = background(base) // Preserve the existing active/inactive color transition.
    val transparency = LocalDesktopChromeAppearance.current.glass
    if (!LocalOpalGlassBackdrop.current.active || transparency == 0) return solid
    val tint = LocalOpalColors.current.glassSpecularTop
    val sheen = remember(tint, transparency) {
        Brush.verticalGradient(0f to tint.copy(alpha = tint.alpha * 0.24f * (transparency / 100f)), 0.6f to Color.Transparent)
    }
    return solid.background(sheen)
}
