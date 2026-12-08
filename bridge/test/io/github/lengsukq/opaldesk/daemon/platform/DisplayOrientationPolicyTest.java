package io.github.lengsukq.opaldesk.daemon.platform;

import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Per-app orientation semantics (issue #8): flags, ignore flag, rotation commands, geometry freeze. */
public class DisplayOrientationPolicyTest {

    @Test
    public void legacyIgnoreModeKeepsEveryExistingFlag() {
        int base = BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS;
        assertEquals(base, DisplayOrientationPolicy.vdFlagsForMode(base, BridgeProtocol.ORIENTATION_IGNORE));
        assertEquals(base, DisplayOrientationPolicy.vdFlagsForMode(base, BridgeProtocol.ORIENTATION_LANDSCAPE));
        assertEquals(base, DisplayOrientationPolicy.vdFlagsForMode(base, BridgeProtocol.ORIENTATION_PORTRAIT));
    }

    @Test
    public void followAppModeAddsRotatesWithContent() {
        int flags = DisplayOrientationPolicy.vdFlagsForMode(
                BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS, BridgeProtocol.ORIENTATION_FOLLOW_APP);
        assertTrue((flags & BridgeProtocol.VD_FLAG_ROTATES_WITH_CONTENT) != 0);
        assertEquals(BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | (1 << 7), flags);
    }

    @Test
    public void onlyFollowAppReleasesIgnoreOrientationRequest() {
        assertTrue(DisplayOrientationPolicy.shouldIgnoreOrientationRequest(BridgeProtocol.ORIENTATION_IGNORE));
        assertTrue(DisplayOrientationPolicy.shouldIgnoreOrientationRequest(BridgeProtocol.ORIENTATION_LANDSCAPE));
        assertTrue(DisplayOrientationPolicy.shouldIgnoreOrientationRequest(BridgeProtocol.ORIENTATION_PORTRAIT));
        assertFalse(DisplayOrientationPolicy.shouldIgnoreOrientationRequest(BridgeProtocol.ORIENTATION_FOLLOW_APP));
    }

    @Test
    public void ignoreModeNeverTouchesPlatformRotation() {
        assertNull(DisplayOrientationPolicy.rotationCommands(12, BridgeProtocol.ORIENTATION_IGNORE));
        assertNull(DisplayOrientationPolicy.rotationCommands(0, BridgeProtocol.ORIENTATION_LANDSCAPE));
    }

    @Test
    public void forcedLandscapeEmitsBothCommands() {
        String[][] commands = DisplayOrientationPolicy.rotationCommands(12, BridgeProtocol.ORIENTATION_LANDSCAPE);
        assertNotNull(commands);
        assertEquals(2, commands.length);
        assertArrayEquals(new String[]{
                "cmd", "window", "fixed-to-user-rotation", "-d", "12", "enabled"}, commands[0]);
        assertArrayEquals(new String[]{
                "cmd", "window", "user-rotation", "-d", "12", "lock 1"}, commands[1]);
    }

    @Test
    public void forcedPortraitLocksZero() {
        String[][] commands = DisplayOrientationPolicy.rotationCommands(7, BridgeProtocol.ORIENTATION_PORTRAIT);
        assertNotNull(commands);
        assertArrayEquals(new String[]{
                "cmd", "window", "user-rotation", "-d", "7", "lock 0"}, commands[1]);
    }

    @Test
    public void followingTheAppReleasesBothPins() {
        String[][] commands = DisplayOrientationPolicy.rotationCommands(3, BridgeProtocol.ORIENTATION_FOLLOW_APP);
        assertNotNull(commands);
        assertArrayEquals(new String[]{
                "cmd", "window", "fixed-to-user-rotation", "-d", "3", "default"}, commands[0]);
        assertArrayEquals(new String[]{
                "cmd", "window", "user-rotation", "-d", "3", "free"}, commands[1]);
    }

    @Test
    public void geometryFreezesOnlyWhileAFollowedDisplayIsRotated() {
        assertTrue(DisplayOrientationPolicy.shouldFreezeGeometry(
                BridgeProtocol.ORIENTATION_FOLLOW_APP, 1));
        assertTrue(DisplayOrientationPolicy.shouldFreezeGeometry(
                BridgeProtocol.ORIENTATION_FOLLOW_APP, 3));
        assertFalse(DisplayOrientationPolicy.shouldFreezeGeometry(
                BridgeProtocol.ORIENTATION_FOLLOW_APP, 0));
        assertFalse(DisplayOrientationPolicy.shouldFreezeGeometry(
                BridgeProtocol.ORIENTATION_FOLLOW_APP, 2));
        assertFalse(DisplayOrientationPolicy.shouldFreezeGeometry(
                BridgeProtocol.ORIENTATION_IGNORE, 1));
        assertFalse(DisplayOrientationPolicy.shouldFreezeGeometry(
                BridgeProtocol.ORIENTATION_LANDSCAPE, 1));
    }

    @Test
    public void unknownModeFallsBackToIgnore() {
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE, BridgeProtocol.normalizeOrientationMode(99));
        assertEquals(BridgeProtocol.ORIENTATION_IGNORE, BridgeProtocol.normalizeOrientationMode(-1));
    }
}
