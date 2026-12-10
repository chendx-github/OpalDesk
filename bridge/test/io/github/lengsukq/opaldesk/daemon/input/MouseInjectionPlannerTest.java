package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Asserts the injected event streams of {@link MouseInjectionPlan}: the real-mouse press / drag /
 * release triple, the per-grade degradation, and the two state self-heals.
 */
public class MouseInjectionPlannerTest {

    private static final int DOWN = MouseRoutingPolicy.ACTION_DOWN;
    private static final int MOVE = MouseRoutingPolicy.ACTION_MOVE;
    private static final int UP = MouseRoutingPolicy.ACTION_UP;
    private static final int HOVER_MOVE = MouseRoutingPolicy.ACTION_HOVER_MOVE;
    private static final int SCROLL = MouseRoutingPolicy.ACTION_SCROLL;
    private static final int BUTTON_PRESS = MouseRoutingPolicy.ACTION_BUTTON_PRESS;
    private static final int BUTTON_RELEASE = MouseRoutingPolicy.ACTION_BUTTON_RELEASE;
    private static final int PRIMARY = MouseRoutingPolicy.BUTTON_PRIMARY;

    /** Drives a plan the way the router does: inject, then mirror the delivered main step. */
    private static MouseInjectionPlan step(
            MouseInjectionState state, MouseScheme scheme, int action, int buttons,
            long hostDownTime, long eventTime, boolean gestureAlreadyTouch) {
        MouseInjectionPlan plan = MouseInjectionPlan.plan(
                state, scheme, action, buttons, hostDownTime, eventTime, gestureAlreadyTouch);
        MouseInjectionPlan.Step main = plan.mainStep();
        state.record(main.action, main.buttonState, main.downTime);
        return plan;
    }

    /**
     * The user-visible bug: a real left-button drag has to arrive as three real mouse events whose
     * source, action, buttonState, actionButton and downTime all agree.
     */
    @Test
    public void realMouseLeftButtonPressDragReleaseStaysOneMouseGesture() {
        MouseInjectionState state = new MouseInjectionState();

        MouseInjectionPlan down = step(state, MouseScheme.REAL_MOUSE, DOWN, PRIMARY, 1000L, 1000L, false);
        assertFalse(down.isTouch());
        assertEquals(MouseRoutingPolicy.SOURCE_MOUSE, down.getSource());
        assertEquals(MouseRoutingPolicy.TOOL_TYPE_MOUSE, down.getToolType());
        assertNull(down.getHealReason());
        // DOWN first, then the announcement of the button that changed.
        assertEquals(2, down.getSteps().size());
        assertEquals(DOWN, down.mainStep().action);
        assertEquals(PRIMARY, down.mainStep().buttonState);
        assertEquals(1000L, down.mainStep().downTime);
        List<MouseInjectionPlan.Step> afterDown = down.postludeSteps();
        assertEquals(1, afterDown.size());
        assertEquals(BUTTON_PRESS, afterDown.get(0).action);
        assertEquals(PRIMARY, afterDown.get(0).buttonState);
        assertEquals(PRIMARY, afterDown.get(0).actionButton);
        assertEquals(1000L, afterDown.get(0).downTime);

        MouseInjectionPlan move = step(state, MouseScheme.REAL_MOUSE, MOVE, PRIMARY, 1000L, 1050L, false);
        assertFalse(move.isTouch());
        assertEquals(MouseRoutingPolicy.SOURCE_MOUSE, move.getSource());
        assertNull(move.getHealReason());
        assertEquals(1, move.getSteps().size());
        assertEquals(MOVE, move.mainStep().action);
        assertEquals(PRIMARY, move.mainStep().buttonState);
        // Drag continuation reuses the gesture clock: a per-frame downTime is what makes Android
        // treat every frame as a new gesture (drag threshold / long-press / velocity all break).
        assertEquals(1000L, move.mainStep().downTime);

        MouseInjectionPlan up = step(state, MouseScheme.REAL_MOUSE, UP, 0, 1000L, 1100L, false);
        assertNull(up.getHealReason());
        assertEquals(2, up.getSteps().size());
        MouseInjectionPlan.Step release = up.preludeSteps().get(0);
        assertEquals(BUTTON_RELEASE, release.action);
        assertEquals(0, release.buttonState);
        assertEquals(PRIMARY, release.actionButton);
        assertEquals(UP, up.mainStep().action);
        assertEquals(0, up.mainStep().buttonState);
        assertEquals(1000L, up.mainStep().downTime);
        // The gesture is over: the mirror is clean for the next press.
        assertEquals(0, state.getInjectedButtons());
        assertEquals(0L, state.getGestureDownTime());
    }

