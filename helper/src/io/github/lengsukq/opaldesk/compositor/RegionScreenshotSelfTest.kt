package io.github.lengsukq.opaldesk.compositor

import android.content.Context
import android.view.KeyEvent
import android.view.Window
import android.view.WindowManager
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.evdevHotkeyRequestedFlow
import io.github.lengsukq.opaldesk.evdevHotkeyWatchingFlow
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.ui.GlobalShortcutAction
import io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutId
import io.github.lengsukq.opaldesk.input.findMatchingKeyBinding
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot seven-ring self-test for `Ctrl+Alt+Q`
 * (`am broadcast -a io.github.lengsukq.opaldesk.REGION_SCREENSHOT_SELFTEST -p io.github.lengsukq.opaldesk`).
 *
 * The chord has seven independent links and a user cannot tell which one is silent:
 * `KEY_Q` may never reach a host window at all (a guest `OpalWin-*` display owns keyboard focus,
 * see `WorkstationKeyDispatcher.resolveCompositorWindowFocusFlags`), the shortcut may be disabled,
 * a custom input binding may shadow it, no capture host may be mounted, `PixelCopy` may refuse the
 * window, and the daemon evdev side-channel may be unarmed or unable to read `/dev/input`.
 *
 * The table is the pure part: [RegionScreenshotSelfTest.evaluate] maps one [RegionSelfTestSnapshot]
 * (gathered by the Android layer in this file) onto seven `ok|fail` rows, so every verdict is
 * asserted in `RegionScreenshotSelfTestTest` without a device or a Binder.
 *
 * Wire shape is one greppable line per ring:
 * `regionshot selftest <ring>=ok|fail reason=<token[,token]>`.
 */
internal const val ACTION_REGION_SCREENSHOT_SELFTEST =
    "io.github.lengsukq.opaldesk.REGION_SCREENSHOT_SELFTEST"

/** The seven links of the chain, in the order a key travels through them. */
internal enum class RegionSelfTestRing(val wire: String) {
    HOST_KEY("host_key"),
    DISPATCH("dispatch"),
    RESOLVE("resolve"),
    PREFS("prefs"),
    REQUEST("request"),
    CAPTURE("capture"),
    EVDEV("evdev"),
}

internal data class RegionSelfTestRingResult(
    val ring: RegionSelfTestRing,
    val ok: Boolean,
    val reason: String,
) {
    fun format(): String = "regionshot selftest ${ring.wire}=${if (ok) "ok" else "fail"} reason=$reason"
}

/** `PixelCopy` result of the dry-run frame grab; `frame == null` carries the failure token. */
internal data class RegionSelfTestCaptureProbe(
    val width: Int,
    val height: Int,
    val failure: String?,
) {
    val ok: Boolean get() = failure == null && width > 0 && height > 0
}

/**
 * Everything the seven verdicts need, as plain data. The Android layer fills it in
 * ([buildRegionSelfTestSnapshot]); the verdict table never reads a pref, a window or a binder again.
 */
internal data class RegionSelfTestSnapshot(
    val hostMounted: Boolean = false,
    val hostCount: Int = 0,
    val hostDisplayId: Int = 0,
    val hostWindowFocusable: Boolean = false,
    val canvasWidthPx: Int = 0,
    val canvasHeightPx: Int = 0,
    val guestFocusedDisplayId: Int = 0,
    val globalShortcutsEnabled: Boolean = true,
    val regionScreenshotDisabled: Boolean = false,
    val catalogResolves: Boolean = false,
    val shadowingBindingAction: String? = null,
    val selecting: Boolean = false,
    val captureInFlight: Boolean = false,
    val lastHostKeyCode: Int = 0,
    val lastHostKeyAgeMs: Long = -1L,
    val lastRequestSource: String? = null,
    val lastRequestAgeMs: Long = -1L,
    val evdevPrefEnabled: Boolean = true,
    val keyMappingToAppEnabled: Boolean = false,
    val daemonConnected: Boolean = false,
    val evdevDaemonRequested: Boolean? = null,
    val evdevDaemonWatching: Boolean? = null,
    val daemonHotkey: DaemonHotkeyState = DaemonHotkeyState.EMPTY,
    val captureProbe: RegionSelfTestCaptureProbe? = null,
)

