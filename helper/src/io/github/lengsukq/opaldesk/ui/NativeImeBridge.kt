package io.github.lengsukq.opaldesk.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.KEYMAP_LOG_TAG
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.compositor.applyWindowTilingLayout
import io.github.lengsukq.opaldesk.diagnostics.OpalLogStore
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.input.InputBindingAction
import io.github.lengsukq.opaldesk.input.KeyMappingDecision
import io.github.lengsukq.opaldesk.input.KeyMappingEscapeHatch
import io.github.lengsukq.opaldesk.input.KeyMappingMode
import io.github.lengsukq.opaldesk.input.KeyMappingPolicy
import io.github.lengsukq.opaldesk.input.KeyMappingProbe
import io.github.lengsukq.opaldesk.input.KeyMappingRequest
import io.github.lengsukq.opaldesk.input.LocalInputBindingExecutor
import io.github.lengsukq.opaldesk.input.findMatchingKeyBinding
import io.github.lengsukq.opaldesk.input.HostKeyConsumer
import io.github.lengsukq.opaldesk.input.HostKeyRoutingPolicy
import io.github.lengsukq.opaldesk.input.HostKeyRoutingRequest
import io.github.lengsukq.opaldesk.input.normalizeAndroidMetaState
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Tracks whether an in-process Compose text field (such as App Drawer search or Trackpad IME bar)
 * currently holds focus so physical keyboards & remote keystreams never lose Space/Enter/Arrow keys
 * to accidental Compose button focus traversal, yet still type cleanly into OpalDesk search boxes.
 */
object OpalImeFocusTracker {
    private val _localComposeTextFieldFocusedFlow = MutableStateFlow(false)
    val localComposeTextFieldFocusedFlow: StateFlow<Boolean> = _localComposeTextFieldFocusedFlow.asStateFlow()

    @Volatile
    var localComposeTextFieldFocused: Boolean = false
        private set

    fun setLocalTextFieldFocused(
        focused: Boolean,
        hostDisplayId: Int = android.view.Display.DEFAULT_DISPLAY,
    ) {
        if (focused) {
            WorkstationKeyDispatcher.clearAltFocusableImForLocalTextInput(hostDisplayId)
        }
        if (localComposeTextFieldFocused == focused) return
        localComposeTextFieldFocused = focused
        _localComposeTextFieldFocusedFlow.value = focused
        BridgeClient.setLocalTextFieldFocusedOneway(focused, hostDisplayId)
    }
}

enum class DesktopBackAction {
    DISMISS_OVERLAY,
    HIDE_SOFT_IME,
    FORWARD_TO_WINDOW,
    CONSUME_DESKTOP_NOOP,
}

/**
 * Mutually exclusive AOSP window focus flags for compositor/trackpad host windows:
 * - `(false, false)`: focusable and IME-capable (local Spotlight / widget text fields / host soft IME).
 * - `(true, false)`: non-focusable (`FLAG_NOT_FOCUSABLE`) for secondary `Presentation` windows.
 * - `(false, true)`: focusable yet IMMS-transparent (`FLAG_ALT_FOCUSABLE_IM`), making
 *   `WindowManager.LayoutParams.mayUseInputMethod(flags) == false` so clicks/taps never trigger
 *   Android 16 `input_timeout_no_focus` ANRs, never break custom shortcuts/key bindings, and never
 *   steal or dismiss a native `DISPLAY_IME_POLICY_LOCAL` IME running inside `OpalWin-*`.
 *
 * Invariant: `notFocusable` and `altFocusableIm` MUST NEVER both be `true`, because AOSP
 * `mayUseInputMethod()` inverts `(FLAG_NOT_FOCUSABLE | FLAG_ALT_FOCUSABLE_IM)` back to `true`.
 */
data class CompositorWindowFocusFlags(
    val notFocusable: Boolean,
    val altFocusableIm: Boolean,
) {
    init {
        require(!(notFocusable && altFocusableIm)) {
            "FLAG_NOT_FOCUSABLE and FLAG_ALT_FOCUSABLE_IM must be mutually exclusive"
        }
    }
}

/**
 * Shared physical/remote keyboard dispatcher across [io.github.lengsukq.opaldesk.DesktopActivity],
 * [io.github.lengsukq.opaldesk.ExternalDesktopActivity], and
 * [io.github.lengsukq.opaldesk.external.ExternalMonitorPresentation].
 */
