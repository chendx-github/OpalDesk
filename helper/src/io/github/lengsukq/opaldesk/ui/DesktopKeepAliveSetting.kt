package io.github.lengsukq.opaldesk.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs

/**
 * "后台保持窗口": keeps the desktop window session alive after the UI is minimized or swiped away from
 * Recents, so reopening the desktop shows the same windows without an app reload. The decision itself
 * lives in [io.github.lengsukq.opaldesk.service.DesktopKeepAlivePolicy]; turning this off restores the
 * previous behavior of handing the helper process back to Android.
 */
@Composable
internal fun DesktopKeepAliveSetting() {
    val ctx = LocalContext.current
    val enabled by AppPrefs.desktopKeepAliveEnabledFlow.collectAsState()
    OpalSwitchRow(
        title = stringResource(R.string.desktop_keep_alive_title),
        subtitle = stringResource(R.string.desktop_keep_alive_hint),
        checked = enabled,
        onCheckedChange = { AppPrefs.setDesktopKeepAliveEnabled(ctx, it) },
    )
}
