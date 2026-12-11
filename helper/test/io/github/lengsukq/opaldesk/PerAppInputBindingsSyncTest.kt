package io.github.lengsukq.opaldesk

import io.github.lengsukq.opaldesk.input.InputBindingAction
import io.github.lengsukq.opaldesk.input.InputBindingCodec
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.prefs.DisplayAndInputPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Durable half of the per-app right-click feature: the helper's local rule copy and which side owns
 * the rules when a daemon binder appears.
 */
class PerAppInputBindingsSyncTest {
    private val rules = listOf(
        InputBindingRule(
            id = "default_mouse_right_back",
            triggerType = InputBindingRule.TRIGGER_MOUSE,
            code = InputBindingRule.MOUSE_BUTTON_SECONDARY,
            actionId = InputBindingAction.BACK.actionId,
            label = "Mouse Right -> Back",
        ),
        InputBindingRule(
            id = "app_mouse_right:com.example.browser",
            triggerType = InputBindingRule.TRIGGER_MOUSE,
            code = InputBindingRule.MOUSE_BUTTON_SECONDARY,
            actionId = InputBindingRule.ACTION_PASSTHROUGH,
            label = "browser native right",
            pkgScope = "com.example.browser",
        ),
    )

    @Test
    fun `local copy round trips through the stored payload including per app rules`() {
        val stored = DisplayAndInputPrefs.formatInputBindingsStore(rules)
        val restored = DisplayAndInputPrefs.parseInputBindingsStore(stored)
        // The pref file keeps exactly this text, so a reinstall reads the same rules back.
        assertEquals(rules, restored)
        assertEquals("com.example.browser", restored?.get(1)?.pkgScope)
    }

    @Test
    fun `absent or empty pref means no local copy yet`() {
        assertNull(DisplayAndInputPrefs.parseInputBindingsStore(null))
        assertNull(DisplayAndInputPrefs.parseInputBindingsStore(""))
        assertNull(DisplayAndInputPrefs.parseInputBindingsStore("   "))
        // A deliberately emptied rule list is a real copy, not a missing one.
        assertEquals(emptyList<InputBindingRule>(), DisplayAndInputPrefs.parseInputBindingsStore("[]"))
    }

    @Test
    fun `connect with a local copy re-pushes it in full instead of adopting the daemon`() {
        assertEquals(InputBindingsConnectSource.PUSH_LOCAL, inputBindingsConnectSource(hasLocalCopy = true))
        assertEquals(rules, inputBindingsConnectPush(rules))
        // Nothing is adopted: the daemon copy is only a push target.
        assertNull(inputBindingsConnectAdopt(rules, InputBindingRule.defaultRules()))
        // The pushed payload is the whole list, per-app rules included.
        val payload = InputBindingCodec.encodeRules(inputBindingsConnectPush(rules)!!)
        assertTrue(payload.contains("\"pkg\":\"com.example.browser\""))
        assertEquals(rules, InputBindingCodec.decodeRules(payload))
    }

    @Test
    fun `connect without a local copy adopts the daemon rules into the local copy`() {
        assertEquals(InputBindingsConnectSource.PULL_DAEMON, inputBindingsConnectSource(hasLocalCopy = false))
        val daemon = listOf(
            InputBindingRule(
                id = "app_mouse_right:com.example.chat",
                triggerType = InputBindingRule.TRIGGER_MOUSE,
                code = InputBindingRule.MOUSE_BUTTON_SECONDARY,
                actionId = InputBindingAction.CLOSE_WINDOW.actionId,
                label = "chat right",
                pkgScope = "com.example.chat",
            ),
        )
        assertNull(inputBindingsConnectPush(null))
        val adopted = inputBindingsConnectAdopt(null, daemon)
        assertEquals(daemon, adopted)
        // Adopted rules are what the local copy then stores, so the next connect pushes them.
        val stored = DisplayAndInputPrefs.parseInputBindingsStore(
            DisplayAndInputPrefs.formatInputBindingsStore(adopted!!),
        )
        assertEquals(daemon, stored)
        assertEquals(stored, inputBindingsConnectPush(stored))
    }
}
