package com.lonny.sensorwidget

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The phone's attitude from the raw gyroscope (pure, unit-tested).
 *
 * Recorded walks showed the system's game rotation vector drifting 15–18°/min in heading even with the phone held
 * steady, while the raw gyro integrated to ~1°/min. So the attitude is integrated here as a quaternion (exact for
 * any motion, however fast) and the system rotation vector is used only for what it gets right: which way is down.
 * Each gyro sample nudges our "up" towards its "up" (a Mahony-style tilt correction), which cannot change heading.
 *
 * Convention as [android.hardware.SensorManager.getRotationMatrixFromVector]: device → world (x east, y north, z up).
 */
class GyroAttitude(private val tiltGain: Double = 1.0, private val bridgeTurn: Boolean = true) {
    private var qw = 1.0; private var qx = 0.0; private var qy = 0.0; private var qz = 0.0
    /**
     * Recent reference attitudes (w, x, y, z) by sensor time. Phones deliver sensors in batches (a Galaxy S23 sends
     * ~0.6 s of rotation vector, then ~0.6 s of gyro), so the latest reference is not the one for the gyro sample at
     * hand: each gyro sample is paired with the reference of its own time.
     */
    private val rt = LongArray(REFS); private val rq = Array(REFS) { DoubleArray(4) }
    private var rn = 0; private var rs = 0
    private val gapRef = DoubleArray(4)
    /** The gyro stopped for a while: the turn during the gap is taken from the reference once it has caught up. */
    private var pending = false
    private var gapEnd = 0L
    private var lastNs = 0L
    private var lastGx = 0.0; private var lastGy = 0.0; private var lastGz = 0.0
    /** Rotation integrated since the end of a gap that is still to be bridged, and its history (t, w, x, y, z). */
    private var pw = 1.0; private var px = 0.0; private var py = 0.0; private var pz = 0.0
    private val ps = Array(SNAPS) { DoubleArray(5) }; private var pn = 0
    private fun snap(t: Long) { if (pn < SNAPS) { ps[pn][0] = t.toDouble(); ps[pn][1] = pw; ps[pn][2] = px; ps[pn][3] = py; ps[pn][4] = pz; pn++ } }
    var ready = false; private set
    /** Gaps bridged so far, and the last one: its length (s) and how far the phone turned during it (deg). */
    var gaps = 0; private set
    /** Gaps seen so far, bridged or not, and when the last one started and ended (sensor time). */
    var gapsSeen = 0; private set
    var lastGapFromNs = 0L; private set
    var lastGapToNs = 0L; private set
    /** True until the turn across the last gap has been bridged or given up. */
    val bridging get() = pending
    var lastGapS = 0.0; private set
    var lastGapDeg = 0.0; private set

    /**
     * A system rotation vector sample (x, y, z[, w]) at sensor time [tNs] (0 = unknown: taken as current): the
     * reference tilt; the first one also starts us off, and after a gap in the gyro it supplies the missing turn.
     */
    fun reference(v: FloatArray, tNs: Long = 0L) {
        val x = v[0].toDouble(); val y = v[1].toDouble(); val z = v[2].toDouble()
        val w = if (v.size > 3 && !v[3].isNaN()) v[3].toDouble() else sqrt((1 - x * x - y * y - z * z).coerceAtLeast(0.0))
        if (!ready) { qw = w; qx = x; qy = y; qz = z; ready = true }
        val i = (rs + rn) % REFS
        rt[i] = tNs; rq[i][0] = w; rq[i][1] = x; rq[i][2] = y; rq[i][3] = z
        if (rn < REFS) rn++ else rs = (rs + 1) % REFS
        if (pending && (tNs == 0L || tNs >= gapEnd - ALIGN_NS)) bridge()
    }

    /** The reference at sensor time [t]: the latest one not after it (or the oldest kept, if all are later). */
    private fun refAt(t: Long): DoubleArray {
        for (k in rn - 1 downTo 0) { val i = (rs + k) % REFS; if (rt[i] <= t) return rq[i] }
        return rq[rs]
    }

    /** The reference nearest in time to [t] (either side). */
    private fun refNear(t: Long): DoubleArray {
        var best = rs; var bestD = Long.MAX_VALUE
        for (k in rn - 1 downTo 0) {
            val i = (rs + k) % REFS
            val d = abs(rt[i] - t)
            if (d < bestD) { bestD = d; best = i } else if (rt[i] < t) break
        }
        return rq[best]
    }

