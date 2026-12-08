package io.github.lengsukq.opaldesk.ui

/** Never recommend disrupting a running session to reactivate the engine. */
internal enum class HostSessionStage { OFFLINE, REMOTE_DESKTOP, REMOTE_APP, EXTERNAL, REACTIVATE, READY }

internal fun hostSessionStage(
    engineConnected: Boolean, remoteConnected: Boolean, remoteDesktop: Boolean,
    externalActive: Boolean, restartRequired: Boolean,
): HostSessionStage = when {
    !engineConnected -> HostSessionStage.OFFLINE
    remoteConnected -> if (remoteDesktop) HostSessionStage.REMOTE_DESKTOP else HostSessionStage.REMOTE_APP
    externalActive -> HostSessionStage.EXTERNAL
    restartRequired -> HostSessionStage.REACTIVATE
    else -> HostSessionStage.READY
}

/** Keep full tab labels and 48dp touch targets instead of collapsing them at large font scales. */
internal fun hostNavOverflows(availableWidthDp: Float, fontScale: Float): Boolean =
    availableWidthDp < 304f * fontScale.coerceAtLeast(1f)

/** Use the panel's real width rather than orientation (including split-screen and font scaling). */
internal fun hostHeroSideBySide(availableWidthDp: Float, fontScale: Float): Boolean =
    availableWidthDp >= 520f * fontScale.coerceAtLeast(1f)

internal fun hostNavInline(availableWidthDp: Float, fontScale: Float): Boolean =
    availableWidthDp >= 560f * fontScale.coerceAtLeast(1f)
