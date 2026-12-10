package io.github.lengsukq.opaldesk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.input.KeyMappingEscapeHatch
import io.github.lengsukq.opaldesk.input.KeyMappingMode
import io.github.lengsukq.opaldesk.input.runKeyMappingSelfTest
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher

/**
 * adb entry points for the "fully map the keyboard to the app" switch:
 *
 * ```
 * adb shell am broadcast -a io.github.lengsukq.opaldesk.KEYMAP --ei mode 0|1 -p io.github.lengsukq.opaldesk
 * adb shell am broadcast -a io.github.lengsukq.opaldesk.KEYMAP_SELFTEST -p io.github.lengsukq.opaldesk
 * ```
 *
 * `mode 0` restores the desktop (the user is un-locked), `mode 1` maps everything to the app. The
 * receiver only writes a preference; it never injects a key or touches the window scene.
 *
 * [KeyMappingBroadcastReceiver] is declared in the manifest instead of being registered at runtime,
 * because the rescue must also work while no desktop host has taken a single key yet (and while the
 * app process only exists because of this broadcast). `android:permission="DUMP"` in the manifest
 * keeps it out of reach of ordinary third-party apps: `adb shell` (uid 2000) holds that permission,
 * exactly like it does for `dumpsys` and for [HostBlackoutActivity].
 */
internal const val ACTION_KEYMAP = "io.github.lengsukq.opaldesk.KEYMAP"
internal const val ACTION_KEYMAP_SELFTEST = "io.github.lengsukq.opaldesk.KEYMAP_SELFTEST"

/** `--ei mode 0|1`. */
internal const val EXTRA_KEYMAP_MODE = "mode"

/** Alternative `--ez enabled true|false`, for scripts that already speak booleans. */
internal const val EXTRA_KEYMAP_ENABLED = "enabled"

/** Free-form origin marker written into the `OPALDESK_KEYMAP` anchor (`settings`, `adb`, ...). */
internal const val EXTRA_KEYMAP_SOURCE = "source"

/** Optional `--ei esc2 200..1500` while `mode` is applied; see [KeyMappingEscapeHatch]. */
internal const val EXTRA_KEYMAP_DOUBLE_TAP_MS = "esc2"

/** Log tag for every `OPALDESK_KEYMAP` / `keymap selftest` line. */
internal const val KEYMAP_LOG_TAG = "KeyMap"

/**
 * Single writer for the switch: persists the preference, drops any stale key ownership / escape
 * override, writes the greppable `OPALDESK_KEYMAP` anchor and re-resolves the daemon evdev
 * side-channel so `Ctrl+Alt+Q` / a bare `Win` tap never fire behind an app that now owns the keys.
 */
internal fun BridgeClient.applyKeyMappingToApp(
    ctx: Context?,
    enabled: Boolean,
    source: String,
) {
    val previous = AppPrefs.isKeyMappingToAppEnabled(ctx)
    AppPrefs.setKeyMappingToAppEnabled(ctx, enabled)
    WorkstationKeyDispatcher.onKeyMappingModeChanged()
    OpalLogStore.i(
        KEYMAP_LOG_TAG,
        keyMappingAnchor(enabled = enabled, source = source, extra = "changed=${previous != enabled}"),
    )
    pushEvdevHotkeyWatchAsync(ctx)
}

/** `OPALDESK_KEYMAP mode=app|desktop source=… esc2=…ms override=…ms`. */
internal fun keyMappingAnchor(enabled: Boolean, source: String, extra: String = ""): String {
    val mode = KeyMappingMode.fromPref(enabled).wire
    val base = "OPALDESK_KEYMAP mode=$mode source=$source " +
        "esc2=${AppPrefs.keyMappingDoubleTapMsFlow.value}ms " +
        "override=${KeyMappingEscapeHatch.DEFAULT_DESKTOP_OVERRIDE_MS}ms"
    return if (extra.isBlank()) base else "$base $extra"
}

/** Startup anchor so every log carries the mode the desktop actually booted in. */
internal fun BridgeClient.logKeyMappingState(ctx: Context?, source: String) {
    OpalLogStore.i(
        KEYMAP_LOG_TAG,
        keyMappingAnchor(enabled = AppPrefs.isKeyMappingToAppEnabled(ctx), source = source),
    )
}

/**
 * `am broadcast` entry point of the switch; see the file KDoc for the two commands and the DUMP guard.
 */
class KeyMappingBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context?.applicationContext ?: return
        when (action) {
            ACTION_KEYMAP -> {
                val rawMode = if (intent.hasExtra(EXTRA_KEYMAP_MODE)) {
                    intent.getIntExtra(EXTRA_KEYMAP_MODE, -1)
                } else {
                    null
                }
                val rawEnabled = if (intent.hasExtra(EXTRA_KEYMAP_ENABLED)) {
                    intent.getBooleanExtra(EXTRA_KEYMAP_ENABLED, false)
                } else {
                    null
                }
                val requested = when {
                    rawMode != null -> KeyMappingMode.fromBroadcastMode(rawMode)
                    rawEnabled != null -> KeyMappingMode.fromPref(rawEnabled)
                    else -> null
                }
                if (requested == null) {
                    OpalLogStore.w(
                        KEYMAP_LOG_TAG,
                        "OPALDESK_KEYMAP ignored reason=bad-mode mode=$rawMode enabled=$rawEnabled",
                    )
                    return
                }
                if (intent.hasExtra(EXTRA_KEYMAP_DOUBLE_TAP_MS)) {
                    AppPrefs.setKeyMappingDoubleTapMs(appCtx, intent.getIntExtra(EXTRA_KEYMAP_DOUBLE_TAP_MS, -1))
                }
                val source = intent.getStringExtra(EXTRA_KEYMAP_SOURCE)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: "adb"
                BridgeClient.applyKeyMappingToApp(
                    ctx = appCtx,
                    enabled = requested.mapsToApp,
                    source = source,
                )
            }
            ACTION_KEYMAP_SELFTEST -> runKeyMappingSelfTest(appCtx)
        }
    }
}
