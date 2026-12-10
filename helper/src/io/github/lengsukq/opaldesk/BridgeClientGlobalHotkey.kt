package io.github.lengsukq.opaldesk

import android.content.Context
import android.os.IBinder
import io.github.lengsukq.opaldesk.compositor.RegionScreenshotController
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.prefs.EvdevHotkeyWatchPolicy
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** `RegionShot` log source for the daemon evdev entry point (the other three are host-side). */
internal const val EVDEV_HOTKEY_SOURCE = "bridge_evdev_hotkey"

/**
 * Last `TX_SET_GLOBAL_HOTKEY_WATCH` reply, for the region-shot self-test ring 7: `null` means the
 * helper never got an answer (daemon absent), `false` means the daemon refused to arm the reader.
 */
private val _evdevHotkeyWatchingFlow = MutableStateFlow<Boolean?>(null)
internal val BridgeClient.evdevHotkeyWatchingFlow: StateFlow<Boolean?>
    get() = _evdevHotkeyWatchingFlow.asStateFlow()

/**
 * Daemon-delivered `Ctrl+Alt+Q` (issue #14).
 *
 * The daemon reads the keyboard device itself, so this callback is the only entry point that still
 * works while a guest window owns keyboard focus. It deliberately does *not* implement anything
 * new: it funnels into the existing [RegionScreenshotController.request], whose host ownership and
 * `selecting` flag already guarantee that several host surfaces (Display 0 workspace, HDMI / USB-C
 * `Presentation`, cast host) or several delivered copies can never open two marquees at once.
 *
 * `context = null` because the marquee belongs to whichever host surface is mounted, exactly like
 * the adb broadcast entry point.
 */
internal fun BridgeClient.onPushedGlobalHotkeyImpl(name: String?) {
    if (BridgeService.sUserStopping) return
    if (name?.trim() != BridgeProtocol.Hotkey.SCREENSHOT) {
        OpalLogStore.w("RegionShot", "daemon hotkey ignored name=$name")
        return
    }
    mainHandler.post {
        RegionScreenshotController.request(context = null, source = EVDEV_HOTKEY_SOURCE)
    }
}

/** Resolves the switch + master-switch + per-shortcut state into one daemon instruction. */
internal fun BridgeClient.resolveEvdevHotkeyWatch(ctx: Context?): Boolean =
    EvdevHotkeyWatchPolicy.shouldWatch(
        globalShortcutsEnabled = AppPrefs.isGlobalShortcutsEnabled(ctx),
        evdevHotkeyEnabled = AppPrefs.isEvdevGlobalHotkeyEnabled(ctx),
        disabledShortcutIds = AppPrefs.getDisabledShortcutIds(ctx),
    )

/** Pushes the resolved switch state on binder connect so the daemon survives helper restarts. */
internal fun BridgeClient.syncEvdevHotkeyWatchSync(svc: IBinder, ctx: Context) {
    val shouldWatch = resolveEvdevHotkeyWatch(ctx)
    val watching = transact(
        svc,
        BridgeProtocol.Tx.SET_GLOBAL_HOTKEY_WATCH,
        oneway = false,
        writeArgs = { d -> d.writeInt(if (shouldWatch) 1 else 0) },
    ) { reply -> reply.readInt() != 0 }
    OpalLogStore.i("RegionShot", "evdev hotkey requested=$shouldWatch watching=$watching")
    _evdevHotkeyWatchingFlow.value = watching
}

/** Applies a settings change without waiting for the next reconnect. */
internal fun BridgeClient.pushEvdevHotkeyWatchAsyncImpl(ctx: Context?) {
    ioExec.execute {
        val svc = getService() ?: return@execute
        syncEvdevHotkeyWatchSync(svc, ctx ?: return@execute)
    }
}
