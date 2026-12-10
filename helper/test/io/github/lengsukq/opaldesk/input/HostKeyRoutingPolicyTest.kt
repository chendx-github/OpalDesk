package io.github.lengsukq.opaldesk.input

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Table-driven tests for the merged host keyboard chain: the order in which the region marquee, the
 * Alt+Tab row, the "keys mapped to the app" gate, a custom binding and the shortcut catalogue are
 * offered one key event. That order was set by hand while two lanes were merged, and no test covered
 * it, so an inversion went unnoticed (`REVIEW-KEYPIPELINE.md` Should-fix 1 + 4). Contract, highest
 * priority first:
 *
 * ```
 * marquee (a selection owns the keyboard)
 *   > an already-open Alt+Tab row
 *   > the "keys mapped to the app" gate
 *   > custom inputBindings
 *   > the bare-Win tap / the catalogue chords
 * ```
 *
 * [HostKeyRoutingPolicy.consumersFor] lists only the candidates that could possibly claim the event,
 * in the order the dispatcher must ask them, ending at [HostKeyConsumer.UNCLAIMED].
 */
class HostKeyRoutingPolicyTest {

    private fun route(
        action: Int,
        keyCode: Int = KeyEvent.KEYCODE_TAB,
        repeatCount: Int = 0,
        marqueeSelecting: Boolean = false,
        altTabRowVisible: Boolean = false,
        appMappingEnabled: Boolean = false,
        claimedKeyTailPending: Boolean = false,
        customBindingMatches: Boolean = false,
        localUiOwnsInput: Boolean = false,
    ) = HostKeyRoutingPolicy.consumersFor(
        HostKeyRoutingRequest(
            action = action,
            keyCode = keyCode,
            repeatCount = repeatCount,
            marqueeSelecting = marqueeSelecting,
            altTabRowVisible = altTabRowVisible,
            appMappingEnabled = appMappingEnabled,
            claimedKeyTailPending = claimedKeyTailPending,
            customBindingMatches = customBindingMatches,
            localUiOwnsInput = localUiOwnsInput,
        ),
    )

    /** The first candidate that can claim the key — [HostKeyConsumer.HOST_GESTURE_FEED] only observes. */
    private fun firstClaimer(consumers: List<HostKeyConsumer>): HostKeyConsumer =
        consumers.first { it != HostKeyConsumer.HOST_GESTURE_FEED }

    // ---- V1: an already-open Alt+Tab row outranks the app gate ------------------------------------

    @Test
    fun `an open alt tab row is offered the key before the app gate in app mode`() {
        // Tab (move), Esc (cancel), the Alt release (commit) and any unrelated key all belong to the
        // row while it is visible, even with "keys mapped to the app" on.
        for (keyCode in listOf(
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_ALT_LEFT,
            KeyEvent.KEYCODE_W,
        )) {
            assertEquals(
                "key $keyCode must reach the visible row first",
                listOf(
                    HostKeyConsumer.ALT_TAB_ROW,
                    HostKeyConsumer.APP_GATE,
                    HostKeyConsumer.HOST_GESTURE_FEED,
                    HostKeyConsumer.FRESH_PRESS_RESET,
                    HostKeyConsumer.CATALOG_CHORD,
                    HostKeyConsumer.UNCLAIMED,
                ),
                route(
                    KeyEvent.ACTION_DOWN,
                    keyCode = keyCode,
                    altTabRowVisible = true,
                    appMappingEnabled = true,
                ),
            )
        }
    }

    @Test
    fun `the alt release that commits an open row is routed to the row and not to the app`() {
        // The stuck-row trigger: Alt held, the 30 s override expires (or the switch is flipped)
        // mid-gesture. Without this order the gate forwards the release and the row never closes.
        assertEquals(
            HostKeyConsumer.ALT_TAB_ROW,
            firstClaimer(
                route(
                    KeyEvent.ACTION_UP,
                    keyCode = KeyEvent.KEYCODE_ALT_LEFT,
                    altTabRowVisible = true,
                    appMappingEnabled = true,
                    claimedKeyTailPending = true,
                ),
            ),
        )
    }

