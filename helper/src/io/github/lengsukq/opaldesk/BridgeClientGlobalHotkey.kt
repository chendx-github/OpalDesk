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
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog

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
 * Daemon-delivered bare Win tap. Must stay in sync with the daemon's
 * `GlobalHotkeyPolicy.HOTKEY_META_SEARCH`; it is carried by the same
 * [BridgeProtocol.PROVIDER_METHOD_GLOBAL_HOTKEY] push as [BridgeProtocol.Hotkey.SCREENSHOT].
 */
internal const val HOTKEY_NAME_META_SEARCH = "meta_search"

/**
 * Daemon-delivered focus-independent named hotkeys.
 *
 * The daemon reads the keyboard device itself, so this callback is the only entry point that still
 * works while a guest window owns keyboard focus. Neither name implements anything new:
 * - [BridgeProtocol.Hotkey.SCREENSHOT] funnels into [RegionScreenshotController.request], whose host
 *   ownership and `selecting` flag already guarantee that several host surfaces or several delivered
 *   copies can never open two marquees at once;
 * - [HOTKEY_NAME_META_SEARCH] funnels into [WorkstationKeyDispatcher.toggleSpotlightFromWinKey], the
 *   same toggle the host dispatcher uses, so the two clocks dedupe and the search stays one state.
 *
 * The gating stays on the helper side (like [resolveEvdevHotkeyWatch] does for arming): a name that
 * the user switched off is dropped here instead of teaching the daemon the shortcut catalogue.
 * `context = null` because the marquee belongs to whichever host surface is mounted, exactly like
 * the adb broadcast entry point.
 */
internal fun BridgeClient.onPushedGlobalHotkeyImpl(name: String?) {
    if (BridgeService.sUserStopping) return
    // "按键完全映射到应用": a push that was already in flight when the switch flipped must not open
    // anything, so the same verdict the host gate uses is applied here as well.
    if (AppPrefs.isKeyMappingToAppEnabled(null)) {
        OpalLogStore.i(
            KEYMAP_LOG_TAG,
            keyMappingAnchor(
                enabled = true,
                source = "daemon-hotkey-dropped",
                extra = "name=${name?.trim() ?: "null"}",
            ),
        )
        return
    }
    when (name?.trim()) {
        BridgeProtocol.Hotkey.SCREENSHOT -> mainHandler.post {
            RegionScreenshotController.request(context = null, source = EVDEV_HOTKEY_SOURCE)
        }
        HOTKEY_NAME_META_SEARCH -> {
            val winKeySearchEnabled = WorkstationShortcutCatalog.resolveWinKeyTapAction(
                globalEnabled = AppPrefs.isGlobalShortcutsEnabled(null),
                disabledIds = AppPrefs.getDisabledShortcutIds(null),
                keyMappingToApp = AppPrefs.isKeyMappingToAppEnabled(null),
            ) != null
            if (!winKeySearchEnabled) {
                OpalLogStore.i(
                    WorkstationKeyDispatcher.WIN_KEY_LOG_TAG,
                    "OPALDESK_WINKEY ignored reason=disabled win=evdev",
                )
                return
            }
            mainHandler.post {
                WorkstationKeyDispatcher.toggleSpotlightFromWinKey("evdev")
            }
        }
        else -> OpalLogStore.w("RegionShot", "daemon hotkey ignored name=$name")
    }
}

/** Resolves the switch + master-switch + per-shortcut state into one daemon instruction. */
internal fun BridgeClient.resolveEvdevHotkeyWatch(ctx: Context?): Boolean =
    EvdevHotkeyWatchPolicy.shouldWatch(
        globalShortcutsEnabled = AppPrefs.isGlobalShortcutsEnabled(ctx),
        evdevHotkeyEnabled = AppPrefs.isEvdevGlobalHotkeyEnabled(ctx),
        disabledShortcutIds = AppPrefs.getDisabledShortcutIds(ctx),
        // The daemon fires Win / Ctrl+Alt+Q straight from `/dev/input`, i.e. below the host key gate,
        // so mapping the keyboard into an app disarms the side-channel whatever its switches say.
        keyMappingToAppEnabled = AppPrefs.isKeyMappingToAppEnabled(ctx),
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
