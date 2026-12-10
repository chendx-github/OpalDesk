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
    public void everyVirtualDisplayIsCreatedRotationCapable() {
        // The flag is read by the platform only while the display is created, so it cannot depend on
        // a mode the user may still switch at runtime. Every candidate flag set of every mode carries it.
        int[] bases = {
                BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS,
                BridgeProtocol.VD_FLAGS_TRUSTED_IME,
                BridgeProtocol.VD_FLAGS_TRUSTED_ISOLATED,
                BridgeProtocol.VD_FLAGS_BASE_PUBLIC,
                BridgeProtocol.VD_FLAGS_TRUSTED_FOCUS | BridgeProtocol.VD_FLAG_SECURE,
        };
        for (int base : bases) {
            int flags = DisplayOrientationPolicy.vdFlags(base);
            assertEquals(base | (1 << 7), flags);
            assertTrue((flags & BridgeProtocol.VD_FLAG_ROTATES_WITH_CONTENT) != 0);
            // Nothing else may change: the pinned modes rely on the rest of the bits staying identical.
            assertEquals(base, flags & ~BridgeProtocol.VD_FLAG_ROTATES_WITH_CONTENT);
        }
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
    public void leavingFollowAppUnRotatesAnAlreadyTurnedDisplay() {
        // "ignore" issues no rotation pin of its own, so a display the platform turned for a followed
        // app has to be pinned back to rotation 0: releasing ignoreOrientationRequest does not undo it.
        String[][] reset = DisplayOrientationPolicy.rotationResetCommands(
                9, BridgeProtocol.ORIENTATION_IGNORE, 1);
        assertNotNull(reset);
        assertEquals(2, reset.length);
        assertArrayEquals(new String[]{
                "cmd", "window", "fixed-to-user-rotation", "-d", "9", "enabled"}, reset[0]);
        assertArrayEquals(new String[]{
                "cmd", "window", "user-rotation", "-d", "9", "lock 0"}, reset[1]);
    }

    @Test
    public void noResetCommandWhenNothingToUndoOrTheModePinsItself() {
        assertNull(DisplayOrientationPolicy.rotationResetCommands(9, BridgeProtocol.ORIENTATION_IGNORE, 0));
        assertNull(DisplayOrientationPolicy.rotationResetCommands(9, BridgeProtocol.ORIENTATION_IGNORE, -1));
        // Forced directions already emit their own lock via rotationCommands().
        assertNull(DisplayOrientationPolicy.rotationResetCommands(9, BridgeProtocol.ORIENTATION_LANDSCAPE, 1));
        assertNull(DisplayOrientationPolicy.rotationResetCommands(9, BridgeProtocol.ORIENTATION_FOLLOW_APP, 1));
        assertNull(DisplayOrientationPolicy.rotationResetCommands(0, BridgeProtocol.ORIENTATION_IGNORE, 1));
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