    private fun refIndexNear(t: Long): Int {
        var best = rs; var bestD = Long.MAX_VALUE
        for (k in rn - 1 downTo 0) {
            val i = (rs + k) % REFS
            val d = abs(rt[i] - t)
            if (d < bestD) { bestD = d; best = i } else if (rt[i] < t) break
        }
        return best
    }

    private fun newestRefT() = if (rn == 0) Long.MIN_VALUE else rt[(rs + rn - 1) % REFS]

    /**
     * Recorded walk: every sensor went quiet for 6 s while the walker turned round, and integrating only what the gyro
     * reported lost the whole turn (the way back was then 120° off for ten minutes). The system rotation vector knows
     * the turn: apply its rotation (in the phone's own frame, so its heading drift does not matter) from just before
     * the gap to the gyro's current time.
     */
    private fun bridge() {
        val ti = refIndexNear(gapEnd)
        val to = rq[ti]
        // d = conj(gapRef) ⊗ to: the phone's rotation in its own frame across the gap.
        val aw = gapRef[0]; val ax = -gapRef[1]; val ay = -gapRef[2]; val az = -gapRef[3]
        val bw = to[0]; val bx = to[1]; val by = to[2]; val bz = to[3]
        val dw = aw * bw - ax * bx - ay * by - az * bz
        val dx = aw * bx + ax * bw + ay * bz - az * by
        val dy = aw * by - ax * bz + ay * bw + az * bx
        val dz = aw * bz + ax * by - ay * bx + az * bw
        // The gyro has gone on since the gap: q = before ⊗ p (p: integrated since). The reference covers the turn up to
        // its own time tr, by which the gyro had integrated p_tr of it, so
        // q' = before ⊗ d ⊗ (p_tr⁻¹ ⊗ p) = q ⊗ p⁻¹ ⊗ d ⊗ p_tr⁻¹ ⊗ p.
        if (bridgeTurn) {
            var k = pn - 1
            while (k > 0 && ps[k][0] > rt[ti].toDouble()) k--
            val a = ps[k]
            val c1 = qmul(pw, -px, -py, -pz, dw, dx, dy, dz)
            val c2 = qmul(c1[0], c1[1], c1[2], c1[3], a[1], -a[2], -a[3], -a[4])
            val c3 = qmul(c2[0], c2[1], c2[2], c2[3], pw, px, py, pz)
            mulRight(c3[0], c3[1], c3[2], c3[3])
        }
        lastGapDeg = Math.toDegrees(2 * acos(abs(dw).coerceAtMost(1.0)))
        gaps++; pending = false
    }

    private fun qmul(aw: Double, ax: Double, ay: Double, az: Double, bw: Double, bx: Double, by: Double, bz: Double) = doubleArrayOf(
        aw * bw - ax * bx - ay * by - az * bz, aw * bx + ax * bw + ay * bz - az * by,
        aw * by - ax * bz + ay * bw + az * bx, aw * bz + ax * by - ay * bx + az * bw)

    /** q ← q ⊗ (bw, bx, by, bz), normalised. */
    private fun mulRight(bw: Double, bx: Double, by: Double, bz: Double) {
        val nw = qw * bw - qx * bx - qy * by - qz * bz
        val nx = qw * bx + qx * bw + qy * bz - qz * by
        val ny = qw * by - qx * bz + qy * bw + qz * bx
        val nz = qw * bz + qx * by - qy * bx + qz * bw
        val norm = sqrt(nw * nw + nx * nx + ny * ny + nz * nz)
        qw = nw / norm; qx = nx / norm; qy = ny / norm; qz = nz / norm
    }

