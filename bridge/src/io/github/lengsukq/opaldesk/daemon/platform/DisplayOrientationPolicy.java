package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

/**
 * Pure JVM-testable policy for the three per-app orientation semantics of a managed VirtualDisplay.
 *
 * <p>Why this exists: the two halves of Android's platform contract live in different lifetimes.
 * {@code VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT (1<<7)} is read when the display is <em>created</em>
 * and can never be added afterwards, while {@code ignoreOrientationRequest} and the two
 * {@code cmd window} calls are pure runtime switches. So the flag is unconditional ({@link #vdFlags})
 * and the orientation mode is applied at runtime only: a hosted app's
 * {@code setRequestedOrientation(LANDSCAPE)} rotates the display exactly when the mode left
 * {@code ignoreOrientationRequest=false}. Releasing a forced direction needs <em>both</em>
 * {@code fixed-to-user-rotation default} and {@code user-rotation free}, otherwise the platform keeps
 * the direction pinned to the last user lock.
 */
public final class DisplayOrientationPolicy {
    /** {@code cmd window fixed-to-user-rotation -d <id>} values. */
    public static final String FIXED_TO_USER_ROTATION_DEFAULT = "default";
    public static final String FIXED_TO_USER_ROTATION_ENABLED = "enabled";

    private DisplayOrientationPolicy() {}

    /**
     * Creation flags for <em>every</em> managed VirtualDisplay: always rotation-capable.
     *
     * <p>Why unconditional: the flag is consumed by the platform while the display is created, so a
     * display created without it can never be rotated by an app request afterwards. Adding it on a
     * live display after the user switched to "follow the app" is inert — {@code Display#getRotation()}
     * stays {@code 0} forever (device-verified on the sibling reference implementation: the app's
     * request is swallowed whole) — and re-creating the display to pick the flag up would migrate the
     * task back onto Display 0, which breaks the never-recreate invariant.
     *
     * <p>Why harmless for the pinned modes: the flag only <em>permits</em> content-driven rotation, it
     * never asks for it. The pinned modes keep the platform from ever asking:
     * {@link #shouldIgnoreOrientationRequest} is {@code true} for them, and the forced directions add
     * the explicit {@code user-rotation lock} of {@link #rotationCommands}, so the display stays put.
     */
    public static int vdFlags(int baseFlags) {
        return baseFlags | BridgeProtocol.VD_FLAG_ROTATES_WITH_CONTENT;
    }

    /** Only "follow the app" lets the platform rotate the display on request. */
    public static boolean shouldIgnoreOrientationRequest(int mode) {
        return BridgeProtocol.normalizeOrientationMode(mode) != BridgeProtocol.ORIENTATION_FOLLOW_APP;
    }

    /** Platform {@code user-rotation lock} value: {@code 1} landscape, {@code 0} portrait, {@code -1} free. */
    public static int rotationLockValue(int mode) {
        switch (BridgeProtocol.normalizeOrientationMode(mode)) {
            case BridgeProtocol.ORIENTATION_LANDSCAPE: return 1;
            case BridgeProtocol.ORIENTATION_PORTRAIT: return 0;
            default: return -1;
        }
    }

    /**
     * Commands that pin or release this display's direction, or {@code null} when the mode must not
     * touch platform rotation at all (the legacy "ignore" mode).
     *
     * <p>Both commands are always emitted together: {@code user-rotation lock} alone is overridden by
     * the app, and {@code free} alone leaves the previous {@code fixed-to-user-rotation enabled} pin in
     * place.
     */
    public static String[][] rotationCommands(int displayId, int mode) {
        int normalized = BridgeProtocol.normalizeOrientationMode(mode);
        if (normalized == BridgeProtocol.ORIENTATION_IGNORE || displayId <= 0) return null;
        int lock = rotationLockValue(normalized);
        String fixed = (lock < 0) ? FIXED_TO_USER_ROTATION_DEFAULT : FIXED_TO_USER_ROTATION_ENABLED;
        String userRotation = (lock < 0) ? "free" : ("lock " + lock);
        return new String[][]{
                {"cmd", "window", "fixed-to-user-rotation", "-d", String.valueOf(displayId), fixed},
                {"cmd", "window", "user-rotation", "-d", String.valueOf(displayId), userRotation},
        };
    }

    /**
     * Commands that un-rotate a display a previous "follow the app" session left rotated, or
     * {@code null} when there is nothing to undo.
     *
     * <p>Returning {@code ignoreOrientationRequest} to {@code true} only stops the platform from
     * following further app requests; it does not turn an already rotated display back. Leaving it
     * turned would keep the committed unrotated buffer sideways once the client stops correcting for
     * the rotation. The forced directions need no reset — {@link #rotationCommands} already emits their
     * own {@code user-rotation lock} — so only the untouched legacy mode gets this.
     */
    public static String[][] rotationResetCommands(int displayId, int mode, int observedRotation) {
        if (displayId <= 0) return null;
        if (BridgeProtocol.normalizeOrientationMode(mode) != BridgeProtocol.ORIENTATION_IGNORE) return null;
        if (observedRotation <= 0) return null;
        return new String[][]{
                {"cmd", "window", "fixed-to-user-rotation", "-d", String.valueOf(displayId),
                        FIXED_TO_USER_ROTATION_ENABLED},
                {"cmd", "window", "user-rotation", "-d", String.valueOf(displayId), "lock 0"},
        };
    }

    /**
     * Rotation-driven geometry freeze: while a followed VirtualDisplay is rotated, its size must stay
     * derived from the unrotated (portrait) geometry. Recomputing it from the now landscape host frame
     * changes bounds, which makes the platform reset rotation and bounce back — an oscillation loop.
     */
    public static boolean shouldFreezeGeometry(int mode, int displayRotation) {
        return BridgeProtocol.normalizeOrientationMode(mode) == BridgeProtocol.ORIENTATION_FOLLOW_APP
                && isQuarterTurnLandscape(displayRotation);
    }

    public static boolean isQuarterTurnLandscape(int displayRotation) {
        return (displayRotation & 1) == 1;
    }
}
