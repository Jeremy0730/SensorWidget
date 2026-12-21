package com.lonny.sensorwidget

import com.lonny.sensorwidget.ParkDetector.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkDetectorTest {
    private var t = 1_000_000L
    /** One fix a second. */
    private fun ParkDetector.go(speed: Double, seconds: Int, acc: Double = 5.0) = (1..seconds).mapNotNull { t += 1000; fix(t, speed, acc) }
    /** Steps at 1.8 a second. */
    private fun ParkDetector.walk(steps: Int) = (1..steps).mapNotNull { t += 550; step(t) }

    @Test fun driveThenWalkIsParking() {
        val d = ParkDetector()
        assertEquals(listOf(Event.DROVE), d.go(14.0, 60))
        d.go(0.0, 90) // red light, or just parked
        assertTrue(d.driving)
        assertEquals(listOf(Event.PARKED), d.walk(40)) // only once
        assertFalse(d.driving)
    }

    @Test fun garageWithoutGpsStillWorks() {
        val d = ParkDetector(); d.go(12.0, 30)
        t += 8 * 60_000 // under ground, no fixes at all
        assertEquals(listOf(Event.PARKED), d.walk(9))
    }

    @Test fun walkingRunningAndCyclingAreNotDriving() {
        val d = ParkDetector()
        assertTrue(d.go(1.4, 600).isEmpty()); assertTrue(d.go(4.5, 600).isEmpty()); assertTrue(d.go(6.0, 600).isEmpty())
        assertTrue(d.walk(50).isEmpty())
    }

    @Test fun aGpsGlitchIsNotADrive() {
        val d = ParkDetector()
        d.go(0.5, 10); d.go(20.0, 2); d.go(0.5, 10); d.go(20.0, 2)
        assertFalse(d.driving)
        assertTrue(d.go(20.0, 60, acc = 80.0).isEmpty())
    }

    @Test fun stepsWhileTheVehicleMovesAreIgnored() {
        val d = ParkDetector(); d.go(14.0, 30)
        // Walking down a moving bus or train, or bumps read as steps.
        repeat(60) { t += 550; d.fix(t, 9.0, 5.0); assertNull(d.step(t + 10)) }
        assertTrue(d.driving)
        // Single bumps and shuffling in the seat.
        d.go(0.0, 10); d.walk(4); t += 5000; d.walk(5); t += 5000
        assertTrue(d.driving)
    }

    @Test fun givesUpAfterAWhileAndCanStartAgain() {
        val d = ParkDetector(); d.go(14.0, 30)
        assertNull(d.tick(t + 10 * 60_000)); t += 31 * 60_000
        assertEquals(Event.GAVE_UP, d.tick(t))
        assertTrue(d.walk(30).isEmpty())
        assertEquals(listOf(Event.DROVE), d.go(14.0, 30))
    }

    @Test fun carConnectionCountsAsDriving() {
        val d = ParkDetector(carOnly = true)
        assertTrue(d.go(20.0, 60).isEmpty()) // a bus
        assertNull(d.car(t, false))
        assertEquals(Event.DROVE, d.car(t, true))
        assertTrue(d.walk(12).isEmpty()) // still connected: more proof needed
        t += 60_000; assertNull(d.tick(t + 60 * 60_000)) // parked with the car on is still a drive
        d.car(t, false)
        assertEquals(listOf(Event.PARKED), d.walk(9))
    }
}