    /** One gyroscope sample (rad/s, device frame) at sensor time [tNs]. */
    fun gyro(tNs: Long, gx: Double, gy: Double, gz: Double) {
        if (tNs <= lastNs) return
        val prev = lastNs
        lastNs = tNs
        if (!ready || prev == 0L) return
        val dtNs = tNs - prev
        var gx = gx; var gy = gy; var gz = gz
        if (dtNs > MAX_DT_NS) {
            if (dtNs < BRIDGE_NS) {
                // A short gap: the phone keeps turning as it was. (Recorded: across a 0.24 s gap with the screen off,
                // a Galaxy S23's rotation vector jumped 92° although the phone sat in a pocket.)
                gx = lastGx; gy = lastGy; gz = lastGz
            } else {
                // A gap (judged by the gyro's own clock only: references running ahead in a batch are not one).
                pending = true; gapEnd = tNs; lastGapS = dtNs / 1e9
                gapsSeen++; lastGapFromNs = prev; lastGapToNs = tNs
                refAt(prev).copyInto(gapRef)
                pw = 1.0; px = 0.0; py = 0.0; pz = 0.0; pn = 0; snap(tNs)
            }
        }
        lastGx = gx; lastGy = gy; lastGz = gz
        if (pending) {
            // Bridge as soon as there is a reference from the end of the gap. Meanwhile the gyro is integrated as
            // usual: dropping it while waiting lost a 90° turn of a phone picked up right after a gap (recorded).
            if (newestRefT() >= gapEnd - ALIGN_NS) bridge()
            else if (tNs - gapEnd > GIVE_UP_NS) pending = false // no reference: carry on without the turn
            if (dtNs >= BRIDGE_NS) return // the gap itself is not integrated
        }
        // Tilt correction: turn our up towards the reference up. A world-fixed vector seen from the device changes as
        // du/dt = u × ω, so a rate of ω = k·(ref × u) moves u towards ref (and has no component about up: no turning).
        val r = refAt(tNs)
        // No reference from after the gap yet: the latest one is from before it, and would pull "up" the wrong way.
        val gain = if (pending) 0.0 else tiltGain
        val rw = r[0]; val rx = r[1]; val ry = r[2]; val rz = r[3]
        val r0 = 2 * rx * rz - 2 * ry * rw; val r1 = 2 * ry * rz + 2 * rx * rw; val r2 = 1 - 2 * rx * rx - 2 * ry * ry
        val ux = 2 * qx * qz - 2 * qy * qw; val uy = 2 * qy * qz + 2 * qx * qw; val uz = 1 - 2 * qx * qx - 2 * qy * qy
        val ex = r1 * uz - r2 * uy; val ey = r2 * ux - r0 * uz; val ez = r0 * uy - r1 * ux
        val wx = gx + gain * ex; val wy = gy + gain * ey; val wz = gz + gain * ez
        val n = sqrt(wx * wx + wy * wy + wz * wz)
        if (n < 1e-12) return
        val dt = dtNs / 1e9
        val half = n * dt / 2; val s = sin(half) / n; val c = cos(half)
        // q ⊗ (c, ω·s)  (body-frame rates)
        mulRight(c, wx * s, wy * s, wz * s)
        if (pending) { val (nw, nx, ny, nz) = qmul(pw, px, py, pz, c, wx * s, wy * s, wz * s); pw = nw; px = nx; py = ny; pz = nz; snap(tNs) }
    }

    /** Row-major 3×3 device → world rotation matrix. */
    fun matrix(out: FloatArray) {
        val w = qw; val x = qx; val y = qy; val z = qz
        out[0] = (1 - 2 * y * y - 2 * z * z).toFloat(); out[1] = (2 * x * y - 2 * z * w).toFloat(); out[2] = (2 * x * z + 2 * y * w).toFloat()
        out[3] = (2 * x * y + 2 * z * w).toFloat(); out[4] = (1 - 2 * x * x - 2 * z * z).toFloat(); out[5] = (2 * y * z - 2 * x * w).toFloat()
        out[6] = (2 * x * z - 2 * y * w).toFloat(); out[7] = (2 * y * z + 2 * x * w).toFloat(); out[8] = (1 - 2 * x * x - 2 * y * y).toFloat()
    }

    private companion object {
        /** Longer than this between gyro samples (50 Hz) is a gap, not jitter. */
        const val MAX_DT_NS = 100_000_000L
        /** Gaps at least this long are bridged with the reference; shorter ones continue the last rotation rate. */
        const val BRIDGE_NS = 500_000_000L
        /** A reference this close to the gyro's time is good enough to bridge with. */
        const val ALIGN_NS = 30_000_000L
        /** Waiting longer than this for a reference after a gap: give up on bridging it. */
        const val GIVE_UP_NS = 2_000_000_000L
        /** ~10 s of references at 50 Hz: enough to find the one from before a long gap. */
        const val REFS = 512
        /** Gyro samples kept while waiting to bridge: more than [GIVE_UP_NS] at up to 200 Hz. */
        const val SNAPS = 512
    }
}

