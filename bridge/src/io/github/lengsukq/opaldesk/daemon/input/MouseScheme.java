package io.github.lengsukq.opaldesk.daemon.input;

/**
 * How an injected physical-mouse contact is delivered into a window's {@code VirtualDisplay}.
 *
 * <p>Three grades, mirroring the reference implementation ({@code macdesk InputInjector#mouse}):
 *
 * <ul>
 *   <li>{@link #REAL_MOUSE} (default) — every left-button press / drag / release is a real
 *       {@code SOURCE_MOUSE} contact with a consistent {@code buttonState}/{@code actionButton};
 *       apps that implement drag semantics for a mouse (list scrolling, text selection, drawing
 *       canvases, remote-desktop viewers) see a mouse, not a finger.</li>
 *   <li>{@link #SCRCPY_TOUCH} — scrcpy's {@code Controller#injectTouch} semantics: a primary-button
 *       press / drag / release becomes {@code SOURCE_TOUCHSCREEN} + {@code TOOL_TYPE_FINGER} with
 *       {@code buttonState} cleared. Hover, wheel, and secondary buttons stay real mouse events.</li>
 *   <li>{@link #TOUCH_ONLY} — the same degradation for every contact action, including a contact
 *       that still reports a secondary button.</li>
 * </ul>
 *
 * <p>Kept free of {@code android.*} so the whole decision table runs in plain JUnit.
 */
public enum MouseScheme {
    REAL_MOUSE(0),
    SCRCPY_TOUCH(1),
    TOUCH_ONLY(2);

    /** Wire code shared with {@code BridgeProtocol.MOUSE_SCHEME_*} on both sides. */
    private final int wire;

    MouseScheme(int wire) {
        this.wire = wire;
    }

    public int wire() {
        return wire;
    }

    /**
     * Decodes a wire code. Unknown/garbage codes fall back to {@link #REAL_MOUSE} so a stale or
     * newer helper can never leave a window without a defined mouse semantics.
     */
    public static MouseScheme fromWire(int wire) {
        for (MouseScheme scheme : values()) {
            if (scheme.wire == wire) return scheme;
        }
        return REAL_MOUSE;
    }

    /** Parses the {@code pkg=scheme} payload used by the replace-all sync. */
    public static MouseScheme parseName(String name) {
        if (name == null) return REAL_MOUSE;
        switch (name.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "scrcpy":
            case "scrcpy_touch":
                return SCRCPY_TOUCH;
            case "touch":
            case "touch_only":
                return TOUCH_ONLY;
            default:
                return REAL_MOUSE;
        }
    }
}
