package io.github.lengsukq.opaldesk.daemon.stream;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * JVM tests for the sticky OpalCast pointer owner healing rules (issue #9(c), second site).
 *
 * <p>The rules must fire on exactly two states that cannot both be true — a second DOWN inside one
 * gesture, or a host packet that reports "nothing pressed" while the session still holds a button —
 * and must stay silent for every normal packet, so the drag/tap path is unchanged.
 */
public class RemotePointerHealPolicyTest {

    private static final int PRIMARY = 1; // MotionEvent.BUTTON_PRIMARY

    // ---------------------------------------------------------------- repeated DOWN

    @Test
    public void healsWhenTheSameOwnerStartsASecondGesture() {
        assertTrue(RemotePointerHealPolicy.isRepeatedDown(
                true, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD));
        assertTrue(RemotePointerHealPolicy.isRepeatedDown(
                true, RemotePointerHealPolicy.OWNER_AIR_MOUSE, RemotePointerHealPolicy.OWNER_AIR_MOUSE));
    }

    @Test
    public void leavesNormalDownAndNonDownPacketsAlone() {
        // First DOWN of a gesture: owner is free.
        assertFalse(RemotePointerHealPolicy.isRepeatedDown(
                true, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, 0));
        // MOVE/UP/SCROLL with a live owner are the normal drag path.
        assertFalse(RemotePointerHealPolicy.isRepeatedDown(
                false, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD));
        // Cross-owner conflict is a deliberate invariant, not a lost event.
        assertFalse(RemotePointerHealPolicy.isRepeatedDown(
                true, RemotePointerHealPolicy.OWNER_AIR_MOUSE, RemotePointerHealPolicy.OWNER_PHONE_MOUSE));
    }

    // ---------------------------------------------------------------- host-asserted buttons

    @Test
    public void healsWhenTheHostReportsNoButtonsWhileWeStillHoldOne() {
        assertTrue(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD,
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD,
                PRIMARY,
                0,
                true));
    }

    @Test
    public void staysSilentWhileTheHostAlsoReportsAHeldButton() {
        // Normal drag: the host keeps reporting the pressed button on every move.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD,
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD,
                PRIMARY,
                PRIMARY,
                true));
    }

    @Test
    public void staysSilentForActionsThatAlreadyReleaseTheGesture() {
        // UP / CANCEL / SCROLL are processed by the normal path; they must never be pre-empted.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD,
                PRIMARY, 0, false));
    }

    @Test
    public void staysSilentWhenNothingIsHeldOrTheOwnerIsFreeOrForeign() {
        // Nothing held: nothing to heal.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, RemotePointerHealPolicy.OWNER_HOST_TRACKPAD,
                0, 0, true));
        // No owner at all.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, 0, PRIMARY, 0, true));
        // Another owner holds the pointer: not ours to heal.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_HOST_TRACKPAD, RemotePointerHealPolicy.OWNER_AIR_MOUSE,
                PRIMARY, 0, true));
        // Unknown source (0) can never own the pointer.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                0, 0, PRIMARY, 0, true));
    }

    @Test
    public void touchSwipeMarkerIsNotAButtonState() {
        // A phone swipe carries TRACKPAD_TOUCH_SWIPE instead of real buttons; its own UP/CANCEL
        // closes it, so button-state healing must stay out of that path.
        assertFalse(RemotePointerHealPolicy.isContradictedByHostButtons(
                RemotePointerHealPolicy.OWNER_AIR_MOUSE,
                RemotePointerHealPolicy.OWNER_AIR_MOUSE,
                BridgeProtocol.TRACKPAD_TOUCH_SWIPE,
                0,
                true));
    }
}