/**
 * What the daemon's own `hotkey:` log lines prove about ring 7. The daemon is the only component
 * that can read `/dev/input/eventN`, so `node=… ok=true` is the one honest answer to "can this ROM
 * deliver the chord at all"; the app can reach those lines through `TX_GET_DAEMON_LOGS`.
 */
internal data class DaemonHotkeyState(
    val watchArmed: Boolean = false,
    val node: String? = null,
    val nodeOpen: Boolean = false,
    val deniedNodes: Int = 0,
    val noKeyboardNode: Boolean = false,
    val source: String? = null,
    /** Last `hotkey: node=… ok=false reason=` simple name (`FileNotFoundException`, `eof`, …). */
    val nodeFailureReason: String? = null,
    /** Last `hotkey: watch=off reason=`; holds the *why* of a disarmed watcher, not just that it is. */
    val watchOffReason: String? = null,
) {
    companion object {
        val EMPTY = DaemonHotkeyState()
    }
}

internal object RegionScreenshotSelfTest {

    fun evaluate(snapshot: RegionSelfTestSnapshot): List<RegionSelfTestRingResult> = listOf(
        hostKeyRing(snapshot),
        dispatchRing(snapshot),
        resolveRing(snapshot),
        prefsRing(snapshot),
        requestRing(snapshot),
        captureRing(snapshot),
        evdevRing(snapshot),
    )

    fun summaryLine(results: List<RegionSelfTestRingResult>): String {
        val failed = results.filterNot { it.ok }
        return if (failed.isEmpty()) {
            "regionshot selftest result=ok rings=${results.size}"
        } else {
            "regionshot selftest result=fail failed=${failed.size}/${results.size} rings=" +
                failed.joinToString(",") { it.ring.wire }
        }
    }

