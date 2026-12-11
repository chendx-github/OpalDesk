package io.github.lengsukq.opaldesk.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-app scoping of the unified input bindings on the helper side: codec compatibility, resolution
 * precedence (`pkg#u<id>` > `pkg` > global), the per-app veto, `passthrough`, and the rule mutation
 * the per-app right-click selector performs.
 */
class PerAppInputBindingTest {
    private val pkg = "com.example.browser"
    private val clone = "com.example.browser#u999"
    private val other = "com.example.chat"
    private val right = InputBindingRule.MOUSE_BUTTON_SECONDARY

    private fun rule(id: String, actionId: String, scope: String = "", enabled: Boolean = true) = InputBindingRule(
        id = id,
        enabled = enabled,
        triggerType = InputBindingRule.TRIGGER_MOUSE,
        code = right,
        actionId = actionId,
        label = id,
        pkgScope = scope,
    )

    @Test
    fun `legacy json without pkg parses and re-encodes byte identically`() {
        val legacy = "[{\"id\":\"default_mouse_right_back\",\"enabled\":true,\"triggerType\":\"mouse\"," +
            "\"code\":2,\"metaMask\":0,\"actionId\":\"back\",\"label\":\"Mouse Right -> Back\"}]"
        val decoded = InputBindingCodec.decodeRules(legacy)
        assertEquals(1, decoded.size)
        assertTrue(decoded[0].isGlobalScope)
        assertEquals("", decoded[0].pkgScope)
        assertEquals("a rule list without per-app entries must encode exactly as before", legacy, InputBindingCodec.encodeRules(decoded))
        assertFalse(InputBindingCodec.encodeRules(InputBindingRule.defaultRules()).contains("\"pkg\""))
    }

    @Test
    fun `pkg and passthrough survive a codec round trip`() {
        val rules = listOf(
            rule("app_right", InputBindingRule.ACTION_PASSTHROUGH, pkg),
            rule("clone_right", InputBindingAction.CLOSE_WINDOW.actionId, clone),
        )
        val json = InputBindingCodec.encodeRules(rules)
        assertTrue(json.contains("\"pkg\":\"$pkg\""))
        assertTrue(json.contains("\"actionId\":\"passthrough\""))
        assertEquals(rules, InputBindingCodec.decodeRules(json))
        assertEquals(pkg, InputBindingCodec.decodeRules(json)[0].pkgScope)
    }

    @Test
    fun `resolution prefers clone over package over global`() {
        val rules = listOf(
            rule("global", InputBindingAction.SPOTLIGHT.actionId),
            rule("pkg", InputBindingAction.SWITCH_WINDOW.actionId, pkg),
            rule("clone", InputBindingAction.TOGGLE_MAXIMIZE.actionId, clone),
        )
        assertEquals("clone", findMatchingMouseBinding(rules, right, 0, clone)?.id)
        assertEquals("pkg", findMatchingMouseBinding(rules, right, 0, pkg)?.id)
        assertEquals("global", findMatchingMouseBinding(rules, right, 0, other)?.id)
        assertEquals("global", findMatchingMouseBinding(rules, right, 0, null)?.id)
        assertEquals("global", findMatchingMouseBinding(rules, right, 0, "")?.id)
    }

    @Test
    fun `per app disabled rule vetoes global for that app only`() {
        val rules = listOf(
            rule("global", InputBindingAction.BACK.actionId),
            rule("off", InputBindingAction.BACK.actionId, pkg, enabled = false),
        )
        assertNull("a switched-off per-app rule must not execute the global action", findMatchingMouseBinding(rules, right, 0, pkg))
        assertEquals("global", findMatchingMouseBinding(rules, right, 0, other)?.id)
        assertEquals("global", findMatchingMouseBinding(rules, right, 0, null)?.id)
    }

    @Test
    fun `passthrough is a veto and never falls back to a global rule`() {
        val rules = listOf(
            rule("global", InputBindingAction.BACK.actionId),
            rule("native", InputBindingRule.ACTION_PASSTHROUGH, pkg),
        )
        assertNull(findMatchingMouseBinding(rules, right, 0, pkg))
        assertEquals("global", findMatchingMouseBinding(rules, right, 0, other)?.id)
    }

