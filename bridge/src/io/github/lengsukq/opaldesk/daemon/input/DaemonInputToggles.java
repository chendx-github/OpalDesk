package io.github.lengsukq.opaldesk.daemon.input;

/**
 * Daemon-side opt-in switches that are not part of the helper↔daemon protocol.
 *
 * <p>Read from Android system properties so a build can be exercised on a device without a new
 * {@code BridgeProtocol} transaction code: {@code adb shell setprop persist.opaldesk.<name> 1}.
 * Every switch defaults to the current shipping behavior when the property is absent, unreadable,
 * or the platform hides {@code android.os.SystemProperties}.
 */
public final class DaemonInputToggles {
    /**
     * {@code 1} suppresses the {@code ACTION_BUTTON_PRESS}/{@code RELEASE} companion that
     * {@link MouseScheme#REAL_MOUSE} injects around a real mouse contact.
     *
     * <p>Defaults to {@code 0} (companion injected): a target that resolves a click through
     * {@code actionButton} — every {@code ACTION_BUTTON_PRESS}-based {@code auxclick} handler,
     * WebView/Chrome, and the {@code BUTTON_RELEASE}-driven drag end of remote-desktop viewers —
     * never sees a click without it. The property exists as a one-line device A/B for an OEM ROM
     * that mis-tracks the synthesized companion.
     */
    public static final String PROP_SUPPRESS_BUTTON_PRESS = "persist.opaldesk.suppress_mouse_button_press";

    /**
     * {@code 1} switches the daemon to upstream's native MotionEvent parcel lane
     * ({@code TX_INJECT_NATIVE_WINDOW_MOTION}) and makes {@code DaemonStatus.nativeMotionPassthrough}
     * report it.
     *
     * <p>Defaults to {@code 0}: the fork's own per-display injection path stays the only lane, so a
     * helper that supports raw parcels cannot silently take over the clicks and drags the fork
     * synthesizes (and grades) itself. Only {@link MouseScheme#REAL_MOUSE} windows are eligible even
     * when it is on, because a raw parcel cannot express a degraded grade.
     */
    public static final String PROP_NATIVE_MOTION_PASSTHROUGH = "persist.opaldesk.native_motion_passthrough";

    private static volatile Boolean suppressButtonPress;
    private static volatile Boolean nativeMotionPassthrough;

    private DaemonInputToggles() {}

    /** Cached because it is consulted for every injected mouse event. */
    public static boolean suppressMouseButtonPress() {
        Boolean cached = suppressButtonPress;
        if (cached == null) {
            cached = readBooleanProperty(PROP_SUPPRESS_BUTTON_PRESS);
            suppressButtonPress = cached;
        }
        return cached;
    }

    /** Test/override hook: forces the value without touching system properties. */
    public static void setSuppressMouseButtonPress(boolean suppressed) {
        suppressButtonPress = suppressed;
    }

    /** Cached because every native-parcel injection asks for it. */
    public static boolean nativeMotionPassthrough() {
        Boolean cached = nativeMotionPassthrough;
        if (cached == null) {
            cached = readBooleanProperty(PROP_NATIVE_MOTION_PASSTHROUGH);
            nativeMotionPassthrough = cached;
        }
        return cached;
    }

    /** Test/override hook: forces the value without touching system properties. */
    public static void setNativeMotionPassthrough(boolean enabled) {
        nativeMotionPassthrough = enabled;
    }

    /** Test hook: forgets the cached values so the next read consults the system properties again. */
    static void resetForTest() {
        suppressButtonPress = null;
        nativeMotionPassthrough = null;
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
