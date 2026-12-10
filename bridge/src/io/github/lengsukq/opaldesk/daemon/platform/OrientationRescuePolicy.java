package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

/**
 * Pure JVM-testable decision for the last-resort "this ROM ignored the app's orientation request"
 * rescue path, plus the {@code ActivityInfo.SCREEN_ORIENTATION_*} → {@code Surface.ROTATION_*}
 * mapping its probe needs.
 *
 * <p>Why a rescue exists at all: {@link DisplayOrientationPolicy#vdFlags} makes every VirtualDisplay
 * rotation-capable from creation, which is what actually lets the platform rotate it. A ROM that
 * caches the display flags at creation time can still swallow the request, and the only thing left
 * to try is what a user would do by hand — restart the app on a freshly created display. That costs
 * the app's state, so it must never fire on a mere mode switch: it fires only when the app's own
 * declared orientation and the platform's rotation disagree on the axis (portrait vs landscape) after
 * the switch had time to take effect, at most once per window.
 */
public final class OrientationRescuePolicy {
    /** Disagreement on the axis only: 90° vs 270° are both landscape and need no rescue. */
    public static final String REASON_REQUEST_IGNORED = "request-ignored";

    private OrientationRescuePolicy() {}

    /**
     * The rotation {@code screenOrientation} asks the platform for, or {@code -1} when the app accepts
     * any direction ({@code unspecified}/{@code sensor}/{@code fullSensor}/…).
     *
     * <p>Values are {@code android.content.pm.ActivityInfo.SCREEN_ORIENTATION_*} constants; a
     * VirtualDisplay is created with the committed (portrait) geometry, so "landscape" maps onto
     * {@code ROTATION_90} and "portrait" onto {@code ROTATION_0}.
     */
    public static int requestedRotationForScreenOrientation(int screenOrientation) {
        switch (screenOrientation) {
            case 0:   // SCREEN_ORIENTATION_LANDSCAPE
            case 6:   // SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            case 11:  // SCREEN_ORIENTATION_USER_LANDSCAPE
                return 1;
            case 1:   // SCREEN_ORIENTATION_PORTRAIT
            case 7:   // SCREEN_ORIENTATION_SENSOR_PORTRAIT
            case 12:  // SCREEN_ORIENTATION_USER_PORTRAIT
                return 0;
            case 8:   // SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                return 3;
            case 9:   // SCREEN_ORIENTATION_REVERSE_PORTRAIT
                return 2;
            default:
                return -1;
        }
    }

    /**
     * {@code REASON_REQUEST_IGNORED} when the platform is demonstrably not honouring a requested
     * direction, {@code null} when there is nothing to rescue.
     *
     * @param orientationMode {@code BridgeProtocol.ORIENTATION_*} of the window under test
     * @param requestedRotation the app's requested {@code Surface.ROTATION_*}, or {@code -1} unknown
     * @param observedRotation {@code Display#getRotation()} of the window's VirtualDisplay, or {@code -1}
     *     when the display is gone
     */
    public static String rescueReason(int orientationMode, int requestedRotation, int observedRotation) {
        if (BridgeProtocol.normalizeOrientationMode(orientationMode) != BridgeProtocol.ORIENTATION_FOLLOW_APP) {
            // Pinned modes hold the direction on purpose: a disagreement is the feature, not a bug.
            return null;
        }
        if (requestedRotation < 0 || observedRotation < 0) return null;
        boolean wantsLandscape = (requestedRotation & 1) == 1;
        boolean isLandscape = (observedRotation & 1) == 1;
        return (wantsLandscape == isLandscape) ? null : REASON_REQUEST_IGNORED;
    }
}
