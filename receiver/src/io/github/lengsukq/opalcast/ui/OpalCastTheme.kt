package io.github.lengsukq.opalcast.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView
import io.github.lengsukq.opalcast.prefs.ReceiverPrefs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * OpalCast companion design tokens — Workspace neutral slate & Opal blue palette,
 * shared with the desktop and browser receivers.
 */
data class OpalCastPalette(
    val isDark: Boolean,
    val bgCanvas: Int,
    val bgCard: Int,
    val bgElevated: Int,
    val border: Int,
    val borderStrong: Int,
    val inkPrimary: Int,
    val inkSecondary: Int,
    val inkMuted: Int,
    val accent: Int,
    val accentSoft: Int,
    val accentBorder: Int,
    val secondaryAccent: Int,
    val secondarySoft: Int,
    val amber: Int,
    val amberSoft: Int,
    val danger: Int,
    val dangerSoft: Int,
    val chipBg: Int,
    val inputBg: Int,
)

object OpalCastTheme {
    private val Dark = OpalCastPalette(
        isDark = true,
        bgCanvas = 0xFF11151C.toInt(),
        bgCard = 0xFF232B38.toInt(),
        bgElevated = 0xFF202733.toInt(),
        border = 0xFF374151.toInt(),
        borderStrong = 0xFF4C5D76.toInt(),
        inkPrimary = 0xFFE8EDF5.toInt(),
        inkSecondary = 0xFFB8C2D1.toInt(),
        inkMuted = 0xFFA0ACBE.toInt(),
        accent = 0xFF91ACED.toInt(),
        accentSoft = 0xFF34445F.toInt(),
        accentBorder = 0xFF4C5D76.toInt(),
        secondaryAccent = 0xFF91ACED.toInt(),
        secondarySoft = 0xFF34445F.toInt(),
        amber = 0xFFF59E0B.toInt(),
        amberSoft = 0x29F59E0B,
        danger = 0xFFF87171.toInt(),
        dangerSoft = 0x28EF4444,
        chipBg = 0x1AFFFFFF,
        inputBg = 0xFF161C26.toInt(),
    )

    private val Light = OpalCastPalette(
        isDark = false,
        bgCanvas = 0xFFF2F4F7.toInt(),
        bgCard = 0xFFFFFFFF.toInt(),
        bgElevated = 0xFFE9EDF3.toInt(),
        border = 0xFFDCE1E8.toInt(),
        borderStrong = 0xFFBCC8DC.toInt(),
        inkPrimary = 0xFF19212D.toInt(),
        inkSecondary = 0xFF465365.toInt(),
        inkMuted = 0xFF647184.toInt(),
        accent = 0xFF456BB4.toInt(),
        accentSoft = 0xFFE5EDFA.toInt(),
        accentBorder = 0xFFBCC8DC.toInt(),
        secondaryAccent = 0xFF456BB4.toInt(),
        secondarySoft = 0xFFE5EDFA.toInt(),
        amber = 0xFFD97706.toInt(),
        amberSoft = 0x1CF59E0B,
        danger = 0xFFDC2626.toInt(),
        dangerSoft = 0x1ADC2626,
        chipBg = 0xFFE9EDF3.toInt(),
        inputBg = 0xFFFFFFFF.toInt(),
    )

    fun resolve(ctx: Context): OpalCastPalette {
        val dark = when (ReceiverPrefs.getThemeMode(ctx)) {
            ReceiverPrefs.THEME_DARK -> true
            ReceiverPrefs.THEME_LIGHT -> false
            else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        return if (dark) Dark else Light
    }

    fun dp(ctx: Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).roundToInt()

    fun roundedDrawable(
        ctx: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeDp: Float = 0f,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(ctx, radiusDp).toFloat()
        if (strokeDp > 0f && strokeColor != Color.TRANSPARENT) {
            setStroke(max(1, (strokeDp * ctx.resources.displayMetrics.density).roundToInt()), strokeColor)
        }
    }

    fun ambientCanvasBackground(ctx: Context, pal: OpalCastPalette): Drawable {
        val colors = if (pal.isDark) {
            intArrayOf(0xFF0E131E.toInt(), 0xFF161E2F.toInt(), 0xFF1C2136.toInt())
        } else {
            intArrayOf(0xFFEAF0FB.toInt(), 0xFFE2EBF9.toInt(), 0xFFEDE9F8.toInt())
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors)
    }

    /** Translucent frosted glass sits on the home canvas, never on the video surface. */
    fun homeSurface(ctx: Context, pal: OpalCastPalette, interactive: Boolean = false): Drawable {
        fun pane(outline: Int, emphasized: Boolean = false): GradientDrawable {
            val colors = if (pal.isDark) intArrayOf(0xC2283346.toInt(), 0xA61A2130.toInt())
                         else intArrayOf(0xD8FFFFFF.toInt(), 0xB8E7EFFB.toInt())
            return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
                cornerRadius = dp(ctx, if (interactive) 22 else 26).toFloat()
                setStroke(dp(ctx, if (emphasized) 2 else 1).coerceAtLeast(1), outline)
            }
        }
        if (!interactive) return pane(pal.borderStrong)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), pane(pal.accent, true))
            addState(intArrayOf(android.R.attr.state_pressed), pane(pal.accent, true))
            addState(intArrayOf(), pane(pal.borderStrong))
        }
    }

    fun buildBadge(
        ctx: Context,
        text: String,
        bgColor: Int,
        textColor: Int,
        borderColor: Int = Color.TRANSPARENT,
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        background = roundedDrawable(ctx, bgColor, 99, borderColor, if (borderColor != Color.TRANSPARENT) 0.8f else 0f)
        setPadding(dp(ctx, 9), dp(ctx, 3), dp(ctx, 9), dp(ctx, 3))
    }

    fun buildPillButton(
        ctx: Context,
        label: String,
        bgColor: Int,
        textColor: Int,
        borderColor: Int = Color.TRANSPARENT,
        bold: Boolean = true,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        val palette = resolve(ctx)
        setTextColor(if (palette.isDark && bgColor == palette.accent && textColor == Color.WHITE) palette.bgCanvas else textColor)
        minHeight = dp(ctx, 44)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = if (bold) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        // Native focus traversal works with keyboards and DPAD controllers.
        setOnFocusChangeListener { _, hasFocus ->
            background = roundedDrawable(ctx, bgColor, 18, if (hasFocus) palette.accent else borderColor, if (hasFocus) 2f else if (borderColor != Color.TRANSPARENT) 1f else 0f)
        }
        background = roundedDrawable(ctx, bgColor, 18, borderColor, if (borderColor != Color.TRANSPARENT) 1f else 0f)
        setPadding(dp(ctx, 14), dp(ctx, 9), dp(ctx, 14), dp(ctx, 9))
        setOnClickListener { onClick() }
    }
}