    @Test
    fun `chord fallback respects scopes and passthrough vetoes`() {
        val back = InputBindingRule.MOUSE_BUTTON_BACK
        val both = right or back
        val rules = listOf(
            rule("global_back", InputBindingAction.BACK.actionId).copy(code = back),
            rule("pkg_back", InputBindingAction.SNAP_LEFT.actionId, pkg).copy(code = back),
            rule("native_back", InputBindingRule.ACTION_PASSTHROUGH, other).copy(code = back),
        )
        // A chord resolves through the most specific subset rule ...
        assertEquals("pkg_back", findMatchingMouseBinding(rules, both, 0, pkg)?.id)
        // ... and a passthrough rule at the top scope suppresses instead of remapping.
        assertNull(findMatchingMouseBinding(rules, both, 0, other))
    }

    @Test
    fun `defaults still map right click and mouse back to back`() {
        val defaults = InputBindingRule.defaultRules()
        for (appKey in listOf(null, pkg, clone)) {
            assertEquals(
                InputBindingAction.BACK.actionId,
                findMatchingMouseBinding(defaults, right, 0, appKey)?.actionId,
            )
            assertEquals(
                InputBindingAction.BACK.actionId,
                findMatchingMouseBinding(defaults, InputBindingRule.MOUSE_BUTTON_BACK, 0, appKey)?.actionId,
            )
            assertNull(findMatchingMouseBinding(defaults, InputBindingRule.MOUSE_BUTTON_FORWARD, 0, appKey))
        }
    }

    @Test
    fun `apply app right click writes one scoped rule and replaces it in place`() {
        val base = listOf(rule("global", InputBindingAction.BACK.actionId))
        val withBack = applyAppRightClickRule(base, pkg, InputBindingAction.CLOSE_WINDOW.actionId)
        assertEquals(2, withBack.size)
        val appRule = withBack.last()
        assertEquals(pkg, appRule.pkgScope)
        assertEquals(InputBindingAction.CLOSE_WINDOW.actionId, appRule.actionId)
        assertTrue(appRule.enabled)
        assertEquals(appRightClickRuleId(pkg), appRule.id)
        // The global rule is untouched, so every other app keeps inheriting it.
        assertEquals(base[0], withBack.first())

        val replaced = applyAppRightClickRule(withBack, pkg, InputBindingRule.ACTION_PASSTHROUGH)
        assertEquals(2, replaced.size)
        assertEquals(InputBindingRule.ACTION_PASSTHROUGH, replaced.last().actionId)

        // A clone is a different app key and must not inherit the primary install's choice.
        val cloneRule = applyAppRightClickRule(replaced, clone, InputBindingAction.MINIMIZE_WINDOW.actionId)
        assertEquals(3, cloneRule.size)
        assertEquals(InputBindingRule.ACTION_PASSTHROUGH, cloneRule.first { it.pkgScope == pkg }.actionId)
    }

    @Test
    fun `follow global removes the app rule instead of pinning an action`() {
        val withRule = applyAppRightClickRule(
            listOf(rule("global", InputBindingAction.BACK.actionId)),
            pkg,
            InputBindingAction.CLOSE_WINDOW.actionId,
        )
        val cleared = applyAppRightClickRule(withRule, pkg, null)
        assertEquals(1, cleared.size)
        assertEquals("global", cleared[0].id)
        // With the local rule gone the app follows the global action again, including later changes.
        assertEquals("global", findMatchingMouseBinding(cleared, right, 0, pkg)?.id)
        val afterGlobalChange = cleared.map {
            if (it.isGlobalScope) it.copy(actionId = InputBindingAction.SPOTLIGHT.actionId) else it
        }
        assertEquals(
            InputBindingAction.SPOTLIGHT.actionId,
            findMatchingMouseBinding(afterGlobalChange, right, 0, pkg)?.actionId,
        )
    }

    @Test
    fun `blank app key never writes a rule`() {
        val base = listOf(rule("global", InputBindingAction.BACK.actionId))
        assertEquals(base, applyAppRightClickRule(base, "", InputBindingAction.CLOSE_WINDOW.actionId))
        assertEquals(base, applyAppRightClickRule(base, "  ", InputBindingAction.CLOSE_WINDOW.actionId))
    }
}
