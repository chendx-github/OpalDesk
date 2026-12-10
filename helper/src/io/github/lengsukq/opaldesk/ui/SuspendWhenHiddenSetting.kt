package io.github.lengsukq.opaldesk.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.prefs.AppPrefs

/**
 * "Suspend windows when the desktop is hidden": the explicit opt-in that restores the old behavior of
 * minimizing and releasing hosted displays while the desktop is in the background.
 *
 * <p>Off by default, which is the macdesk semantic and the default the whole lane implements: hiding the
 * desktop parks its displays, releases nothing and holds soft reclaim, so a hosted video or game keeps
 * running and comes back without a reload. Turning this on trades that for battery: the daemon may minimize
 * what it cannot see, release a minimized display after 45s and hibernate under memory pressure, and the App
 * then reloads when its window is shown again.
 */
@Composable
internal fun SuspendWhenHiddenSetting() {
    val ctx = LocalContext.current
    val enabled by AppPrefs.suspendWhenHiddenFlow.collectAsState()
    OpalSwitchRow(
        title = stringResource(R.string.suspend_when_hidden_title),
        subtitle = stringResource(R.string.suspend_when_hidden_hint),
        checked = enabled,
        onCheckedChange = { checked ->
            AppPrefs.setSuspendWhenHidden(ctx, checked)
            BridgeClient.pushHostForegroundAsync(ctx, "setting")
        },
    )
}
