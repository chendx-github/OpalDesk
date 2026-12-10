package io.github.lengsukq.opaldesk.daemon.input;

/**
 * What a window's target is believed to be holding, per display, for the injected mouse stream.
 *
 * <p>This is mirror state, not truth: the host's {@code buttonState} is authoritative. A lost
 * {@code ACTION_UP} would otherwise leave the target believing a button is still down forever
 * (no further {@code ACTION_DOWN} ever reaches it, so clicks and drags stop working until the app
 * restarts). {@link MouseInjectionPlan} compares this belief with the host's real button state on
 * every event and emits the repair sequence; this class only records what was actually injected.
 */
public final class MouseInjectionState {
    private volatile int injectedButtons;
    private volatile long gestureDownTime;

    /** Buttons the target currently believes are held ({@code 0} = nothing). */
    public int getInjectedButtons() {
        return injectedButtons;
    }

    /** {@code downTime} of the gesture the target is currently in ({@code 0} = none). */
    public long getGestureDownTime() {
        return gestureDownTime;
    }

    /**
     * Records the delivered (last) step of a plan after it was injected successfully.
     *
     * <p>Only successful injections are recorded: mirroring a dropped event is exactly how the
     * belief becomes wrong in the first place.
     */
    public void record(int action, int buttonState, long downTime) {
        if (action == MouseRoutingPolicy.ACTION_UP
                || action == MouseRoutingPolicy.ACTION_CANCEL
                || action == MouseRoutingPolicy.ACTION_HOVER_MOVE) {
            reset();
            return;
        }
        if (action == MouseRoutingPolicy.ACTION_DOWN) gestureDownTime = downTime;
        injectedButtons = Math.max(0, buttonState);
    }

    public void reset() {
        injectedButtons = 0;
        gestureDownTime = 0L;
    }
}
