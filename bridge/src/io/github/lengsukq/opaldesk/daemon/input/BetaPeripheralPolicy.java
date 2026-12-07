package io.github.lengsukq.opaldesk.daemon.input;

import android.view.InputDevice;

/** Conservative, opt-in classification; never takes ownership of an existing keyboard or mouse. */
final class BetaPeripheralPolicy {
    enum Kind { NONE, TABLET, GAMEPAD }

    static Kind classify(String name, int sources, int keyboardType, boolean virtual,
            boolean external, boolean absolutePenAxes) {
        if (virtual || !external || (name != null && name.startsWith("OpalDesk Virtual"))
                || has(sources, InputDevice.SOURCE_MOUSE)
                || has(sources, InputDevice.SOURCE_MOUSE_RELATIVE)
                || has(sources, InputDevice.SOURCE_TRACKBALL)
                || has(sources, InputDevice.SOURCE_TOUCHPAD)
                || keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                || MouseRoutingPolicy.shouldRouteDevice(name, sources, keyboardType, virtual, external)) {
            return Kind.NONE;
        }
        boolean pen = has(sources, InputDevice.SOURCE_STYLUS) && absolutePenAxes;
        boolean gamepad = has(sources, InputDevice.SOURCE_GAMEPAD) || has(sources, InputDevice.SOURCE_JOYSTICK);
        if (pen == gamepad) return Kind.NONE;
        return pen ? Kind.TABLET : Kind.GAMEPAD;
    }

    static boolean has(int sources, int source) {
        return (sources & source) == source;
    }

    static int target(Kind kind, boolean active, int outerDisplay, int focusedDisplay) {
        if (!active || kind == Kind.NONE) return -1;
        if (kind == Kind.TABLET && outerDisplay > 0) return outerDisplay;
        return focusedDisplay > 0 ? focusedDisplay : -1;
    }

    static boolean validDescriptor(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}");
    }

    static boolean canBind(Integer associatedDisplayId) {
        return associatedDisplayId != null && associatedDisplayId <= 0;
    }

    static boolean shouldListen(boolean enabled, boolean sessionActive) {
        return enabled && sessionActive;
    }

    static boolean acceptsSnapshot(long previous, long incoming) {
        return incoming > previous;
    }
}
