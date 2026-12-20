package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DayStepsTest {
    @Test fun firstReadingStartsTodayAtZero() {
        val s = DaySteps.observe(DayStepState(), 12_000f, "2026-12-19")
        assertEquals(0f, DaySteps.todayCount(s), 0f)
        assertEquals(12_000f, s.baseline, 0f)
    }

    @Test fun sameDayCountsOnlyNewSteps() {
        var s = DaySteps.observe(DayStepState(), 12_000f, "2026-12-19")
        s = DaySteps.observe(s, 12_340f, "2026-12-19")
        assertEquals(340f, DaySteps.todayCount(s), 0f)
    }

    @Test fun newDayCountsStepsSinceLastReading() {
        var s = DaySteps.observe(DayStepState(), 12_000f, "2026-12-19")
        s = DaySteps.observe(s, 12_800f, "2026-12-19")
        s = DaySteps.observe(s, 12_860f, "2026-12-20")
        assertEquals(60f, DaySteps.todayCount(s), 0f)
    }

    @Test fun midnightWithoutANewStepResetsToZero() {
        var s = DaySteps.observe(DayStepState(), 5_000f, "2026-12-19")
        s = DaySteps.observe(s, 5_200f, "2026-12-19")
        s = DaySteps.roll(s, "2026-12-20")
        assertEquals(0f, DaySteps.todayCount(s), 0f)
        s = DaySteps.observe(s, 5_215f, "2026-12-20")
        assertEquals(15f, DaySteps.todayCount(s), 0f)
    }

    @Test fun rebootKeepsStepsAlreadyCountedToday() {
        var s = DaySteps.observe(DayStepState(), 8_000f, "2026-12-19")
        s = DaySteps.observe(s, 8_200f, "2026-12-19")
        s = DaySteps.observe(s, 40f, "2026-12-19")
        assertEquals(240f, DaySteps.todayCount(s), 0f)
        s = DaySteps.observe(s, 55f, "2026-12-19")
        assertEquals(255f, DaySteps.todayCount(s), 0f)
    }

    @Test fun rebootAfterMidnightCountsStepsSinceBoot() {
        var s = DaySteps.observe(DayStepState(), 8_000f, "2026-12-19")
        s = DaySteps.observe(s, 8_200f, "2026-12-19")
        s = DaySteps.roll(s, "2026-12-20")
        s = DaySteps.observe(s, 30f, "2026-12-20")
        assertEquals(30f, DaySteps.todayCount(s), 0f)
    }

    @Test fun unchangedCounterDoesNotChangeToday() {
        var s = DaySteps.observe(DayStepState(), 100f, "2026-12-19")
        s = DaySteps.observe(s, 100f, "2026-12-19")
        assertEquals(0f, DaySteps.todayCount(s), 0f)
        assertTrue(DaySteps.todayCount(DayStepState()).isNaN())
    }
}
