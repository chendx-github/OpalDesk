package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.After;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Cell-by-cell assertions of the per-app mouse semantics decision table
 * ({@link MouseScheme} × action × {@code buttonState} × in-flight gesture) plus the daemon-side
 * resolution rules of {@link MouseSchemeStore}.
 */
public class MouseSchemeDecisionTest {

    @After
    public void tearDown() {
        MouseSchemeStore.resetForTest();
    }

    private static boolean deliverAsTouch(MouseScheme scheme, int action, int buttons, boolean alreadyTouch) {
        return MouseRoutingPolicy.shouldDeliverMouseContactAsTouch(
                scheme, action, true, buttons, alreadyTouch);
    }

    /**
     * Hover, wheel, and the button announcements are never degraded in any grade: they only exist
     * for a real pointer, and every app that resolves a click through {@code actionButton} breaks
     * without them.
     */
    @Test
    public void passiveAndButtonActionsAreAlwaysRealMouse() {
        int[] passive = {
            MouseRoutingPolicy.ACTION_HOVER_ENTER,
            MouseRoutingPolicy.ACTION_HOVER_MOVE,
            MouseRoutingPolicy.ACTION_HOVER_EXIT,
            MouseRoutingPolicy.ACTION_SCROLL,
            MouseRoutingPolicy.ACTION_BUTTON_PRESS,
            MouseRoutingPolicy.ACTION_BUTTON_RELEASE,
        };
        for (MouseScheme scheme : MouseScheme.values()) {
            for (int action : passive) {
                for (int buttons : new int[]{0, MouseRoutingPolicy.BUTTON_PRIMARY, MouseRoutingPolicy.BUTTON_SECONDARY}) {
                    for (boolean alreadyTouch : new boolean[]{false, true}) {
                        assertFalse(scheme + "/action=" + action + "/btn=" + buttons,
                                deliverAsTouch(scheme, action, buttons, alreadyTouch));
                    }
                }
            }
        }
    }

    /** The full contact grid: every scheme × action × buttonState combination, both gesture states. */
    @Test
    public void contactGridMatchesTheReferenceSemantics() {
        int[] contacts = {
            MouseRoutingPolicy.ACTION_DOWN,
            MouseRoutingPolicy.ACTION_MOVE,
            MouseRoutingPolicy.ACTION_UP,
            MouseRoutingPolicy.ACTION_CANCEL,
        };
        int[] buttonStates = {
            0,
            MouseRoutingPolicy.BUTTON_PRIMARY,
            MouseRoutingPolicy.BUTTON_SECONDARY,
            MouseRoutingPolicy.BUTTON_PRIMARY | MouseRoutingPolicy.BUTTON_SECONDARY,
        };
        for (MouseScheme scheme : MouseScheme.values()) {
            for (int action : contacts) {
                for (int buttons : buttonStates) {
                    for (boolean alreadyTouch : new boolean[]{false, true}) {
                        boolean expected;
                        if (alreadyTouch) {
                            // A gesture never flips delivery halfway: it stays whatever it started as.
                            expected = true;
                        } else if ((buttons & ~MouseRoutingPolicy.BUTTON_PRIMARY) != 0) {
                            // Secondary/middle buttons stay real mice in every grade.
                            expected = false;
                        } else if (scheme == MouseScheme.REAL_MOUSE) {
                            expected = false;
                        } else if (scheme == MouseScheme.TOUCH_ONLY) {
                            expected = true;
                        } else {
                            // SCRCPY_TOUCH == scrcpy's Controller#injectTouch: only a fresh primary
                            // press becomes a finger; move/up inherit it through the gesture flag.
                            expected = action == MouseRoutingPolicy.ACTION_DOWN;
                        }
                        assertEquals(scheme + "/action=" + action + "/btn=" + buttons
                                        + "/alreadyTouch=" + alreadyTouch,
                                expected, deliverAsTouch(scheme, action, buttons, alreadyTouch));
                    }
                }
            }
        }
    }

    @Test
    public void nonMousePointersKeepTheirOwnSemantics() {
        for (MouseScheme scheme : MouseScheme.values()) {
            assertFalse(MouseRoutingPolicy.shouldDeliverMouseContactAsTouch(
                    scheme, MouseRoutingPolicy.ACTION_DOWN, false, MouseRoutingPolicy.BUTTON_PRIMARY, false));
        }
    }

    @Test
    public void defaultGradeIsRealMouseForEveryApp() {
        MouseSchemeStore.resetForTest();
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.getGlobalDefault());
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve("com.example.app"));
        // No package at all (Display 0 automation, unknown window) still resolves.
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve(null));
    }

    @Test
    public void perAppOverrideWinsOverTheGlobalDefault() {
        MouseSchemeStore.setGlobalDefault(MouseScheme.SCRCPY_TOUCH);
        MouseSchemeStore.put("com.example.touch", MouseScheme.TOUCH_ONLY);
        MouseSchemeStore.put("com.example.real", MouseScheme.REAL_MOUSE);

        assertEquals(MouseScheme.SCRCPY_TOUCH, MouseSchemeStore.resolve("com.example.other"));
        assertEquals(MouseScheme.TOUCH_ONLY, MouseSchemeStore.resolve("com.example.touch"));
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve("com.example.real"));

        MouseSchemeStore.clear("com.example.touch");
        assertEquals(MouseScheme.SCRCPY_TOUCH, MouseSchemeStore.resolve("com.example.touch"));
    }

    @Test
    public void replaceAllPayloadRoundTripsAndSkipsMalformedLines() {
        Map<String, MouseScheme> initial = new LinkedHashMap<>();
        initial.put("com.a", MouseScheme.SCRCPY_TOUCH);
        initial.put("com.b", MouseScheme.TOUCH_ONLY);
        MouseSchemeStore.replaceAll(initial);
        String payload = MouseSchemeStore.formatPayload();
        assertEquals("com.a=1\ncom.b=2", payload);

        Map<String, MouseScheme> parsed = MouseSchemeStore.parsePayload("com.a=0\n\nbroken\ncom.b=scrcpy\n=x\ncom.c");
        assertEquals(2, parsed.size());
        assertEquals(MouseScheme.REAL_MOUSE, parsed.get("com.a"));
        assertEquals(MouseScheme.SCRCPY_TOUCH, parsed.get("com.b"));
        assertNull(parsed.get("com.c"));

        MouseSchemeStore.replaceAll(parsed);
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve("com.a"));
        assertEquals(MouseScheme.SCRCPY_TOUCH, MouseSchemeStore.resolve("com.b"));
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve("com.c"));
    }

    @Test
    public void unknownWireCodesFallBackToRealMouse() {
        // A stale helper (or a newer one) must never leave a window without a defined semantics.
        assertEquals(MouseScheme.REAL_MOUSE, MouseScheme.fromWire(99));
        assertEquals(MouseScheme.REAL_MOUSE, MouseScheme.fromWire(-1));
        assertEquals(MouseScheme.SCRCPY_TOUCH, MouseScheme.fromWire(1));
        assertEquals(MouseScheme.TOUCH_ONLY, MouseScheme.fromWire(2));
        assertTrue(MouseScheme.parseName("touch") == MouseScheme.TOUCH_ONLY);
        assertEquals(MouseScheme.REAL_MOUSE, MouseScheme.parseName("garbage"));
        assertEquals(MouseScheme.REAL_MOUSE, MouseScheme.parseName(null));
    }
}
