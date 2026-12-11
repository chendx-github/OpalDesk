package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.Test;

import static io.github.lengsukq.opaldesk.daemon.input.MotionDriverArbitration.Driver.NATIVE;
import static io.github.lengsukq.opaldesk.daemon.input.MotionDriverArbitration.Driver.SYNTHESIZED;
import static io.github.lengsukq.opaldesk.daemon.input.MotionDriverArbitration.Verdict.ACCEPT;
import static io.github.lengsukq.opaldesk.daemon.input.MotionDriverArbitration.Verdict.CANCEL_THEN_ACCEPT;
import static io.github.lengsukq.opaldesk.daemon.input.MotionDriverArbitration.Verdict.DROP;
import static org.junit.Assert.assertEquals;

/**
 * Asserts the single-driver rule that keeps one physical click from being resolved twice while the
 * native MotionEvent parcel lane and the fork's synthesized plan lane are both available.
 */
public class MotionDriverArbitrationTest {

    @Test
    public void newContactClaimsAnIdleDisplayOnEitherLane() {
        assertEquals(ACCEPT, MotionDriverArbitration.decide(SYNTHESIZED, true, false, null));
        assertEquals(ACCEPT, MotionDriverArbitration.decide(NATIVE, true, false, null));
    }

    @Test
    public void sameLaneKeepsItsOwnContact() {
        assertEquals(ACCEPT, MotionDriverArbitration.decide(SYNTHESIZED, true, false, SYNTHESIZED));
        assertEquals(ACCEPT, MotionDriverArbitration.decide(SYNTHESIZED, false, false, SYNTHESIZED));
        assertEquals(ACCEPT, MotionDriverArbitration.decide(NATIVE, true, false, NATIVE));
        assertEquals(ACCEPT, MotionDriverArbitration.decide(NATIVE, false, false, NATIVE));
    }

    @Test
    public void continuationFromTheOtherLaneIsDroppedNotInjected() {
        // This is the double-trigger guard: a MOVE/UP that belongs to a contact the other lane
        // started never reaches the target, so the app cannot see two gesture drivers at once.
        assertEquals(DROP, MotionDriverArbitration.decide(SYNTHESIZED, false, false, NATIVE));
        assertEquals(DROP, MotionDriverArbitration.decide(NATIVE, false, false, SYNTHESIZED));
    }

    @Test
    public void newContactCancelsTheOtherLanesLiveContactInsteadOfJustDropping() {
        assertEquals(CANCEL_THEN_ACCEPT, MotionDriverArbitration.decide(SYNTHESIZED, true, false, NATIVE));
        assertEquals(CANCEL_THEN_ACCEPT, MotionDriverArbitration.decide(NATIVE, true, false, SYNTHESIZED));
    }

    @Test
    public void passiveActionsAreNeverArbitrated() {
        assertEquals(ACCEPT, MotionDriverArbitration.decide(SYNTHESIZED, false, true, NATIVE));
        assertEquals(ACCEPT, MotionDriverArbitration.decide(NATIVE, false, true, SYNTHESIZED));
    }

    @Test
    public void exactlyOneLaneMayDriveAContinuation() {
        for (MotionDriverArbitration.Driver liveOwner : new MotionDriverArbitration.Driver[]{SYNTHESIZED, NATIVE}) {
            MotionDriverArbitration.Verdict synthesized =
                    MotionDriverArbitration.decide(SYNTHESIZED, false, false, liveOwner);
            MotionDriverArbitration.Verdict nativeLane =
                    MotionDriverArbitration.decide(NATIVE, false, false, liveOwner);
            int accepted = (synthesized == ACCEPT ? 1 : 0) + (nativeLane == ACCEPT ? 1 : 0);
            assertEquals("exactly one lane may drive a continuation of " + liveOwner, 1, accepted);
            assertEquals(ACCEPT, liveOwner == SYNTHESIZED ? synthesized : nativeLane);
            assertEquals(DROP, liveOwner == SYNTHESIZED ? nativeLane : synthesized);
        }
    }
}