/**
 * Where the phone points, averaged over a gait cycle, as a continuous bearing (pure, unit-tested).
 *
 * Adding up the phone's turning about the vertical sample by sample is wrong while it swings in the hand: each swing
 * returns the phone to the same attitude, yet the vertical components of the rotations do not cancel (rotations do
 * not commute), and in a recorded walk that summed to −170°/min of heading on a straight road. The phone's attitude
 * itself has no such problem, so this tracks the direction of the phone's "forward" (top edge plus camera side)
 * averaged over [windowNs] (about one gait cycle, so the swing averages out), and turns of the walker show up as
 * changes of that average.
 *
 * When the phone is re-gripped (raised to look at it, let down to swing, put in a pocket) its forward direction jumps
 * although the walker did not turn. That shows as a change in where "down" is in the phone's own frame, which a turn
 * of the walker (about the vertical) never changes. It is only recognisable a few tenths of a second in, so the
 * heading is then put back to where it was just before, and held until the average no longer sees the old grip.
 */
class WalkDirection(private val windowNs: Long = 1_100_000_000L, private val regripDeg: Double = 35.0) {
    private val ts = ArrayDeque<Long>()
    private val fs = ArrayDeque<DoubleArray>() // forward unit vector (x, y) or null-ish (0, 0)
    private val us = ArrayDeque<DoubleArray>() // world up in device frame
    private var sfx = 0.0; private var sfy = 0.0; private var sux = 0.0; private var suy = 0.0; private var suz = 0.0
    private val upHist = ArrayDeque<Pair<Long, DoubleArray>>()
    private var prevCycle = Double.NaN
    private var holdUntil = 0L
    private val headHist = ArrayDeque<Pair<Long, Double>>()

    /** Continuous (unwrapped) heading of the cycle-averaged forward direction, degrees. */
    var heading = Double.NaN; private set
    /** Instantaneous bearing of the phone's forward direction (for the on-screen arrow), or NaN if it points up/down. */
    var pointing = Double.NaN; private set
    /** The phone is being re-gripped: heading is held. */
    val regripping get() = lastT < holdUntil
    private var lastT = 0L

    /** Attitude sample [m] (row-major device → world) at sensor time [tNs]. Returns [heading]. */
    fun update(tNs: Long, m: FloatArray): Double {
        lastT = tNs
        val fx = (m[1] - m[2]).toDouble(); val fy = (m[4] - m[5]).toDouble()
        val fn = hypot(fx, fy)
        pointing = if (fn > 0.2) WayMath.bearing(fx, fy) else Double.NaN
        val f = if (fn > 0.2) doubleArrayOf(fx / fn, fy / fn) else doubleArrayOf(0.0, 0.0)
        val u = doubleArrayOf(m[6].toDouble(), m[7].toDouble(), m[8].toDouble())
        ts.addLast(tNs); fs.addLast(f); us.addLast(u)
        sfx += f[0]; sfy += f[1]; sux += u[0]; suy += u[1]; suz += u[2]
        while (ts.isNotEmpty() && ts.first() < tNs - windowNs) {
            ts.removeFirst(); val of = fs.removeFirst(); val ou = us.removeFirst()
            sfx -= of[0]; sfy -= of[1]; sux -= ou[0]; suy -= ou[1]; suz -= ou[2]
        }
        // Re-grip: the cycle-averaged "down" moved a lot within half a second.
        val un = sqrt(sux * sux + suy * suy + suz * suz)
        if (un > 1e-9) {
            val cu = doubleArrayOf(sux / un, suy / un, suz / un)
            upHist.addLast(tNs to cu)
            while (upHist.size > 2 && upHist.first().first < tNs - 600_000_000L) upHist.removeFirst()
            val old = upHist.first()
            if (tNs - old.first >= 400_000_000L) {
                val dot = (old.second[0] * cu[0] + old.second[1] * cu[1] + old.second[2] * cu[2]).coerceIn(-1.0, 1.0)
                if (Math.toDegrees(acos(dot)) > regripDeg) {
                    if (tNs >= holdUntil) {
                        // Just recognised: undo what the re-grip has already added.
                        headHist.firstOrNull { it.first >= tNs - LOOKBACK_NS }?.let { heading = it.second }
                    }
                    holdUntil = tNs + windowNs
                }
            }
        }
        if (hypot(sfx, sfy) < 1e-6 * ts.size) return heading // phone pointing straight up or down all cycle
        val cycle = Math.toDegrees(atan2(sfy, sfx)).let { 90 - it } // bearing of (sfx, sfy)
        if (heading.isNaN()) heading = cycle
        else if (!prevCycle.isNaN() && tNs >= holdUntil) heading += WayMath.angleDiff(prevCycle, cycle)
        prevCycle = cycle
        headHist.addLast(tNs to heading)
        while (headHist.size > 2 && headHist.first().first < tNs - 2 * LOOKBACK_NS) headHist.removeFirst()
        return heading
    }