    /**
     * Ring 1: does a `Ctrl+Alt+Q` key event have any chance of reaching an OpalDesk host window?
     *
     * Two independent gates: the host window must be focusable (`FLAG_NOT_FOCUSABLE` cleared), and
     * WindowManager must not be delivering the keyboard to another display. Clearing the flag does
     * not move focus, so "guest display owns the keyboard" is its own reason.
     */
    private fun hostKeyRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val reason = when {
            !snapshot.hostMounted -> "no-host-mounted"
            !snapshot.hostWindowFocusable -> "host-window-not-focusable"
            snapshot.guestFocusedDisplayId > 0 && snapshot.guestFocusedDisplayId != snapshot.hostDisplayId ->
                "guest-display=${snapshot.guestFocusedDisplayId}-owns-keyboard"
            else -> "ok,host-display=${snapshot.hostDisplayId}"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.HOST_KEY, reason.startsWith("ok,"), reason)
    }

    /** Ring 2: is any dispatcher mounted that funnels keys into `handleGlobalShortcut`? */
    private fun dispatchRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val keyAge = if (snapshot.lastHostKeyAgeMs < 0L) "none" else "${snapshot.lastHostKeyAgeMs}ms"
        val ok = snapshot.hostMounted && snapshot.hostCount > 0
        val reason = if (ok) {
            "ok,hosts=${snapshot.hostCount},key-age=$keyAge"
        } else {
            "no-dispatcher-mounted,hosts=${snapshot.hostCount}"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.DISPATCH, ok, reason)
    }

    /** Ring 3: does the catalog still map the chord onto `CaptureRegion`, and nothing shadow it? */
    private fun resolveRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val reason = when {
            !snapshot.globalShortcutsEnabled -> "master-switch-off"
            snapshot.regionScreenshotDisabled -> "item-disabled"
            snapshot.shadowingBindingAction != null ->
                "shadowed-by-input-binding=${snapshot.shadowingBindingAction}"
            !snapshot.catalogResolves -> "catalog-null"
            else -> "ok,chord=ctrl+alt+q"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.RESOLVE, reason.startsWith("ok,"), reason)
    }

    /** Ring 4: the two persisted switches that gate the chord. */
    private fun prefsRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val reason = when {
            !snapshot.globalShortcutsEnabled -> "master-switch-off"
            snapshot.regionScreenshotDisabled -> "item-disabled"
            else -> "ok,global=on,${WorkstationShortcutId.REGION_SCREENSHOT.prefKey}=on"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.PREFS, reason.startsWith("ok,"), reason)
    }

    /** Ring 5: would `RegionScreenshotController.request` be accepted right now? */
    private fun requestRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val lastSource = snapshot.lastRequestSource ?: "none"
        val requestAge = if (snapshot.lastRequestAgeMs < 0L) "none" else "${snapshot.lastRequestAgeMs}ms"
        val reason = when {
            !snapshot.hostMounted -> "no-host-mounted"
            snapshot.canvasWidthPx <= 0 || snapshot.canvasHeightPx <= 0 -> "canvas-not-ready"
            snapshot.selecting -> "already-selecting"
            snapshot.captureInFlight -> "capture-in-flight"
            else -> "ok,canvas=${snapshot.canvasWidthPx}x${snapshot.canvasHeightPx}," +
                "last-request=$lastSource,age=$requestAge"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.REQUEST, reason.startsWith("ok,"), reason)
    }

    /** Ring 6: the dry-run `PixelCopy` of this very host window. */
    private fun captureRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val probe = snapshot.captureProbe
        val reason = when {
            probe == null -> "not-probed"
            !probe.ok -> "freeze-failed=${probe.failure ?: "unknown"}"
            else -> "ok,frame=${probe.width}x${probe.height}"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.CAPTURE, reason.startsWith("ok,"), reason)
    }

    /**
     * Ring 7: the focus-independent daemon side-channel. The verdict needs both halves — the user's
     * switches/daemon reply arm the watcher, and the daemon's own log proves a keyboard node is
     * actually being read (`node=… ok=true`), which is what a SELinux/ROM refusal breaks.
     *
     * The three off-cases are deliberately distinct because the fix differs:
     * - `daemon-not-connected`: no Binder yet, nothing was ever pushed;
     * - `watch-not-requested`: the helper's policy is off (switch, shortcut, or key-mapping-to-app),
     *   so the daemon was never asked and `TX_SET_GLOBAL_HOTKEY_WATCH` cannot be blamed;
     * - `watch-requested-not-armed`: the helper asked for a watch but the daemon is not running one,
     *   with the daemon's own node/permission anchor as the reason.
     */
    private fun evdevRing(snapshot: RegionSelfTestSnapshot): RegionSelfTestRingResult {
        val state = snapshot.daemonHotkey
        val reason = when {
            !snapshot.evdevPrefEnabled -> "switch-off"
            !snapshot.globalShortcutsEnabled -> "master-switch-off"
            snapshot.regionScreenshotDisabled -> "item-disabled"
            !snapshot.daemonConnected -> "daemon-not-connected"
            // The entire keystream belongs to the guest: the helper intentionally does not arm the
            // side-channel, so "daemon-watch-off" would blame the wrong component.
            snapshot.keyMappingToAppEnabled -> "watch-not-requested,reason=key-mapping-to-app"
            snapshot.evdevDaemonRequested == false -> "watch-not-requested,reason=policy-off"
            snapshot.evdevDaemonRequested == null -> "watch-request-unconfirmed,reason=no-connect-push"
            snapshot.evdevDaemonWatching == null -> "watch-request-unconfirmed,reason=no-reply"
            snapshot.evdevDaemonWatching == false ->
                "watch-requested-not-armed,reason=${watchNotArmedReason(state)}"
            state.noKeyboardNode -> "no-keyboard-node,source=${state.source ?: "none"}"
            state.deniedNodes > 0 && !state.nodeOpen -> nodeFailureReason(state)
            !state.watchArmed -> "watch-unconfirmed,reason=daemon-log-quiet"
            !state.nodeOpen -> "node-unknown,source=${state.source ?: "none"}"
            else -> "ok,node=${state.node}"
        }
        return RegionSelfTestRingResult(RegionSelfTestRing.EVDEV, reason.startsWith("ok,"), reason)
    }

    /** Why a daemon that answered `watching=false` is not reading keys, from its own log anchors. */
    private fun watchNotArmedReason(state: DaemonHotkeyState): String = when {
        state.noKeyboardNode -> "no-keyboard-node,source=${state.source ?: "none"}"
        state.deniedNodes > 0 && !state.nodeOpen -> nodeFailureReason(state)
        state.watchOffReason != null -> "watch-off,last=${state.watchOffReason}"
        state.watchArmed -> "daemon-replied-off"
        else -> "daemon-log-quiet"
    }

    /** `node=… ok=false reason=` is a permission refusal or a broken/unplugged node. */
    private fun nodeFailureReason(state: DaemonHotkeyState): String {
        val reason = state.nodeFailureReason
        val denied = state.deniedNodes
        return when {
            reason == null -> "node-open-failed,denied=$denied"
            isPermissionFailure(reason) -> "node-permission-denied,denied=$denied,reason=$reason"
            else -> "node-open-failed,denied=$denied,reason=$reason"
        }
    }

    private fun isPermissionFailure(reason: String): Boolean =
        reason.contains("FileNotFound") || reason.contains("Security") ||
            reason.contains("Permission") || reason.contains("Access")

    /**
     * Parses the daemon's `hotkey:` log anchors (see `GlobalHotkeyWatcher`) into the ring-7 state.
     * Last anchor wins, because the watcher logs only state changes: a later `node=… ok=true` means
     * a node was opened after an earlier denial, and `watch=off` means nobody is reading anything.
     */
    fun parseDaemonHotkeyLog(text: String?): DaemonHotkeyState {
        if (text.isNullOrBlank()) return DaemonHotkeyState.EMPTY
        var armed = false
        var node: String? = null
        var nodeOpen = false
        var denied = 0
        var noKeyboardNode = false
        var source: String? = null
        var nodeFailureReason: String? = null
        var watchOffReason: String? = null
        for (raw in text.split('\n')) {
            val line = raw.trim()
            if (!line.contains("hotkey: ")) continue
            when {
                line.contains("hotkey: watch=on") -> {
                    armed = true
                    watchOffReason = null
                }
                line.contains("hotkey: watch=off") -> {
                    armed = false
                    nodeOpen = false
                    watchOffReason = anchorValue(line, "reason=")
                }
                line.contains("hotkey: node-scan ") -> source = scanSourceValue(line)
                line.contains("hotkey: node=- ") -> {
                    noKeyboardNode = true
                    nodeOpen = false
                }
                line.contains("hotkey: node=") -> {
                    noKeyboardNode = false
                    if (line.contains("ok=true")) {
                        nodeOpen = true
                        nodeFailureReason = null
                        node = anchorValue(line, "node=")
                    } else {
                        nodeOpen = false
                        denied++
                        nodeFailureReason = anchorValue(line, "reason=")
                    }
                }
            }
        }
        return DaemonHotkeyState(
            watchArmed = armed,
            node = node,
            nodeOpen = nodeOpen,
            deniedNodes = denied,
            noKeyboardNode = noKeyboardNode,
            source = source,
            nodeFailureReason = nodeFailureReason,
            watchOffReason = watchOffReason,
        )
    }

    /** Reads one `key=value` anchor from a daemon log line, stopping at the next space. */
    private fun anchorValue(line: String, key: String): String? {
        val at = line.indexOf(key)
        if (at < 0) return null
        val start = at + key.length
        if (start >= line.length) return null
        val end = line.indexOf(' ', start).let { if (it < 0) line.length else it }
        return line.substring(start, end).takeIf { it.isNotBlank() }
    }

    /**
     * `hotkey: node-scan source=<path> nodes=<n> […]`: the source itself may contain a space
     * (`/system/bin/getevent -pl`), so it stops at the counter that always follows it.
     */
    private fun scanSourceValue(line: String): String? {
        val at = line.indexOf("source=")
        if (at < 0) return null
        val rest = line.substring(at + "source=".length)
        val end = listOf(rest.indexOf(" nodes="), rest.indexOf(" unreachable="))
            .filter { it >= 0 }
            .minOrNull() ?: rest.length
        return rest.substring(0, end).trim().takeIf { it.isNotBlank() }
    }
}

