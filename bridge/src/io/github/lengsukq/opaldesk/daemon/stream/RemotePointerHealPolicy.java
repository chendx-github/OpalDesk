package io.github.lengsukq.opaldesk.daemon.stream;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

/**
 * Pure decisions for healing a *sticky* OpalCast pointer owner (issue #9(c), second site).
 *
 * <p>{@code ActiveRemoteSession.mouseOwner} is session-global state that only the matching
 * {@code ACTION_UP}/{@code ACTION_CANCEL} clears. Losing that one event (focus stolen by the
 * system, a cancelled gesture swallowed by an intermediate window, app switch) used to reject every
 * later {@code ACTION_DOWN}, so the phone mouse and the host trackpad stayed dead until the session
 * was recreated. The rule here is deliberately narrow: correct only two states that cannot be true
 * at the same time, and leave the normal path byte-for-byte unchanged.
 *
 * <ul>
 *   <li><b>Repeated DOWN</b>: one gesture cannot start twice, so a DOWN that arrives while the same
 *       owner is still set proves the previous UP never arrived.</li>
 *   <li><b>Contradicted by the host</b>: every host packet carries the host's authoritative button
 *       state. The host saying "nothing pressed" while this session still holds buttons for that
 *       owner proves the UP was lost.</li>
 * </ul>
 *
 * <p>Cross-owner conflicts (a live host-trackpad drag versus a phone-mouse press) are left alone:
 * one synthesized mouse stream per display is a deliberate invariant, and there is no host-asserted
 * evidence that the other owner's gesture is dead.
 */
final class RemotePointerHealPolicy {

    /** Phone-side {@code MOUSE_*} packets. */
    static final int OWNER_PHONE_MOUSE = 1;
    /** Host trackpad packets that own the synthesized pointer until release. */
    static final int OWNER_HOST_TRACKPAD = 2;
    /** Token-scoped air-mouse / phone-swipe gestures. */
    static final int OWNER_AIR_MOUSE = 3;

    private RemotePointerHealPolicy() {}

    /**
     * @return true when this DOWN cannot start a new gesture because the previous one never closed.
     */
    static boolean isRepeatedDown(boolean isDown, int owner, int currentOwner) {
        return isDown && owner != 0 && owner == currentOwner;
    }

    /**
     * @param heldButtons  buttons this session believes are down
     * @param reportedButtons the host's authoritative button state for the same owner
     * @param gestureAction true for DOWN / MOVE / HOVER_MOVE, i.e. actions the normal path would
     *                      inject as a press or a drag
     * @return true when the host reports "nothing pressed" while this session still holds buttons
     */
    static boolean isContradictedByHostButtons(
            int owner, int currentOwner, int heldButtons, int reportedButtons, boolean gestureAction) {
        if (!gestureAction) return false;
        if (owner == 0 || owner != currentOwner) return false;
        // A touch-swipe gesture carries the TRACKPAD_TOUCH_SWIPE marker instead of real buttons.
        if (heldButtons == 0 || heldButtons == BridgeProtocol.TRACKPAD_TOUCH_SWIPE) return false;
        return reportedButtons == 0;
    }
}
