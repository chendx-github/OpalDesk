package io.github.lengsukq.opaldesk.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot

internal enum class BuiltinDesktopShortcut(val placementKey: String) {
    DEX_SETTINGS("builtin_dex_settings"), GUIDE("builtin_guide")
}

internal data class SpotlightDragItem(val appKey: String, val title: String, val icon: ImageBitmap?, val start: Offset, val position: Offset, val builtin: BuiltinDesktopShortcut? = null)
@Stable
internal class SpotlightDragController {
    var item by mutableStateOf<SpotlightDragItem?>(null)
        private set
    var settling by mutableStateOf(false)
    var sourceBounds by mutableStateOf<Rect?>(null)
    var onDrop: (SpotlightDragItem) -> Unit = {}
    var settlingBuiltin by mutableStateOf(false)
    val isTransferActive: Boolean get() = item?.let { it.builtin == null } ?: (settling && !settlingBuiltin)
    fun start(key: String, title: String, icon: ImageBitmap?, position: Offset, builtin: BuiltinDesktopShortcut? = null) {
        if (settling) return
        item = SpotlightDragItem(key, title, icon, position, position, builtin)
    }
    fun move(position: Offset) { item = item?.copy(position = position) }
    fun end(position: Offset) {
        val value = item?.copy(position = position)
        item = null
        if (value != null) onDrop(value)
    }
    fun cancel() { item = null }
}
internal val LocalSpotlightDrag = staticCompositionLocalOf<SpotlightDragController?> { null }
internal val LocalDockShortcutDrag = staticCompositionLocalOf<SpotlightDragController?> { null }
internal val LocalDesktopShortcutDrag = staticCompositionLocalOf<SpotlightDragController?> { null }

/** Tap launches, a held primary pointer lifts a shortcut; secondary click is optional. */
@Composable
internal fun Modifier.spotlightDragGesture(key: String, title: String, icon: ImageBitmap?, controller: SpotlightDragController, onSecondaryTap: ((Offset) -> Unit)? = null, immediateDrag: Boolean = false, builtin: BuiltinDesktopShortcut? = null, onTap: () -> Unit): Modifier {
    val origin = remember { mutableStateOf(Offset.Zero) }
    val latestIcon by rememberUpdatedState(icon)
    val latestTap by rememberUpdatedState(onTap)
    val latestSecondaryTap by rememberUpdatedState(onSecondaryTap)
    val latestTitle by rememberUpdatedState(title)
    return this.onGloballyPositioned { origin.value = it.positionInRoot() }.pointerInput(key, controller, immediateDrag, builtin) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (currentEvent.buttons.isSecondaryPressed) {
                down.consume()
                latestSecondaryTap?.invoke(origin.value + down.position)
                return@awaitEachGesture
            }
            if (currentEvent.buttons.isTertiaryPressed || currentEvent.buttons.isBackPressed || currentEvent.buttons.isForwardPressed) {
                down.consume()
                return@awaitEachGesture
            }
            val first = down.position
            var last = first
            val tap = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull false
                    last = change.position
                    if (change.isConsumed) return@withTimeoutOrNull false
                    if ((last - first).getDistance() > viewConfiguration.touchSlop) {
                        if (immediateDrag && change.pressed) { change.consume(); return@withTimeoutOrNull null }
                        return@withTimeoutOrNull false
                    }
                    if (!change.pressed) { change.consume(); return@withTimeoutOrNull true }
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
            if (tap == true) latestTap()
            else if (tap == null) {
                val held = currentEvent.changes.firstOrNull { it.id == down.id && it.pressed } ?: return@awaitEachGesture
                held.consume()
                controller.start(key, latestTitle, latestIcon, origin.value + first, builtin)
                controller.move(origin.value + last)
                try {
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        val position = origin.value + change.position
                        change.consume()
                        if (!change.pressed) { controller.end(position); break }
                        controller.move(position)
                    }
                } finally { controller.cancel() }
            }
        }
    }
}