/**
 * Android glue: gathers one [RegionSelfTestSnapshot] from the live host, prefs and daemon, runs the
 * dry-run capture probe, then prints the seven lines. Called from the broadcast receiver so the
 * answer arrives with a single `am broadcast` on a device that has no debugger attached.
 */
internal fun runRegionScreenshotSelfTest(
    host: RegionCaptureHost,
    ctx: Context,
    captureWindow: Window?,
    canvasW: Int,
    canvasH: Int,
) {
    val appCtx = ctx.applicationContext
    OpalLogStore.i(
        "RegionShot",
        "regionshot selftest begin host=${host.hostId} canvas=${canvasW}x$canvasH " +
            "source=$ACTION_REGION_SCREENSHOT_SELFTEST",
    )
    val emitted = AtomicBoolean(false)
    fun emit(daemon: DaemonHotkeyState, probe: RegionSelfTestCaptureProbe?) {
        if (!emitted.compareAndSet(false, true)) return
        val snapshot = buildRegionSelfTestSnapshot(
            host = host,
            ctx = appCtx,
            captureWindow = captureWindow,
            canvasW = canvasW,
            canvasH = canvasH,
            daemon = daemon,
            probe = probe,
        )
        val results = RegionScreenshotSelfTest.evaluate(snapshot)
        for (result in results) OpalLogStore.i("RegionShot", result.format())
        OpalLogStore.i("RegionShot", RegionScreenshotSelfTest.summaryLine(results))
    }
    // TX_GET_DAEMON_LOGS is a synchronous Binder call; keep it off the main thread.
    Thread({
        val daemonLog = runCatching { BridgeClient.fetchDaemonLogs(300) }.getOrDefault("")
        val daemon = RegionScreenshotSelfTest.parseDaemonHotkeyLog(daemonLog)
        val canProbe = RegionScreenshotController.isHostOwner(host) &&
            canvasW > 0 && canvasH > 0 &&
            !RegionScreenshotController.isSelecting() &&
            !ScreenCaptureFrame.isCapturing()
        if (!canProbe) {
            // Nothing to freeze (no live host yet, marquee already open, or a grab in flight): report
            // the six rings that can be judged instead of hanging the answer on an impossible probe.
            android.os.Handler(android.os.Looper.getMainLooper()).post { emit(daemon, null) }
            return@Thread
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            host.requestFrame { frame, reason ->
                val probe = if (frame == null || frame.isRecycled) {
                    RegionSelfTestCaptureProbe(0, 0, reason ?: "null-frame")
                } else {
                    RegionSelfTestCaptureProbe(frame.width, frame.height, null).also {
                        runCatching { frame.recycle() }
                    }
                }
                emit(daemon, probe)
            }
        }
    }, "OpalRegionSelfTest").start()
}