    @Test
    public void scrcpyTouchDegradesOnlyAPrimaryContactAndKeepsHoverScrollAndButtonsReal() {
        MouseInjectionState state = new MouseInjectionState();
        MouseInjectionPlan down = step(state, MouseScheme.SCRCPY_TOUCH, DOWN, PRIMARY, 500L, 500L, false);
        assertTrue(down.isTouch());
        assertEquals(MouseRoutingPolicy.SOURCE_TOUCHSCREEN, down.getSource());
        assertEquals(MouseRoutingPolicy.TOOL_TYPE_FINGER, down.getToolType());
        assertEquals(0, down.mainStep().buttonState);
        assertEquals(1, down.getSteps().size());

        // Sticky for the rest of the gesture: MOVE with no button bit reported stays a finger.
        MouseInjectionPlan move = step(state, MouseScheme.SCRCPY_TOUCH, MOVE, 0, 500L, 520L, true);
        assertTrue(move.isTouch());
        assertEquals(0, move.mainStep().buttonState);

        MouseInjectionPlan hover = step(state, MouseScheme.SCRCPY_TOUCH, HOVER_MOVE, 0, 0L, 600L, false);
        assertFalse(hover.isTouch());
        assertEquals(MouseRoutingPolicy.SOURCE_MOUSE, hover.getSource());

        MouseInjectionPlan scroll = step(state, MouseScheme.SCRCPY_TOUCH, SCROLL, 0, 0L, 700L, false);
        assertFalse(scroll.isTouch());
        assertEquals(MouseRoutingPolicy.SOURCE_MOUSE, scroll.getSource());
        assertEquals(0, scroll.mainStep().buttonState);

        MouseInjectionPlan rightClick = step(state, MouseScheme.SCRCPY_TOUCH, DOWN,
                MouseRoutingPolicy.BUTTON_SECONDARY, 800L, 800L, false);
        assertFalse(rightClick.isTouch());
        assertEquals(MouseRoutingPolicy.SOURCE_MOUSE, rightClick.getSource());
        assertEquals(MouseRoutingPolicy.BUTTON_SECONDARY, rightClick.mainStep().buttonState);
    }

    @Test
    public void touchOnlyDegradesEveryPrimaryContact() {
        MouseInjectionState state = new MouseInjectionState();
        assertTrue(step(state, MouseScheme.TOUCH_ONLY, DOWN, PRIMARY, 10L, 10L, false).isTouch());
        assertTrue(step(state, MouseScheme.TOUCH_ONLY, MOVE, PRIMARY, 10L, 20L, true).isTouch());
        assertTrue(step(state, MouseScheme.TOUCH_ONLY, UP, 0, 10L, 30L, true).isTouch());
        // A secondary button still needs a real pointer: a finger cannot express actionButton.
        assertFalse(step(state, MouseScheme.TOUCH_ONLY, DOWN, MouseRoutingPolicy.BUTTON_SECONDARY, 40L, 40L, false).isTouch());
    }

    @Test
    public void lostReleaseIsClosedBeforeTheNextPressOfTheSameButton() {
        MouseInjectionState state = new MouseInjectionState();
        step(state, MouseScheme.REAL_MOUSE, DOWN, PRIMARY, 1000L, 1000L, false);
        // The UP never reached the target (window teardown, focus grab, dropped injection).
        MouseInjectionPlan again = step(state, MouseScheme.REAL_MOUSE, DOWN, PRIMARY, 5000L, 5000L, false);
        assertEquals("duplicate-down", again.getHealReason());
        assertEquals(4, again.getSteps().size());
        MouseInjectionPlan.Step release = again.preludeSteps().get(0);
        assertEquals(BUTTON_RELEASE, release.action);
        assertEquals(PRIMARY, release.actionButton);
        // The stale gesture is closed with ITS OWN downTime, not the new one.
        assertEquals(1000L, release.downTime);
        assertEquals(UP, again.preludeSteps().get(1).action);
        assertEquals(DOWN, again.mainStep().action);
        assertEquals(5000L, again.mainStep().downTime);
        assertEquals(BUTTON_PRESS, again.postludeSteps().get(0).action);
    }

