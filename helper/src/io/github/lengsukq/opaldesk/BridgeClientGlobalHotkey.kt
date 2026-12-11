package io.github.lengsukq.opaldesk

import android.content.Context
import android.os.IBinder
import io.github.lengsukq.opaldesk.compositor.RegionScreenshotController
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.input.SwitcherChord
import io.github.lengsukq.opaldesk.input.WinTabPolicy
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
 * Daemon reply to `TX_SET_GLOBAL_HOTKEY_WATCH` for the region-shot self-test ring 7: `null` means
 * the helper never got an answer (daemon absent), `false` means the daemon did not arm the reader.
 */
private val _evdevHotkeyWatchingFlow = MutableStateFlow<Boolean?>(null)
internal val BridgeClient.evdevHotkeyWatchingFlow: StateFlow<Boolean?>
    get() = _evdevHotkeyWatchingFlow.asStateFlow()

/**
 * Last value the helper asked the daemon to apply. Kept separately from the reply so ring 7 can
 * tell "the user never requested a watch" apart from "the request was made but the daemon stayed
 * off" — two failures that used to collapse into one misleading `daemon-watch-off`.
 */
private val _evdevHotkeyRequestedFlow = MutableStateFlow<Boolean?>(null)
internal val BridgeClient.evdevHotkeyRequestedFlow: StateFlow<Boolean?>
    get() = _evdevHotkeyRequestedFlow.asStateFlow()

/**
 * Connect-time gate for `TX_SET_GLOBAL_HOTKEY_WATCH`.
 *
 * Every newly bound daemon Binder gets one watch push, because a restarted daemon starts with no
 * watcher and no memory of the previous request. A repeated handshake for the same Binder must not
 * produce a second transaction: the switch-change path already pushes without waiting for a
 * reconnect, and replaying it here would double-arm a scan.
 */
internal class EvdevHotkeyWatchConnectSync {
    private var lastBinder: Any? = null

    /** @return true when this connect must transact, false for a duplicate handshake. */
    @Synchronized
    fun shouldPush(binder: Any): Boolean {
        if (lastBinder === binder) return false
        lastBinder = binder
        return true
    }
}

/** One gate for the live client; tests construct their own instance. */
internal val evdevHotkeyConnectSync = EvdevHotkeyWatchConnectSync()

/**
 * Daemon-delivered `Ctrl+Alt+Q` (issue #14).
 * Daemon-delivered bare Win tap. Must stay in sync with the daemon's
 * `GlobalHotkeyPolicy.HOTKEY_META_SEARCH`; it is carried by the same
 * [BridgeProtocol.PROVIDER_METHOD_GLOBAL_HOTKEY] push as [BridgeProtocol.Hotkey.SCREENSHOT].
 */
internal const val HOTKEY_NAME_META_SEARCH = "meta_search"

/**
 * `Win`(`Meta`) + `Tab`, the user's first binding for our window switcher. Must stay in sync with the
 * daemon's `GlobalHotkeyPolicy.HOTKEY_WIN_TAB`. The emulator run showed this chord *is* answered by
 * the platform (Recents opens on top of our switcher), exactly like [HOTKEY_NAME_ALT_TAB], so it is
 * kept as an alias while [HOTKEY_NAME_WIN_GRAVE] is the chord without a system conflict.
 */
internal const val HOTKEY_NAME_WIN_TAB = "win_tab"

/**
 * `Alt` + `Tab`, kept because some users reach for it out of habit. The daemon sees the chord in
 * `/dev/input` but cannot consume it, so `PhoneWindowManager` opens the system Recents (as
 * `APP_SWITCH`) at the same time this push arrives.
 */
internal const val HOTKEY_NAME_ALT_TAB = "alt_tab"

/**
 * `Win`(`Meta`) + grave (`` ` ``). Must stay in sync with the daemon's
 * `GlobalHotkeyPolicy.HOTKEY_WIN_GRAVE`. Measured on the emulator with injected kernel events:
 * `Win+Tab` is answered by the system exactly like `Alt+Tab` (the Recents covers our switcher),
 * while `Win`+grave produces no system reaction at all — this is the chord that owns the switcher
 * exclusively, with the other two kept as aliases.
 */
internal const val HOTKEY_NAME_WIN_GRAVE = "win_grave"

/**
 * The chord the user recorded in the settings page (`TX_SET_SWITCHER_CHORD`). Must stay in sync with
 * the daemon's `GlobalHotkeyPolicy.HOTKEY_SWITCHER_CHORD`. It is a fourth way into the same
 * `AltTabSwitcherController` entry as the three aliases above, not a second switcher: the recording
 * adds a chord, it never removes an alias.
 */
internal const val HOTKEY_NAME_SWITCHER_CHORD = "switcher_chord"

