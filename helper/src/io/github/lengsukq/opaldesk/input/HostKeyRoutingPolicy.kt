package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent

/**
 * One candidate consumer of a physical key event inside
 * `io.github.lengsukq.opaldesk.ui.WorkstationKeyDispatcher.handleGlobalShortcut`.
 *
 * The host dispatcher used to hard-code this chain as a wall of `return` statements, so the order in
 * which the region marquee, the Alt+Tab row, the "keys mapped to the app" gate, the user's own
 * `inputBindings` and the shortcut catalogue get the key was only visible by reading the function
 * top to bottom. Merging two lanes that both claim the same keystrokes silently inverted that order
 * (review `REVIEW-KEYPIPELINE.md`, Should-fix 1) and nothing in the test suite could see it. This
 * enum plus [HostKeyRoutingPolicy.consumersFor] makes the chain a pure, table-testable list; the
 * dispatcher only walks it and performs the claims.
 */
enum class HostKeyConsumer {
    /** A live region-screenshot marquee swallows the key, or cancels the selection on `Esc`/`Back`. */
    MARQUEE,

    /** The Alt+Tab row is on screen: it owns every key until it commits (Alt release) or cancels. */
    ALT_TAB_ROW,

    /** The "keys mapped to the app" gate. Its own tri-state answer decides the rest of the chain. */
    APP_GATE,

    /**
     * Feed the bare-Win tap machine and the closed-state Alt latch. Both observe the event without
     * ever claiming it, but they have to see the release before the release short-circuits below.
     */
    HOST_GESTURE_FEED,

    /**
     * The release or auto-repeat of a key whose press was already claimed by a chord, a custom
     * binding or an injection into a window. The tail must reach that same owner, otherwise the
     * guest keeps a stuck `Alt`/`Ctrl` (issue #13) and a held chord re-executes on focus changes.
     */
    KEY_TAIL,

    /** A brand-new press ends the previous key's ownership bookkeeping. Never claims the key. */
    FRESH_PRESS_RESET,

    /** A user-defined `inputBindings` rule matched this chord. */
    CUSTOM_BINDING,

    /** `Esc` while a local desktop text field or overlay owns the input: the host Activity keeps it. */
    ESC_LOCAL_UI,

    /** The closed-state Alt+Tab gesture may open the row. Deliberately after [CUSTOM_BINDING]. */
    ALT_TAB_OPEN,

    /** A [io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog] chord. */
    CATALOG_CHORD,

    /** Nobody claimed the key; the host window's own key handling takes over. */
    UNCLAIMED,
}

/**
 * Everything [HostKeyRoutingPolicy.consumersFor] reads: host state snapshots plus the event edges.
 * Plain booleans on purpose — the whole merged keyboard order can then be asserted on the JVM with no
 * Binder, no scene and no device.
 */
data class HostKeyRoutingRequest(
    val action: Int,
    val keyCode: Int,
    val repeatCount: Int = 0,
    /** A region-screenshot marquee is live (`RegionScreenshotController.isSelecting()`). */
    val marqueeSelecting: Boolean = false,
    /** The Alt+Tab row is on screen (`AltTabSwitcherController.isActive`). */
    val altTabRowVisible: Boolean = false,
    /** The persisted "keys mapped to the app" switch. The gate itself still decides per key. */
    val appMappingEnabled: Boolean = false,
    /**
     * Some owner (catalogue chord, custom binding, or an injected window key) still holds the press
     * for this key sequence, so its release/repeat belongs to that owner.
     */
    val claimedKeyTailPending: Boolean = false,
    /** A user `inputBindings` rule matches this key + meta state. */
    val customBindingMatches: Boolean = false,
    /** A local Compose text field or an open local overlay owns the typed input. */
    val localUiOwnsInput: Boolean = false,
) {
    /**
     * A release, or an auto-repeat of a press this dispatcher already routed somewhere. The exact
     * edges mirror the historical chain: `ACTION_UP`, then a repeat of an `ACTION_DOWN`; any other
     * action (e.g. `ACTION_MULTIPLE`) is neither a tail nor a press.
     */
    val isKeyTail: Boolean
        get() = action == KeyEvent.ACTION_UP ||
            (action == KeyEvent.ACTION_DOWN && repeatCount > 0)

    /** A real new press (not a release, not an auto-repeat). */
    val isFreshPress: Boolean get() = action == KeyEvent.ACTION_DOWN && repeatCount == 0

    /** Neither a tail nor a press: nothing below a fresh press can run for it. */
    val isUnroutedAction: Boolean get() = !isKeyTail && action != KeyEvent.ACTION_DOWN
}