    private companion object {
        /** How far back a re-grip had begun when it is recognised. */
        const val LOOKBACK_NS = 700_000_000L
    }
}

/**
 * The angle between where the phone points (cycle-averaged) and where the walker goes, for the current grip (pure,
 * unit-tested). Two things observe it: while the walker looks at the phone it points where they walk; and the
 * horizontal acceleration of each step lies along the walking direction (very clearly while the phone swings).
 * Not bounded: a phone swinging by the side was measured 59° away from how it points when held to look at.
 */
class GripAngle {
    /** Degrees to add to the phone heading to get the walking direction. */
    var value = 0.0; private set

    /** While looking at the phone (it points where the walker goes): follow, τ ≈ 0.7 s at 50 Hz. */
    fun viewing(phoneHeading: Double, pointing: Double) {
        if (pointing.isNaN()) return
        value += 0.03 * WayMath.angleDiff(phoneHeading + value, pointing)
    }

    /**
     * A step's acceleration axis ([axis] mod 180°, [linearity] = how clear it is) while the walker went straight.
     * Clear axes (a swinging phone) are trusted more and can correct more.
     */
    fun axis(phoneHeading: Double, axis: Double, linearity: Double) {
        if (linearity < 4) return
        val cur = phoneHeading + value
        val d = WayMath.angleDiff(cur, WalkAxis.nearest(axis, cur))
        val (gate, gain) = if (linearity >= 8) 70.0 to 0.15 else 40.0 to 0.03
        if (abs(d) < gate) value = WayMath.angleDiff(0.0, value + gain * d)
    }

    fun set(v: Double) { value = v }
}

/**
 * Catches a heading that is wrong by a lot (a gyro gap, a wrong grip angle) from an absolute reference: the GNSS
 * course while walking, or the compass while the phone is looked at (pure, unit-tested). The filter only ever
 * nudges the heading with each observation, gated and rate-limited, so in a recorded walk a 120° error stayed for
 * ten minutes although GNSS and compass both said so all along. Here: if the reference disagrees by more than
 * [minDeg], steadily (all within [maxSpread] of their mean) for [spanNs], the heading is simply that far off.
 */
class HeadingWatch(
    private val minDeg: Double = 40.0,
    private val spanNs: Long = 8_000_000_000L,
    private val maxSpread: Double = 20.0,
    private val minCount: Int = 5,
) {
    private val obs = ArrayDeque<Pair<Long, Double>>()

    /**
     * One observation at [tNs]: how much the heading should turn (clockwise +) to agree with the reference.
     * Returns the correction once the disagreement is large and steady (and starts over), else null.
     */
    fun offer(tNs: Long, diffDeg: Double): Double? {
        obs.addLast(tNs to diffDeg)
        while (obs.isNotEmpty() && obs.first().first < tNs - spanNs) obs.removeFirst()
        if (obs.size < minCount || tNs - obs.first().first < spanNs * 3 / 4) return null
        var s = 0.0; var c = 0.0
        for ((_, d) in obs) { s += sin(Math.toRadians(d)); c += cos(Math.toRadians(d)) }
        val mean = Math.toDegrees(atan2(s, c))
        if (abs(mean) < minDeg) return null
        if (obs.any { abs(WayMath.angleDiff(mean, it.second)) > maxSpread }) return null
        obs.clear()
        return mean
    }

    fun clear() = obs.clear()
}

/**
 * Recent attitudes by sensor time (pure). Some phones deliver sensors in batches (a Galaxy S23 with the screen off:
 * ~0.6 s of acceleration, then the matching gyro), so an acceleration sample must be turned into the world frame with
 * the attitude of its own moment, not the latest one.
 */
class AttitudeHistory(private val capacity: Int = 256) {
    private val ts = LongArray(capacity)
    private val ms = Array(capacity) { DoubleArray(9) }
    private var n = 0; private var start = 0

    fun clear() { n = 0; start = 0 }

    fun add(t: Long, m: FloatArray) {
        val i = (start + n) % capacity
        ts[i] = t; for (k in 0..8) ms[i][k] = m[k].toDouble()
        if (n < capacity) n++ else start = (start + 1) % capacity
    }

