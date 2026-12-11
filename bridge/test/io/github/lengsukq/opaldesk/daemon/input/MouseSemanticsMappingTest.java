package io.github.lengsukq.opaldesk.daemon.input;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Asserts the fork-grade × upstream-boolean table in {@link MouseSemanticsMapping} and that
 * upstream's booleans can never become the source of truth for a window's grade.
 */
public class MouseSemanticsMappingTest {

    @After
    public void tearDown() {
        MouseSchemeStore.resetForTest();
        DaemonInputToggles.resetForTest();
    }

    @Test
    public void gradeProjectsOntoUpstreamCompatibilityBoolean() {
        assertFalse(MouseSemanticsMapping.compatibilityOf(MouseScheme.REAL_MOUSE));
        assertTrue(MouseSemanticsMapping.compatibilityOf(MouseScheme.SCRCPY_TOUCH));
        assertTrue(MouseSemanticsMapping.compatibilityOf(MouseScheme.TOUCH_ONLY));
    }

    @Test
    public void upstreamCompatibilityBooleanDecodesToCoarseGrade() {
        assertEquals(MouseScheme.REAL_MOUSE, MouseSemanticsMapping.fromCompatibility(false));
        assertEquals(MouseScheme.SCRCPY_TOUCH, MouseSemanticsMapping.fromCompatibility(true));
    }

    @Test
    public void encodeThenDecodeRoundTripsExceptForTouchOnly() {
        // TOUCH_ONLY is strictly richer than upstream's boolean, so it projects to "degraded" and
        // decodes back as the coarse SCRCPY_TOUCH — the only documented lossy cell.
        for (MouseScheme grade : MouseScheme.values()) {
            MouseScheme roundTripped = MouseSemanticsMapping.fromCompatibility(
                    MouseSemanticsMapping.compatibilityOf(grade));
            MouseScheme expected = (grade == MouseScheme.TOUCH_ONLY) ? MouseScheme.SCRCPY_TOUCH : grade;
            assertEquals(grade + " round-trip", expected, roundTripped);
        }
    }

    @Test
    public void decodingUpstreamBooleanNeverChangesTheStoreOrDefault() {
        MouseSchemeStore.resetForTest();
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve("com.example.app"));
        // Reading a legacy "touch compatibility on" state is a pure projection: it must not degrade
        // the windows of a helper that has not pushed a grade.
        MouseSemanticsMapping.fromCompatibility(true);
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.getGlobalDefault());
        assertEquals(MouseScheme.REAL_MOUSE, MouseSchemeStore.resolve("com.example.app"));
        // A pushed grade still wins over the boolean in the other direction.
        MouseSchemeStore.put("com.example.app", MouseScheme.SCRCPY_TOUCH);
        assertTrue(MouseSemanticsMapping.compatibilityOf(MouseSchemeStore.resolve("com.example.app")));
        assertFalse(MouseSemanticsMapping.compatibilityOf(MouseSchemeStore.resolve("com.other.app")));
    }

    @Test
    public void nativeParcelLaneIsEligibleOnlyForRealMouse() {
        assertTrue(MouseSemanticsMapping.allowsNativeMouseContact(MouseScheme.REAL_MOUSE));
        assertFalse(MouseSemanticsMapping.allowsNativeMouseContact(MouseScheme.SCRCPY_TOUCH));
        assertFalse(MouseSemanticsMapping.allowsNativeMouseContact(MouseScheme.TOUCH_ONLY));
        // Unknown grade means the shipping default, exactly like MouseScheme.fromWire.
        assertTrue(MouseSemanticsMapping.allowsNativeMouseContact(null));
    }

    @Test
    public void nativeParcelLaneRequiresExplicitOptIn() {
        // Shipping default: the fork's own injection path is the only lane. Nothing in the merge may
        // flip this without an explicit device switch.
        DaemonInputToggles.resetForTest();
        assertFalse(DaemonInputToggles.nativeMotionPassthrough());
        DaemonInputToggles.setNativeMotionPassthrough(true);
        assertTrue(DaemonInputToggles.nativeMotionPassthrough());
    }
}
