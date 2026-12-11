package io.github.lengsukq.opaldesk.daemon.input;

/**
 * Arbitration between the two daemon-side motion lanes that can drive the same window: the
 * synthesized plan lane ({@code PerDisplayInputRouter.injectWindowMotion}, {@link MouseScheme}
 * grades, button companions and self-heal) and the native MotionEvent parcel lane
 * ({@code TX_INJECT_NATIVE_WINDOW_MOTION} into {@code injectNativeWindowMotion}).
 *
 * <p>Rule: a live contact has exactly one driver. Its {@code ACTION_DOWN} claims the display and
 * only that driver may emit the contact's continuation and terminal edge; the other lane's
 * continuation is dropped instead of injected. That is what keeps one physical click from being
 * resolved twice (once as a synthesized DOWN/UP pair and once as the app's own parcel edge).
 *
 * <p>A new {@code ACTION_DOWN} always wins: the live contact of the other lane is cancelled first
 * ({@link Verdict#CANCEL_THEN_ACCEPT}), because a cancel is the only edge a target cannot mistake
 * for a click. Passive actions (hover, wheel) carry no contact and are never arbitrated.
 *
 * <p>A continuation with no live contact at all is not this table's decision — the caller drops it
 * with its own reason, because the plan lane may still rebuild a missing {@code ACTION_DOWN}.
 * Pure and framework-free so the whole driver × edge table is asserted in plain JUnit.
 */
final class MotionDriverArbitration {

    /** Who is delivering a contact into one display. */
    enum Driver {
        /** Our per-app grading path ({@code injectWindowMotion}). */
        SYNTHESIZED,
        /** Upstream's raw parcel path ({@code injectNativeWindowMotion}). */
        NATIVE
    }

    /** What the incoming edge may do given the live contact's driver. */
    enum Verdict {
        ACCEPT,
        DROP,
        CANCEL_THEN_ACCEPT
    }

    private MotionDriverArbitration() {}

    /**
     * @param incoming     the lane that is about to inject
     * @param startsContact {@code true} for {@code ACTION_DOWN}
     * @param passive      hover / wheel: carries no contact, so it owns nothing
     * @param liveOwner    the lane that owns the display's live contact, {@code null} when there is none
     */
    static Verdict decide(Driver incoming, boolean startsContact, boolean passive, Driver liveOwner) {
        if (passive) return Verdict.ACCEPT;
        if (liveOwner == null) return Verdict.ACCEPT;
        if (liveOwner == incoming) return Verdict.ACCEPT;
        return startsContact ? Verdict.CANCEL_THEN_ACCEPT : Verdict.DROP;
    }
}
