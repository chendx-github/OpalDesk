package io.github.lengsukq.opaldesk.daemon.ipc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * Structural guard for the transaction-code table.
 *
 * <p>Two failures this exists to prevent, both of which are silent at runtime:
 *
 * <ul>
 *   <li><b>Ceiling.</b> {@code BridgeBinderService.onTransact} only enforces the interface descriptor
 *       for {@code code <= BridgeProtocol.TX_MAX_CODE}. A transaction declared above the ceiling still
 *       compiles and still reaches the switch, but the helper sees a bare "no reply" — exactly the
 *       symptom a merge once produced for {@code TX_SET_GLOBAL_HOTKEY_WATCH} (108) because upstream's
 *       table stopped at 105.
 *   <li><b>Collision.</b> Two {@code TX_*} names sharing a number dispatch to whichever case the switch
 *       evaluates first, so one feature quietly impersonates another. Merging upstream re-numbered
 *       {@code TX_OPEN_WINDOW} to 68 and {@code TX_OPEN_INDEPENDENT_WINDOW} to 69, which collided with
 *       our 68/69 pair until the table was re-based at 106.
 * </ul>
 *
 * <p>Reflection keeps this honest without a hand-maintained list: every {@code TX_*} int constant is
 * discovered automatically, so a new transaction cannot be added outside the guard's reach.
 */
public final class BridgeProtocolTxCeilingTest {

    /** The smallest transaction code the daemon dispatches (10 = {@code TX_GET_DAEMON_STATUS}). */
    private static final int TX_MIN_CODE = 10;

    @Test
    public void everyTransactionCodeStaysUnderTheDispatchCeiling() {
        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : txCodes().entrySet()) {
            int code = entry.getValue();
            if (code > BridgeProtocol.TX_MAX_CODE) {
                offenders.add(entry.getKey() + "=" + code);
            }
        }
        assertTrue(
                "transaction codes above TX_MAX_CODE (" + BridgeProtocol.TX_MAX_CODE
                        + ") skip enforceInterface and answer with a silent no-reply: " + offenders,
                offenders.isEmpty());
    }

    @Test
    public void everyTransactionCodeIsAtLeastTheLowestDispatchedCode() {
        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : txCodes().entrySet()) {
            if (entry.getValue() < TX_MIN_CODE) {
                offenders.add(entry.getKey() + "=" + entry.getValue());
            }
        }
        assertTrue("transaction codes below " + TX_MIN_CODE + " are never dispatched: " + offenders,
                offenders.isEmpty());
    }

    @Test
    public void noTwoTransactionsShareACode() {
        Map<Integer, List<String>> byCode = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : txCodes().entrySet()) {
            byCode.computeIfAbsent(entry.getValue(), key -> new ArrayList<>()).add(entry.getKey());
        }
        Map<Integer, List<String>> collisions = new LinkedHashMap<>();
        for (Map.Entry<Integer, List<String>> entry : byCode.entrySet()) {
            if (entry.getValue().size() > 1) collisions.put(entry.getKey(), entry.getValue());
        }
        assertTrue("two transactions share a code, so one silently impersonates the other: " + collisions,
                collisions.isEmpty());
    }

    @Test
    public void theCeilingIsNotBelowTheHighestDeclaredTransaction() {
        int highest = 0;
        String highestName = "";
        for (Map.Entry<String, Integer> entry : txCodes().entrySet()) {
            if (entry.getValue() > highest) {
                highest = entry.getValue();
                highestName = entry.getKey();
            }
        }
        assertEquals(
                "TX_MAX_CODE must cover the highest declared transaction (" + highestName + ")",
                highest, BridgeProtocol.TX_MAX_CODE);
    }

    @Test
    public void theForkTransactionsSurviveUpstreamRenumbering() {
        // The fork's codes sit above upstream's table (which ends at 105) so that a
        // future upstream commit can take 68..105 without colliding again.
        assertEquals(106, BridgeProtocol.TX_SET_APP_RESOLUTION_LOCK);
        assertEquals(107, BridgeProtocol.TX_SET_APP_ORIENTATION_MODE);
        assertEquals(108, BridgeProtocol.TX_SET_GLOBAL_HOTKEY_WATCH);
        assertEquals(109, BridgeProtocol.TX_SET_APP_DISPLAY_OVERRIDE);
        assertEquals(110, BridgeProtocol.TX_SET_DEFAULT_WINDOW_SPEC);
        assertEquals(111, BridgeProtocol.TX_SET_MOUSE_SCHEME);
        assertEquals(112, BridgeProtocol.TX_SET_HOST_FOREGROUND);
        assertEquals(113, BridgeProtocol.TX_SET_SWITCHER_CHORD);
        assertNotNull(BridgeProtocol.BINDER_DESC);
    }

    @Test
    public void theRecordedSwitcherChordBumpsTheWireProtocolWithoutReusingAhotkeyCode() {
        // The chord payload is new, so an old daemon must be asked to restart rather than silently
        // ignoring TX 113; and the recording must not have been folded into the watch code, whose
        // meaning ("arm/disarm the evdev reader") stays exactly as it was.
        assertEquals(5, BridgeProtocol.PROTOCOL_VERSION);
        assertEquals(108, BridgeProtocol.TX_SET_GLOBAL_HOTKEY_WATCH);
        assertEquals(113, BridgeProtocol.TX_MAX_CODE);
    }

    /** Every {@code public static final int TX_*} except the ceiling itself. */
    private static Map<String, Integer> txCodes() {
        Map<String, Integer> codes = new LinkedHashMap<>();
        for (Field field : BridgeProtocol.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() != int.class) continue;
            String name = field.getName();
            if (!name.startsWith("TX_") || "TX_MAX_CODE".equals(name)) continue;
            try {
                codes.put(name, field.getInt(null));
            } catch (IllegalAccessException e) {
                throw new AssertionError("cannot read " + name, e);
            }
        }
        assertTrue("reflection found no TX_* constants; the guard would be vacuous", !codes.isEmpty());
        return codes;
    }
}
