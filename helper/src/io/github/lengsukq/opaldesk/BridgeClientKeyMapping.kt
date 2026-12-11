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
 * adb shell am broadcast -a com.chendx.opaldesk.KEYMAP --ei mode 0|1 -p com.chendx.opaldesk
 * adb shell am broadcast -a com.chendx.opaldesk.KEYMAP_SELFTEST -p com.chendx.opaldesk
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
 *
 * Because `am broadcast -a … -p …` is an *implicit* broadcast, the receiver also needs an
 * `<intent-filter>` for these two actions in the manifest; the package restriction alone does not
 * resolve it. Without that filter the command completes with zero receivers, no log line, and
 * `result=0` — i.e. the rescue path silently does nothing.
 *
 * The action names are prefixed with this build's applicationId, not the code namespace: an implicit
 * broadcast is delivered to every matching receiver on the device, so the upstream
 * `io.github.lengsukq.opaldesk` build and this fork must not share one action name.
 */
internal const val ACTION_KEYMAP = "com.chendx.opaldesk.KEYMAP"
internal const val ACTION_KEYMAP_SELFTEST = "com.chendx.opaldesk.KEYMAP_SELFTEST"

/** `--ei mode 0|1`. */
internal const val EXTRA_KEYMAP_MODE = "mode"

/** Alternative `--ez enabled true|false`, for scripts that already speak booleans. */
internal const val EXTRA_KEYMAP_ENABLED = "enabled"

/**
 * Result codes returned by [KeyMappingBroadcastReceiver]; `am broadcast` echoes them as
 * `Broadcast completed: result=…` (`1` applied, `0` ignored). `0` is also what a broadcast that
 * matched *no* receiver prints, so the `OPALDESK_KEYMAP` anchor log — not the code — is the
 * authoritative signal on a device.
 */
internal const val KEYMAP_RESULT_APPLIED = 1

/** Nothing was applied (unknown action or an out-of-range `mode`). */
internal const val KEYMAP_RESULT_IGNORED = 0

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
 * The single implementation of both `am broadcast` entry points, shared so a second entry point can
 * never drift from the receiver's decisions. Returns the result code [KeyMappingBroadcastReceiver]
 * reports back.
 */
internal fun handleKeyMappingBroadcast(ctx: Context, intent: Intent): Int {
    val appCtx = ctx.applicationContext ?: ctx
    return when (intent.action) {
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
                return KEYMAP_RESULT_IGNORED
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
            KEYMAP_RESULT_APPLIED
        }
        ACTION_KEYMAP_SELFTEST -> {
            runKeyMappingSelfTest(appCtx)
            KEYMAP_RESULT_APPLIED
        }
        else -> KEYMAP_RESULT_IGNORED
    }
}

/**
 * `am broadcast` entry point of the switch; see the file KDoc for the two commands, the DUMP guard
 * and why the manifest filter is mandatory. `onReceive` runs the work synchronously (a preference
 * write plus log lines), so no `goAsync()` is needed and the result code is set immediately.
 */
class KeyMappingBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val appCtx = context?.applicationContext ?: return
        setResultCode(handleKeyMappingBroadcast(appCtx, intent ?: return))
    }
}
