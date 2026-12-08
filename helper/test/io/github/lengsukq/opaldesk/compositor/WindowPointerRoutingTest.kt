package io.github.lengsukq.opaldesk.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowPointerRoutingTest {
    private val p = WindowPointerRouting
    private val shift = WindowPointerRouting.ACTION_POINTER_INDEX_SHIFT

    private fun WindowPointerRouting.InjectionFrame.actionIndex(): Int =
        WindowPointerRouting.actionIndex(action)

    @Test
    fun singlePointerEventsKeepTheirOriginalShape() {
        val move = p.resolveInjectionFrames(WindowPointerRouting.ACTION_MOVE, 1)
        assertEquals(1, move.size)
        assertEquals(WindowPointerRouting.ACTION_MOVE, move[0].action)
        assertEquals(listOf(0), move[0].activeIndices)

        val scroll = p.resolveInjectionFrames(WindowPointerRouting.ACTION_SCROLL, 1)
        assertEquals(1, scroll.size)
        assertEquals(WindowPointerRouting.ACTION_SCROLL, scroll[0].action)

        assertTrue(p.resolveInjectionFrames(WindowPointerRouting.ACTION_DOWN, 0).isEmpty())
    }

    @Test
    fun multiPointerDownIsSplitBecauseAndroidCollapsesItToOnePointer() {
        val frames = p.resolveInjectionFrames(WindowPointerRouting.ACTION_DOWN, 2)
        assertEquals(2, frames.size)
        assertEquals(WindowPointerRouting.ACTION_DOWN, frames[0].action)
        assertEquals(listOf(0), frames[0].activeIndices)
        assertEquals(WindowPointerRouting.ACTION_POINTER_DOWN, p.maskAction(frames[1].action))
        assertEquals(1, frames[1].actionIndex())
        assertEquals(listOf(0, 1), frames[1].activeIndices)

        val three = p.resolveInjectionFrames(WindowPointerRouting.ACTION_DOWN, 3)
        assertEquals(3, three.size)
        assertEquals(listOf(0, 1, 2), three[2].activeIndices)
        assertEquals(2, three[2].actionIndex())
    }

    @Test
    fun multiPointerUpIsSplitIntoPointerUpsThenOneFingerUp() {
        val frames = p.resolveInjectionFrames(WindowPointerRouting.ACTION_UP, 2)
        assertEquals(2, frames.size)
        assertEquals(WindowPointerRouting.ACTION_POINTER_UP, p.maskAction(frames[0].action))
        assertEquals(1, frames[0].actionIndex())
        assertEquals(listOf(0, 1), frames[0].activeIndices)
        assertEquals(WindowPointerRouting.ACTION_UP, frames[1].action)
        assertEquals(listOf(0), frames[1].activeIndices)
    }

    @Test
    fun pointerDownAndUpCarryAnIndexThatExistsInTheForwardedArray() {
        val down = p.resolveInjectionFrames(WindowPointerRouting.ACTION_POINTER_DOWN or (5 shl shift), 2)
        assertEquals(1, down.size)
        assertEquals(WindowPointerRouting.ACTION_POINTER_DOWN, p.maskAction(down[0].action))
        assertEquals(1, down[0].actionIndex())

        val up = p.resolveInjectionFrames(WindowPointerRouting.ACTION_POINTER_UP or (3 shl shift), 3)
        assertEquals(1, up.size)
        assertEquals(2, up[0].actionIndex())

        // A pointer event that lost its siblings becomes a plain one-finger contact.
        assertEquals(
            WindowPointerRouting.ACTION_DOWN,
            p.resolveInjectionFrames(WindowPointerRouting.ACTION_POINTER_DOWN or (1 shl shift), 1)[0].action,
        )
        assertEquals(
            WindowPointerRouting.ACTION_UP,
            p.resolveInjectionFrames(WindowPointerRouting.ACTION_POINTER_UP or (1 shl shift), 1)[0].action,
        )
    }

    @Test
    fun cancelKeepsEveryPointerSoTheAppCanClearAllOfThem() {
        val frames = p.resolveInjectionFrames(WindowPointerRouting.ACTION_CANCEL, 3)
        assertEquals(1, frames.size)
        assertEquals(WindowPointerRouting.ACTION_CANCEL, frames[0].action)
        assertEquals(listOf(0, 1, 2), frames[0].activeIndices)
    }

    @Test
    fun pointerCountAboveThePlatformMaximumIsClamped() {
        val frames = p.resolveInjectionFrames(WindowPointerRouting.ACTION_MOVE, 14)
        assertEquals(1, frames.size)
        assertEquals(WindowPointerRouting.MAX_POINTERS, frames[0].activeIndices.size)
        assertEquals(listOf(9), frames[0].activeIndices.takeLast(1))
    }

    @Test
    fun dropLoggerIsRateLimited() {
        val logger = PointerDropLogger(minIntervalMs = 1000L)
        assertTrue(logger.shouldLog(5_000L))
        assertFalse(logger.shouldLog(5_500L))
        assertTrue(logger.shouldLog(6_000L))
        // A clock that goes backwards must not silence the diagnostic forever.
        assertTrue(logger.shouldLog(10L))
    }
}
