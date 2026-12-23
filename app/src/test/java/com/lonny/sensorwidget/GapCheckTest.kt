package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GapCheckTest {
    private val s = 1_000_000_000L

    private fun GapCheck.feed(vararg d: Double): Double? { var r: Double? = null; d.forEachIndexed { i, x -> r = offer(100 * s + i * s, x) ?: r }; return r }

    @Test fun correctsWhatTheGapGotWrong() {
        val c = GapCheck().apply { start(99 * s) }
        assertEquals(-89.0, c.feed(-90.0, -85.0, -88.0, 175.0, -91.0)!!, 3.0) // one bad reading does not matter
        assertNull(c.offer(200 * s, -90.0)) // done until the next gap
    }

    @Test fun smallDifferencesAndDisturbedCompassesAreLeftAlone() {
        assertEquals(0.0, GapCheck().apply { start(99 * s) }.feed(10.0, 12.0, 8.0, 15.0, 9.0)!!, 0.0)
        // Disturbed: no answer yet; it waits for cleaner readings instead.
        val c = GapCheck().apply { start(99 * s) }
        assertNull(c.feed(-90.0, 60.0, 170.0, 10.0, -150.0))
        assertEquals(-60.0, (0..4).mapNotNull { c.offer(110 * s + it * s, -60.0) }.single(), 1e-9)
    }

    @Test fun waitsUntilTheBridgeIsDone() {
        val c = GapCheck().apply { start(99 * s, 3 * s) }
        assertNull(c.offer(100 * s, -90.0)); assertNull(c.offer(101 * s, -90.0)) // before 102 s: ignored
        assertEquals(-90.0, (0..4).mapNotNull { c.offer(102 * s + it * s, -90.0) }.single(), 1e-9)
    }

    @Test fun aroundOneEightyDoesNotAverageToZero() {
        assertEquals(179.0, GapCheck().apply { start(99 * s) }.feed(178.0, -178.0, 179.0, 176.0, -179.0)!!, 1.0)
    }

    @Test fun onlyAfterAGapAndNotForever() {
        val c = GapCheck()
        assertNull(c.feed(-90.0, -90.0, -90.0, -90.0, -90.0))
        c.start(0)
        assertNull(c.feed(-90.0, -90.0, -90.0, -90.0, -90.0)) // more than a minute later
    }
}