    /** The attitude nearest in time to [t] (row-major device → world), or null if none is within 100 ms. */
    fun at(t: Long): DoubleArray? {
        var best = -1; var bestD = Long.MAX_VALUE
        for (k in n - 1 downTo 0) {
            val i = (start + k) % capacity
            val d = abs(ts[i] - t)
            if (d < bestD) { bestD = d; best = i } else if (ts[i] < t) break
        }
        return if (best >= 0 && bestD <= 100_000_000L) ms[best] else null
    }
}

/**
 * The walking direction from acceleration alone, independent of how the phone is held (pure, unit-tested).
 *
 * The horizontal acceleration of walking lies along the walking direction (its principal axis), which leaves
 * forward and backward. The body vaults over the standing leg like an inverted pendulum: it is slowest at the top of
 * each step and fastest at the bottom, so the forward acceleration leads the vertical one by a quarter step. The sign
 * of their correlation at that lag says which end of the axis is forward.
 *
 * Why: a phone turned in the hand or put into a pocket while walking straight changes where it points without
 * changing its "down" (seen in a recorded walk: 60° while handing it over, 130° going into the pocket), and nothing
 * in the attitude can tell that from the walker turning. This can.
 */
class StepDirection(private val windowNs: Long = 2_200_000_000L) {
    data class Estimate(val bearing: Double, val linearity: Double, val quality: Double)

    private val t = ArrayDeque<Long>(); private val ex = ArrayDeque<Double>(); private val ny = ArrayDeque<Double>(); private val up = ArrayDeque<Double>()
    private val steps = ArrayDeque<Long>()

    /** World-frame linear acceleration (east, north, up) at sensor time [tNs]. */
    fun add(tNs: Long, ax: Double, ay: Double, az: Double) {
        t.addLast(tNs); ex.addLast(ax); ny.addLast(ay); up.addLast(az)
        while (t.isNotEmpty() && t.first() < tNs - windowNs - 500_000_000L) { t.removeFirst(); ex.removeFirst(); ny.removeFirst(); up.removeFirst() }
    }

    fun step(tNs: Long) {
        steps.addLast(tNs)
        while (steps.size > 8) steps.removeFirst()
    }

    fun clear() { t.clear(); ex.clear(); ny.clear(); up.clear(); steps.clear() }

    /**
     * Walking direction over the last window ending at [tNs]: bearing (degrees), how linear the horizontal
     * acceleration is (0..1) and how clear the forward/backward call is (0..1). Null without enough data.
     */
    fun estimate(tNs: Long): Estimate? {
        val iv = steps.zipWithNext { a, b -> b - a }.filter { it in 300_000_000L..1_000_000_000L }.sorted()
        if (iv.size < 3) return null
        val period = iv[iv.size / 2]
        val idx = t.indices.filter { t[it] in (tNs - windowNs)..tNs }
        if (idx.size < 40) return null
        val dt = (t[idx.last()] - t[idx.first()]).toDouble() / (idx.size - 1)
        // Principal axis of the horizontal acceleration (means removed).
        val mx = idx.sumOf { ex[it] } / idx.size; val my = idx.sumOf { ny[it] } / idx.size
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in idx) { val x = ex[i] - mx; val y = ny[i] - my; sxx += x * x; syy += y * y; sxy += x * y }
        val tr = sxx + syy; if (tr < 1e-9) return null
        val det = sxx * syy - sxy * sxy
        val l1 = tr / 2 + sqrt((tr * tr / 4 - det).coerceAtLeast(0.0)); val l2 = tr - l1
        val ang = 0.5 * atan2(2 * sxy, sxx - syy) // math angle of the axis
        val ux = cos(ang); val uy = sin(ang)
        // Forward acceleration now against vertical acceleration a quarter step later.
        val lag = (period / 4.0 / dt).toInt().coerceAtLeast(1)
        val mv = idx.sumOf { up[it] } / idx.size
        var c = 0.0; var ff = 0.0; var vv = 0.0
        for (k in 0 until idx.size - lag) {
            val f = (ex[idx[k]] - mx) * ux + (ny[idx[k]] - my) * uy
            val v = up[idx[k + lag]] - mv
            c += f * v; ff += f * f; vv += v * v
        }
        if (ff < 1e-9 || vv < 1e-9) return null
        val corr = c / sqrt(ff * vv)
        val fx = if (corr >= 0) ux else -ux; val fy = if (corr >= 0) uy else -uy
        return Estimate(WayMath.bearing(fx, fy), 1 - l2 / l1, abs(corr))
    }
}

