package com.example.autoloopkaroo

import com.example.autoloopkaroo.controller.ScrollLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollLogicTest {

    private fun dwells(vararg ms: Long): (Int) -> Long = { ms[it] }

    @Test fun `next page with a dwell is one press away`() {
        assertEquals(1 to 1, ScrollLogic.burst(0, 3, dwells(5000, 5000, 5000)))
        assertEquals(1 to 0, ScrollLogic.burst(2, 3, dwells(5000, 5000, 5000)))
    }

    @Test fun `pages at 0 s are pressed past in one burst`() {
        assertEquals(3 to 3, ScrollLogic.burst(0, 4, dwells(5000, 0, 0, 5000)))
        assertEquals(2 to 0, ScrollLogic.burst(2, 4, dwells(5000, 5000, 5000, 0)))
    }

    @Test fun `nothing to press with one page or only the current one not at 0 s`() {
        assertNull(ScrollLogic.burst(0, 1, dwells(5000)))
        assertNull(ScrollLogic.burst(0, 3, dwells(5000, 0, 0)))
        assertNull(ScrollLogic.burst(1, 3, dwells(0, 0, 0)))   // all at 0 s, reached by hand
    }

    @Test fun `no turn is not a turn at 0 m`() {
        assertFalse(ScrollLogic.validTurnDistance(0.0))
        assertFalse(ScrollLogic.validTurnDistance(-1.0))
        assertFalse(ScrollLogic.validTurnDistance(Double.NaN))
        assertFalse(ScrollLogic.validTurnDistance(Double.POSITIVE_INFINITY))
        assertTrue(ScrollLogic.validTurnDistance(12.5))
    }

    @Test fun `back to the page before the turn, forward and wrapping`() {
        assertEquals(0, ScrollLogic.pressesTo(2, 2, 5))
        assertEquals(2, ScrollLogic.pressesTo(1, 3, 5))
        assertEquals(3, ScrollLogic.pressesTo(4, 2, 5))   // map on page 4, back to page 2: 4→0→1→2
        assertEquals(0, ScrollLogic.pressesTo(0, 1, 0))
    }
}
