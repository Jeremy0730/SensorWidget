package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogicTest {
    @Test fun distanceOneDegreeLatitude() {
        assertEquals(111_195.0, Geo.distance(0.0, 0.0, 1.0, 0.0), 200.0)
    }

    @Test fun distanceIsSymmetricAndZeroForSamePoint() {
        val d1 = Geo.distance(-12.46, 130.84, -12.40, 130.90)
        val d2 = Geo.distance(-12.40, 130.90, -12.46, 130.84)
        assertEquals(d1, d2, 1e-6)
        assertEquals(0.0, Geo.distance(-12.46, 130.84, -12.46, 130.84), 1e-6)
    }

    @Test fun angleDiffWrapsAround() {
        assertEquals(20.0, Geo.angleDiff(350.0, 10.0), 1e-9)
        assertEquals(180.0, Geo.angleDiff(0.0, 180.0), 1e-9)
    }

    @Test fun parseSpeedFormats() {
        assertEquals(60, SpeedLimits.parseSpeed("60"))
        assertEquals(80, SpeedLimits.parseSpeed("80;60"))
        assertEquals(48, SpeedLimits.parseSpeed("30 mph"))
        assertEquals(50, SpeedLimits.parseSpeed("AU:urban"))
        assertEquals(100, SpeedLimits.parseSpeed("au:rural"))
        assertNull(SpeedLimits.parseSpeed("none"))
        assertNull(SpeedLimits.parseSpeed(""))
        assertNull(SpeedLimits.parseSpeed(null))
    }

    @Test fun alertThresholdNegativeTolerance() {
        // Limit 70, tolerance -10: alert from 60.
        assertFalse(DriveService.reachesAlert(59.9f, 70, -10))
        assertTrue(DriveService.reachesAlert(60f, 70, -10))
    }

    @Test fun alertThresholdZeroAndPositive() {
        assertFalse(DriveService.reachesAlert(70f, 70, 0))
        assertTrue(DriveService.reachesAlert(70.5f, 70, 0))
        assertFalse(DriveService.reachesAlert(75f, 70, 5))
        assertTrue(DriveService.reachesAlert(76f, 70, 5))
    }

    @Test fun perfSplitsRoundTrip() {
        val l = listOf(PerfSplit("60", 3.21, 60.0, 25.5), PerfSplit("201m", 9.87, 112.4, 201.0))
        assertEquals(l, PerfRun.decode(PerfRun.encode(l)))
        assertTrue(PerfRun.decode("").isEmpty())
    }

    @Test fun versionComparison() {
        assertTrue(Updater.isNewer("3.1.2", "3.1"))
        assertTrue(Updater.isNewer("3.1.10", "3.1.9"))
        assertTrue(Updater.isNewer("v3.2.1", "3.1.30"))
        assertFalse(Updater.isNewer("3.1.2", "3.1.2"))
        assertFalse(Updater.isNewer("3.1.1", "3.1.2"))
    }
}