/**
 * Re-locks the grip angle when the phone was turned in the hand or put away without its "down" changing (pure,
 * unit-tested). Each straight step offers how far the grip angle should move for the phone heading plus grip to
 * match the walking direction from acceleration ([StepDirection], which does not care how the phone is held). Single
 * steps are noisy (in a pocket a quarter of them are off), so only a clear majority of recent steps agreeing on a
 * large move counts; small differences are left to the other observations.
 */
class GripRelock(
    private val minDeg: Double = 45.0,
    private val keep: Int = 16,
    private val need: Int = 10,
    private val share: Double = 0.65,
    private val spanNs: Long = 5_000_000_000L,
) {
    private val obs = ArrayDeque<Pair<Long, Double>>()

    /** [moveDeg]: grip angle that would match this step, minus the current one. Returns the move to make, or null. */
    fun offer(tNs: Long, moveDeg: Double): Double? {
        obs.addLast(tNs to moveDeg)
        while (obs.size > keep) obs.removeFirst()
        if (obs.size < need || tNs - obs.first().first < spanNs) return null
        // Densest direction: the observation with the most others within ±30°, then their circular mean.
        val best = obs.maxBy { o -> obs.count { abs(WayMath.angleDiff(o.second, it.second)) <= 30 } }.second
        val agree = obs.filter { abs(WayMath.angleDiff(best, it.second)) <= 30 }
        if (agree.size < share * obs.size) return null
        val mean = Math.toDegrees(atan2(agree.sumOf { sin(Math.toRadians(it.second)) }, agree.sumOf { cos(Math.toRadians(it.second)) }))
        if (abs(mean) < minDeg) return null
        obs.clear()
        return mean
    }

    fun clear() = obs.clear()

    companion object {
        /** [StepDirection.Estimate.quality] needed for a step to count. */
        const val MIN_QUALITY = 0.4
    }
}

/**
 * Learns the constant error (bias) of the gyroscope, which turns into heading drift (pure, unit-tested). Recorded on a
 * Galaxy S23 held flat: 3.45° a minute for 45 minutes, in the system's own rotation vector as well; the same constant
 * about the phone's z axis explained the whole curve, against GNSS course and against the compass independently.
 *
 * What is observed is how the direction of north in the gyro's own frame changes over minutes ([north]); a constant
 * compass error says nothing about the bias. The bias acts through whichever device axis points up, so [tick] adds up
 * how long each one did. Compass errors last for many seconds (the same steel), hence few, loose observations and an
 * error that may wander by itself. A wrong bias is worse than none, so each axis is only [applied] once it clearly
 * differs from zero. Once learned it also holds where there is neither compass nor GPS.
 */
class GyroBias {
    /** Best estimate, device frame x y z (deg/s). */
    val value = DoubleArray(3)
    /** What to subtract from the gyro now (deg/s); 0 for an axis whose bias is not certain. */
    val applied = DoubleArray(3)
    // State: direction of north (deg), bias (deg/s, x y z); p is its covariance.
    private var e = Double.NaN
    private val p = Array(4) { DoubleArray(4) }
    private val up = DoubleArray(3)
    private var grown = 0.0 // what the unapplied part of the bias should have added to e since the last observation
    private var since = 0.0
    private var sumS = 0.0; private var sumC = 0.0; private var n = 0; private var firstNs = 0L
    private var rejects = 0

    init { for (i in 1..3) p[i][i] = PRIOR * PRIOR }

    /** 1σ of an axis (0..2), deg/min. */
    fun sigma(axis: Int) = sqrt(p[axis + 1][axis + 1]) * 60

    /** [dt] seconds passed with the world up at (ux, uy, uz) in the device frame. */
    fun tick(dt: Double, ux: Double, uy: Double, uz: Double) {
        if (dt <= 0 || dt > 1) return
        up[0] += ux * dt; up[1] += uy * dt; up[2] += uz * dt; since += dt
        grown -= (applied[0] * ux + applied[1] * uy + applied[2] * uz) * dt
    }

