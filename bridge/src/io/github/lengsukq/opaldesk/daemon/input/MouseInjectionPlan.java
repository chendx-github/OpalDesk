package io.github.lengsukq.opaldesk.daemon.input;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The exact event sequence one host mouse event has to produce, decided off-device.
 *
 * <p>Purpose: the injection path used to interleave three unrelated mechanisms (touch degradation,
 * the opt-in {@code ACTION_BUTTON_PRESS} companion, the missing-{@code DOWN} rebuild) inline inside
 * {@code PerDisplayInputRouter}, which meant the only way to check a semantics grade was a real
 * device. Everything that decides <em>what</em> is injected now lives here, so the whole
 * {@code scheme × action × buttonState × believed-state} table is asserted in plain JUnit;
 * {@code PerDisplayInputRouter} only turns each {@link Step} into a {@code MotionEvent}.
 *
 * <p>Ordering contract: {@link #steps()} is the complete ordered sequence and exactly one step — the
 * host event itself — is marked {@link #mainIndex()}. Repairs injected before it close a gesture the
 * target still believes is running; a step after it is the button announcement that must follow a
 * real {@code ACTION_DOWN} ({@code BUTTON_PRESS}) or precede the {@code ACTION_UP} that ends a
 * gesture ({@code BUTTON_RELEASE}).
 */
public final class MouseInjectionPlan {

    /** Heal reason: the host is dragging while no {@code ACTION_DOWN} ever reached the target. */
    public static final String HEAL_DRAG_WITHOUT_DOWN = "drag-without-down";

    /** One injected event. {@code downTime} is the gesture this event belongs to. */
    public static final class Step {
        public final int action;
        public final int buttonState;
        public final int actionButton;
        public final long downTime;

        Step(int action, int buttonState, int actionButton, long downTime) {
            this.action = action;
            this.buttonState = buttonState;
            this.actionButton = actionButton;
            this.downTime = downTime;
        }

        @Override
        public String toString() {
            return "Step{a=" + action + ", btn=" + buttonState + ", actBtn=" + actionButton
                    + ", downTime=" + downTime + "}";
        }
    }

    private final boolean touch;
    private final int source;
    private final int toolType;
    private final String healReason;
    private final List<Step> steps;
    private final int mainIndex;

    private MouseInjectionPlan(boolean touch, int source, int toolType,
            String healReason, List<Step> steps, int mainIndex) {
        this.touch = touch;
        this.source = source;
        this.toolType = toolType;
        this.healReason = healReason;
        this.steps = Collections.unmodifiableList(steps);
        this.mainIndex = mainIndex;
    }

    /** {@code true} when this contact must be delivered as a finger (touchscreen). */
    public boolean isTouch() {
        return touch;
    }

    public int getSource() {
        return source;
    }

    public int getToolType() {
        return toolType;
    }

    /** {@code null} unless the believed button state had to be repaired; used for the heal log. */
    public String getHealReason() {
        return healReason;
    }

    public List<Step> getSteps() {
        return steps;
    }

    public int mainIndex() {
        return mainIndex;
    }

    /** The host event itself. */
    public Step mainStep() {
        return steps.get(mainIndex);
    }

    /** Repairs that must reach the target before {@link #mainStep()}. */
    public List<Step> preludeSteps() {
        return steps.subList(0, mainIndex);
    }

    /** Button announcements that must follow {@link #mainStep()}. */
    public List<Step> postludeSteps() {
        return steps.subList(mainIndex + 1, steps.size());
    }

    /**
     * Builds the plan for one incoming <em>mouse</em> event.
     *
     * @param state               what this display's target is believed to be holding right now
     * @param scheme              the app's semantics grade
     * @param actionMasked        host action
     * @param hostButtonState     host-reported buttons (the authoritative truth about the device)
     * @param hostDownTime        host {@code downTime}, a fallback for a continuation whose gesture
     *                            clock was never recorded
     * @param eventTime           host event time, used as {@code downTime} for a gesture start
     * @param gestureAlreadyTouch {@code true} while the current gesture is already a finger contact,
     *                            so delivery can never flip in the middle of a drag
     */
    public static MouseInjectionPlan plan(
            MouseInjectionState state,
            MouseScheme scheme,
            int actionMasked,
            int hostButtonState,
            long hostDownTime,
            long eventTime,
            boolean gestureAlreadyTouch) {
        MouseInjectionState known = (state != null) ? state : new MouseInjectionState();
        MouseScheme grade = (scheme != null) ? scheme : MouseScheme.REAL_MOUSE;
        int buttons = Math.max(0, hostButtonState);
        if (MouseRoutingPolicy.shouldDeliverMouseContactAsTouch(
                grade, actionMasked, true, buttons, gestureAlreadyTouch)) {
            long downTime = hostDownTime > 0L ? hostDownTime : eventTime;
            List<Step> touchStep = new ArrayList<>(1);
            touchStep.add(new Step(actionMasked, 0, 0, downTime));
            return new MouseInjectionPlan(true, MouseRoutingPolicy.SOURCE_TOUCHSCREEN,
                    MouseRoutingPolicy.TOOL_TYPE_FINGER, null, touchStep, 0);
        }
        if (!MouseRoutingPolicy.isMouseContactAction(actionMasked)) {
            // Hover / wheel / BUTTON_PRESS / BUTTON_RELEASE: always a real mouse pointer and never
            // part of a button gesture, so the gesture clock is neither consulted nor advanced.
            int hoverButtons = (actionMasked == MouseRoutingPolicy.ACTION_SCROLL) ? 0 : buttons;
            List<Step> hoverStep = new ArrayList<>(1);
            hoverStep.add(new Step(actionMasked, hoverButtons, 0, eventTime));
            return new MouseInjectionPlan(false, MouseRoutingPolicy.SOURCE_MOUSE,
                    MouseRoutingPolicy.TOOL_TYPE_MOUSE, null, hoverStep, 0);
        }

        List<Step> steps = new ArrayList<>(4);
        String healReason = null;
        int mainIndex;
        int believed = known.getInjectedButtons();

        if (actionMasked == MouseRoutingPolicy.ACTION_DOWN) {
            // A repeated press of a button we still believe is held means its release was lost
            // (display teardown, focus grab, dropped injection). Without closing it the target never
            // sees another ACTION_DOWN, so clicks and drags silently stop working until a restart.
            if (believed != 0 && believed == buttons) {
                healReason = "duplicate-down";
                appendReleaseAndUp(steps, known, eventTime);
                believed = 0;
            }
            // Only the button that actually changed goes into actionButton: with two buttons held
            // (left+right) the bitmap and the changed button are not the same value.
            int changed = buttons & ~believed;
            int actionButton = changed != 0 ? changed : buttons;
            if (believed == 0) {
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_DOWN, buttons, 0, eventTime));
                steps.add(new Step(MouseRoutingPolicy.ACTION_BUTTON_PRESS, buttons, actionButton, eventTime));
            } else {
                // A second button pressed inside a running gesture: no second ACTION_DOWN, only the
                // announcement of the button that changed.
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_BUTTON_PRESS, buttons, actionButton,
                        resolveDownTime(known, hostDownTime, eventTime)));
            }
        } else if (actionMasked == MouseRoutingPolicy.ACTION_MOVE) {
            long downTime;
            if (buttons != 0 && believed == 0) {
                // The host is dragging but no DOWN ever reached the target: every MOVE would arrive
                // as a bare pointer move and the drag would do nothing.
                healReason = HEAL_DRAG_WITHOUT_DOWN;
                downTime = eventTime;
                steps.add(new Step(MouseRoutingPolicy.ACTION_DOWN, buttons, 0, downTime));
                steps.add(new Step(MouseRoutingPolicy.ACTION_BUTTON_PRESS, buttons, buttons, downTime));
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_MOVE, buttons, 0, downTime));
            } else if (buttons == 0 && believed != 0) {
                // The host reports nothing held while we still believe in a gesture: the release was
                // lost. Close it, then deliver the movement as the hover it really is instead of
                // feeding the target a drag it can never finish.
                healReason = "host-released";
                appendReleaseAndUp(steps, known, eventTime);
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_HOVER_MOVE, 0, 0, eventTime));
            } else {
                downTime = resolveDownTime(known, hostDownTime, eventTime);
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_MOVE, buttons, 0, downTime));
            }
        } else if (actionMasked == MouseRoutingPolicy.ACTION_UP) {
            long downTime = resolveDownTime(known, hostDownTime, eventTime);
            int released = believed & ~buttons;
            if (released == 0) released = believed != 0 ? believed : buttons;
            if (buttons == 0) {
                // The gesture ends here: the release announcement has to reach the target first.
                steps.add(new Step(MouseRoutingPolicy.ACTION_BUTTON_RELEASE, 0, released, downTime));
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_UP, 0, 0, downTime));
            } else {
                // Another button is still held: release one without cutting the drag short.
                mainIndex = steps.size();
                steps.add(new Step(MouseRoutingPolicy.ACTION_BUTTON_RELEASE, buttons, released, downTime));
            }
        } else { // ACTION_CANCEL
            long downTime = resolveDownTime(known, hostDownTime, eventTime);
            mainIndex = steps.size();
            steps.add(new Step(MouseRoutingPolicy.ACTION_CANCEL, 0, 0, downTime));
        }
        return new MouseInjectionPlan(false, MouseRoutingPolicy.SOURCE_MOUSE,
                MouseRoutingPolicy.TOOL_TYPE_MOUSE, healReason, steps, mainIndex);
    }

    private static long resolveDownTime(MouseInjectionState state, long hostDownTime, long eventTime) {
        long recorded = state.getGestureDownTime();
        if (recorded > 0L) return recorded;
        return hostDownTime > 0L ? hostDownTime : eventTime;
    }

    private static void appendReleaseAndUp(List<Step> steps, MouseInjectionState state, long eventTime) {
        int held = state.getInjectedButtons();
        if (held == 0) return;
        long downTime = state.getGestureDownTime() > 0L ? state.getGestureDownTime() : eventTime;
        steps.add(new Step(MouseRoutingPolicy.ACTION_BUTTON_RELEASE, 0, held, downTime));
        steps.add(new Step(MouseRoutingPolicy.ACTION_UP, 0, 0, downTime));
    }
}