    @Test
    public void dragThatNeverStartedGetsItsMissingDownFirst() {
        MouseInjectionState state = new MouseInjectionState();
        MouseInjectionPlan move = step(state, MouseScheme.REAL_MOUSE, MOVE, PRIMARY, 3000L, 3000L, false);
        assertEquals("drag-without-down", move.getHealReason());
        assertEquals(3, move.getSteps().size());
        assertEquals(DOWN, move.preludeSteps().get(0).action);
        assertEquals(PRIMARY, move.preludeSteps().get(0).buttonState);
        assertEquals(3000L, move.preludeSteps().get(0).downTime);
        assertEquals(BUTTON_PRESS, move.preludeSteps().get(1).action);
        assertEquals(MOVE, move.mainStep().action);
        assertEquals(PRIMARY, move.mainStep().buttonState);
        assertEquals(3000L, move.mainStep().downTime);
        assertEquals(PRIMARY, state.getInjectedButtons());
    }

    @Test
    public void releaseReportedByTheHostClosesTheGestureAndTheMoveBecomesAHover() {
        MouseInjectionState state = new MouseInjectionState();
        step(state, MouseScheme.REAL_MOUSE, DOWN, PRIMARY, 1000L, 1000L, false);
        MouseInjectionPlan move = step(state, MouseScheme.REAL_MOUSE, MOVE, 0, 1000L, 4000L, false);
        assertEquals("host-released", move.getHealReason());
        assertEquals(BUTTON_RELEASE, move.preludeSteps().get(0).action);
        assertEquals(1000L, move.preludeSteps().get(0).downTime);
        assertEquals(UP, move.preludeSteps().get(1).action);
        assertEquals(HOVER_MOVE, move.mainStep().action);
        assertEquals(0, move.mainStep().buttonState);
        assertEquals(0, state.getInjectedButtons());
    }

    @Test
    public void secondButtonInsideAGestureOnlyAnnouncesTheChangedButton() {
        MouseInjectionState state = new MouseInjectionState();
        step(state, MouseScheme.REAL_MOUSE, DOWN, PRIMARY, 1000L, 1000L, false);
        MouseInjectionPlan second = step(state, MouseScheme.REAL_MOUSE, DOWN,
                PRIMARY | MouseRoutingPolicy.BUTTON_SECONDARY, 1000L, 1200L, false);
        assertNull(second.getHealReason());
        assertEquals(1, second.getSteps().size());
        assertEquals(BUTTON_PRESS, second.mainStep().action);
        assertEquals(PRIMARY | MouseRoutingPolicy.BUTTON_SECONDARY, second.mainStep().buttonState);
        assertEquals(MouseRoutingPolicy.BUTTON_SECONDARY, second.mainStep().actionButton);
        assertEquals(1000L, second.mainStep().downTime);

        // Releasing one of two buttons must not cut the drag short: no ACTION_UP is emitted.
        MouseInjectionPlan releaseOne = step(state, MouseScheme.REAL_MOUSE, UP, PRIMARY, 1000L, 1400L, false);
        assertEquals(1, releaseOne.getSteps().size());
        assertEquals(BUTTON_RELEASE, releaseOne.mainStep().action);
        assertEquals(PRIMARY, releaseOne.mainStep().buttonState);
        assertEquals(MouseRoutingPolicy.BUTTON_SECONDARY, releaseOne.mainStep().actionButton);
        assertEquals(PRIMARY, state.getInjectedButtons());
    }

    @Test
    public void mirrorOnlyFollowsSuccessfulInjectionsAndResetClearsIt() {
        MouseInjectionState state = new MouseInjectionState();
        state.record(DOWN, PRIMARY, 1000L);
        assertEquals(PRIMARY, state.getInjectedButtons());
        assertEquals(1000L, state.getGestureDownTime());
        state.record(MOVE, PRIMARY, 1000L);
        assertEquals(PRIMARY, state.getInjectedButtons());
        assertEquals(1000L, state.getGestureDownTime());
        state.record(MouseRoutingPolicy.ACTION_CANCEL, 0, 1000L);
        assertEquals(0, state.getInjectedButtons());
        assertEquals(0L, state.getGestureDownTime());
    }
}
