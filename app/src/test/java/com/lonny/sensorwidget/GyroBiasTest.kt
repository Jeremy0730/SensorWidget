package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class GyroBiasTest {
    private val dt = 0.02

    /**
     * Walks [minutes] with the phone flat while the gyro reads [biasPerMin] (deg/min, z) too much, through the real
     * attitude integration; the compass is off by a slowly wandering error. Returns how far north has turned (deg).
     */
    private fun walk(b: GyroBias, biasPerMin: Double, minutes: Int, seed: Long, compass: Boolean = true): Double {
        val rnd = Random(seed); val att = GyroAttitude(); val m = FloatArray(9)
        att.reference(floatArrayOf(0f, 0f, 0f, 1f))
        var yaw = 0.0; var err = 0.0; var t = 0L; var drift = 0.0
        for (i in 0 until (minutes * 60 / dt).toInt()) {
            t += (dt * 1e9).toLong()
            val rate = 20 * sin(i * dt / 15) // the walker turns about (deg/s, counter-clockwise +)
            yaw += rate * dt
            att.gyro(t, -Math.toRadians(b.applied[0]), -Math.toRadians(b.applied[1]), Math.toRadians(rate + biasPerMin / 60 - b.applied[2]))
            att.matrix(m)
            b.tick(dt, m[6].toDouble(), m[7].toDouble(), m[8].toDouble())
            if (i % 100 == 0) {
                err = 0.97 * err + 1.5 * rnd.nextGaussian() // ~6° for a minute
                // True north in the device frame, turned into the gyro's frame.
                val a = Math.toRadians(yaw + err)
                val x = sin(a); val y = cos(a)
                val north = WayMath.bearing(m[0] * x + m[1] * y, m[3] * x + m[4] * y)
                if (compass) b.north(t, -north)
                drift = WayMath.angleDiff(err, -north)
            }
        }
        return drift
    }

    @Test fun learnsAConstantBiasFromTheCompassAndThenHoldsWithoutIt() {
        for (bias in listOf(-3.45, 3.45)) {
            val without = walk(GyroBias(), bias, 30, 1, compass = false)
            assertTrue("$without", abs(without) > 95)
            val b = GyroBias()
            walk(b, bias, 30, 1)
            assertEquals(bias, b.applied[2] * 60, 1.0)
            // The next walk, in a garage without any compass, starts with what this one learned.
            val next = GyroBias().apply { load(b.save()) }
            val left = walk(next, bias, 30, 2, compass = false)
            assertTrue("$left", abs(left) < 35)
        }
    }

    @Test fun leavesAGoodGyroAlone() {
        var worst = 0.0; var wrong = 0
        for (seed in 1L..30L) { val b = GyroBias(); walk(b, 0.0, 15, seed); worst = maxOf(worst, abs(b.applied[2]) * 60); if (b.applied[2] != 0.0) wrong++ }
        assertTrue("$wrong of 30, worst $worst", wrong <= 2 && worst < 3)
    }

    @Test fun lyingStillMeasuresItAtOnce() {
        val b = GyroBias()
        assertTrue(!b.still(0.0, 0.0, -3.4 / 60, 1.0)) // too short
        assertTrue(b.still(0.0, 0.0, -3.4 / 60, 10.0))
        assertEquals(-3.4, b.applied[2] * 60, 0.2)
        assertEquals(0.0, b.applied[0], 0.0)
        // And it takes over from a wrong estimate.
        val c = GyroBias().apply { load(doubleArrayOf(0.0, 0.0, -3.0 / 60, 1e-4, 1e-4, 1e-4)) }
        assertTrue(c.applied[2] != 0.0)
        c.still(0.0, 0.0, 0.0, 30.0)
        assertEquals(0.0, c.applied[2] * 60, 0.4) // within what lying still can tell
    }

    @Test fun ignoresBrokenSavedValues() {
        val b = GyroBias()
        b.load(doubleArrayOf(1.0)); b.load(DoubleArray(6) { Double.NaN })
        assertEquals(0.0, b.applied[2], 0.0)
        b.load(doubleArrayOf(0.0, 0.0, 5.0, 0.0, 0.0, 0.0))
        assertEquals(10.0, b.applied[2] * 60, 1e-6)
    }
}
