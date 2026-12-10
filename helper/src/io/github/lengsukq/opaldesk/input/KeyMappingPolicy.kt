package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent

/**
 * Keyboard ownership mode for the "fully map the keyboard to the app" switch (`KeyMapping`).
 *
 * `DESKTOP` is the shipped behaviour: chords are resolved by `WorkstationShortcutCatalog` and only
 * the leftovers are forwarded to the focused window. `APP` means the whole physical key sequence —
 * bare modifiers included — belongs to the focused app, so `Alt+Tab`, bare `Win`, `Ctrl+Alt+Q` and
 * every configured chord must be injected instead of executed here.
 *
 * Wire names are the `OPALDESK_KEYMAP mode=…` anchors and the adb `--ei mode 0|1` values.
 */
enum class KeyMappingMode(val wire: String, val mapsToApp: Boolean) {
    DESKTOP("desktop", false),
    APP("app", true),
    ;

    /** The adb `--ei mode` number: 0 = desktop, 1 = app. */
    fun broadcastMode(): Int = if (mapsToApp) 1 else 0

    companion object {
        /** `am broadcast -a io.github.lengsukq.opaldesk.KEYMAP --ei mode 0|1`. */
        const val BROADCAST_MODE_DESKTOP = 0
        const val BROADCAST_MODE_APP = 1

        fun fromPref(enabled: Boolean): KeyMappingMode = if (enabled) APP else DESKTOP

        /** `null` for anything but 0/1: an unknown adb value must leave the pref untouched. */
        fun fromBroadcastMode(mode: Int?): KeyMappingMode? = when (mode) {
            BROADCAST_MODE_DESKTOP -> DESKTOP
            BROADCAST_MODE_APP -> APP
            else -> null
        }
    }
}

/**
 * What the host dispatcher must do with one key event while [KeyMappingMode.APP] is on.
 *
 * The distinction between [DESKTOP_UI_ONLY] and [DESKTOP_PIPELINE] is what keeps the switch from
 * breaking the desktop's own text entry: a local Compose text field or an open local overlay owns
 * the keyboard, but catalogue chords, custom input bindings and the daemon-side Win tap must still
 * not fire behind it.
 */
enum class KeyMappingDecision(val wire: String) {
    /** Inject the whole sequence into the focused window and consume it here. */
    FORWARD_TO_APP("forward"),

    /** Local interactive UI (search box, Spotlight/Control Center, rename field) owns the key. */
    DESKTOP_UI_ONLY("ui-only"),

    /** Existing desktop pipeline as it runs today (switch off, escape override, no target, system keys). */
    DESKTOP_PIPELINE("desktop"),
}

/**
 * Everything [KeyMappingPolicy.decide] needs, as plain data: the decision is a pure function of the
 * event and the host state, so it can be asserted on the JVM without a Binder or a device.
 */
data class KeyMappingRequest(
    val mode: KeyMappingMode,
    val action: Int,
    val keyCode: Int,
    val repeatCount: Int = 0,
    /** False for keys the host already refuses to inject: volume/power/home/app-switch (system keys). */
    val forwardable: Boolean = true,
    val cancelled: Boolean = false,
    /** The escape hatch armed by a double `Esc` put the desktop back in charge for a while. */
    val desktopOverrideActive: Boolean = false,
    /** The region-screenshot marquee freezes the desktop and owns the whole keyboard. */
    val regionMarqueeSelecting: Boolean = false,
    /** A local Compose text field (App Drawer / Spotlight / widget search / rename) has focus. */
    val localComposeTextFieldFocused: Boolean = false,
    /** Spotlight, Control Center, App Drawer or any other local overlay is open. */
    val localOverlayActive: Boolean = false,
    /** A live, non-minimized focused window exists, i.e. there is somewhere to inject. */
    val hasFocusedLiveWindow: Boolean = false,
)

/**
 * Single source of truth for "does this key belong to the app or to the desktop?".
 *
 * Order matters and is the contract:
 * 1. switch off → exactly today's desktop pipeline (zero behavioural change);
 * 2. escape override / region marquee → desktop pipeline, because those states exist to rescue the user;
 * 3. non-key / cancelled / non-forwardable system keys → desktop pipeline (the platform owns them);
 * 4. local text entry or an open overlay → [KeyMappingDecision.DESKTOP_UI_ONLY] (no desktop chord
 *    may fire, but the visible desktop UI still receives the key);
 * 5. no live focused window → desktop pipeline (there is nothing to map to, so the desktop stays usable);
 * 6. otherwise the whole event, chords and bare modifiers included, goes to the app.
 *
 * The function never touches focus, z-order or the scene: it only classifies.
 */
object KeyMappingPolicy {
    fun decide(request: KeyMappingRequest): KeyMappingDecision {
        if (!request.mode.mapsToApp) return KeyMappingDecision.DESKTOP_PIPELINE
        if (request.desktopOverrideActive) return KeyMappingDecision.DESKTOP_PIPELINE
        if (request.regionMarqueeSelecting) return KeyMappingDecision.DESKTOP_PIPELINE
        if (request.action != KeyEvent.ACTION_DOWN && request.action != KeyEvent.ACTION_UP) {
            return KeyMappingDecision.DESKTOP_PIPELINE
        }
        if (request.cancelled) return KeyMappingDecision.DESKTOP_PIPELINE
        if (!request.forwardable) return KeyMappingDecision.DESKTOP_PIPELINE
        if (request.localComposeTextFieldFocused || request.localOverlayActive) {
            return KeyMappingDecision.DESKTOP_UI_ONLY
        }
        if (!request.hasFocusedLiveWindow) return KeyMappingDecision.DESKTOP_PIPELINE
        return KeyMappingDecision.FORWARD_TO_APP
    }
}
