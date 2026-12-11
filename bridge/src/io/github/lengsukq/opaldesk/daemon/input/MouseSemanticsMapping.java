package io.github.lengsukq.opaldesk.daemon.input;

/**
 * Compatibility mapping between this fork's three mouse grades ({@link MouseScheme}) and the two
 * booleans upstream's protocol carried ({@code DaemonStatus.mouseTouchCompatibility} and
 * {@code DaemonStatus.nativeMotionPassthrough}).
 *
 * <p>The grade is the only source of truth for how a contact is injected: it is a superset (it also
 * expresses {@link MouseScheme#TOUCH_ONLY} and per-app overrides), so upstream's boolean is only
 * ever <em>derived</em> from a grade. Decoding the boolean alone can never pick a grade for a
 * window — in particular it can never move a window off the shipping default
 * {@link MouseScheme#REAL_MOUSE}, and it cannot re-decide a window whose grade the helper pushed.
 *
 * <pre>
 * grade        -&gt; mouseTouchCompatibility   nativeMotionPassthrough (daemon opted in)
 * REAL_MOUSE      false                      eligible
 * SCRCPY_TOUCH    true                       not eligible
 * TOUCH_ONLY      true                       not eligible
 *
 * mouseTouchCompatibility -&gt; grade (decode only; lossy: {@code true} means "some degradation")
 * false                      REAL_MOUSE
 * true                       SCRCPY_TOUCH
 * </pre>
 *
 * <p>Kept free of {@code android.*} so the table above is asserted in plain JUnit.
 */
final class MouseSemanticsMapping {
    private MouseSemanticsMapping() {}

    /** Projects a grade onto upstream's {@code mouseTouchCompatibility}: any degradation means true. */
    static boolean compatibilityOf(MouseScheme grade) {
        return grade != null && grade != MouseScheme.REAL_MOUSE;
    }

    /**
     * Decodes upstream's {@code mouseTouchCompatibility}.
     *
     * <p>Read-direction only: use it to interpret state that arrived from an upstream-shaped client,
     * never to override {@link MouseSchemeStore#resolve(String)}.
     */
    static MouseScheme fromCompatibility(boolean mouseTouchCompatibility) {
        return mouseTouchCompatibility ? MouseScheme.SCRCPY_TOUCH : MouseScheme.REAL_MOUSE;
    }

    /**
     * Projects a grade onto upstream's {@code nativeMotionPassthrough}: a raw MotionEvent parcel is
     * delivered unchanged, so only a window that needs no rewriting may use that lane.
     */
    static boolean allowsNativeMouseContact(MouseScheme grade) {
        return grade == null || grade == MouseScheme.REAL_MOUSE;
    }
}