object WorkstationKeyDispatcher {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val textCommitExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "OpalImeTextCommit").apply { isDaemon = true }
    }
    private val shortcutOwners = io.github.lengsukq.opaldesk.input.KeySequenceOwners<Unit>()
    private val windowKeyOwners = io.github.lengsukq.opaldesk.input.KeySequenceOwners<io.github.lengsukq.opaldesk.protocol.CompositorWindow>()
    internal fun clearKeyOwners() {
        shortcutOwners.clear()
        windowKeyOwners.clear()
        winKeySearchPolicy.cancelPending()
        // A host that loses key focus must never leave the Alt+Tab row on screen without its keys.
        io.github.lengsukq.opaldesk.compositor.AltTabSwitcherController.clearHostState()
    }
    private fun keySequence(event: KeyEvent) =
        io.github.lengsukq.opaldesk.input.KeySequenceId(event.deviceId, event.keyCode, event.scanCode)
    private val _spotlightTogglePulseFlow = MutableStateFlow(0L)
    val spotlightTogglePulseFlow: StateFlow<Long> = _spotlightTogglePulseFlow.asStateFlow()

    /**
     * Last key code that actually reached a host dispatcher, and when (uptime ms). The region-shot
     * self-test reports the age so "no key ever reaches the host" (guest display owns the keyboard)
     * is distinguishable from "the key arrives and a later ring is silent".
     */
    @Volatile
    internal var lastHostKeyCode: Int = 0
        private set

    @Volatile
    internal var lastHostKeyAtMs: Long = 0L
        private set
    /** Log source for every `OPALDESK_WINKEY` line (host dispatcher and daemon evdev entry point). */
    const val WIN_KEY_LOG_TAG = "WinKey"

    /** Bare Win (Meta) tap tracking; see [WinKeySearchPolicy] for the gesture table. */
    private val winKeySearchPolicy = WinKeySearchPolicy()

    /** Timestamp of the last accepted Win tap, so the host and the daemon cannot toggle twice. */
    private var lastWinKeyToggleMs = 0L

    @Volatile
    private var activeSpotlightKeyHandler: ((KeyEvent) -> Boolean)? = null

    @Volatile
    private var activeOverlayBackHandler: (() -> Boolean)? = null

    @Volatile
    private var activeOverlayOpenChecker: (() -> Boolean)? = null

    fun setActiveSpotlightKeyHandler(handler: ((KeyEvent) -> Boolean)?) {
        activeSpotlightKeyHandler = handler
    }

    fun clearActiveSpotlightKeyHandler(expected: ((KeyEvent) -> Boolean)?) {
        if (expected == null || activeSpotlightKeyHandler === expected) {
            activeSpotlightKeyHandler = null
        }
    }

    fun setActiveOverlayBackHandlers(
        isOverlayOpen: (() -> Boolean)?,
        dismissOverlay: (() -> Boolean)?,
    ) {
        activeOverlayOpenChecker = isOverlayOpen
        activeOverlayBackHandler = dismissOverlay
    }

    fun clearActiveOverlayBackHandlers(expectedDismiss: (() -> Boolean)?) {
        if (expectedDismiss == null || activeOverlayBackHandler === expectedDismiss) {
            activeOverlayOpenChecker = null
            activeOverlayBackHandler = null
        }
    }

    fun hasActiveLocalOverlay(): Boolean =
        activeSpotlightKeyHandler != null || activeOverlayOpenChecker?.invoke() == true

    fun dismissActiveLocalOverlay(): Boolean {
        if (activeSpotlightKeyHandler?.invoke(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)) == true) {
            return true
        }
        return activeOverlayBackHandler?.invoke() == true
    }

    fun handleActiveSpotlightKeyEvent(event: KeyEvent): Boolean =
        activeSpotlightKeyHandler?.invoke(event) == true

    /**
     * Pure JVM-testable desktop back-button policy:
     * 1) Dismiss any open local overlay/popover (Spotlight, Control Center, App Drawer, etc.),
     * 2) Hide any active soft keyboard,
     * 3) Forward Back to the focused live app window,
     * 4) In pure desktop state, silently consume so external/local desktop never exits accidentally.
     */
    fun resolveDesktopBackAction(
        hasLocalOverlay: Boolean,
        hasSoftImeVisible: Boolean,
        hasFocusedLiveWindow: Boolean,
    ): DesktopBackAction = when {
        hasLocalOverlay -> DesktopBackAction.DISMISS_OVERLAY
        hasSoftImeVisible -> DesktopBackAction.HIDE_SOFT_IME
        hasFocusedLiveWindow -> DesktopBackAction.FORWARD_TO_WINDOW
        else -> DesktopBackAction.CONSUME_DESKTOP_NOOP
    }

    fun handleDesktopBack(
        hostSoftImeVisible: Boolean = false,
        onHideHostSoftIme: (() -> Unit)? = null,
    ): Boolean {
        val focusedLive = BridgeClient.sceneFlow.value.focusedWindow?.takeIf { !it.isMinimized && it.isLive }
        when (resolveDesktopBackAction(
            hasLocalOverlay = hasActiveLocalOverlay(),
            hasSoftImeVisible = hostSoftImeVisible,
            hasFocusedLiveWindow = focusedLive != null,
        )) {
            DesktopBackAction.DISMISS_OVERLAY -> dismissActiveLocalOverlay()
            DesktopBackAction.HIDE_SOFT_IME -> {
                if (hostSoftImeVisible) onHideHostSoftIme?.invoke()
            }
            DesktopBackAction.FORWARD_TO_WINDOW -> focusedLive?.let {
                BridgeClient.sendWindowActionAsync(it.windowId, BridgeProtocol.WinAction.SEND_BACK)
            }
            DesktopBackAction.CONSUME_DESKTOP_NOOP -> Unit
        }
        return true
    }

    fun triggerSpotlightToggle() {
        _spotlightTogglePulseFlow.value = _spotlightTogglePulseFlow.value + 1L
    }

    /**
     * True when the master switch, the per-shortcut toggle and the key map all allow the bare Win
     * tap. In app mode the tap belongs to the app, so no tap may toggle the search. The `Esc`×2
     * desktop override is temporary desktop mode and therefore allows the search again.
     */
    private fun isWinKeySearchEnabled(): Boolean = WorkstationShortcutCatalog.resolveWinKeyTapAction(
        globalEnabled = AppPrefs.globalShortcutsEnabledFlow.value,
        disabledIds = AppPrefs.disabledShortcutIdsFlow.value,
        keyMappingToApp = AppPrefs.keyMappingToAppEnabledFlow.value &&
            !KeyMappingEscapeHatch.isDesktopOverrideActive(android.os.SystemClock.uptimeMillis()),
    ) != null

    /**
     * Single entry point for "a Win tap happened", shared by both clocks that can see the hardware:
     * - `left` / `right`: the host dispatcher saw the physical key (an OpalDesk surface had focus);
     * - `evdev`: only the daemon side-channel could see it (a guest window owned keyboard focus).
     *
     * The overlay is toggled, never opened unconditionally, so a second tap closes the search. Two
     * clocks can report the same tap, hence [WinKeyTapDeduper]; a live region-screenshot marquee owns
     * the keyboard and must not be replaced by the search.
     */
    fun toggleSpotlightFromWinKey(winKey: String) {
        if (io.github.lengsukq.opaldesk.compositor.RegionScreenshotController.isSelecting()) {
            OpalLogStore.i(WIN_KEY_LOG_TAG, "OPALDESK_WINKEY ignored reason=marquee win=$winKey")
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (!WinKeyTapDeduper.shouldToggle(lastWinKeyToggleMs, now)) {
            OpalLogStore.i(WIN_KEY_LOG_TAG, "OPALDESK_WINKEY ignored reason=duplicate win=$winKey")
            return
        }
        lastWinKeyToggleMs = now
        OpalLogStore.i(WIN_KEY_LOG_TAG, "OPALDESK_WINKEY tap win=$winKey")
        triggerSpotlightToggle()
    }

    /**
     * "按键完全映射到应用" gate: the first thing every host dispatcher asks, so the whole keystream —
     * chords, bare keys and IME keys alike — belongs to the focused app before
     * [WorkstationShortcutCatalog], a custom [InputBindingRule] or the Win-tap machine can claim it.
     *
     * Three answers, because "app owns the key" and "the desktop's own text entry owns the key" are
     * different from "today's pipeline":
     * - `true`: consumed here — injected through [forwardToFocusedWindow] (the same channel every
     *   unconsumed key already uses) or swallowed as the second `Esc` of the escape hatch;
     * - `false`: a local desktop surface (App Drawer search box, Spotlight, Control Center) owns the
     *   key, so the desktop pipeline must not resolve a chord for it either;
     * - `null`: today's desktop pipeline, unchanged.
     *
     * It never changes window state or focus, and it runs before any desktop shortcut resolution.
     */
    private fun handleAppMappedKey(event: KeyEvent): Boolean? {
        if (!AppPrefs.keyMappingToAppEnabledFlow.value) return null
        val nowMs = android.os.SystemClock.uptimeMillis()
        // The temporary desktop override expires on its own, so the switch re-arms without a click.
        if (KeyMappingEscapeHatch.consumeExpired(nowMs)) {
            OpalLogStore.i(KEYMAP_LOG_TAG, "OPALDESK_KEYMAP mode=app source=escape-expired")
        }
        // The release that belongs to the Esc consumed by the hatch is always swallowed, even though
        // the override now routes everything else to the desktop.
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP &&
            KeyMappingEscapeHatch.swallowEscapeUp(nowMs)
        ) return true
        // A press that was injected while app mode was on keeps its release and repeats even if a
        // search box or an overlay took the keyboard in the meantime: dropping the release would
        // leave the app with a stuck modifier. Ownership only exists for keys this gate forwarded.
        if (event.action == KeyEvent.ACTION_UP || event.repeatCount > 0) {
            if (forwardToFocusedWindow(event, forwardImeSwitch = true)) return true
        }
        val focusedLive = BridgeClient.sceneFlow.value.focusedWindow
            ?.takeIf { it.isLive && !it.isMinimized }
        val decision = KeyMappingPolicy.decide(
            KeyMappingRequest(
                mode = KeyMappingMode.APP,
                action = event.action,
                keyCode = event.keyCode,
                repeatCount = event.repeatCount,
                forwardable = isForwardableKey(event.keyCode),
                cancelled = (event.flags and KeyEvent.FLAG_CANCELED) != 0,
                desktopOverrideActive = KeyMappingEscapeHatch.isDesktopOverrideActive(nowMs),
                regionMarqueeSelecting =
                    io.github.lengsukq.opaldesk.compositor.RegionScreenshotController.isSelecting(),
                localComposeTextFieldFocused = OpalImeFocusTracker.localComposeTextFieldFocused,
                localOverlayActive = hasActiveLocalOverlay(),
                hasFocusedLiveWindow = focusedLive != null,
            ),
        )
        if (decision != KeyMappingDecision.FORWARD_TO_APP) {
            recordKeyMappingDecision(event, decision, forwardOk = null, nowMs = nowMs)
            return if (decision == KeyMappingDecision.DESKTOP_UI_ONLY) false else null
        }
        // `Esc`×2 is the keyboard-only way back to the desktop (macdesk's `guestKeyGrab` escape).
        // Only an app-owned Esc may arm it, so a search box or an open overlay keeps both presses.
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            KeyMappingEscapeHatch.onEscapeDown(
                nowMs = nowMs,
                doubleTapMs = AppPrefs.keyMappingDoubleTapMsFlow.value,
            ) == KeyMappingEscapeHatch.EscapeOutcome.SWAPPED_TO_DESKTOP
        ) {
            OpalLogStore.i(
                KEYMAP_LOG_TAG,
                "OPALDESK_KEYMAP mode=desktop source=escape-esc2 " +
                    "override=${KeyMappingEscapeHatch.DEFAULT_DESKTOP_OVERRIDE_MS}ms",
            )
            notifyKeyMappingEscape()
            return true
        }
        val forwardOk = forwardToFocusedWindow(event, forwardImeSwitch = true)
        recordKeyMappingDecision(event, decision, forwardOk = forwardOk, nowMs = nowMs)
        // If the focused window disappeared between the check and the injection there is no target
        // left; fall back to today's desktop pipeline instead of executing a chord behind the user.
        return if (forwardOk) true else null
    }

    /** Probe bookkeeping + the one-per-mode-change forward anchor. */
    private fun recordKeyMappingDecision(
        event: KeyEvent,
        decision: KeyMappingDecision,
        forwardOk: Boolean?,
        nowMs: Long,
    ) {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return
        val firstForward = KeyMappingProbe.record(
            keyCode = event.keyCode,
            decision = decision,
            forwardOk = forwardOk,
            nowMs = nowMs,
        )
        // One line per mode change, not per keystroke: typing into an app must not bury the log.
        if (firstForward) {
            OpalLogStore.i(
                KEYMAP_LOG_TAG,
                "OPALDESK_KEYMAP mode=app source=forward key=" + event.keyCode +
                    " meta=" + event.metaState + " win=" +
                    (BridgeClient.sceneFlow.value.focusedWindow?.windowId ?: 0),
            )
        }
    }

    /** The `Esc`×2 escape hint; the only user-visible proof that the keys went back to the desktop. */
    private fun notifyKeyMappingEscape() {
        val appCtx = BridgeClient.appContext ?: return
        mainHandler.post {
            runCatching {
                android.widget.Toast.makeText(
                    appCtx,
                    appCtx.getString(R.string.keymap_escape_toast),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * Called by the switch writer on every explicit mode change: a press that began in the other mode
     * must not finish (or be swallowed) in this one, and the self-test probe starts from a clean slate.
     *
     * Clearing the owners is not enough on its own: the matching `ACTION_UP` of a modifier that was
     * injected in the previous mode then finds no owner here and none in the gate either, so the app
     * keeps a stuck `Alt`/`Ctrl`. The daemon releases the held keys instead — the same anti-sticky-key
     * call `DesktopActivity.onStop` and `onWindowFocusChanged` already make.
     */
    internal fun onKeyMappingModeChanged() {
        shortcutOwners.clear()
        windowKeyOwners.clear()
        winKeySearchPolicy.cancelPending()
        io.github.lengsukq.opaldesk.compositor.AltTabSwitcherController.clearHostState()
        KeyMappingEscapeHatch.reset()
        KeyMappingProbe.reset()
        BridgeClient.releaseLocalInputAsync(keysOnly = true)
    }
    private fun handleAltTabKey(event: KeyEvent): Boolean {
        val enabled = WorkstationShortcutCatalog.isWindowSwitcherEnabled(
            globalEnabled = AppPrefs.globalShortcutsEnabledFlow.value,
            disabledIds = AppPrefs.disabledShortcutIdsFlow.value,
        )
        val scene = BridgeClient.sceneFlow.value
        // A Win switcher chord (`Win+`` ` ``/`Win+Tab`) is offered first: the same call is what the
        // evdev channel reaches when a guest owns the keyboard. One gesture, one switcher.
        if (io.github.lengsukq.opaldesk.compositor.AltTabSwitcherController.handleSwitcherChordKey(
                event = event,
                enabled = enabled,
                scene = scene,
            )
        ) {
            return true
        }
        return io.github.lengsukq.opaldesk.compositor.AltTabSwitcherController.handleHostKey(
            event = event,
            enabled = enabled,
            scene = scene,
            allowOpen = !hasActiveLocalOverlay(),
        )
    }

    /**
     * A switcher chord from the focus-independent channel: the daemon's evdev reader pushed
     * `win_grave` / `win_tab` / `alt_tab` because a guest window owned the keyboard and the host never
     * saw the chord key.
     *
     * Deliberately the same controller entry the host dispatcher uses, with the same switch / scene
     * resolution as [handleAltTabKey], so the row obeys one set of rules whichever clock reported the
     * gesture. The keys that follow belong to the guest, so this entry takes no release: the row
     * commits when the user picks a card, and a tap outside cancels it.
     */
    fun openSwitcherFromHotkey(source: String) {
        val enabled = WorkstationShortcutCatalog.isWindowSwitcherEnabled(
            globalEnabled = AppPrefs.globalShortcutsEnabledFlow.value,
            disabledIds = AppPrefs.disabledShortcutIdsFlow.value,
        )
        if (!io.github.lengsukq.opaldesk.compositor.AltTabSwitcherController.openSwitcherFromHotkey(
                enabled = enabled,
                scene = BridgeClient.sceneFlow.value,
                source = source,
            )
        ) {
            OpalLogStore.i(WIN_KEY_LOG_TAG, "OPALDESK_WINTAB ignored reason=switcher source=$source")
        }
    }

    /**
     * Shared entry point of every workstation host (`DesktopActivity`, `ExternalDesktopActivity`,
     * `ExternalMonitorPresentation`, `OpalDeskImeService`, `RemoteTrackpadActivity`).
     *
     * The order in which the consumers are offered a key is the contract and it is a pure function:
     * see [HostKeyRoutingPolicy.consumersFor]. Highest priority first:
     *
     * ```
     * marquee (a selection owns the keyboard)
     *   > an already-open Alt+Tab row
     *   > the "keys mapped to the app" gate
     *   > custom inputBindings
     *   > the bare-Win tap / the catalogue chords
     * ```
     *
     * The open row outranks the gate, because the row is the only thing that can commit or cancel
     * itself and the gate can take the keys back at any moment (the 30 s `Esc`×2 override expiring,
     * or the switch being flipped) while `Alt` is still held. With no row on screen the gate still
     * owns `Alt+Tab` and a bare `Win`, which is what the switch promises: those keys then belong to
     * the app and no desktop chord can fire behind it.
     *
     * This function only performs the claims; it never decides the order itself.
     */
    fun handleGlobalShortcut(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            lastHostKeyCode = event.keyCode
            lastHostKeyAtMs = android.os.SystemClock.uptimeMillis()
        }
        val sequence = keySequence(event)
        val altTabRowVisible = io.github.lengsukq.opaldesk.compositor.AltTabSwitcherController.isActive
        val freshPress = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        // Only a brand-new press can be re-routed to a new consumer, and only a release/repeat can be
        // a claimed tail, so the (pure) binding lookup and the ownership peek each run for one edge.
        val customRule = if (freshPress) {
            findMatchingKeyBinding(
                rules = BridgeClient.inputBindingsFlow.value,
                keyCode = event.keyCode,
                androidMetaState = event.metaState,
            )
        } else {
            null
        }
        val route = HostKeyRoutingPolicy.consumersFor(
            HostKeyRoutingRequest(
                action = event.action,
                keyCode = event.keyCode,
                repeatCount = event.repeatCount,
                marqueeSelecting =
                    io.github.lengsukq.opaldesk.compositor.RegionScreenshotController.isSelecting(),
                altTabRowVisible = altTabRowVisible,
                appMappingEnabled = AppPrefs.keyMappingToAppEnabledFlow.value,
                claimedKeyTailPending = !freshPress &&
                    (shortcutOwners.owner(sequence) != null || windowKeyOwners.owner(sequence) != null),
                customBindingMatches = customRule != null,
                localUiOwnsInput = freshPress &&
                    (OpalImeFocusTracker.localComposeTextFieldFocused || hasActiveLocalOverlay()),
            ),
        )
        for (consumer in route) {
            when (consumer) {
                // A live region-screenshot marquee owns the whole keyboard: Esc / Back cancel it and
                // every other key is swallowed here, so a half-finished selection never types into
                // the guest.
                HostKeyConsumer.MARQUEE ->
                    if (io.github.lengsukq.opaldesk.compositor.RegionScreenshotController.handleHostKey(event)) {
                        return true
                    }
                // Windows-style Alt+Tab: while the row is visible it owns every key, so nothing leaks
                // through to the app or to the bare-Win tap. It is offered the key before the gate.
                HostKeyConsumer.ALT_TAB_ROW -> if (handleAltTabKey(event)) return true
                // "按键完全映射到应用": decided before any custom binding and the catalogue, so in app
                // mode no desktop chord can claim a key that belongs to the app.
                HostKeyConsumer.APP_GATE -> when (handleAppMappedKey(event)) {
                    true -> return true
                    false -> return false
                    null -> Unit
                }
                HostKeyConsumer.HOST_GESTURE_FEED -> feedHostGestureObservers(event, altTabRowVisible)
                // The release / auto-repeat of a claimed press keeps its owner: dropping it leaves the
                // guest with a stuck modifier, and the marquee must not swallow it either.
                HostKeyConsumer.KEY_TAIL -> if (forwardClaimedKeyTail(event, sequence)) return true
                HostKeyConsumer.FRESH_PRESS_RESET -> {
                    shortcutOwners.finish(sequence)
                    windowKeyOwners.finish(sequence)
                }
                HostKeyConsumer.CUSTOM_BINDING ->
                    if (executeCustomKeyBinding(event, sequence, customRule)) return true
                // The desktop's own text field / overlay keeps `Esc`; the catalogue must not resolve a
                // chord behind it.
                HostKeyConsumer.ESC_LOCAL_UI -> return false
                HostKeyConsumer.ALT_TAB_OPEN -> if (handleAltTabKey(event)) return true
                HostKeyConsumer.CATALOG_CHORD -> if (handleCatalogChord(event, sequence)) return true
                HostKeyConsumer.UNCLAIMED -> return false
            }
        }
        return false
    }

    /**
     * Feeds the two consumers that observe every key without ever claiming it: the bare-Win tap
     * machine (its outcome only exists on the release, so it must run before the release is
     * short-circuited) and the closed-state Alt latch, which keeps the `AltTabPolicy` "Alt is down"
     * flag honest without swallowing a lone modifier.
     */
    private fun feedHostGestureObservers(event: KeyEvent, altTabRowVisible: Boolean) {
        winKeySearchPolicy.onKey(
            keyCode = event.keyCode,
            action = event.action,
            repeatCount = event.repeatCount,
            otherModifiersHeld = WinKeySearchPolicy.hasOtherModifierPressed(event.metaState),
            nowMs = android.os.SystemClock.uptimeMillis(),
            enabled = isWinKeySearchEnabled(),
        )?.let { outcome ->
            when (outcome) {
                is WinKeyTapOutcome.Toggle -> toggleSpotlightFromWinKey(outcome.winKey.anchor)
                is WinKeyTapOutcome.Ignored -> OpalLogStore.i(
                    WIN_KEY_LOG_TAG,
                    "OPALDESK_WINKEY ignored reason=${outcome.reason.anchor} win=${outcome.winKey.anchor}",
                )
            }
        }
        if (!altTabRowVisible && event.action == KeyEvent.ACTION_UP &&
            io.github.lengsukq.opaldesk.compositor.AltTabPolicy.isAltKey(event.keyCode)
        ) {
            handleAltTabKey(event)
        }
    }

    /**
     * Delivers the tail (release or auto-repeat) of a key whose press was already claimed. A held
     * shortcut must not execute a second time, and a release that never lands leaves Alt/Ctrl stuck.
     */
    private fun forwardClaimedKeyTail(event: KeyEvent, sequence: io.github.lengsukq.opaldesk.input.KeySequenceId): Boolean =
        if (event.action == KeyEvent.ACTION_UP) {
            shortcutOwners.finish(sequence) != null || forwardOwnedWindowKey(event)
        } else {
            shortcutOwners.owner(sequence) != null || forwardOwnedWindowKey(event)
        }

    /** A user-defined rule wins over the desktop: it also cancels a pending bare-Win tap. */
    private fun executeCustomKeyBinding(
        event: KeyEvent,
        sequence: io.github.lengsukq.opaldesk.input.KeySequenceId,
        rule: InputBindingRule?,
    ): Boolean {
        if (rule == null) return false
        val executed = LocalInputBindingExecutor.execute(
            actionId = rule.actionId,
            targetWindow = BridgeClient.sceneFlow.value.focusedWindow,
            triggerType = InputBindingRule.TRIGGER_KEY,
            code = event.keyCode,
            metaMask = normalizeAndroidMetaState(event.metaState),
        )
        if (!executed) return false
        // The user's explicit binding wins over the Win tap.
        winKeySearchPolicy.cancelPending()
        shortcutOwners.remember(sequence, Unit)
        return true
    }

    /** The catalogue chord, resolved only after every owner above declined the key. */
    private fun handleCatalogChord(
        event: KeyEvent,
        sequence: io.github.lengsukq.opaldesk.input.KeySequenceId,
    ): Boolean {
        val scene = BridgeClient.sceneFlow.value
        val focused = scene.focusedWindow
        val action = WorkstationShortcutCatalog.resolveGlobalShortcutAction(
            keyCode = event.keyCode,
            metaState = event.metaState,
            hasFocusedWindow = focused != null,
            focusedIsFullscreen = focused?.isFullscreen == true,
            globalEnabled = AppPrefs.globalShortcutsEnabledFlow.value,
            disabledIds = AppPrefs.disabledShortcutIdsFlow.value,
        ) ?: return false

        when (action) {
            GlobalShortcutAction.OpenSpotlight -> {
                triggerSpotlightToggle()
            }
            GlobalShortcutAction.SwitchNextWindow -> {
                if (io.github.lengsukq.opaldesk.compositor.WorkspaceStageInputRouter.handle(InputBindingAction.SWITCH_WINDOW, focused?.windowId)) {
                    shortcutOwners.remember(sequence, Unit)
                    return true
                }
                val candidates = scene.windows.filter { !it.isMinimized }
                if (candidates.size >= 2) {
                    val idx = candidates.indexOfFirst { it.focused }
                    val next = candidates[(idx + 1) % candidates.size]
                    BridgeClient.sendWindowActionAsync(next.windowId, BridgeProtocol.WinAction.FOCUS)
                }
            }
            is GlobalShortcutAction.ApplyTiling -> {
                if (io.github.lengsukq.opaldesk.compositor.WorkspaceStageInputRouter.tile(action.layout)) {
                    shortcutOwners.remember(sequence, Unit)
                    return true
                }
                val st = BridgeClient.statusFlow.value
                applyWindowTilingLayout(
                    layout = action.layout,
                    scene = scene,
                    canvasW = st.canvasWidth,
                    canvasH = st.canvasHeight,
                    density = (st.canvasDpi / 160f).coerceIn(0.8f, 3.5f),
                )
            }
            GlobalShortcutAction.CloseFocusedWindow -> {
                if (focused != null) {
                    BridgeClient.sendWindowActionAsync(focused.windowId, BridgeProtocol.WinAction.CLOSE)
                }
            }
            GlobalShortcutAction.ToggleFullscreen,
            GlobalShortcutAction.ExitFullscreen,
            -> {
                if (focused != null) {
                    BridgeClient.sendWindowActionAsync(focused.windowId, BridgeProtocol.WinAction.TOGGLE_FULLSCREEN)
                }
            }
            GlobalShortcutAction.CaptureRegion -> {
                // Freezes this host window and opens the marquee on the topmost workspace layer.
                io.github.lengsukq.opaldesk.compositor.RegionScreenshotController.request(
                    context = null,
                    source = "hotkey_ctrl_alt_q",
                )
            }
        }
        shortcutOwners.remember(sequence, Unit)
        return true
    }

    /**
     * Pure JVM-testable matcher identifying real physical keyboard devices (Bluetooth / USB / OTG)
     * while rejecting virtual keyboards, soft-keyboard synthetic events (`deviceId <= 0`), and
     * OpalDesk's own kernel UHID keyboards.
     */
    fun isPhysicalKeyboardDevice(
        deviceId: Int,
        name: String?,
        isVirtual: Boolean,
        isExternal: Boolean,
        keyboardType: Int,
    ): Boolean {
        if (deviceId <= 0 || isVirtual) return false
        if (name != null && name.startsWith("OpalDesk Virtual")) return false
        return isExternal || keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    fun isPhysicalKeyboardEvent(event: KeyEvent): Boolean {
        val devId = event.deviceId
        if (devId <= 0) return false
        val dev = event.device ?: return true
        return isPhysicalKeyboardDevice(
            deviceId = devId,
            name = dev.name,
            isVirtual = dev.isVirtual,
            isExternal = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) dev.isExternal else false,
            keyboardType = dev.keyboardType,
        )
    }

    /**
     * Pure JVM-testable policy deciding whether an IME switch shortcut (`Shift+Space`, `Ctrl+Space`,
     * `KEYCODE_LANGUAGE_SWITCH`, etc.) should be forwarded directly to the focused window's local IME
     * (physical keyboard mode with `DISPLAY_IME_POLICY_LOCAL`) rather than hijacking focus onto the
     * host Activity's soft-keyboard `NativeImeBridgeHost`.
     */
    fun shouldForwardImeSwitchToWindow(
        localComposeTextFieldFocused: Boolean,
        hostSoftImeVisible: Boolean,
        isPhysicalKeyEvent: Boolean,
    ): Boolean = !localComposeTextFieldFocused && !hostSoftImeVisible && isPhysicalKeyEvent

    private val activeAltFocusableWindows = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<android.view.Window, Unit>(),
    )

    /**
     * Unified focus & IMMS-isolation policy across ALL compositor host windows
     * (`ExternalMonitorPresentation`, `DesktopActivity`, `ExternalDesktopActivity`, and Display 0
     * trackpad hosts).
     *
     * Foreground Activity windows (`isForegroundActivityWindow = true`) NEVER set
     * `FLAG_NOT_FOCUSABLE` (preventing Android 14–16 `input_timeout_no_focus` ANRs) and instead
     * use `FLAG_ALT_FOCUSABLE_IM` whenever a managed `OpalWin-*` window holds a local native IME,
     * keeping the host window invisible to IMMS while preserving key/shortcut dispatch.
     */
    fun resolveCompositorWindowFocusFlags(
        focusedWindowDisplayId: Int,
        windowLocalImeActive: Boolean,
        localOverlayNeedsFocus: Boolean,
        localTextFieldFocused: Boolean,
        hostSoftImeVisible: Boolean,
        hasEnabledKeyBindings: Boolean = false,
        isForegroundActivityWindow: Boolean = false,
        comboKeyboardBoundToOuter: Boolean = false,
    ): CompositorWindowFocusFlags {
        if (focusedWindowDisplayId <= 0 ||
            !windowLocalImeActive ||
            localOverlayNeedsFocus ||
            localTextFieldFocused ||
            hostSoftImeVisible
        ) {
            return CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = false)
        }
        if (!isForegroundActivityWindow && !comboKeyboardBoundToOuter && !hasEnabledKeyBindings) {
            return CompositorWindowFocusFlags(notFocusable = true, altFocusableIm = false)
        }
        return CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = true)
    }

    /**
     * Atomically applies [CompositorWindowFocusFlags] to [window] in a single `setFlags` mask
     * update so `FLAG_NOT_FOCUSABLE` and `FLAG_ALT_FOCUSABLE_IM` are never transiently set together.
     */
    fun applyCompositorWindowFocusFlags(
        window: android.view.Window?,
        flags: CompositorWindowFocusFlags,
    ) {
        val win = window ?: return
        val mask = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val desired = when {
            flags.notFocusable -> android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            flags.altFocusableIm -> android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            else -> 0
        }
        if (flags.altFocusableIm) {
            activeAltFocusableWindows[win] = Unit
        } else {
            activeAltFocusableWindows.remove(win)
        }
        val cur = win.attributes?.flags ?: 0
        if ((cur and mask) != desired) {
            win.setFlags(desired, mask)
        }
    }

    /**
     * Synchronously clears `FLAG_ALT_FOCUSABLE_IM` on host windows matching [hostDisplayId]
     * when a local Compose text field gains focus, eliminating any 1-frame race before IMM opens.
     */
    fun clearAltFocusableImForLocalTextInput(hostDisplayId: Int) {
        val snapshot = synchronized(activeAltFocusableWindows) {
            if (activeAltFocusableWindows.isEmpty()) return
            activeAltFocusableWindows.keys.toList()
        }
        val mask = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        for (win in snapshot) {
            val winDispId = runCatching { win.decorView.display?.displayId }.getOrNull()
            if (winDispId == null || hostDisplayId < 0 || winDispId == hostDisplayId) {
                activeAltFocusableWindows.remove(win)
                val cur = runCatching { win.attributes?.flags ?: 0 }.getOrDefault(0)
                if ((cur and mask) != 0) {
                    runCatching { win.setFlags(0, mask) }
                }
            }
        }
    }

    /** Convenience predicate preserved for callers/tests inspecting `FLAG_NOT_FOCUSABLE` specifically. */
    fun shouldSetCompositorWindowNotFocusable(
        focusedWindowDisplayId: Int,
        bridgeImeActive: Boolean,
        localOverlayNeedsFocus: Boolean,
        localTextFieldFocused: Boolean,
        hostSoftImeVisible: Boolean,
        hasEnabledKeyBindings: Boolean = false,
        isForegroundActivityWindow: Boolean = false,
        comboKeyboardBoundToOuter: Boolean = false,
    ): Boolean = resolveCompositorWindowFocusFlags(
        focusedWindowDisplayId = focusedWindowDisplayId,
        windowLocalImeActive = bridgeImeActive,
        localOverlayNeedsFocus = localOverlayNeedsFocus,
        localTextFieldFocused = localTextFieldFocused,
        hostSoftImeVisible = hostSoftImeVisible,
        hasEnabledKeyBindings = hasEnabledKeyBindings,
        isForegroundActivityWindow = isForegroundActivityWindow,
        comboKeyboardBoundToOuter = comboKeyboardBoundToOuter,
    ).notFocusable

    /**
     * Pure JVM-testable matcher for physical/Bluetooth keyboard IME language-switch keys and chords
     * (e.g. Ctrl+Space, Shift+Space, Meta+Space, Globe/Language-Switch, CJK toggle keys).
     */
    fun isImeSwitchShortcut(keyCode: Int, metaState: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_LANGUAGE_SWITCH,
            KeyEvent.KEYCODE_SWITCH_CHARSET,
            KeyEvent.KEYCODE_ZENKAKU_HANKAKU,
            KeyEvent.KEYCODE_EISU,
            KeyEvent.KEYCODE_KANA,
            KeyEvent.KEYCODE_HENKAN,
            KeyEvent.KEYCODE_MUHENKAN,
            KeyEvent.KEYCODE_KATAKANA_HIRAGANA -> return true
        }
        if (keyCode == KeyEvent.KEYCODE_SPACE) {
            val hasSwitchMod = (metaState and (KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_META_ON)) != 0
            val hasAlt = (metaState and KeyEvent.META_ALT_ON) != 0
            if (hasSwitchMod && !hasAlt) return true
        }
        return false
    }

    fun isForwardableKey(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE,
        KeyEvent.KEYCODE_POWER,
        KeyEvent.KEYCODE_SLEEP,
        KeyEvent.KEYCODE_WAKEUP,
        KeyEvent.KEYCODE_HOME,
        KeyEvent.KEYCODE_APP_SWITCH -> false
        else -> true
    }

    private val sideBackDeduplicator = io.github.lengsukq.opaldesk.protocol.CompositorGeometry.SideBackKeyDeduplicator()

    fun tryClaimMouseSideBack(uptimeMs: Long = android.os.SystemClock.uptimeMillis()): Boolean =
        sideBackDeduplicator.tryClaimSideButtonBack(uptimeMs)

    fun consumeDuplicateMouseBackKey(
        event: KeyEvent,
        uptimeMs: Long = android.os.SystemClock.uptimeMillis(),
    ): Boolean = sideBackDeduplicator.shouldSuppressDuplicateBackKey(event.keyCode, event.action, uptimeMs)

    fun recordBackKeyForwarded(uptimeMs: Long = android.os.SystemClock.uptimeMillis()) {
        sideBackDeduplicator.recordBackKeyForwarded(uptimeMs)
    }

    /**
     * Pure JVM-testable guard deciding whether a host KeyEvent may be forwarded to a background
     * VirtualDisplay window. While any local Compose text field (App Drawer / Spotlight / Widget
     * search / Notes) holds focus, BOTH ACTION_DOWN and ACTION_UP MUST stay on the host display:
     * Compose BasicTextField consumes ACTION_DOWN only, so letting ACTION_UP fall through would
     * inject into the background app and trigger daemon focusDisplay/focusTopTask theft (<1s).
     */
    fun shouldForwardKeyEventToFocusedWindow(
        action: Int,
        flags: Int,
        keyCode: Int,
        metaState: Int,
        forwardImeSwitch: Boolean,
        localComposeTextFieldFocused: Boolean,
    ): Boolean {
        if (localComposeTextFieldFocused) return false
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        if ((flags and KeyEvent.FLAG_CANCELED) != 0) return false
        if (!isForwardableKey(keyCode)) return false
        if (!forwardImeSwitch && isImeSwitchShortcut(keyCode, metaState)) return false
        return true
    }

    fun forwardToFocusedWindow(event: KeyEvent, forwardImeSwitch: Boolean = false): Boolean {
        if (event.action == KeyEvent.ACTION_UP || event.repeatCount > 0) {
            return forwardOwnedWindowKey(event)
        }
        if (!shouldForwardKeyEventToFocusedWindow(
                action = event.action,
                flags = event.flags,
                keyCode = event.keyCode,
                metaState = event.metaState,
                forwardImeSwitch = forwardImeSwitch,
                localComposeTextFieldFocused = OpalImeFocusTracker.localComposeTextFieldFocused,
            )
        ) return false
        val focused = BridgeClient.sceneFlow.value.focusedWindow ?: return false
        if (!focused.isLive || focused.isMinimized) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_DOWN) {
            sideBackDeduplicator.recordBackKeyForwarded(android.os.SystemClock.uptimeMillis())
        }
        windowKeyOwners.remember(keySequence(event), focused)
        injectOwnedWindowKey(focused, event)
        return true
    }

    private fun forwardOwnedWindowKey(event: KeyEvent): Boolean {
        val sequence = keySequence(event)
        val owner = if (event.action == KeyEvent.ACTION_UP) windowKeyOwners.finish(sequence)
            else windowKeyOwners.owner(sequence)
        owner ?: return false
        val current = BridgeClient.sceneFlow.value.windows.firstOrNull {
            it.windowId == owner.windowId && it.displayId == owner.displayId &&
                it.taskId == owner.taskId && it.displayUniqueId == owner.displayUniqueId && it.isLive
        }
        // Never send the tail of an old sequence to a reused display or another task.
        if (current != null && BridgeClient.statusFlow.value.connected) {
            injectOwnedWindowKey(owner, event)
        }
        return true
    }

    private fun injectOwnedWindowKey(window: io.github.lengsukq.opaldesk.protocol.CompositorWindow, event: KeyEvent) {
        val effDeviceId = if (isPhysicalKeyboardEvent(event)) {
            event.deviceId
        } else {
            KeyCharacterMap.VIRTUAL_KEYBOARD
        }
        BridgeClient.injectGuardedWindowKeyAsync(
            window = window,
            action = event.action,
            keyCode = event.keyCode,
            metaState = event.metaState,
            deviceId = effDeviceId,
            scanCode = event.scanCode,
            repeatCount = event.repeatCount,
        )
    }

    fun commitTextToFocusedWindow(ctx: Context, text: String) {
        if (text.isEmpty()) return
        val appCtx = ctx.applicationContext
        val focused = BridgeClient.sceneFlow.value.focusedWindow?.takeIf { it.isLive } ?: return
        fun stillFocused(): Boolean = BridgeClient.sceneFlow.value.focusedWindow?.let {
            it.isLive && it.windowId == focused.windowId && it.displayId == focused.displayId &&
                it.taskId == focused.taskId && it.displayUniqueId == focused.displayUniqueId
        } == true && BridgeClient.statusFlow.value.connected
        // Serialize clipboard + Ctrl+V commits on a dedicated single thread so rapid consecutive
        // Chinese IME phrases in apps like WeChat never overwrite each other before pasting lands.
        textCommitExec.execute {
            if (!stillFocused()) return@execute
            // Fast path: when OpalDesk's built-in channel IME holds a live InputConnection to a
            // managed app window (never looping back into OpalDesk itself), commit directly with
            // zero clipboard mutation and zero Ctrl+V delay.
            val committedDirectly = io.github.lengsukq.opaldesk.ime.OpalDeskImeChannel.commitTextSync(
                text = text,
                rejectSelfPackage = true,
                selfPackageName = appCtx.packageName,
                expectedDisplayId = focused.displayId,
                expectedPackageName = focused.pkg,
            )
            if (committedDirectly) return@execute
            val clipLatch = CountDownLatch(1)
            val clipboardReady = java.util.concurrent.atomic.AtomicBoolean(false)
            mainHandler.post {
                try {
                    if (!stillFocused()) return@post
                    val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("OpalDesk", text))
                        clipboardReady.set(true)
                    }
                } catch (_: Throwable) {
                } finally {
                    clipLatch.countDown()
                }
            }
            try {
                if (!clipLatch.await(150L, TimeUnit.MILLISECONDS) || !clipboardReady.get()) return@execute
                Thread.sleep(32L)
                if (!stillFocused()) return@execute
                val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                BridgeClient.injectGuardedWindowKeyAsync(focused, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, ctrl, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0)
                BridgeClient.injectGuardedWindowKeyAsync(focused, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_V, ctrl, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0)
                Thread.sleep(45L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}

/**
 * Imperative controller for summoning / hiding the host device's native system IME (Xiaomi / Sogou /
 * Gboard / Baidu / handwriting / voice) directly onto a SurfaceView cast stream or VirtualDisplay canvas.
 */
class NativeImeHostController {
    internal var bridgeView: NativeImeBridgeView? = null
    private val _pendingShowFlow = MutableStateFlow(false)
    val pendingShowFlow: StateFlow<Boolean> = _pendingShowFlow.asStateFlow()

    val isHardwareImeFocused: Boolean
        get() = bridgeView?.isHardwareImeFocused == true

    internal fun setPendingShow(pending: Boolean) {
        if (_pendingShowFlow.value != pending) {
            _pendingShowFlow.value = pending
        }
    }

    fun showKeyboard(inputType: Int = 0) {
        bridgeView?.showIme(inputType)
    }

    fun focusForHardwareIme(inputType: Int = 0) {
        setPendingShow(false)
        bridgeView?.focusForHardwareIme(inputType)
    }

    fun hideSoftKeyboardOnly() {
        setPendingShow(false)
        bridgeView?.hideSoftKeyboardOnly()
    }

    fun hideKeyboard() {
        setPendingShow(false)
        bridgeView?.hideIme()
    }

    fun toggleKeyboard(currentlyVisible: Boolean) {
        if (currentlyVisible) hideKeyboard() else showKeyboard()
    }
}

@Composable
fun rememberNativeImeHostController(): NativeImeHostController = remember { NativeImeHostController() }

/**
 * Invisible 1dp native [InputConnection] host that summons the device's built-in IME and routes
 * ASCII keys, Chinese/Unicode phrases, backspace, and Enter/Search actions seamlessly.
 */
@Composable
fun NativeImeBridgeHost(
    controller: NativeImeHostController,
    onSendKey: (action: Int, keyCode: Int, metaState: Int) -> Unit,
    onCommitText: (String) -> Unit,
    onComposingChanged: (String) -> Unit = {},
    onImeVisibilityChanged: (Boolean) -> Unit = {},
    hostWindow: android.view.Window? = null,
    notifyLocalBridgeFocus: Boolean = true,
    preferDirectCommitForAscii: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val curSendKey by rememberUpdatedState(onSendKey)
    val curCommitText by rememberUpdatedState(onCommitText)
    val curComposing by rememberUpdatedState(onComposingChanged)
    val curVisibility by rememberUpdatedState(onImeVisibilityChanged)
    val curHostWindow by rememberUpdatedState(hostWindow)

    DisposableEffect(controller) {
        onDispose {
            controller.hideKeyboard()
            controller.bridgeView = null
        }
    }

    AndroidView(
        modifier = modifier.size(1.dp),
        factory = { ctx ->
            NativeImeBridgeView(
                ctx = ctx,
                hostWindowProvider = { curHostWindow },
                onSendKey = { a, k, m -> curSendKey(a, k, m) },
                onCommitText = { txt -> curCommitText(txt) },
                onComposingChanged = { comp -> curComposing(comp) },
                onImeVisibilityChanged = { vis -> curVisibility(vis) },
                onPendingShowChanged = { pending -> controller.setPendingShow(pending) },
                notifyLocalBridgeFocus = notifyLocalBridgeFocus,
                preferDirectCommitForAscii = preferDirectCommitForAscii,
            ).also { v ->
                controller.bridgeView = v
            }
        },
        update = { v ->
            v.notifyLocalBridgeFocus = notifyLocalBridgeFocus
            v.preferDirectCommitForAscii = preferDirectCommitForAscii
            controller.bridgeView = v
        },
    )
}

@SuppressLint("ViewConstructor")
internal class NativeImeBridgeView(
    ctx: Context,
    private val hostWindowProvider: () -> android.view.Window?,
    private val onSendKey: (Int, Int, Int) -> Unit,
    private val onCommitText: (String) -> Unit,
    private val onComposingChanged: (String) -> Unit,
    private val onImeVisibilityChanged: (Boolean) -> Unit,
    private val onPendingShowChanged: (Boolean) -> Unit = {},
    @Volatile var notifyLocalBridgeFocus: Boolean = true,
    @Volatile var preferDirectCommitForAscii: Boolean = false,
) : View(ctx) {

    companion object {
        private const val DEFAULT_INPUT_TYPE =
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE

        /**
         * Pure JVM-testable routing decision for committed IME segments:
         * - Remote cast viewers set [preferDirectCommitForAscii] = true so committed ASCII words/phrases
         *   flow as one atomic `TEXT_MODE_COMMIT_PASTE` frame instead of per-character `KEY_DOWN/UP` bursts.
         * - Local compositor hosts keep per-character key synthesis for short printable ASCII (<=64 chars)
         *   and use direct commit for Unicode / long segments.
         */
        internal fun shouldCommitSegmentDirectly(
            segment: String,
            preferDirectCommitForAscii: Boolean,
        ): Boolean {
            if (segment.isEmpty()) return false
            if (preferDirectCommitForAscii) return true
            return segment.length > 64 || !segment.all { it.code in 0x20..0x7E }
        }
    }

    private val keyCharMap: KeyCharacterMap? by lazy {
        try {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        } catch (_: Throwable) {
            null
        }
    }
    private var lastImeVisible = false
    private var pendingShowAfterFocus = false
    private var keepHardwareImeFocus = false
    private var claimedLocalImeFocus = false
    private var showAttemptGen = 0L
    private var activeInputType = DEFAULT_INPUT_TYPE

    val isHardwareImeFocused: Boolean
        get() = keepHardwareImeFocus && hasFocus()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (visible != lastImeVisible) {
                lastImeVisible = visible
                if (visible) {
                    pendingShowAfterFocus = false
                    onPendingShowChanged(false)
                }
                onImeVisibilityChanged(visible)
                if (!visible) {
                    onComposingChanged("")
                    if (!pendingShowAfterFocus && !keepHardwareImeFocus) {
                        onPendingShowChanged(false)
                        clearFocus()
                        if (claimedLocalImeFocus) {
                            claimedLocalImeFocus = false
                            if (notifyLocalBridgeFocus) {
                                BridgeClient.setLocalTextFieldFocusedOneway(false, resolveHostDisplayId())
                            }
                        }
                    }
                }
            }
            insets
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && pendingShowAfterFocus && isAttachedToWindow) {
            pendingShowAfterFocus = false
            triggerShowNow()
        }
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = activeInputType
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_SEND
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                onComposingChanged("")
                val str = text?.toString().orEmpty()
                if (str.isNotEmpty()) {
                    dispatchCommittedString(str)
                }
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                onComposingChanged(text?.toString().orEmpty())
                return true
            }

            override fun finishComposingText(): Boolean {
                onComposingChanged("")
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceIn(0, 16)) {
                    sendTap(KeyEvent.KEYCODE_DEL)
                }
                repeat(afterLength.coerceIn(0, 16)) {
                    sendTap(KeyEvent.KEYCODE_FORWARD_DEL)
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                    onSendKey(event.action, event.keyCode, event.metaState)
                    return true
                }
                return super.sendKeyEvent(event)
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                onComposingChanged("")
                sendTap(KeyEvent.KEYCODE_ENTER)
                return true
            }
        }
    }

    @Suppress("DEPRECATION")
    fun showIme(inputType: Int = 0) {
        activeInputType = if (inputType != 0) inputType else DEFAULT_INPUT_TYPE
        val gen = ++showAttemptGen
        pendingShowAfterFocus = true
        onPendingShowChanged(true)
        WorkstationKeyDispatcher.applyCompositorWindowFocusFlags(
            window = resolveOwnDisplayWindow(),
            flags = CompositorWindowFocusFlags(notFocusable = false, altFocusableIm = false),
        )
        requestFocus()
        if (notifyLocalBridgeFocus) {
            // Focus THIS view's hosting display in system_server (via synchronous Binder ack) BEFORE
            // calling showSoftInput() so Android 14-17 IMMS never rejects or misroutes the IME onto a
            // previously focused OpalWin-* VirtualDisplay or Display 0.
            val hostDispId = resolveHostDisplayId()
            claimedLocalImeFocus = true
            BridgeClient.setLocalTextFieldFocusedAndAwaitAck(true, hostDispId) {
                if (!isAttachedToWindow || showAttemptGen != gen) return@setLocalTextFieldFocusedAndAwaitAck
                if (!lastImeVisible) {
                    triggerShowNow()
                }
            }
        } else {
            claimedLocalImeFocus = false
            post {
                if (!isAttachedToWindow || showAttemptGen != gen) return@post
                if (!lastImeVisible) {
                    triggerShowNow()
                }
            }
        }
        postDelayed({
            if (!isAttachedToWindow || showAttemptGen != gen) return@postDelayed
            if (!lastImeVisible) {
                triggerShowNow()
            }
        }, 140L)
        postDelayed({
            if (!isAttachedToWindow || showAttemptGen != gen) return@postDelayed
            pendingShowAfterFocus = false
            onPendingShowChanged(false)
            if (!lastImeVisible) {
                // Soft IME stayed hidden (e.g. a physical keyboard suppresses soft input): release
                // focus and daemon localImeActive lock so window keyboard input never gets stranded.
                clearFocus()
                if (claimedLocalImeFocus) {
                    claimedLocalImeFocus = false
                    if (notifyLocalBridgeFocus && !OpalImeFocusTracker.localComposeTextFieldFocused) {
                        BridgeClient.setLocalTextFieldFocusedOneway(false, resolveHostDisplayId())
                    }
                }
            }
        }, 650L)
    }

    @Suppress("DEPRECATION")
    private fun triggerShowNow() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(this)
        resolveOwnDisplayWindow()?.let { win ->
            WindowCompat.getInsetsController(win, this).show(WindowInsetsCompat.Type.ime())
        }
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun focusForHardwareIme(inputType: Int = 0) {
        showAttemptGen++
        pendingShowAfterFocus = false
        onPendingShowChanged(false)
        activeInputType = if (inputType != 0) inputType else DEFAULT_INPUT_TYPE
        keepHardwareImeFocus = true
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.restartInput(this)
        if (lastImeVisible) {
            hideSoftKeyboardOnly()
        }
    }

    fun hideSoftKeyboardOnly() {
        showAttemptGen++
        pendingShowAfterFocus = false
        onPendingShowChanged(false)
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        resolveOwnDisplayWindow()?.let { win ->
            WindowCompat.getInsetsController(win, this).hide(WindowInsetsCompat.Type.ime())
        }
    }

    fun hideIme() {
        showAttemptGen++
        pendingShowAfterFocus = false
        keepHardwareImeFocus = false
        onPendingShowChanged(false)
        onComposingChanged("")
        val shouldNotifyDaemon = claimedLocalImeFocus && notifyLocalBridgeFocus
        claimedLocalImeFocus = false
        if (shouldNotifyDaemon) {
            BridgeClient.setLocalTextFieldFocusedOneway(false, resolveHostDisplayId())
        }
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        resolveOwnDisplayWindow()?.let { win ->
            WindowCompat.getInsetsController(win, this).hide(WindowInsetsCompat.Type.ime())
        }
        clearFocus()
    }

    private fun resolveHostDisplayId(): Int {
        return display?.displayId
            ?: hostWindowProvider()?.decorView?.display?.displayId
            ?: android.view.Display.DEFAULT_DISPLAY
    }

    /**
     * Resolves the Window that actually owns this view's Display. Never falls back to a Display 0
     * Activity Window when this view is hosted inside a secondary-display Presentation.
     */
    private fun resolveOwnDisplayWindow(): android.view.Window? {
        hostWindowProvider()?.let { return it }
        val actWin = findHostActivity(context)?.window ?: return null
        val myDispId = display?.displayId ?: return actWin
        val actDispId = actWin.decorView.display?.displayId ?: android.view.Display.DEFAULT_DISPLAY
        return if (myDispId == actDispId) actWin else null
    }

    private fun dispatchCommittedString(raw: String) {
        val lines = raw.split('\n')
        lines.forEachIndexed { idx, segment ->
            if (segment.isNotEmpty()) {
                if (shouldCommitSegmentDirectly(segment, preferDirectCommitForAscii)) {
                    onCommitText(segment)
                } else {
                    val events = keyCharMap?.getEvents(segment.toCharArray())
                    if (events != null && events.isNotEmpty()) {
                        for (ev in events) {
                            onSendKey(ev.action, ev.keyCode, ev.metaState)
                        }
                    } else {
                        onCommitText(segment)
                    }
                }
            }
            if (idx < lines.lastIndex) {
                sendTap(KeyEvent.KEYCODE_ENTER)
            }
        }
    }

    private fun sendTap(keyCode: Int, metaState: Int = 0) {
        onSendKey(KeyEvent.ACTION_DOWN, keyCode, metaState)
        onSendKey(KeyEvent.ACTION_UP, keyCode, metaState)
    }

    private tailrec fun findHostActivity(ctx: Context?): Activity? = when (ctx) {
        is Activity -> ctx
        is ContextWrapper -> findHostActivity(ctx.baseContext)
        else -> null
    }
}