    @Test
    fun `with no row on screen app mode still owns alt tab and a bare win`() {
        for (keyCode in listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_META_LEFT)) {
            assertEquals(
                "key $keyCode belongs to the app while the switch is on and no row is open",
                HostKeyConsumer.APP_GATE,
                firstClaimer(
                    route(KeyEvent.ACTION_DOWN, keyCode = keyCode, appMappingEnabled = true),
                ),
            )
            assertFalse(HostKeyConsumer.ALT_TAB_ROW in route(KeyEvent.ACTION_DOWN, appMappingEnabled = true))
        }
    }

    @Test
    fun `routing never consults the escape override so it cannot strand an open row`() {
        // The gate's temporary desktop override is not a routing input at all: an override that
        // expires under a held Alt leaves the row in front, with or without the switch on.
        assertEquals(
            listOf(
                HostKeyConsumer.ALT_TAB_ROW,
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.KEY_TAIL,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(KeyEvent.ACTION_UP, keyCode = KeyEvent.KEYCODE_ALT_LEFT, altTabRowVisible = true),
        )
        assertEquals(
            0,
            route(
                KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_ALT_LEFT,
                altTabRowVisible = true,
                appMappingEnabled = true,
                claimedKeyTailPending = true,
            ).indexOf(HostKeyConsumer.ALT_TAB_ROW),
        )
    }

    // ---- V3: a live marquee must not swallow the tail of an already injected key -------------------

    @Test
    fun `a live marquee owns every new key`() {
        assertEquals(
            listOf(
                HostKeyConsumer.MARQUEE,
                HostKeyConsumer.APP_GATE,
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.FRESH_PRESS_RESET,
                HostKeyConsumer.CUSTOM_BINDING,
                HostKeyConsumer.ALT_TAB_OPEN,
                HostKeyConsumer.CATALOG_CHORD,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(
                KeyEvent.ACTION_DOWN,
                marqueeSelecting = true,
                appMappingEnabled = true,
                customBindingMatches = true,
            ),
        )
    }

    @Test
    fun `the release and the repeat of an injected key keep their owner under a live marquee`() {
        for ((action, repeat) in listOf(KeyEvent.ACTION_UP to 0, KeyEvent.ACTION_DOWN to 2)) {
            assertEquals(
                "action=$action repeat=$repeat",
                listOf(
                    HostKeyConsumer.KEY_TAIL,
                    HostKeyConsumer.MARQUEE,
                    HostKeyConsumer.HOST_GESTURE_FEED,
                    HostKeyConsumer.UNCLAIMED,
                ),
                route(
                    action,
                    keyCode = KeyEvent.KEYCODE_ALT_LEFT,
                    repeatCount = repeat,
                    marqueeSelecting = true,
                    claimedKeyTailPending = true,
                ),
            )
        }
    }

    @Test
    fun `a tail nobody owns is still swallowed by the marquee`() {
        assertEquals(
            HostKeyConsumer.MARQUEE,
            firstClaimer(
                route(
                    KeyEvent.ACTION_UP,
                    keyCode = KeyEvent.KEYCODE_ALT_LEFT,
                    marqueeSelecting = true,
                ),
            ),
        )
    }

    // ---- Esc x2 in its three states ---------------------------------------------------------------

    @Test
    fun `esc with the switcher row visible belongs to the row, not to the escape hatch`() {
        assertEquals(
            HostKeyConsumer.ALT_TAB_ROW,
            firstClaimer(
                route(
                    KeyEvent.ACTION_DOWN,
                    keyCode = KeyEvent.KEYCODE_ESCAPE,
                    altTabRowVisible = true,
                    appMappingEnabled = true,
                ),
            ),
        )
    }

    @Test
    fun `esc while a selection is live cancels the marquee and never reaches the gate`() {
        val consumers = route(
            KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_ESCAPE,
            marqueeSelecting = true,
            appMappingEnabled = true,
        )
        assertEquals(HostKeyConsumer.MARQUEE, consumers.first())
    }

    @Test
    fun `esc into a local search box stops before alt tab and the catalogue`() {
        // Desktop mode: the gate is not in play, the local surface keeps Esc and no chord may fire
        // behind the search box.
        assertEquals(
            listOf(
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.FRESH_PRESS_RESET,
                HostKeyConsumer.ESC_LOCAL_UI,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(
                KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ESCAPE,
                localUiOwnsInput = true,
            ),
        )
        // App mode: the gate answers first (it owns the keystream and the hatch itself), and the row
        // never takes the `Esc` that would otherwise arm the hatch.
        assertEquals(
            listOf(
                HostKeyConsumer.APP_GATE,
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.FRESH_PRESS_RESET,
                HostKeyConsumer.ESC_LOCAL_UI,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(
                KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ESCAPE,
                appMappingEnabled = true,
                localUiOwnsInput = true,
            ),
        )
    }

    @Test
    fun `esc into a search box in app mode with a row open belongs to the row`() {
        val consumers = route(
            KeyEvent.ACTION_DOWN,
            keyCode = KeyEvent.KEYCODE_ESCAPE,
            altTabRowVisible = true,
            appMappingEnabled = true,
            localUiOwnsInput = true,
        )
        assertEquals(HostKeyConsumer.ALT_TAB_ROW, consumers.first())
    }

    // ---- custom bindings keep winning over the switcher and the catalogue -------------------------

    @Test
    fun `a user binding on alt tab wins over the switcher and the catalogue`() {
        val consumers = route(KeyEvent.ACTION_DOWN, customBindingMatches = true)
        assertTrue(
            "binding=${consumers}",
            consumers.indexOf(HostKeyConsumer.CUSTOM_BINDING) in 0 until consumers.indexOf(HostKeyConsumer.ALT_TAB_OPEN),
        )
        assertTrue(
            consumers.indexOf(HostKeyConsumer.CUSTOM_BINDING) < consumers.indexOf(HostKeyConsumer.CATALOG_CHORD),
        )
    }

    @Test
    fun `the closed-state switcher runs after the gate and before the catalogue`() {
        assertEquals(
            listOf(
                HostKeyConsumer.APP_GATE,
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.FRESH_PRESS_RESET,
                HostKeyConsumer.ALT_TAB_OPEN,
                HostKeyConsumer.CATALOG_CHORD,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(KeyEvent.ACTION_DOWN, appMappingEnabled = true),
        )
    }

    // ---- switch off is today's chain, candidate by candidate ---------------------------------------

    @Test
    fun `gate off lists no app gate candidate and keeps the historical chain`() {
        assertEquals(
            listOf(
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.FRESH_PRESS_RESET,
                HostKeyConsumer.CUSTOM_BINDING,
                HostKeyConsumer.ALT_TAB_OPEN,
                HostKeyConsumer.CATALOG_CHORD,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(KeyEvent.ACTION_DOWN, customBindingMatches = true),
        )
        assertEquals(
            listOf(
                HostKeyConsumer.HOST_GESTURE_FEED,
                HostKeyConsumer.FRESH_PRESS_RESET,
                HostKeyConsumer.ALT_TAB_OPEN,
                HostKeyConsumer.CATALOG_CHORD,
                HostKeyConsumer.UNCLAIMED,
            ),
            route(KeyEvent.ACTION_DOWN),
        )
    }

    @Test
    fun `gate off release and auto repeat are feed then owner tail then unclaimed`() {
        val expected = listOf(
            HostKeyConsumer.HOST_GESTURE_FEED,
            HostKeyConsumer.KEY_TAIL,
            HostKeyConsumer.UNCLAIMED,
        )
        assertEquals(expected, route(KeyEvent.ACTION_UP))
        assertEquals(expected, route(KeyEvent.ACTION_DOWN, repeatCount = 3))
    }

    @Test
    fun `an action that is neither a press nor a tail stops after the observers`() {
        assertEquals(
            listOf(HostKeyConsumer.HOST_GESTURE_FEED, HostKeyConsumer.UNCLAIMED),
            route(KeyEvent.ACTION_MULTIPLE, keyCode = KeyEvent.KEYCODE_A),
        )
    }

    @Test
    fun `every route ends unclaimed and asks each candidate at most once`() {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP, KeyEvent.ACTION_MULTIPLE)) {
            for (repeat in listOf(0, 2)) {
                for (flags in listOf(
                    booleanArrayOf(false, false, false, false, false, false),
                    booleanArrayOf(true, true, true, true, true, true),
                    booleanArrayOf(false, true, false, true, false, true),
                    booleanArrayOf(true, false, true, false, true, false),
                    booleanArrayOf(true, false, false, false, false, false),
                    booleanArrayOf(false, true, true, true, true, true),
                )) {
                    val consumers = route(
                        action,
                        repeatCount = repeat,
                        marqueeSelecting = flags[0],
                        altTabRowVisible = flags[1],
                        appMappingEnabled = flags[2],
                        claimedKeyTailPending = flags[3],
                        customBindingMatches = flags[4],
                        localUiOwnsInput = flags[5],
                    )
                    val label = "action=$action repeat=$repeat flags=${flags.joinToString()}"
                    assertEquals("$label -> $consumers", HostKeyConsumer.UNCLAIMED, consumers.last())
                    assertEquals("$label -> $consumers", consumers.size, consumers.distinct().size)
                }
            }
        }
    }
}
