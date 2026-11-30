package io.github.lengsukq.opaldesk.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/** Short, interruptible, layer-only desktop transitions. Compose honors system animator scale. */
internal object DesktopMotion {
    const val ENTER = 200
    const val EXIT = 140
    const val PRESS = 85
    const val RELEASE = 150
    val Ease = CubicBezierEasing(0.2f, 0f, 0f, 1f)
}

/** Animate only the panel layer, never its measured size or the live application Surface. */
internal fun Modifier.desktopPanelEntrance(
    origin: TransformOrigin = TransformOrigin.Center,
    duration: Int = DesktopMotion.ENTER,
    travelDp: Float = 6f,
): Modifier = composed {
    var shown by remember { mutableStateOf(false) }
    val progress = animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(duration, easing = DesktopMotion.Ease),
        label = "desktopPanelEntrance",
    )
    LaunchedEffect(Unit) { shown = true }
    graphicsLayer {
        val p = progress.value
        transformOrigin = origin
        alpha = p
        scaleX = 0.975f + 0.025f * p
        scaleY = scaleX
        translationY = travelDp.dp.toPx() * (1f - p)
    }
}

/** Preserve Foundation click semantics and ripple while adding subtle mouse/touch feedback. */
internal fun Modifier.desktopMotionClick(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier = composed {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    val scale = animateFloatAsState(
        targetValue = if (!enabled) 1f else if (pressed) 0.96f else if (hovered) 1.015f else 1f,
        animationSpec = tween(if (pressed) DesktopMotion.PRESS else DesktopMotion.RELEASE, easing = DesktopMotion.Ease),
        label = "desktopPress",
    )
    graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
    }.hoverable(interaction, enabled = enabled)
        .clickable(interactionSource = interaction, indication = androidx.compose.foundation.LocalIndication.current,
            enabled = enabled, onClick = onClick)
}
