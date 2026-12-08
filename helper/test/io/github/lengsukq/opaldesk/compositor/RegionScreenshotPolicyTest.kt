package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the two pure decision tables behind the region-screenshot marquee: who owns
 * the keyboard while a selection is live (issue #14 "选区期间按键一律吞掉"), and which mounted
 * workspace surface owns the frozen frame when several hosts are composed at once.
 */
class RegionScreenshotPolicyTest {

    @Test
    fun `keys pass through when no marquee is live`() {
        assertEquals(
            RegionKeyDecision.NOT_SELECTING,
            RegionScreenshotKeyPolicy.resolveSelectionKey(
                selecting = false,
                isEscapeLike = true,
                isActionDown = true,
                isAutoRepeat = false,
            ),
        )
    }

    @Test
    fun `esc and back cancel only on the fresh down edge`() {
        assertEquals(
            RegionKeyDecision.CANCEL,
            RegionScreenshotKeyPolicy.resolveSelectionKey(
                selecting = true,
                isEscapeLike = true,
                isActionDown = true,
                isAutoRepeat = false,
            ),
        )
        // The matching ACTION_UP and every auto-repeat must not cancel a second time.
        assertEquals(
            RegionKeyDecision.CONSUME,
            RegionScreenshotKeyPolicy.resolveSelectionKey(
                selecting = true,
                isEscapeLike = true,
                isActionDown = false,
                isAutoRepeat = false,
            ),
        )
        assertEquals(
            RegionKeyDecision.CONSUME,
            RegionScreenshotKeyPolicy.resolveSelectionKey(
                selecting = true,
                isEscapeLike = true,
                isActionDown = true,
                isAutoRepeat = true,
            ),
        )
    }

    @Test
    fun `every other key is swallowed so nothing reaches the guest display`() {
        for (isDown in booleanArrayOf(true, false)) {
            for (repeat in booleanArrayOf(false, true)) {
                assertEquals(
                    "ctrl/alt/q/typing must stay on the host while selecting (isDown=$isDown repeat=$repeat)",
                    RegionKeyDecision.CONSUME,
                    RegionScreenshotKeyPolicy.resolveSelectionKey(
                        selecting = true,
                        isEscapeLike = false,
                        isActionDown = isDown,
                        isAutoRepeat = repeat,
                    ),
                )
            }
        }
    }

    private class FakeHost(val label: String)

    @Test
    fun `latest attached host owns the marquee`() {
        val ownership = RegionHostOwnership<FakeHost>()
        val dex = FakeHost("display0")
        val external = FakeHost("hdmi")
        assertNull(ownership.owner())
        ownership.attach(dex)
        assertSame(dex, ownership.owner())
        assertTrue(ownership.isOwner(dex))
        assertFalse(ownership.isOwner(external))

        ownership.attach(external)
        assertEquals(2, ownership.size)
        assertSame(external, ownership.owner())
        assertFalse(ownership.isOwner(dex))
    }

    @Test
    fun `detaching the current owner reports it so the session can be recycled`() {
        val ownership = RegionHostOwnership<FakeHost>()
        val dex = FakeHost("display0")
        val external = FakeHost("hdmi")
        ownership.attach(dex)
        ownership.attach(external)

        assertTrue(ownership.detach(external))
        assertSame(dex, ownership.owner())

        // A host leaving from the middle of the stack must not be reported as an owner change.
        val third = FakeHost("cast")
        ownership.attach(third)
        assertFalse(ownership.detach(dex))
        assertSame(third, ownership.owner())
        assertFalse(ownership.detach(dex))
        assertTrue(ownership.detach(third))
        assertNull(ownership.owner())
    }

    @Test
    fun `re-attaching the same host keeps a single entry`() {
        val ownership = RegionHostOwnership<FakeHost>()
        val dex = FakeHost("display0")
        val other = FakeHost("hdmi")
        ownership.attach(dex)
        ownership.attach(other)
        ownership.attach(dex)
        assertEquals(2, ownership.size)
        assertSame(dex, ownership.owner())
        assertTrue(ownership.detach(dex))
        assertSame(other, ownership.owner())
    }
}
