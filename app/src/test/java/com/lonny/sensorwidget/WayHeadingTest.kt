package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class WayHeadingTest {
    // ---- small rotation toolkit (row-major 3×3, device → world, x east, y north, z up) ----
    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { k -> val i = k / 3; val j = k % 3; (0..2).sumOf { a[i * 3 + it] * b[it * 3 + j] } }
    private fun tr(a: DoubleArray) = DoubleArray(9) { k -> a[(k % 3) * 3 + k / 3] }
    private fun rx(a: Double) = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(a), -sin(a), 0.0, sin(a), cos(a))
    private fun ry(a: Double) = doubleArrayOf(cos(a), 0.0, sin(a), 0.0, 1.0, 0.0, -sin(a), 0.0, cos(a))
    private fun rz(a: Double) = doubleArrayOf(cos(a), -sin(a), 0.0, sin(a), cos(a), 0.0, 0.0, 0.0, 1.0)
    private fun rad(d: Double) = Math.toRadians(d)

    /** Rotation vector values (x, y, z, w) for a rotation matrix. */
    private fun quat(m: DoubleArray): FloatArray {
        val t = m[0] + m[4] + m[8]
        val w: Double; val x: Double; val y: Double; val z: Double
        if (t > 0) { val s = sqrt(t + 1) * 2; w = s / 4; x = (m[7] - m[5]) / s; y = (m[2] - m[6]) / s; z = (m[3] - m[1]) / s }
        else if (m[0] > m[4] && m[0] > m[8]) { val s = sqrt(1 + m[0] - m[4] - m[8]) * 2; w = (m[7] - m[5]) / s; x = s / 4; y = (m[1] + m[3]) / s; z = (m[2] + m[6]) / s }
        else if (m[4] > m[8]) { val s = sqrt(1 + m[4] - m[0] - m[8]) * 2; w = (m[2] - m[6]) / s; x = (m[1] + m[3]) / s; y = s / 4; z = (m[5] + m[7]) / s }
        else { val s = sqrt(1 + m[8] - m[0] - m[4]) * 2; w = (m[3] - m[1]) / s; x = (m[2] + m[6]) / s; y = (m[5] + m[7]) / s; z = s / 4 }
        return if (w < 0) floatArrayOf(-x.toFloat(), -y.toFloat(), -z.toFloat(), -w.toFloat()) else floatArrayOf(x.toFloat(), y.toFloat(), z.toFloat(), w.toFloat())
    }

    /** Body-frame angular rate that takes attitude [a] to [b] in [dt] s (what the gyroscope measures). */
    private fun rate(a: DoubleArray, b: DoubleArray, dt: Double): DoubleArray {
        val d = mul(tr(a), b)
        val ang = acos(((d[0] + d[4] + d[8] - 1) / 2).coerceIn(-1.0, 1.0))
        val f = if (ang < 1e-9) 0.5 else ang / (2 * sin(ang))
        return doubleArrayOf((d[7] - d[5]) * f / dt, (d[2] - d[6]) * f / dt, (d[3] - d[1]) * f / dt)
    }

    /** Bearing (clockwise from north) of a world-frame horizontal vector. */
    private fun bearingOf(x: Double, y: Double) = WayMath.bearing(x, y)

    /**
     * Phone attitude for a walker heading [walk] degrees: [grip] (phone in the hand, relative to the walker), swung by
     * [pitch] about the walker's sideways axis and [roll] about the forward axis.
     */
    private fun attitude(walk: Double, grip: DoubleArray, pitch: Double, roll: Double) =
        mul(mul(mul(rz(-rad(walk)), rx(pitch)), ry(roll)), grip)

    private class Run(val heading: List<Double>, val oldSum: List<Double>, val pointing: List<Double>)

    /**
     * Simulates [seconds] of walking at 100 Hz: [walk](t) the true walking direction, [grip](t) the phone in the hand,
     * [swing] whether the arm swings (≈1 Hz, pitch ±35° and roll ±15° a quarter-cycle apart: what makes summed yaw drift).
     */
    private fun simulate(seconds: Double, walk: (Double) -> Double, grip: (Double) -> DoubleArray, swing: (Double) -> Boolean): Run {
        val att = GyroAttitude(); val dir = WalkDirection()
        val hz = 100; val dt = 1.0 / hz
        fun at(t: Double): DoubleArray {
            val s = if (swing(t)) 1.0 else 0.0
            return attitude(walk(t), grip(t), s * rad(35.0) * sin(2 * PI * 0.95 * t), s * rad(15.0) * cos(2 * PI * 0.95 * t))
        }
        val heading = ArrayList<Double>(); val old = ArrayList<Double>(); val pointing = ArrayList<Double>()
        val m = FloatArray(9); val prevF = FloatArray(9); var oldSum = 0.0; var hasPrev = false
        var prev = at(0.0)
        att.reference(quat(prev))
        for (k in 1..(seconds * hz).toInt()) {
            val t = k * dt
            val cur = at(t)
            val w = rate(prev, cur, dt)
            att.reference(quat(cur))
            att.gyro((t * 1e9).toLong(), w[0], w[1], w[2])
            att.matrix(m)
            heading += dir.update((t * 1e9).toLong(), m)
            pointing += dir.pointing
            if (hasPrev) oldSum += WayYaw.increment(prevF, m)
            System.arraycopy(m, 0, prevF, 0, 9); hasPrev = true
            old += oldSum
            prev = cur
        }
        return Run(heading, old, pointing)
    }

    /** Screen up, top edge forward, tilted 30° towards the face: looking at the phone. */
    private val looking = rx(rad(30.0))
    /** Hanging at the side, top edge down, screen facing the leg, a little twisted: swinging in the hand. */
    private val hanging = mul(rz(rad(25.0)), mul(rx(rad(-100.0)), ry(rad(80.0))))

    @Test fun gyroAttitudeIntegratesTurns() {
        val att = GyroAttitude()
        att.reference(floatArrayOf(0f, 0f, 0f, 1f)) // level, top edge north
        for (k in 1..200) att.gyro(k * 10_000_000L, 0.0, 0.0, 0.5) // 0.5 rad/s anticlockwise for 2 s
        val m = FloatArray(9); att.matrix(m)
        // Top edge (device y) now points 57.3° anticlockwise of north.
        assertEquals(360 - Math.toDegrees(0.995), bearingOf(m[1].toDouble(), m[4].toDouble()), 0.5)
    }

    @Test fun tiltCorrectionDoesNotTurnTheHeading() {
        val att = GyroAttitude()
        att.reference(floatArrayOf(0f, 0f, 0f, 1f))
        // The reference now says the phone is tilted 30° about its x axis; the gyro saw nothing (it was wrong).
        val tilted = quat(rx(rad(30.0)))
        repeat(500) { k -> att.reference(tilted); att.gyro((k + 1) * 10_000_000L, 0.0, 0.0, 0.0) }
        val m = FloatArray(9); att.matrix(m)
        // Our up matches the reference's up ...
        val ref = rx(rad(30.0))
        assertEquals(ref[7], m[7].toDouble(), 0.01); assertEquals(ref[8], m[8].toDouble(), 0.01)
        // ... and the device x axis still points east: no heading change.
        assertEquals(90.0, bearingOf(m[0].toDouble(), m[3].toDouble()), 0.5)
    }

    @Test fun swingingOnAStraightLineDoesNotDrift() {
        val r = simulate(60.0, { 0.0 }, { hanging }, { true })
        val h = r.heading.drop(200)
        val spread = h.max() - h.min()
        val oldDrift = abs(r.oldSum.last() - r.oldSum[200])
        println("swinging 60 s straight: cycle heading spread ${"%.1f".format(spread)}°, summed yaw drifted ${"%.1f".format(oldDrift)}°")
        assertTrue("spread $spread", spread < 6)
        assertTrue("summed yaw should drift here (else the test motion is too gentle): $oldDrift", oldDrift > 3 * spread)
    }

    @Test fun turnsWhileSwingingAreMeasured() {
        // Straight, then a 90° right turn over 2 s at t = 20 s, then straight.
        val r = simulate(40.0, { t -> if (t < 20) 0.0 else if (t < 22) 45 * (t - 20) else 90.0 }, { hanging }, { true })
        val before = r.heading[1800]; val after = r.heading.last()
        assertEquals(90.0, after - before, 5.0)
    }

    @Test fun regripIsNotATurn() {
        // Looking at the phone for 15 s, then letting it down to swing at the side; walking straight north all along.
        val r = simulate(30.0, { 0.0 }, { t -> if (t < 15) looking else hanging }, { t -> t >= 15.5 })
        val before = r.heading[1400]; val after = r.heading.last()
        val pointBefore = r.pointing[1400]
        println("regrip: heading moved ${"%.1f".format(WayMath.angleDiff(before, after))}°, phone pointing was $pointBefore")
        assertTrue("heading moved ${after - before}", abs(WayMath.angleDiff(before, after)) < 15)
    }

    @Test fun gripAngleLearnsFromViewingAndFromTheStepAxis() {
        val g = GripAngle()
        repeat(200) { g.viewing(10.0, 30.0) } // phone heading 10°, it points (and so the walker goes) 30°
        assertEquals(20.0, g.value, 0.5)
        // Swinging: phone heading 100°, clear step axis along 41°/221° (the walker goes 41°, 59° away).
        val s = GripAngle()
        repeat(40) { s.axis(100.0, 41.0, 20.0) }
        assertEquals(-59.0, s.value, 2.0)
        // A weak axis teaches nothing.
        val w = GripAngle(); repeat(40) { w.axis(100.0, 41.0, 2.0) }
        assertEquals(0.0, w.value, 1e-9)
    }

    @Test
    fun aGyroGapIsBridgedByTheReference() {
        // Phone flat, top edge forward. Every sensor stops for 6 s while the walker turns round by 130°; the system
        // rotation vector (whose own heading is 40° off: it does not matter) has the turn when it comes back.
        for (refFirst in listOf(true, false)) {
            val att = GyroAttitude(); val m = FloatArray(9)
            fun refOf(h: Double) = quat(mul(rz(rad(40.0)), rz(-rad(h))))
            var t = 0L; val dt = 20_000_000L; var h = 10.0
            att.reference(refOf(h), t)
            repeat(100) { t += dt; att.reference(refOf(h), t); att.gyro(t, 0.0, 0.0, 0.0) }
            att.matrix(m); val before = bearingOf(m[1].toDouble(), m[4].toDouble())
            t += 6_000_000_000L; h += 130.0
            if (refFirst) { att.reference(refOf(h), t); att.gyro(t + 1_000_000, 0.0, 0.0, 0.0) }
            else { att.gyro(t, 0.0, 0.0, 0.0); att.reference(refOf(h), t + 1_000_000) }
            repeat(50) { t += dt; att.reference(refOf(h), t + 2_000_000); att.gyro(t + 2_000_000, 0.0, 0.0, 0.0) }
            att.matrix(m); val after = bearingOf(m[1].toDouble(), m[4].toDouble())
            assertEquals("refFirst=$refFirst", 130.0, WayMath.angleDiff(before, after), 1.0)
            assertEquals(1, att.gaps)
            assertEquals(130.0, att.lastGapDeg, 1.0)
        }
    }

    @Test
    fun turnsWhileWaitingForTheReferenceAreKept() {
        // A 6 s gap (the walker turns 60°), then the gyro is back and the phone turns another 45° in 1.5 s (picked up).
        // With the reference (late, in a batch) both turns must be there: the wait used to drop the gyro. Without
        // one for over 2 s, the gyro's 45° at least.
        for (refComes in listOf(true, false)) {
            val att = GyroAttitude(); val m = FloatArray(9)
            fun refOf(h: Double) = quat(mul(rz(rad(25.0)), rz(-rad(h))))
            var t = 0L; val dt = 20_000_000L; var h = 0.0
            repeat(100) { t += dt; att.reference(refOf(h), t); att.gyro(t, 0.0, 0.0, 0.0) }
            att.matrix(m); val before = bearingOf(m[1].toDouble(), m[4].toDouble())
            t += 6_000_000_000L; h += 60.0
            val back = t
            att.gyro(t, 0.0, 0.0, 0.0)
            assertTrue(att.bridging); assertEquals(1, att.gapsSeen); assertEquals(back, att.lastGapToNs)
            val w = rad(30.0) // clockwise seen from above: −z
            repeat(75) { t += dt; h += 30.0 * dt / 1e9; att.gyro(t, 0.0, 0.0, -w) }
            if (refComes) {
                // The reference for the end of the gap, and then for now, arrive late (a batch).
                var k = back; var hh = 60.0
                while (k <= t) { att.reference(refOf(hh), k); k += dt; hh += 30.0 * dt / 1e9 }
            } else repeat(30) { t += dt; att.gyro(t, 0.0, 0.0, 0.0) } // the reference only after giving up (2 s)
            repeat(50) { t += dt; att.reference(refOf(h), t); att.gyro(t, 0.0, 0.0, 0.0) }
            att.matrix(m); val after = bearingOf(m[1].toDouble(), m[4].toDouble())
            // Without the reference only the gyro's 45° are known; with it, the 60° of the gap as well.
            assertEquals("refComes=$refComes", if (refComes) 105.0 else 45.0, WayMath.angleDiff(before, after), 2.0)
            assertTrue(!att.bridging)
        }
    }

    @Test
    fun headingWatchCatchesOnlyALargeSteadyError() {
        val sec = 1_000_000_000L
        // 120° off, read once a second with ±8° noise: caught after ~6 s, once.
        val w = HeadingWatch()
        val fixes = (0 until 20).mapNotNull { k -> w.offer(k * sec, 120.0 + 8 * sin(k * 1.7)) }
        assertEquals(2, fixes.size) // it starts over after each catch (the heading would have been fixed)
        assertEquals(120.0, fixes[0], 5.0)
        // Small disagreement: the filter's business.
        val small = HeadingWatch()
        assertTrue((0 until 20).all { k -> small.offer(k * sec, 25.0 + 5 * sin(k.toDouble())) == null })
        // Large but all over the place (turning, GNSS course lagging): not trusted.
        val wild = HeadingWatch()
        assertTrue((0 until 20).all { k -> wild.offer(k * sec, 70.0 + 45 * sin(k * 2.1)) == null })
        // Across ±180: still one steady error.
        val wrap = HeadingWatch()
        val f = (0 until 10).firstNotNullOfOrNull { k -> wrap.offer(k * sec, if (k % 2 == 0) 178.0 else -176.0) }
        assertEquals(180.0, abs(f!!), 5.0)
    }

    @Test
    fun batchedSensorsAreNotGaps() {
        // Galaxy S23: ~0.6 s of rotation vector arrives, then the same 0.6 s of gyro. The phone (flat) turns 90° in
        // 3 s. That must be integrated from the gyro as usual, with no "gap" bridged, and end up 90° round.
        val att = GyroAttitude(); val m = FloatArray(9)
        val dtNs = 20_000_000L; val rate = rad(30.0) // rad/s, clockwise seen from above = −z
        fun refAt(k: Int) = quat(rz(-rate * k * dtNs / 1e9))
        att.reference(refAt(0), 0L)
        att.matrix(m); val before = bearingOf(m[1].toDouble(), m[4].toDouble())
        val n = 150; val batch = 30
        var k = 1
        while (k <= n) {
            val end = minOf(n, k + batch - 1)
            for (j in k..end) att.reference(refAt(j), j * dtNs)
            for (j in k..end) att.gyro(j * dtNs, 0.0, 0.0, -rate)
            k = end + 1
        }
        att.matrix(m); val after = bearingOf(m[1].toDouble(), m[4].toDouble())
        assertEquals(0, att.gaps)
        assertEquals(90.0, WayMath.angleDiff(before, after), 1.5)
    }

    @Test
    fun aShortGapContinuesTheTurn() {
        val dt = 20_000_000L
        // A 0.24 s gap while turning at 30°/s: the turn goes on, the reference is not consulted (it is not a gap).
        val att = GyroAttitude(); val m = FloatArray(9)
        val ref = quat(rz(0.0))
        var t = 0L; att.reference(ref, t)
        repeat(100) { t += dt; att.reference(ref, t); att.gyro(t, 0.0, 0.0, 0.0) }
        val w = rad(30.0)
        repeat(50) { t += dt; att.gyro(t, 0.0, 0.0, w) }
        att.matrix(m); val before = bearingOf(m[1].toDouble(), m[4].toDouble())
        t += 240_000_000L; att.gyro(t, 0.0, 0.0, w)
        att.matrix(m); val after = bearingOf(m[1].toDouble(), m[4].toDouble())
        assertEquals(-30.0 * 0.24, WayMath.angleDiff(before, after), 1.0) // counter-clockwise: bearing goes down
        assertEquals(0, att.gaps)
    }

    @Test
    fun stepDirectionFindsTheWayForwardFromAccelerationAlone() {
        for (bearing in listOf(0.0, 75.0, 200.0, 310.0)) for (sign in listOf(1.0, -1.0)) {
            val d = StepDirection(); val p = 0.55; val b = rad(bearing)
            var t = 0.0; var nextStep = p
            while (t < 4.0) {
                // Inverted pendulum: forward acceleration leads the vertical by a quarter step; sideways sway per stride.
                val v = sin(2 * PI * t / p); val f = sign * 0.8 * cos(2 * PI * t / p); val l = 0.4 * sin(PI * t / p)
                d.add((t * 1e9).toLong(), f * sin(b) + l * cos(b), f * cos(b) - l * sin(b), v)
                if (t >= nextStep) { d.step((t * 1e9).toLong()); nextStep += p }
                t += 0.02
            }
            val e = d.estimate((t * 1e9).toLong())!!
            val want = if (sign > 0) bearing else bearing + 180
            assertEquals("bearing=$bearing sign=$sign", 0.0, WayMath.angleDiff(want, e.bearing), 5.0)
            assertTrue(e.quality > 0.5)
        }
    }

    @Test
    fun gripRelockOnlyForALargeLastingMajority() {
        val stepNs = 550_000_000L
        // Phone turned 120° in the pocket, steps read with ±15° noise and a quarter of them wild: one re-lock, ~120°.
        val r = GripRelock(); var grip = 0.0
        val moves = (0 until 30).mapNotNull { k ->
            val wild = k % 4 == 3
            r.offer(k * stepNs, if (wild) -60.0 + 37 * k % 90 else 120.0 - grip + 15 * sin(k * 1.3))?.also { grip += it }
        }
        assertEquals(1, moves.size)
        assertEquals(120.0, moves[0], 8.0)
        // Small steady disagreement: left to the other learners.
        val small = GripRelock()
        assertTrue((0 until 30).all { k -> small.offer(k * stepNs, 30.0 + 8 * sin(k.toDouble())) == null })
        // Large but scattered: not trusted.
        val scattered = GripRelock()
        assertTrue((0 until 30).all { k -> scattered.offer(k * stepNs, 90.0 + 80 * sin(k * 2.3)) == null })
        // Large and steady but only for a moment (fewer than 5 s of steps): not yet.
        val brief = GripRelock()
        assertTrue((0 until 8).all { k -> brief.offer(k * stepNs, 100.0) == null })
    }
}