/** Fills [RegionSelfTestSnapshot] from the live process. Pure verdicts stay in the object above. */
private fun buildRegionSelfTestSnapshot(
    host: RegionCaptureHost,
    ctx: Context,
    captureWindow: Window?,
    canvasW: Int,
    canvasH: Int,
    daemon: DaemonHotkeyState,
    probe: RegionSelfTestCaptureProbe?,
): RegionSelfTestSnapshot {
    val scene = BridgeClient.sceneFlow.value
    val focused = scene.focusedWindow
    val hostDisplayId = runCatching { captureWindow?.decorView?.display?.displayId }
        .getOrNull() ?: android.view.Display.DEFAULT_DISPLAY
    val flags = runCatching { captureWindow?.attributes?.flags ?: 0 }.getOrDefault(0)
    val globalEnabled = AppPrefs.isGlobalShortcutsEnabled(ctx)
    val disabledIds = AppPrefs.getDisabledShortcutIds(ctx)
    val chordMetaState = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON
    // Mirrors WorkstationKeyDispatcher.handleGlobalShortcut: a custom binding claims the chord first.
    val shadowingBinding = findMatchingKeyBinding(
        rules = BridgeClient.inputBindingsFlow.value,
        keyCode = KeyEvent.KEYCODE_Q,
        androidMetaState = chordMetaState,
    )
    val catalogResolves = WorkstationShortcutCatalog.resolveGlobalShortcutAction(
        keyCode = KeyEvent.KEYCODE_Q,
        metaState = chordMetaState,
        hasFocusedWindow = focused != null,
        focusedIsFullscreen = focused?.isFullscreen == true,
        globalEnabled = globalEnabled,
        disabledIds = disabledIds,
    ) == GlobalShortcutAction.CaptureRegion
    val now = android.os.SystemClock.uptimeMillis()
    val keyAge = WorkstationKeyDispatcher.lastHostKeyAtMs
        .takeIf { it > 0L }?.let { now - it } ?: -1L
    val requestAge = RegionScreenshotController.lastRequestAtMs
        .takeIf { it > 0L }?.let { now - it } ?: -1L
    return RegionSelfTestSnapshot(
        hostMounted = RegionScreenshotController.isHostOwner(host) || RegionScreenshotController.hostCount() > 0,
        hostCount = RegionScreenshotController.hostCount(),
        hostDisplayId = hostDisplayId,
        hostWindowFocusable =
            (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0,
        canvasWidthPx = canvasW,
        canvasHeightPx = canvasH,
        // `scene.focusedWindow` is the guest window the daemon routed the keyboard to; a nested
        // virtual display id means the host itself no longer receives the chord.
        guestFocusedDisplayId = focused?.displayId ?: 0,
        globalShortcutsEnabled = globalEnabled,
        regionScreenshotDisabled = WorkstationShortcutId.REGION_SCREENSHOT.prefKey in disabledIds,
        catalogResolves = catalogResolves,
        shadowingBindingAction = shadowingBinding?.actionId,
        selecting = RegionScreenshotController.isSelecting(),
        captureInFlight = ScreenCaptureFrame.isCapturing(),
        lastHostKeyCode = WorkstationKeyDispatcher.lastHostKeyCode,
        lastHostKeyAgeMs = keyAge,
        lastRequestSource = RegionScreenshotController.lastRequestSource,
        lastRequestAgeMs = requestAge,
        evdevPrefEnabled = AppPrefs.isEvdevGlobalHotkeyEnabled(ctx),
        keyMappingToAppEnabled = AppPrefs.isKeyMappingToAppEnabled(ctx),
        daemonConnected = BridgeClient.statusFlow.value.connected,
        evdevDaemonRequested = BridgeClient.evdevHotkeyRequestedFlow.value,
        evdevDaemonWatching = BridgeClient.evdevHotkeyWatchingFlow.value,
        daemonHotkey = daemon,
        captureProbe = probe,
    )
}
