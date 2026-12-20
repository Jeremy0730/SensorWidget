package com.lonny.sensorwidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.cos
import kotlin.math.sin

class AccelFusionTest {

    private fun rx(a: Double) = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(a), -sin(a), 0.0, sin(a), cos(a))
    private fun ry(a: Double) = doubleArrayOf(cos(a), 0.0, sin(a), 0.0, 1.0, 0.0, -sin(a), 0.0, cos(a))
    private fun rz(a: Double) = doubleArrayOf(cos(a), -sin(a), 0.0, sin(a), cos(a), 0.0, 0.0, 0.0, 1.0)
    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { val i = it / 3; val j = it % 3; a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j] }
    /** Rᵀ·v */
    private fun tv(r: DoubleArray, v: DoubleArray) = DoubleArray(3) { j -> r[j] * v[0] + r[3 + j] * v[1] + r[6 + j] * v[2] }

    class Sim(val acc: Samples, val gyro: Samples, val fixes: List<GpsFix>, val launch: Long,
              val truth0: Double, val truth: Map<Int, Double>, val truthDist: Map<Int, Double>)

    /**
     * A ~0–100-in-9-s car: launch at 3 s, acceleration fading with speed, two gear changes. Phone mounted at an odd
     * angle, body pitches with acceleration, noisy biased sensors at 200 Hz. GNSS 1 Hz, [lag] s behind, reporting 0
     * below 1.4 m/s ("static hold").
     */
    private fun simulate(lag: Double = 0.7, seed: Long = 1, gpsPhase: Double = 0.37): Sim {
        val rnd = Random(seed)
        val rcd = mul(rz(0.7), mul(rx(1.2), ry(-0.25))) // device -> car
        val acc = Samples(); val gyro = Samples()
        val dt = 0.001
        var t = 0.0; var v = 0.0; var d = 0.0; var a = 0.0; var th = 0.0
        val vHist = ArrayList<Pair<Double, Double>>()
        var truth0 = -1.0
        val truth = HashMap<Int, Double>(); val truthDist = HashMap<Int, Double>()
        var shiftUntil = -1.0; val shifted = HashSet<Int>()
        var nextSample = 0.0013
        while (t < 18.0) {
            var target = if (t < 3.0) 0.0 else (4.2 - 2.6 * v / 27.8) * minOf(1.0, (t - 3.0) / 0.2)
            for (sv in listOf(14, 21)) if (v >= sv && sv !in shifted) { shifted += sv; shiftUntil = t + 0.35 }
            if (t < shiftUntil) target = 0.3
            a += (target - a) * minOf(1.0, dt / 0.03)
            val thTarget = -0.004 * a
            val thDot = (thTarget - th) / 0.15
            th += thDot * dt
            val vPrev = v
            v += a * dt; d += (vPrev + v) / 2 * dt; t += dt
            if (truth0 < 0 && v >= 0.15) truth0 = t
            for (mk in listOf(30, 50, 60, 80, 100)) if (mk !in truth && vPrev < mk / 3.6 && v >= mk / 3.6) truth[mk] = t
            for (dm in listOf(60, 100)) if (dm !in truthDist && d >= dm) truthDist[dm] = t
            vHist += t to v
            if (t >= nextSample) {
                nextSample += 0.005
                val rwd = mul(ry(th), rcd)
                val f = tv(rwd, doubleArrayOf(a, 0.0, 9.81))
                val w = tv(rwd, doubleArrayOf(0.0, thDot, 0.0))
                val ns = (t * 1e9).toLong()
                acc.add(ns, (f[0] + 0.05 + rnd.nextGaussian() * 0.25).toFloat(), (f[1] - 0.03 + rnd.nextGaussian() * 0.25).toFloat(),
                    (f[2] + 0.04 + rnd.nextGaussian() * 0.25).toFloat())
                gyro.add(ns + 400_000, (w[0] + 0.004 + rnd.nextGaussian() * 0.01).toFloat(), (w[1] - 0.003 + rnd.nextGaussian() * 0.01).toFloat(),
                    (w[2] + 0.002 + rnd.nextGaussian() * 0.01).toFloat())
            }
        }
        fun vAt(x: Double) = vHist.lastOrNull { it.first <= x }?.second ?: 0.0
        val fixes = ArrayList<GpsFix>()
        var ft = gpsPhase
        while (ft < 18.0) {
            val tv = vAt(ft - lag)
            val rep = if (tv < 1.4) 0.0 else tv + rnd.nextGaussian() * 0.08
            fixes += GpsFix((ft * 1e9).toLong(), rep.toFloat(), 4f, 0.3f)
            ft += 1.0
        }
        return Sim(acc, gyro, fixes, (3.05 * 1e9).toLong(), truth0, truth, truthDist)
    }

    @Test fun fusedTimingRecoversTruthDespiteGnssLag() {
        for (seed in 1L..5L) {
            val sim = simulate(seed = seed, gpsPhase = 0.13 + 0.17 * seed)
            val r = AccelFusion.solve(sim.acc, sim.gyro, sim.fixes, sim.launch, PerfConfig(0, 0, 100), rollout = false) { println("seed $seed: $it") }
            println("seed $seed truth ${sim.truth.mapValues { it.value - sim.truth0 }} got ${r?.seconds} lag ${r?.lag} drift ${r?.drift} splits ${r?.splits}")
            assertNotNull("seed $seed", r)
            r!!
            val true100 = sim.truth.getValue(100) - sim.truth0
            assertEquals("0-100 seed $seed", true100, r.seconds, 0.12)
            assertEquals("lag seed $seed", 0.7, r.lag, 0.15)
            val s30 = r.splits.first { it.name == "30" }
            assertEquals("0-30 seed $seed", sim.truth.getValue(30) - sim.truth0, s30.seconds, 0.08)
            val s60 = r.splits.first { it.name == "60" }
            assertEquals("0-60 seed $seed", sim.truth.getValue(60) - sim.truth0, s60.seconds, 0.1)
            assertTrue("peak ${r.peakG}", r.peakG in 0.35..0.5)
        }
    }

    @Test fun distanceMode() {
        val sim = simulate()
        val r = AccelFusion.solve(sim.acc, sim.gyro, sim.fixes, sim.launch, PerfConfig(1, 0, 100, 100), rollout = false)!!
        assertEquals(sim.truthDist.getValue(100) - sim.truth0, r.seconds, 0.12)
        assertEquals(sim.truthDist.getValue(60) - sim.truth0, r.splits.first { it.name == "60m" }.seconds, 0.12)
    }

    @Test fun rolloutStartsTheClockAfterOneFoot() {
        val sim = simulate()
        val plain = AccelFusion.solve(sim.acc, sim.gyro, sim.fixes, sim.launch, PerfConfig(0, 0, 100), rollout = false)!!
        val ro = AccelFusion.solve(sim.acc, sim.gyro, sim.fixes, sim.launch, PerfConfig(0, 0, 100), rollout = true)!!
        val diff = plain.seconds - ro.seconds
        assertTrue("rollout saves $diff s", diff in 0.25..0.55)
    }

    @Test fun noFusionWithoutGyroOrForRollingStarts() {
        val sim = simulate()
        assertNull(AccelFusion.solve(sim.acc, Samples(), sim.fixes, sim.launch, PerfConfig(0, 0, 100), false))
        assertNull(AccelFusion.solve(sim.acc, sim.gyro, sim.fixes, sim.launch, PerfConfig(0, 60, 100), false))
    }

    @Test fun logRoundTripReplaysIdentically() {
        val sim = simulate()
        val cfg = PerfConfig(0, 0, 100)
        val r = AccelFusion.solve(sim.acc, sim.gyro, sim.fixes, sim.launch, cfg, false)!!
        val file = java.io.File.createTempFile("accel", ".csv")
        file.bufferedWriter().use { AccelLog.writeTo(it, cfg, false, sim.launch, sim.acc, sim.gyro, sim.fixes, null, r, "") }
        val p = AccelLog.read(file)
        file.delete()
        assertEquals(sim.acc.n, p.acc.n); assertEquals(sim.gyro.n, p.gyro.n); assertEquals(sim.fixes.size, p.fixes.size)
        val r2 = AccelFusion.solve(p.acc, p.gyro, p.fixes, p.launch, p.cfg, p.rollout)!!
        assertEquals(r.seconds, r2.seconds, 0.005)
        assertTrue(p.lines.any { it.startsWith("FUSE,") })
    }

    @Test fun samplesBuffer() {
        val s = Samples(2)
        for (i in 0 until 10) s.add(i * 10L, i.toFloat(), 0f, 0f)
        assertEquals(10, s.n)
        assertEquals(3, s.lowerBound(25))
        s.dropBefore(50)
        assertEquals(5, s.n)
        assertEquals(50L, s.t[0]); assertEquals(5f, s.x[0])
    }
}
