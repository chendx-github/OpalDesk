package io.github.lengsukq.opaldesk.ui

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/** Shared rounded visual language for controls and nested desktop surfaces. */
internal object OpalShapes {
    val compactRadius = 12.dp
    val controlRadius = 16.dp
    val cardRadius = 20.dp
    val panelRadius = 26.dp
    val windowRadius = 18.dp
    val capsule = CircleShape
    val compact = RoundedCornerShape(compactRadius)
    val control = RoundedCornerShape(controlRadius)
    val card = RoundedCornerShape(cardRadius)
    val panel = RoundedCornerShape(panelRadius)
    val window = RoundedCornerShape(windowRadius)
}
