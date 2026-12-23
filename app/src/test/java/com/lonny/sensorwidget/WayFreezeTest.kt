package com.lonny.sensorwidget

import com.lonny.sensorwidget.WayFreeze.Count
import org.junit.Assert.assertEquals
import org.junit.Test

class WayFreezeTest {
    private val s = 1_000_000_000L

    @Test fun countsWhatWasWalkedWhileFrozen() {
        // 100 steps seen, then 130 s frozen (200 steps), then 10 more steps seen by both.
        val c = listOf(Count(10 * s, 1000f, 90), Count(20 * s, 1010f, 100), Count(155 * s, 1210f, 100), Count(160 * s, 1220f, 110))
        assertEquals(200, WayFreeze.missed(c, 25 * s))
    }

    @Test fun nothingKnownNothingAdded() {
        assertEquals(0, WayFreeze.missed(emptyList(), 25 * s))
        assertEquals(0, WayFreeze.missed(listOf(Count(30 * s, 10f, 0)), 25 * s)) // no reading from before
        assertEquals(0, WayFreeze.missed(listOf(Count(10 * s, 10f, 0)), 25 * s)) // none since
        assertEquals(0, WayFreeze.missed(listOf(Count(10 * s, 500f, 0), Count(40 * s, 3f, 2)), 25 * s)) // reboot
        // Our detector saw more than the counter: never negative.
        assertEquals(0, WayFreeze.missed(listOf(Count(10 * s, 10f, 0), Count(40 * s, 15f, 9)), 25 * s))
    }
}
