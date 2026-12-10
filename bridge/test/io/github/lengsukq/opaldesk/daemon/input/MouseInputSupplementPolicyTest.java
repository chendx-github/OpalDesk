package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the mouse/touch injection policies: synchronous multi-pointer injection, the
 * missing-{@code ACTION_DOWN} self-heal, and the button-announcement escape hatch. The semantics
 * grade table itself is covered by {@link MouseSchemeDecisionTest} and {@link MouseInjectionPlannerTest}.
 */
public class MouseInputSupplementPolicyTest {

    @Test
    public void onlyPointerSetChangesOfMultiTouchGesturesAreInjectedSynchronously() {
        assertFalse(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_MOVE, 2));
        assertFalse(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_DOWN, 2));
        assertTrue(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_POINTER_DOWN, 2));
        assertTrue(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_POINTER_UP, 2));
        assertTrue(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_UP, 2));

        // Single-pointer gestures keep the async fast path.
        assertFalse(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_POINTER_UP, 1));
        assertFalse(MouseRoutingPolicy.shouldInjectSynchronously(MouseRoutingPolicy.ACTION_UP, 1));
    }

    @Test
    public void missingMouseDownIsOnlyRebuiltForAHeldMouseButton() {
        assertTrue(MouseRoutingPolicy.shouldSynthesizeMissingMouseDown(
                MouseRoutingPolicy.ACTION_MOVE, true, MouseRoutingPolicy.BUTTON_PRIMARY));
        assertTrue(MouseRoutingPolicy.shouldSynthesizeMissingMouseDown(
                MouseRoutingPolicy.ACTION_MOVE, true, MouseRoutingPolicy.BUTTON_SECONDARY));

        // A hover (no button reported) must never turn into a press.
        assertFalse(MouseRoutingPolicy.shouldSynthesizeMissingMouseDown(MouseRoutingPolicy.ACTION_MOVE, true, 0));
        // Touch pointers without a down keep being dropped: they cannot be re-created safely.
        assertFalse(MouseRoutingPolicy.shouldSynthesizeMissingMouseDown(
                MouseRoutingPolicy.ACTION_MOVE, false, MouseRoutingPolicy.BUTTON_PRIMARY));
        // A stray up must not fabricate a click.
        assertFalse(MouseRoutingPolicy.shouldSynthesizeMissingMouseDown(
                MouseRoutingPolicy.ACTION_UP, true, MouseRoutingPolicy.BUTTON_PRIMARY));
    }

    @Test
    public void onlySinglePointerGesturesCanBeTaps() {
        assertTrue(MouseRoutingPolicy.isSinglePointerTap(1));
        assertFalse(MouseRoutingPolicy.isSinglePointerTap(2));
        assertFalse(MouseRoutingPolicy.isSinglePointerTap(0));
    }

    @Test
    public void buttonAnnouncementEscapeHatchDefaultsToShippingBehavior() {
        // No system property in a plain JVM test: the companion BUTTON_PRESS/RELEASE stays enabled,
        // which is what every actionButton-based click handler needs.
        assertFalse(DaemonInputToggles.suppressMouseButtonPress());
    }
}
