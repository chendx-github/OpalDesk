package io.github.lengsukq.opaldesk.protocol

import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the helper's hand-maintained copy of the transaction table.
 *
 * `BridgeProtocol.java` (daemon) and `BridgeProtocol.Tx` (helper) are two separate literal lists of
 * the same wire contract. When the v1.0.38 merge moved the daemon's fork transactions to 106..112,
 * this copy kept 68..74 — the daemon then fell through to `Binder.onTransact`, which returns false, and
 * the helper reported a bare "no reply" for `SET_GLOBAL_HOTKEY_WATCH` with no error anywhere.
 *
 * The daemon side is pinned by `BridgeProtocolTxCeilingTest`; these two tests are the only thing that
 * keeps the copies from drifting again.
 */
class BridgeProtocolTxParityTest {

    @Test
    fun `fork transactions sit above upstream's table`() {
        assertEquals(106, BridgeProtocol.Tx.SET_APP_RESOLUTION_LOCK)
        assertEquals(107, BridgeProtocol.Tx.SET_APP_ORIENTATION_MODE)
        assertEquals(108, BridgeProtocol.Tx.SET_GLOBAL_HOTKEY_WATCH)
        assertEquals(109, BridgeProtocol.Tx.SET_APP_DISPLAY_OVERRIDE)
        assertEquals(110, BridgeProtocol.Tx.SET_DEFAULT_WINDOW_SPEC)
        assertEquals(111, BridgeProtocol.Tx.SET_MOUSE_SCHEME)
        assertEquals(112, BridgeProtocol.Tx.SET_HOST_FOREGROUND)
        assertEquals(113, BridgeProtocol.Tx.SET_SWITCHER_CHORD)
    }

    @Test
    fun `the recorded switcher chord bumps the wire protocol`() {
        // A new payload (mods mask + evdev key code) means an older daemon must be asked to restart
        // instead of silently ignoring TX 113; the watch code keeps its own meaning untouched.
        assertEquals(5, BridgeProtocol.PROTOCOL_VERSION)
        assertEquals(108, BridgeProtocol.Tx.SET_GLOBAL_HOTKEY_WATCH)
    }

    @Test
    fun `no two transactions share a code`() {
        val byCode = LinkedHashMap<Int, MutableList<String>>()
        for (field in BridgeProtocol.Tx::class.java.declaredFields) {
            if (!Modifier.isStatic(field.modifiers) || field.type != Int::class.javaPrimitiveType) continue
            field.isAccessible = true
            val code = field.getInt(null)
            byCode.getOrPut(code) { mutableListOf() }.add(field.name)
        }
        assertTrue("reflection found no transaction constants; the guard would be vacuous", byCode.isNotEmpty())
        val collisions = byCode.filterValues { it.size > 1 }
        assertTrue("two transactions share a code, so one silently impersonates the other: $collisions",
            collisions.isEmpty())
    }

    @Test
    fun `every transaction stays under the daemon's dispatch ceiling`() {
        // Mirrors BridgeProtocol.TX_MAX_CODE on the daemon: above it, enforceInterface is skipped and
        // the transaction can only answer "no reply".
        val ceiling = 113
        val offenders = BridgeProtocol.Tx::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
            .onEach { it.isAccessible = true }
            .map { it.name to it.getInt(null) }
            .filter { it.second > ceiling }
        assertTrue("transaction codes above the daemon ceiling ($ceiling): $offenders", offenders.isEmpty())
    }
}
