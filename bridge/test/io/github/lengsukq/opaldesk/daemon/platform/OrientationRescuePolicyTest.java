package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** Opt-in rescue decision for ROMs that swallow a followed app's orientation request. */
public class OrientationRescuePolicyTest {

    @Test
    public void mapsFixedOrientationsOntoAQuarterTurn() {
        assertEquals(1, OrientationRescuePolicy.requestedRotationForScreenOrientation(0));  // landscape
        assertEquals(1, OrientationRescuePolicy.requestedRotationForScreenOrientation(6));  // sensorLandscape
        assertEquals(1, OrientationRescuePolicy.requestedRotationForScreenOrientation(11)); // userLandscape
        assertEquals(0, OrientationRescuePolicy.requestedRotationForScreenOrientation(1));  // portrait
        assertEquals(0, OrientationRescuePolicy.requestedRotationForScreenOrientation(7));  // sensorPortrait
        assertEquals(0, OrientationRescuePolicy.requestedRotationForScreenOrientation(12)); // userPortrait
        assertEquals(3, OrientationRescuePolicy.requestedRotationForScreenOrientation(8));  // reverseLandscape
        assertEquals(2, OrientationRescuePolicy.requestedRotationForScreenOrientation(9));  // reversePortrait
    }

    @Test
    public void appsThatAcceptAnyDirectionAreNeverRescued() {
        assertEquals(-1, OrientationRescuePolicy.requestedRotationForScreenOrientation(-1)); // unspecified
        assertEquals(-1, OrientationRescuePolicy.requestedRotationForScreenOrientation(4));  // sensor
        assertEquals(-1, OrientationRescuePolicy.requestedRotationForScreenOrientation(10)); // fullSensor
        assertEquals(-1, OrientationRescuePolicy.requestedRotationForScreenOrientation(5));  // nosensor
        assertEquals(-1, OrientationRescuePolicy.requestedRotationForScreenOrientation(2));  // user
    }

    @Test
    public void rescuesOnlyAnAxisMismatchWhileFollowingTheApp() {
        assertEquals(OrientationRescuePolicy.REASON_REQUEST_IGNORED,
                OrientationRescuePolicy.rescueReason(
                        BridgeProtocol.ORIENTATION_FOLLOW_APP, 1, 0));
        assertEquals(OrientationRescuePolicy.REASON_REQUEST_IGNORED,
                OrientationRescuePolicy.rescueReason(
                        BridgeProtocol.ORIENTATION_FOLLOW_APP, 0, 1));
    }

    @Test
    public void sameAxisOrUnknownInformationIsNotRescued() {
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_FOLLOW_APP, 1, 3));
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_FOLLOW_APP, 0, 2));
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_FOLLOW_APP, 1, 1));
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_FOLLOW_APP, -1, 0));
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_FOLLOW_APP, 1, -1));
    }

    @Test
    public void pinnedModesHoldTheirDirectionOnPurpose() {
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_IGNORE, 1, 0));
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_LANDSCAPE, 0, 1));
        assertNull(OrientationRescuePolicy.rescueReason(BridgeProtocol.ORIENTATION_PORTRAIT, 1, 0));
        assertNull(OrientationRescuePolicy.rescueReason(99, 1, 0));
    }
}