/**
 * Daemon-delivered focus-independent named hotkeys.
 *
 * The daemon reads the keyboard device itself, so this callback is the only entry point that still
 * works while a guest window owns keyboard focus. None of these names implements anything new:
 * - [BridgeProtocol.Hotkey.SCREENSHOT] funnels into [RegionScreenshotController.request], whose host
 *   ownership and `selecting` flag already guarantee that several host surfaces or several delivered
 *   copies can never open two marquees at once;
 * - [HOTKEY_NAME_META_SEARCH] funnels into [WorkstationKeyDispatcher.toggleSpotlightFromWinKey], the
 *   same toggle the host dispatcher uses, so the two clocks dedupe and the search stays one state;
 * - the switcher chords ([HOTKEY_NAME_WIN_GRAVE] / [HOTKEY_NAME_WIN_TAB] / [HOTKEY_NAME_ALT_TAB]
 *   plus the user's [HOTKEY_NAME_SWITCHER_CHORD]) funnel into
 *   [WorkstationKeyDispatcher.openSwitcherFromHotkey], the same entry the host dispatcher calls, so
 *   both channels drive one switcher.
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
        else -> {
            // One predicate for the evdev channel (`WinTabPolicy`), the same object the host key
            // channel asks, so the two can never disagree about which pushed names open the switcher.
            val switcherHotkey = name?.trim().orEmpty()
            if (!WinTabPolicy.isSwitcherHotkey(switcherHotkey)) {
                OpalLogStore.w("RegionShot", "daemon hotkey ignored name=$name")
                return
            }
            mainHandler.post {
                WorkstationKeyDispatcher.openSwitcherFromHotkey("evdev:$switcherHotkey")
            }
        }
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
        // A chord the user recorded only reaches the daemon through this reader, so recording one is
        // itself a reason to arm it — otherwise the settings page would save a chord nobody delivers.
        switcherChordConfigured = isSwitcherChordConfigured(ctx),
    )

/**
 * True when the switcher binding differs from the shipped one and the switcher shortcut is on.
 *
 * The default `Win+`` ` ` is *not* "configured" on purpose: it is the built-in `win_grave` alias, so an
 * untouched installation keeps its exact previous arming rules.
 */
internal fun isSwitcherChordConfigured(ctx: Context?): Boolean =
    AppPrefs.getSwitcherChord(ctx) != SwitcherChord.DEFAULT &&
        WorkstationShortcutCatalog.isWindowSwitcherEnabled(
            globalEnabled = AppPrefs.isGlobalShortcutsEnabled(ctx),
            disabledIds = AppPrefs.getDisabledShortcutIds(ctx),
        )

/**
 * Pushes the resolved switch state on every binder (re)connect. The daemon is the writer of its
 * watcher and loses it when the process restarts, so the helper cannot wait for the next user
 * toggle: an unchanged `requested=true` must be replayed after every reconnect.
 */
internal fun BridgeClient.syncEvdevHotkeyWatchSync(
    svc: IBinder,
    ctx: Context?,
    requested: Boolean = resolveEvdevHotkeyWatch(ctx),
) {
    _evdevHotkeyRequestedFlow.value = requested
    val watching = transact(
        svc,
        BridgeProtocol.Tx.SET_GLOBAL_HOTKEY_WATCH,
        oneway = false,
        writeArgs = { d -> d.writeInt(if (requested) 1 else 0) },
    ) { reply -> reply.readInt() != 0 }
    OpalLogStore.i("RegionShot", "evdev hotkey requested=$requested watching=$watching")
    _evdevHotkeyWatchingFlow.value = watching
}

/** Applies a settings change without waiting for the next reconnect. */
internal fun BridgeClient.pushEvdevHotkeyWatchAsyncImpl(ctx: Context?) {
    ioExec.execute {
        val svc = getService() ?: return@execute
        syncEvdevHotkeyWatchSync(svc, ctx ?: appContext)
    }
}

/**
 * Pushes the recorded switcher chord. Replayed on every binder (re)connect for the same reason the
 * watch push is: a restarted daemon has no memory of the recording. The reply is the daemon's own
 * verdict ({@code 1} applied), so a chord it cannot run leaves the previous one armed instead of
 * silently disabling the switcher.
 */
internal fun BridgeClient.syncSwitcherChordSync(svc: IBinder, ctx: Context?): Int? {
    val chord = AppPrefs.getSwitcherChord(ctx)
    return transact(
        svc,
        BridgeProtocol.Tx.SET_SWITCHER_CHORD,
        oneway = false,
        writeArgs = { d ->
            d.writeInt(chord.modsMask)
            d.writeInt(chord.evdevKeyCode)
        },
    ) { reply -> reply.readInt() }
}

/** Applies a newly recorded / reset switcher chord right away, then re-arms the watcher if needed. */
internal fun BridgeClient.pushSwitcherChordAsyncImpl(ctx: Context?) {
    ioExec.execute {
        val svc = getService() ?: return@execute
        val applied = syncSwitcherChordSync(svc, ctx ?: appContext)
        OpalLogStore.i(
            "RegionShot",
            "switcher chord applied=" + applied + " " + AppPrefs.getSwitcherChord(ctx ?: appContext).describe(),
        )
        // Recording a chord can be the only reason this side-channel is armed at all.
        syncEvdevHotkeyWatchSync(svc, ctx ?: appContext)
    }
}
