package io.github.lengsukq.opaldesk.daemon.input;

import android.view.InputDevice;
import org.junit.Test;
import static org.junit.Assert.*;
import static io.github.lengsukq.opaldesk.daemon.input.BetaPeripheralPolicy.Kind.*;

public class BetaPeripheralPolicyTest {
    @Test public void identifiesOnlyDedicatedExternalDevices() {
        assertEquals(TABLET, BetaPeripheralPolicy.classify("Tablet", InputDevice.SOURCE_STYLUS, 0, false, true, true));
        assertEquals(GAMEPAD, BetaPeripheralPolicy.classify("Pad", InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK, 1, false, true, false));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Built-in pen", InputDevice.SOURCE_STYLUS, 0, false, false, true));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Pen buttons", InputDevice.SOURCE_STYLUS, 0, false, true, false));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Hybrid", InputDevice.SOURCE_STYLUS | InputDevice.SOURCE_MOUSE, 0, false, true, true));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Keyboard", InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_KEYBOARD, InputDevice.KEYBOARD_TYPE_ALPHABETIC, false, true, false));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Virtual", InputDevice.SOURCE_GAMEPAD, 0, true, true, false));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Touchscreen", InputDevice.SOURCE_TOUCHSCREEN, 0, false, true, true));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Mouse", InputDevice.SOURCE_MOUSE, 0, false, true, false));
        assertEquals(NONE, BetaPeripheralPolicy.classify("Relative pointer", InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_MOUSE_RELATIVE, 0, false, true, false));
    }

    @Test public void staleLifecycleSnapshotsCannotReactivateAClosedSession() {
        assertTrue(BetaPeripheralPolicy.acceptsSnapshot(100, 101));
        assertFalse(BetaPeripheralPolicy.acceptsSnapshot(101, 100));
        assertFalse(BetaPeripheralPolicy.acceptsSnapshot(101, 101));
    }

    @Test public void targetNeverUsesHostDisplayAndRequiresActiveDex() {
        assertEquals(-1, BetaPeripheralPolicy.target(TABLET, false, 5, 8));
        assertEquals(5, BetaPeripheralPolicy.target(TABLET, true, 5, 8));
        assertEquals(8, BetaPeripheralPolicy.target(TABLET, true, 0, 8));
        assertEquals(8, BetaPeripheralPolicy.target(GAMEPAD, true, 5, 8));
        assertEquals(-1, BetaPeripheralPolicy.target(GAMEPAD, true, 5, 0));
        assertEquals(-1, BetaPeripheralPolicy.target(NONE, true, 5, 8));
        assertTrue(BetaPeripheralPolicy.validDescriptor("ab12cd34"));
        assertFalse(BetaPeripheralPolicy.validDescriptor("a\nb"));
    }

    @Test public void neverOverwritesExistingExternalAssociation() {
        assertTrue(BetaPeripheralPolicy.canBind(-1));
        assertTrue(BetaPeripheralPolicy.canBind(0));
        assertFalse(BetaPeripheralPolicy.canBind(8));
        assertFalse(BetaPeripheralPolicy.canBind(null));
    }

    @Test public void listeningRequiresExplicitOptInAndActiveDex() {
        assertFalse(BetaPeripheralPolicy.shouldListen(false, false));
        assertFalse(BetaPeripheralPolicy.shouldListen(false, true));
        assertFalse(BetaPeripheralPolicy.shouldListen(true, false));
        assertTrue(BetaPeripheralPolicy.shouldListen(true, true));
    }
}
