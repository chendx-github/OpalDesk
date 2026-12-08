package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

/**
 * Pure JVM-testable policy for the three per-app orientation semantics of a managed VirtualDisplay.
 *
 * <p>Why this exists: {@code ignoreOrientationRequest=true} plus the absence of
 * {@code VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT (1<<7)} means a hosted app's
 * {@code setRequestedOrientation(LANDSCAPE)} can never rotate its own VirtualDisplay — that is the
 * stable desktop behavior OpalDesk shipped and remains the default ({@link BridgeProtocol#ORIENTATION_IGNORE}).
 * "Follow the app" needs both halves of the platform contract: the flag on the display <em>and</em>
 * {@code ignoreOrientationRequest=false}. Forcing a direction needs the two {@code cmd window} calls —
 * releasing it needs <em>both</em> {@code fixed-to-user-rotation default} and {@code user-rotation free},
 * otherwise the platform keeps the direction pinned to the last user lock.
 */
public final class DisplayOrientationPolicy {
    /** {@code cmd window fixed-to-user-rotation -d <id>} values. */
    public static final String FIXED_TO_USER_ROTATION_DEFAULT = "default";
    public static final String FIXED_TO_USER_ROTATION_ENABLED = "enabled";

    private DisplayOrientationPolicy() {}

    /** Adds {@code VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT} only when the app drives orientation. */
    public static int vdFlagsForMode(int baseFlags, int mode) {
        if (BridgeProtocol.normalizeOrientationMode(mode) != BridgeProtocol.ORIENTATION_FOLLOW_APP) {
            return baseFlags;
        }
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
