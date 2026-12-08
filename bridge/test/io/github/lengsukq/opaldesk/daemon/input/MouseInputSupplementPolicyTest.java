package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies the three mouse/touch injection policies added for the tracking-pointer fixes:
 * supplemental {@code ACTION_BUTTON_PRESS}/{@code RELEASE}, synchronous multi-pointer injection,
 * and the missing-{@code ACTION_DOWN} self-heal.
 */
public class MouseInputSupplementPolicyTest {

    @Test
    public void supplementalButtonPressIsOptInAndNeverTouchesTouchMappedClicks() {
        int down = MouseRoutingPolicy.ACTION_DOWN;
        int up = MouseRoutingPolicy.ACTION_UP;

        // Shipping default: disabled, so the injected stream stays exactly as before.
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(false, down, true, false));
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(false, up, true, false));

        assertTrue(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, down, true, false));
        assertTrue(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, up, true, false));

        // Primary clicks are already delivered as touch, so no button companion is needed.
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, down, true, true));
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, up, true, true));

        // Never for touch/stylus sources or for move/hover/scroll actions.
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, down, false, false));
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, MouseRoutingPolicy.ACTION_MOVE, true, false));
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, MouseRoutingPolicy.ACTION_HOVER_MOVE, true, false));
        assertFalse(MouseRoutingPolicy.shouldSupplementMouseButtonPress(true, MouseRoutingPolicy.ACTION_SCROLL, true, false));
    }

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
    public void supplementSwitchDefaultsToTheCurrentStream() {
        // No system property in a plain JVM test: the opt-in stays off.
        assertTrue(!DaemonInputToggles.supplementMouseButtonPress());
    }
}
