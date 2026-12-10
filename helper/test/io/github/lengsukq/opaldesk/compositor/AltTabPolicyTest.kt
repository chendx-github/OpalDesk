package io.github.lengsukq.opaldesk.compositor

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Windows-style Alt+Tab gesture: first Tab opens on the previous window, repeats move
 * within the MRU row, releasing Alt commits, Esc cancels, and every key in between stays on the
 * host instead of leaking to the focused guest.
 */
class AltTabPolicyTest {
    private val altDown = KeyEvent.META_ALT_ON

    private fun feed(
        policy: AltTabPolicy,
        keyCode: Int,
        action: Int = KeyEvent.ACTION_DOWN,
        metaState: Int = altDown,
        repeatCount: Int = 0,
        windowCount: Int = 4,
        nowMs: Long = 1_000L,
        enabled: Boolean = true,
    ): AltTabDecision = policy.onKey(
        keyCode = keyCode,
        action = action,
        metaState = metaState,
        repeatCount = repeatCount,
        windowCount = windowCount,
        nowMs = nowMs,
        enabled = enabled,
    )

    private fun open(policy: AltTabPolicy, windowCount: Int = 4): AltTabDecision {
        feed(policy, KeyEvent.KEYCODE_ALT_LEFT, nowMs = 100L, windowCount = windowCount)
        return feed(policy, KeyEvent.KEYCODE_TAB, nowMs = 120L, windowCount = windowCount)
    }

    @Test
    fun `first tab opens the row on the previous window`() {
        val policy = AltTabPolicy()
        assertEquals(
            AltTabDecision.Opened(1),
            open(policy, windowCount = 4),
        )
        assertTrue(policy.isOpen)
        assertEquals(1, policy.selectedIndex)
    }

    @Test
    fun `later tabs move forward and wrap, while ctrl or shift moves backward`() {
        val forward = AltTabPolicy()
        forward.let { open(it) }
        assertEquals(AltTabDecision.Moved(2), feed(forward, KeyEvent.KEYCODE_TAB, nowMs = 200L))
        assertEquals(AltTabDecision.Moved(3), feed(forward, KeyEvent.KEYCODE_TAB, nowMs = 300L))
        assertEquals(AltTabDecision.Moved(0), feed(forward, KeyEvent.KEYCODE_TAB, nowMs = 400L))
        assertEquals(AltTabDecision.Moved(1), feed(forward, KeyEvent.KEYCODE_TAB, nowMs = 500L))

        val backward = AltTabPolicy()
        open(backward)
        assertEquals(
            "Ctrl+Alt+Tab walks backwards",
            AltTabDecision.Moved(0),
            feed(backward, KeyEvent.KEYCODE_TAB, metaState = altDown or KeyEvent.META_CTRL_ON, nowMs = 200L),
        )
        assertEquals(
            "Shift+Alt+Tab walks backwards",
            AltTabDecision.Moved(3),
            feed(backward, KeyEvent.KEYCODE_TAB, metaState = altDown or KeyEvent.META_SHIFT_ON, nowMs = 300L),
        )
    }

    @Test
    fun `shift or ctrl on the first tab opens at the older end of the row`() {
        val policy = AltTabPolicy()
        assertEquals(
            AltTabDecision.Opened(3),
            feed(policy, KeyEvent.KEYCODE_TAB, metaState = altDown or KeyEvent.META_SHIFT_ON, windowCount = 4),
        )
    }

