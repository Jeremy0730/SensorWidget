package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class WayFusionTest {
    /**
     * The failure seen in the field: the walking heading is off by 35° (pocket / drift) and steps are 10 % short,
     * with GPS at ±8 m. The EKF must learn both and keep the track on the true path.
     */
    @Test fun ekfLearnsHeadingBiasAndScaleFromGps() {
        val rnd = Random(1)
        val ekf = PdrEkf()
        var tx = 0.0; var ty = 0.0
        var maxErrLate = 0.0
        val legs = listOf(180.0 to 300, 215.0 to 1500, 180.0 to 400) // true bearing, steps
        var n = 0
        for ((bearing, count) in legs) repeat(count) {
            val len = 0.7
            tx += len * sin(Math.toRadians(bearing)); ty += len * cos(Math.toRadians(bearing))
            // Sensors: heading 35° too far clockwise + noise, step length 10 % short.
            ekf.step(len * 0.9 * (1 + rnd.nextGaussian() * 0.03), bearing + 35 + rnd.nextGaussian() * 3)
            n++
            if (n % 2 == 0) ekf.gps(tx + rnd.nextGaussian() * 6, ty + rnd.nextGaussian() * 6, 8.0)
            if (n > 600) maxErrLate = maxOf(maxErrLate, hypot(ekf.x - tx, ekf.y - ty))
        }
        assertEquals(-35.0, ekf.biasDeg, 4.0)
        assertEquals(1 / 0.9, ekf.scale, 0.05)
        assertTrue("max error after convergence $maxErrLate", maxErrLate < 12)
    }

    /** Learned bias and scale keep dead reckoning accurate after GPS is lost (going indoors). */
    @Test fun ekfCarriesCalibrationIndoors() {
        val rnd = Random(2)
        val ekf = PdrEkf()
        var tx = 0.0; var ty = 0.0
        fun walk(bearing: Double, steps: Int, gps: Boolean) = repeat(steps) {
            tx += 0.7 * sin(Math.toRadians(bearing)); ty += 0.7 * cos(Math.toRadians(bearing))
            ekf.step(0.7 * 0.9, bearing + 20 + rnd.nextGaussian() * 2)
            if (gps && it % 2 == 0) ekf.gps(tx + rnd.nextGaussian() * 5, ty + rnd.nextGaussian() * 5, 6.0)
        }
        walk(90.0, 400, true); walk(0.0, 400, true); walk(270.0, 200, true)
        val e0 = hypot(ekf.x - tx, ekf.y - ty)
        walk(180.0, 300, false); walk(90.0, 300, false) // 420 m indoors, no GPS
        val err = hypot(ekf.x - tx, ekf.y - ty)
        assertTrue("indoor error $err m (was $e0 m when GPS was lost) over 420 m", err < e0 + 420 * 0.04)
    }

    @Test fun ekfResetsWhenGpsKeepsDisagreeing() {
        val ekf = PdrEkf()
        repeat(100) { ekf.step(0.7, 0.0) } // thinks it is 70 m north
        var res = PdrEkf.Gps.ACCEPTED
        repeat(4) { res = ekf.gps(500.0, 0.0, 5.0) }
        assertEquals(PdrEkf.Gps.RESET, res)
        assertEquals(500.0, ekf.x, 1e-6)
    }

    @Test fun ekfRotateKeepsGeometry() {
        val ekf = PdrEkf()
        repeat(10) { ekf.step(1.0, 0.0) }
        ekf.rotate(90.0)
        assertEquals(10.0, ekf.x, 1e-6); assertEquals(0.0, ekf.y, 1e-6)
    }

    @Test fun headingObservationGatesOutliers() {
        val ekf = PdrEkf()
        assertTrue(ekf.heading(5.0, 5.0))
        assertTrue(ekf.biasDeg > 1)
        assertTrue(!ekf.heading(170.0, 5.0)) // a disturbed compass reading is ignored
    }

    // ---------------- lifts ----------------

    private fun ride(up: Boolean, accel: Double, accT: Double, cruiseT: Double, noise: Double, rnd: Random, bias: Double = 0.03): DoubleArray {
        val hz = WayLift.HZ
        val seq = ArrayList<Double>()
        fun seg(t: Double, a: Double) = repeat((t * hz).toInt()) { seq += a + bias + rnd.nextGaussian() * noise }
        val s = if (up) 1.0 else -1.0
        seg(1.0, 0.0); seg(accT, s * accel); seg(cruiseT, 0.0); seg(accT, -s * accel); seg(1.0, 0.0)
        return seq.toDoubleArray()
    }

    @Test fun liftRidesAreMeasured() {
        val rnd = Random(3)
        // 1.5 m/s after 1.5 s at 1 m/s², cruise 6 s: h = 1.5·1.5 + 1.5·6 = 11.25 m ≈ 3 floors.
        val h = WayLift.evaluate(ride(true, 1.0, 1.5, 6.0, 0.05, rnd))!!
        assertEquals(11.25, h, 1.0)
        assertEquals(3, WayLift.floors(h))
        val d = WayLift.evaluate(ride(false, 0.8, 1.2, 2.0, 0.05, rnd))!!
        assertTrue(d < -2.5)
        assertEquals(-1, WayLift.floors(d))
    }

    @Test fun handMotionIsNotALift() {
        val rnd = Random(4)
        val hz = WayLift.HZ
        // Phone moved up and down in the hand while waiting at a crossing: oscillation ~1 Hz.
        val wave = DoubleArray(20 * hz) { i -> 1.2 * sin(2 * PI * 1.0 * i / hz) + rnd.nextGaussian() * 0.1 }
        assertNull(WayLift.evaluate(wave))
        // Picking the phone up once (short up then down) is too small / too short.
        val lift = DoubleArray(4 * hz) { i -> val t = i.toDouble() / hz; if (t in 1.0..1.25) 2.0 else if (t in 1.25..1.5) -2.0 else 0.0 }
        assertNull(WayLift.evaluate(lift))
        // Pure noise with bias (what double-integrating ~90 s of nothing used to turn into hundreds of metres).
        val noise = DoubleArray(90 * hz) { rnd.nextGaussian() * 0.2 + 0.05 }
        assertNull(WayLift.evaluate(noise))
        // Unbalanced pulses (velocity not returned to zero): not a ride.
        val unbalanced = ride(true, 1.0, 1.5, 3.0, 0.03, rnd).also { a -> for (i in a.size - 2 * hz until a.size - hz) a[i] = 0.0 }
        assertNull(WayLift.evaluate(unbalanced))
        assertTrue(abs(WayLift.floors(500.0)) <= 25)
    }

    // ---------------- yaw from rotation matrices ----------------

    private fun rz(deg: Double): Array<DoubleArray> { val r = Math.toRadians(deg); return arrayOf(doubleArrayOf(cos(r), -sin(r), 0.0), doubleArrayOf(sin(r), cos(r), 0.0), doubleArrayOf(0.0, 0.0, 1.0)) }
    private fun rx(deg: Double): Array<DoubleArray> { val r = Math.toRadians(deg); return arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, cos(r), -sin(r)), doubleArrayOf(0.0, sin(r), cos(r))) }
    private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { a[i][it] * b[it][j] } } }
    private fun flat(m: Array<DoubleArray>) = FloatArray(9) { m[it / 3][it % 3].toFloat() }

    @Test fun yawIgnoresArmSwingButSeesTurns() {
        // Phone hanging at the side (top down), body facing some direction.
        val hang = mul(rz(30.0), rx(-90.0))
        var prev = flat(hang)
        var total = 0.0
        // Arm swing: ±35° about the body's lateral (world-horizontal) axis, several steps.
        for (i in 1..200) {
            val swing = 35 * sin(i * 0.3)
            val lateral = mul(mul(rz(30.0), rx(swing)), rz(-30.0)) // rotation about the horizontal axis of the body
            val now = flat(mul(lateral, hang))
            total += WayYaw.increment(prev, now); prev = now
        }
        assertEquals(0.0, total, 0.5)
        // Body turns right 90° (clockwise seen from above = rotation by -90° about z) while swinging.
        for (i in 1..90) {
            val now = flat(mul(rz(-i.toDouble()), mul(rx(10 * sin(i * 0.5)), hang)))
            total += WayYaw.increment(prev, now); prev = now
        }
        assertEquals(90.0, total, 6.0)
    }

    @Test fun lateStepsUseTheHeadingOfTheirOwnTime() {
        val h = MotionHistory(300)
        // 50 Hz for 4 s: heading 0° for 2 s, then a 90° turn.
        for (i in 0 until 200) { val t = i * 20_000_000L; h.addHeading(t, if (i < 100) 0.0 else 90.0); h.addAccel(t, if (i == 50) 3.0 else if (i == 60) -2.0 else 0.0) }
        assertEquals(0.0, h.headingAt(1_000_000_000L)!!, 1e-9)   // a step at 1 s, delivered after the turn
        assertEquals(90.0, h.headingAt(3_000_000_000L)!!, 1e-9)
        assertEquals(45.0, h.headingAt(1_990_000_000L)!!, 1e-6)  // interpolated
        assertEquals(3.0 to -2.0, h.accelRange(0L, 1_500_000_000L))
        // Ring buffer keeps only the newest samples.
        val r = MotionHistory(100)
        for (i in 0 until 200) r.addHeading(i * 20_000_000L, if (i < 100) 0.0 else 90.0)
        assertEquals(90.0, r.headingAt(0L)!!, 1e-9)
    }

    private fun walkSignal(seconds: Double, hz: Double, amp: Double, rnd: Random, quietBefore: Double = 2.0): Pair<LongArray, DoubleArray> {
        val n = ((quietBefore + seconds) * 50).toInt()
        val t = LongArray(n) { it * 20_000_000L }
        val a = DoubleArray(n) { i ->
            val s = i / 50.0
            (if (s < quietBefore) 0.0 else amp * sin(2 * PI * hz * (s - quietBefore))) + rnd.nextGaussian() * 0.15
        }
        return t to a
    }

    @Test fun missedStartStepsAreRecovered() {
        val rnd = Random(5)
        // Quiet 2 s, then walking at 1.8 steps/s (±3 m/s²) for 6 s; the system reports its first step at 8 s.
        val (t, a) = walkSignal(6.0, 1.8, 3.0, rnd)
        val filled = WayStepFill.fill(t, a, 0L, 8_000_000_000L)
        // 6 s × 1.8 = 10.8 peaks; the last one (within 0.3 s of the system step) belongs to the system step.
        assertTrue("filled ${filled.size}", filled.size in 9..11)
        assertTrue(filled.zipWithNext().all { (p, q) -> q.t - p.t in 450_000_000L..650_000_000L })
    }

    @Test fun noStepsInventedFromHandling() {
        val rnd = Random(6)
        // Phone picked up once and put down: one bump.
        val n = 400; val t = LongArray(n) { it * 20_000_000L }
        val a = DoubleArray(n) { i -> val s = i / 50.0; (if (s in 3.0..3.3) 2.5 else if (s in 3.3..3.6) -2.0 else 0.0) + rnd.nextGaussian() * 0.15 }
        assertEquals(0, WayStepFill.fill(t, a, 0L, 8_000_000_000L).size)
        // Standing and fidgeting: small motions.
        val f = DoubleArray(n) { rnd.nextGaussian() * 0.4 }
        assertEquals(0, WayStepFill.fill(t, f, 0L, 8_000_000_000L).size)
        // Walking that stopped long before the system step: not part of this walk.
        val (tw, aw) = walkSignal(3.0, 1.8, 3.0, rnd, quietBefore = 0.5)
        val longT = tw + LongArray(200) { tw.last() + (it + 1) * 20_000_000L }
        val longA = aw + DoubleArray(200) { rnd.nextGaussian() * 0.1 }
        assertEquals(0, WayStepFill.fill(longT, longA, 0L, longT.last() + 100_000_000L).size)
    }

    @Test fun shufflesAndPivotsAreShortSteps() {
        val k = 0.4672
        val normal = WayStep.length(k, 7.0, 7.0, 0.0)
        assertEquals(k * Math.pow(7.0, 0.25), normal, 1e-9)                // ordinary step: plain Weinberg
        assertTrue(WayStep.length(k, 3.0, 7.0, 0.0) < normal * 0.6)          // hesitant, weak step
        assertTrue(WayStep.length(k, 7.0, 7.0, 90.0) < normal * 0.45)        // pivoting through 90°
        assertTrue(WayStep.length(k, 2.8, 7.0, 120.0) < 0.2)                 // shuffling round on the spot
        val m = SwingMedian()
        listOf(6.0, 8.0, 7.5, 6.5, 2.0, 9.0).forEach { m.offer(it, 0.0) }   // the weak 2.0 is not "typical"
        m.offer(8.0, 45.0)                                                   // nor a turning step
        assertEquals(7.5, m.median(), 1e-9)
    }

    @Test fun walkAxisFindsTheWalkingDirection() {
        val rnd = Random(7)
        val w = WalkAxis()
        // Walking towards bearing 30°: forward/back surge ±1.5 m/s² at step rate, side sway ±0.5 at half step rate.
        val fwd = Math.toRadians(30.0)
        for (i in 0 until 80) {
            val t = i / 50.0
            val surge = 1.5 * sin(2 * PI * 1.8 * t); val sway = 0.5 * sin(2 * PI * 0.9 * t)
            w.add(surge * sin(fwd) + sway * cos(fwd) + rnd.nextGaussian() * 0.1, surge * cos(fwd) - sway * sin(fwd) + rnd.nextGaussian() * 0.1)
        }
        val (axis, lin) = w.axis()!!
        assertEquals(30.0, WalkAxis.nearest(axis, 20.0), 5.0)
        assertEquals(210.0, WalkAxis.nearest(axis, 200.0), 5.0)
        assertTrue("linearity $lin", lin > 3)
    }

    /**
     * Seen in a recorded walk: the position was 20 m off GPS and each fix turned the heading bias ~5° and shrank the
     * step scale, until bias had spun round and scale sat at its 0.6 floor. A single fix may only nudge them.
     */
    @Test fun oneFixCannotSpinTheBiasOrCollapseTheScale() {
        val ekf = PdrEkf()
        repeat(60) { ekf.step(0.7, 90.0) } // 42 m east
        val b0 = ekf.biasDeg; val s0 = ekf.scale
        val r = ekf.gps(ekf.x - 5.0, ekf.y - 20.0, 9.0) // within the gate, but far off
        assertEquals(PdrEkf.Gps.ACCEPTED, r)
        assertTrue(!ekf.lastAgreed)
        assertTrue("bias moved ${ekf.biasDeg - b0}°", abs(ekf.biasDeg - b0) <= 2.0 + 1e-9)
        assertTrue("scale moved ${ekf.scale - s0}", abs(ekf.scale - s0) <= 0.01 + 1e-9)
    }

    @Test
    fun ownStepsFollowTheWalkingRhythm() {
        // 20 s of walking at 1.8 steps/s (vertical acceleration ±3 m/s²), sampled at 50 Hz.
        val n = 1000
        val t = LongArray(n) { it * 20_000_000L }
        val a = DoubleArray(n) { 3 * kotlin.math.sin(2 * Math.PI * 1.8 * it * 0.02) }
        val until = t.last()
        val fresh = WayStepFill.ownSteps(t, a, 0L, until)
        assertEquals((19.5 * 1.8).toInt().toDouble(), fresh.size.toDouble(), 2.0)
        // Carrying on from a step 0.55 s before the first peak: no warm-up needed.
        val first = fresh.first().t
        val linked = WayStepFill.ownSteps(t, a, first - 555_000_000L, until)
        assertEquals(fresh.size, linked.size)
        // Only the last half second is held back: it cannot be judged yet.
        assertTrue(until - fresh.last().t in 500_000_000L..1_100_000_000L)
    }

    @Test
    fun ownStepsIgnoreHandlingThePhone() {
        // Standing: two bumps (picking the phone up, putting it down) 3 s apart, and a short wobble of three peaks.
        val n = 600
        val t = LongArray(n) { it * 20_000_000L }
        val a = DoubleArray(n) { i ->
            val s = i * 0.02
            fun bump(c: Double) = 4 * kotlin.math.exp(-((s - c) * (s - c)) / 0.005)
            bump(2.0) + bump(5.0) + (if (s in 8.0..9.6) 3 * kotlin.math.sin(2 * Math.PI * 1.8 * (s - 8.0)) else 0.0)
        }
        assertTrue(WayStepFill.ownSteps(t, a, 0L, t.last()).isEmpty())
    }
}