/**
 * The merged host keyboard chain as one pure function. Contract, highest priority first:
 *
 * ```
 * marquee (a selection owns the keyboard)
 *   > an already-open Alt+Tab row
 *   > the "keys mapped to the app" gate
 *   > custom inputBindings
 *   > the bare-Win tap / catalogue chords
 * ```
 *
 * Two of these positions are load-bearing and are exactly what the merge got wrong:
 *
 * 1. The open row is offered the key **before** the app gate. While the row is on screen it is the
 *    only thing that can commit or cancel it, and its `Esc` / Alt-release can be demoted away at any
 *    moment by the gate: the 30 s escape override expiring, or the switch being flipped, both happen
 *    with `Alt` still physically held (`KeyMappingEscapeHatch` keeps the override invisible to the
 *    row, and `BridgeClient.applyKeyMappingToApp` writes the pref while keys are down). A row that
 *    lost its keys could never be dismissed.
 * 2. The gate is still offered the key **before** the closed-state Alt+Tab open and before the
 *    catalogue, so with the switch on and no row on screen `Alt+Tab` and a bare `Win` keep belonging
 *    to the app. The temporary desktop override does not move the row down either: routing never
 *    consults it, so an override that expires under a held `Alt` cannot strand the row.
 *
 * [HostKeyConsumer.HOST_GESTURE_FEED] is listed before [HostKeyConsumer.CUSTOM_BINDING] even though
 * a user binding outranks the bare-Win tap: the tap machine has to observe the press edges to be
 * able to decide anything at all on the release, and it never claims a key. The binding claims the
 * press and cancels the pending tap (`WinKeySearchPolicy.cancelPending`), so the effective order
 * stays `custom inputBindings > bare Win tap`.
 *
 * A candidate is listed only when it could possibly claim the event, and the list ends at
 * [HostKeyConsumer.UNCLAIMED] so the caller always has an explicit fall-off.
 */
object HostKeyRoutingPolicy {

    /** The ordered candidates the dispatcher must offer this event to. */
    fun consumersFor(request: HostKeyRoutingRequest): List<HostKeyConsumer> {
        val consumers = ArrayList<HostKeyConsumer>(6)

        if (request.marqueeSelecting) {
            // A live marquee owns the keyboard, but it must never eat the release/repeat of a key
            // that was already injected: the guest would keep a stuck modifier. `handleAppMappedKey`
            // already protects that tail for the app-mapping case (`NativeImeBridge` keeps the tail
            // even after a search box took the keyboard); the marquee needs the same rule.
            if (request.isKeyTail && request.claimedKeyTailPending) consumers += HostKeyConsumer.KEY_TAIL
            consumers += HostKeyConsumer.MARQUEE
        }

        if (request.altTabRowVisible) consumers += HostKeyConsumer.ALT_TAB_ROW
        if (request.appMappingEnabled) consumers += HostKeyConsumer.APP_GATE

        // The tap/latch observers run for every event that survives the owners above, and the Win tap
        // has to see the release because the tap is only decided on release.
        consumers += HostKeyConsumer.HOST_GESTURE_FEED

        if (request.isKeyTail) {
            // Already offered ahead of the marquee when a claim was pending; never ask it twice.
            if (HostKeyConsumer.KEY_TAIL !in consumers) consumers += HostKeyConsumer.KEY_TAIL
            consumers += HostKeyConsumer.UNCLAIMED
            return consumers
        }
        if (request.isUnroutedAction) {
            consumers += HostKeyConsumer.UNCLAIMED
            return consumers
        }

        consumers += HostKeyConsumer.FRESH_PRESS_RESET
        if (request.customBindingMatches) consumers += HostKeyConsumer.CUSTOM_BINDING
        if (request.keyCode == KeyEvent.KEYCODE_ESCAPE && request.localUiOwnsInput) {
            // A local search box / overlay keeps `Esc`; no Alt+Tab row and no catalogue chord may run
            // behind it, so the route stops here (as it did with the old early `return false`).
            consumers += HostKeyConsumer.ESC_LOCAL_UI
            consumers += HostKeyConsumer.UNCLAIMED
            return consumers
        }
        if (!request.altTabRowVisible) consumers += HostKeyConsumer.ALT_TAB_OPEN
        consumers += HostKeyConsumer.CATALOG_CHORD
        consumers += HostKeyConsumer.UNCLAIMED
        return consumers
    }
}