    @Test
    fun `releasing alt commits the highlighted index and closes`() {
        val policy = AltTabPolicy()
        open(policy)
        feed(policy, KeyEvent.KEYCODE_TAB, nowMs = 200L)
        assertEquals(
            AltTabDecision.Committed(2),
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, action = KeyEvent.ACTION_UP, nowMs = 300L),
        )
        assertFalse(policy.isOpen)
        assertEquals("a later alt release is not a commit", AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, action = KeyEvent.ACTION_UP, windowCount = 0))
    }

    @Test
    fun `escape cancels without a commit and the following alt release passes through`() {
        val policy = AltTabPolicy()
        open(policy)
        assertEquals(AltTabDecision.Cancelled, feed(policy, KeyEvent.KEYCODE_ESCAPE, nowMs = 200L))
        assertFalse(policy.isOpen)
        assertEquals(
            AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, action = KeyEvent.ACTION_UP, nowMs = 240L),
        )
    }

    @Test
    fun `every other key is swallowed while the row is visible`() {
        val policy = AltTabPolicy()
        open(policy)
        assertEquals(AltTabDecision.Consumed, feed(policy, KeyEvent.KEYCODE_Q, metaState = altDown or KeyEvent.META_CTRL_ON))
        assertEquals(AltTabDecision.Consumed, feed(policy, KeyEvent.KEYCODE_Q, action = KeyEvent.ACTION_UP))
        assertEquals(AltTabDecision.Consumed, feed(policy, KeyEvent.KEYCODE_TAB, action = KeyEvent.ACTION_UP))
        assertEquals(AltTabDecision.Consumed,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, metaState = altDown, repeatCount = 1))
    }

    @Test
    fun `plain tab, alt alone, and a disabled shortcut keep their normal path`() {
        val policy = AltTabPolicy()
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, metaState = 0))
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, action = KeyEvent.ACTION_UP, metaState = 0))
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_TAB, metaState = 0))
        assertEquals("one window cannot form a row",
            AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_TAB, windowCount = 1))
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_TAB, enabled = false))

        assertFalse(policy.isOpen)
        assertEquals("metaState can stand in for an unobserved Alt down", AltTabDecision.Opened(1),
            feed(policy, KeyEvent.KEYCODE_TAB, enabled = true))
    }

    @Test
    fun `feature disabled while open cancels instead of leaving an orphan row`() {
        val policy = AltTabPolicy()
        open(policy)
        assertEquals(AltTabDecision.Cancelled, feed(policy, KeyEvent.KEYCODE_TAB, enabled = false))
        assertFalse(policy.isOpen)
    }

    @Test
    fun `held tab repeats are throttled and a shrinking window count clamps the highlight`() {
        val policy = AltTabPolicy(repeatStepMs = 100L)
        open(policy, windowCount = 4)
        assertEquals(AltTabDecision.Consumed,
            feed(policy, KeyEvent.KEYCODE_TAB, repeatCount = 1, nowMs = 150L, windowCount = 4))
        assertEquals(AltTabDecision.Moved(2),
            feed(policy, KeyEvent.KEYCODE_TAB, repeatCount = 2, nowMs = 220L, windowCount = 4))
        assertEquals(AltTabDecision.Moved(0),
            feed(policy, KeyEvent.KEYCODE_TAB, nowMs = 320L, windowCount = 1))
    }

    @Test
    fun `all windows going away cancels the row`() {
        val policy = AltTabPolicy()
        open(policy)
        assertEquals(AltTabDecision.Cancelled, feed(policy, KeyEvent.KEYCODE_TAB, windowCount = 0))
        assertFalse(policy.isOpen)
    }

    @Test
    fun `the alt latch resets on release so a later plain tab cannot open the row`() {
        val policy = AltTabPolicy()
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, metaState = 0, nowMs = 100L))
        assertTrue(policy.isAltHeld)
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_ALT_LEFT, action = KeyEvent.ACTION_UP, metaState = 0, nowMs = 160L))
        assertFalse(policy.isAltHeld)
        assertEquals(AltTabDecision.PassThrough,
            feed(policy, KeyEvent.KEYCODE_TAB, metaState = 0, nowMs = 200L))
        assertFalse(policy.isOpen)
    }

    @Test
    fun `index helpers stay inside the live row`() {
        assertEquals(0, AltTabPolicy.initialSelection(0))
        assertEquals(0, AltTabPolicy.initialSelection(1))
        assertEquals(1, AltTabPolicy.initialSelection(2))
        assertEquals(0, AltTabPolicy.stepSelection(2, 3, backward = false))
        assertEquals(2, AltTabPolicy.stepSelection(0, 3, backward = true))
        assertEquals(0, AltTabPolicy.stepSelection(9, 3, backward = false))
        assertFalse(AltTabPolicy.isAltDown(0))
        assertTrue(AltTabPolicy.isAltDown(KeyEvent.META_ALT_LEFT_ON))
        assertTrue(AltTabPolicy.isBackward(KeyEvent.META_CTRL_ON))
        assertTrue(AltTabPolicy.isBackward(KeyEvent.META_SHIFT_RIGHT_ON))
        assertFalse(AltTabPolicy.isBackward(KeyEvent.META_ALT_ON))
    }
}