    /** A clean compass reading: north in the gyro's frame (deg, clockwise +). True when a new estimate was made of them. */
    fun north(tNs: Long, deg: Double): Boolean {
        if (n == 0) firstNs = tNs
        sumS += sin(Math.toRadians(deg)); sumC += cos(Math.toRadians(deg)); n++
        if (tNs - firstNs < SPACING_NS) return false
        val mean = Math.toDegrees(atan2(sumS, sumC))
        sumS = 0.0; sumC = 0.0; n = 0
        if (e.isNaN()) { restart(mean); return false }
        // Predict: e grows by (bias - applied) · up; F = I except F[0][i] = up[i-1].
        e += grown + value[0] * up[0] + value[1] * up[1] + value[2] * up[2]
        val f = doubleArrayOf(1.0, up[0], up[1], up[2])
        val row = DoubleArray(4) { j -> (0..3).sumOf { f[it] * p[it][j] } }
        p[0][0] = (0..3).sumOf { row[it] * f[it] } + WANDER * WANDER * since / 60
        for (j in 1..3) { p[0][j] = row[j]; p[j][0] = row[j]; p[j][j] = (p[j][j] + CHANGE * CHANGE * since / 600).coerceAtMost(PRIOR * PRIOR) }
        up.fill(0.0); since = 0.0; grown = 0.0
        val nu = WayMath.angleDiff(e, mean)
        if (nu * nu > 9 * (p[0][0] + SIGMA * SIGMA)) {
            // A few in a row: something else changed (a magnet nearby, a gap in the gyro). Start again from there.
            if (++rejects >= 3) restart(mean)
            return false
        }
        rejects = 0
        update(0, nu, SIGMA * SIGMA)
        return true
    }

    /** The phone lay still for [seconds] and the raw gyro read this much on average (deg/s): the bias itself. */
    fun still(x: Double, y: Double, z: Double, seconds: Double): Boolean {
        if (seconds < 3) return false
        val m = doubleArrayOf(x, y, z)
        for (a in 0..2) update(a + 1, m[a] - value[a], STILL * STILL)
        return true
    }

    /** Kalman update with a direct measurement of state [i], off by [nu], variance [r]. */
    private fun update(i: Int, nu: Double, r: Double) {
        val s = p[i][i] + r
        val k = DoubleArray(4) { p[it][i] / s }; val pi = p[i].copyOf()
        for (a in 0..3) for (b in 0..3) p[a][b] -= k[a] * pi[b]
        if (!e.isNaN()) e += k[0] * nu
        for (a in 0..2) value[a] = (value[a] + k[a + 1] * nu).coerceIn(-LIMIT, LIMIT)
        apply()
    }

    private fun apply() {
        for (a in 0..2) {
            val z = abs(value[a]) * 60 / sigma(a)
            // Hysteresis: on at 2σ, off again below 1σ.
            applied[a] = if (z > (if (applied[a] != 0.0) 1.0 else 2.0)) value[a] else 0.0
        }
    }

    private fun restart(deg: Double) {
        e = deg; rejects = 0; up.fill(0.0); since = 0.0; grown = 0.0
        for (i in 1..3) { p[0][i] = 0.0; p[i][0] = 0.0 }
        p[0][0] = SIGMA * SIGMA
    }

    /** The gyro's frame is a new one (the sensors were off): north before and after cannot be compared. */
    fun reframe() { e = Double.NaN; n = 0; sumS = 0.0; sumC = 0.0 }

    fun save() = doubleArrayOf(value[0], value[1], value[2], p[1][1], p[2][2], p[3][3])

    /** What an earlier session learned; it may have changed a little since (temperature, the system's own calibration). */
    fun load(a: DoubleArray) {
        if (a.size != 6 || a.any { it.isNaN() }) return
        e = Double.NaN
        for (i in 0..2) {
            value[i] = a[i].coerceIn(-LIMIT, LIMIT)
            for (j in 0..3) { p[i + 1][j] = 0.0; p[j][i + 1] = 0.0 }
            p[i + 1][i + 1] = (a[3 + i].coerceAtLeast(0.0) + SESSION * SESSION).coerceAtMost(PRIOR * PRIOR)
        }
        apply()
    }

    private companion object {
        /** 1σ before anything is known: 2.5°/min. */
        const val PRIOR = 2.5 / 60
        const val LIMIT = 10.0 / 60
        /** The bias changes slowly: 1σ of 0.5°/min in 10 minutes, 0.7°/min from one session to the next. */
        const val CHANGE = 0.5 / 60
        const val SESSION = 0.7 / 60
        /** The compass error wanders with the surroundings: degrees per √minute; and is this large (deg) to begin with. */
        const val WANDER = 3.0
        const val SIGMA = 12.0
        /** A gyro at rest reads its bias this well: 0.3°/min (the Earth's own rotation is 0.25). */
        const val STILL = 0.3 / 60
        const val SPACING_NS = 20_000_000_000L
    }
}
