package io.github.lengsukq.opaldesk.daemon.input;

/**
 * Daemon-side opt-in switches that are not part of the helper↔daemon protocol yet.
 *
 * <p>Read from Android system properties so a build can be exercised on a device without a new
 * {@code BridgeProtocol} transaction code: {@code adb shell setprop persist.opaldesk.<name> 1}.
 * Every switch defaults to the current shipping behavior when the property is absent, unreadable,
 * or the platform hides {@code android.os.SystemProperties}.
 */
public final class DaemonInputToggles {
    /** {@code 1} enables the supplemental {@code ACTION_BUTTON_PRESS}/{@code RELEASE} injection. */
    public static final String PROP_SUPPLEMENT_BUTTON_PRESS = "persist.opaldesk.supplement_button_press";

    private static volatile Boolean supplementButtonPress;

    private DaemonInputToggles() {}

    /** Cached because it is consulted for every injected mouse event. */
    public static boolean supplementMouseButtonPress() {
        Boolean cached = supplementButtonPress;
        if (cached == null) {
            cached = readBooleanProperty(PROP_SUPPLEMENT_BUTTON_PRESS);
            supplementButtonPress = cached;
        }
        return cached;
    }

    /** Test/override hook: forces the value without touching system properties. */
    public static void setSupplementMouseButtonPress(boolean enabled) {
        supplementButtonPress = enabled;
    }

    private static boolean readBooleanProperty(String name) {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            Object value = props.getMethod("get", String.class, String.class).invoke(null, name, "0");
            if (value instanceof String) {
                String text = ((String) value).trim();
                return "1".equals(text) || "true".equalsIgnoreCase(text);
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            // Plain JVM unit tests and OEM ROMs without the hidden class: keep the default.
        }
        return false;
    }
}
