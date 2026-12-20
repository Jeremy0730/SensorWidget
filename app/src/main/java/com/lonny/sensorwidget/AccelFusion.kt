package com.lonny.sensorwidget

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Growable buffer of timestamped 3-axis samples (elapsed-realtime nanos). */
class Samples(cap: Int = 4096) {
    var n = 0; private set
    var t = LongArray(cap); private set
    var x = FloatArray(cap); private set
    var y = FloatArray(cap); private set
    var z = FloatArray(cap); private set

    fun add(ts: Long, a: Float, b: Float, c: Float) {
        if (n == t.size) {
            val m = n * 2
            t = t.copyOf(m); x = x.copyOf(m); y = y.copyOf(m); z = z.copyOf(m)
        }
        t[n] = ts; x[n] = a; y[n] = b; z[n] = c; n++
    }

    fun clear() { n = 0 }

    /** Drop samples older than [ts]. */
    fun dropBefore(ts: Long) {
        val k = lowerBound(ts)
        if (k == 0) return
        System.arraycopy(t, k, t, 0, n - k); System.arraycopy(x, k, x, 0, n - k)
        System.arraycopy(y, k, y, 0, n - k); System.arraycopy(z, k, z, 0, n - k)
        n -= k
    }

    /** First index with t >= ts (n if none). */
    fun lowerBound(ts: Long): Int {
        var lo = 0; var hi = n
        while (lo < hi) { val m = (lo + hi) ushr 1; if (t[m] < ts) lo = m + 1 else hi = m }
        return lo
    }
}

/** One GNSS fix as the timer sees it. [speedAcc] <= 0 = unknown. */
data class GpsFix(val t: Long, val speed: Float, val acc: Float, val speedAcc: Float)

data class FusionResult(
    /** Elapsed-realtime nanos where timing starts (first motion, or the end of the rollout). */
    val t0: Long,
    val seconds: Double, val meters: Double, val endKmh: Double,
    val splits: List<PerfSplit>, val peakG: Double,
    /** Estimated GNSS speed latency (s), IMU drift corrected by the end (m/s), rms GNSS residual (m/s), fixes used. */
    val lag: Double, val drift: Double, val rms: Double, val fixes: Int,
)

/**
 * Standing-start acceleration timing from IMU + GNSS.
 *
 * Phone GNSS speed is ~1 Hz and lags reality by roughly 0.3–1.5 s (chipset filtering, "static hold" reporting 0 for the
 * first metres). Timing the start from the accelerometer and the finish from GNSS speed therefore adds that lag to every
 * result, and linear interpolation between 1 s fixes mis-places checkpoints near gear changes.
 *
 * Instead:
 *  1. Find a still window just before launch: its mean accelerometer vector is gravity (plus sensor bias), its mean gyro
 *     reading is the gyro bias.
 *  2. Track the phone's rotation from there with the gyro, so gravity is removed exactly even as the car squats and
 *     pitches; keep the horizontal part of the remaining acceleration.
 *  3. Forward = mean horizontal acceleration direction during the launch. Integrating forward acceleration gives a
 *     100+ Hz speed curve that is exactly 0 at the start.
 *  4. Fit GNSS speeds to that curve: v_gnss(t) = V(t − L) + drift(t − L), drift a low-order polynomial with no constant
 *     term (gyro-bias leaks of gravity grow smoothly with time). Because V is exact at the launch, a constant offset can
 *     only be explained by the lag, which makes L identifiable.
 *  5. Checkpoints come from the fused curve; timing starts at first motion (or after a 1-ft rollout).
 * Returns null whenever the data do not support it (no gyro, moving at "start", too few fixes, implausible fit): callers
 * then fall back to the GNSS-only method.
 */
object AccelFusion {
    const val ROLLOUT_M = 0.3048
    private const val G = 9.80665
    private const val SEC = 1_000_000_000L
    /** Speed (m/s) that counts as "moving": the start line. */
    private const val MOVE_MS = 0.15

    fun solve(acc: Samples, gyro: Samples, fixes: List<GpsFix>, launch: Long, cfg: PerfConfig, rollout: Boolean,
              why: (String) -> Unit = {}): FusionResult? {
        fun fail(r: String): FusionResult? { why(r); return null }
        if (cfg.rolling || acc.n < 100 || gyro.n < 100) return fail("rolling start or no IMU data")

        // 1. Still window: the latest 0.8 s window before launch whose acceleration magnitude is as steady as the best.
        val win = 800_000_000L
        data class Cand(val end: Long, val std: Double)
        val cands = ArrayList<Cand>()
        var e = launch - 100_000_000L
        while (e - win >= maxOf(launch - 6 * SEC, acc.t[0])) {
            val i0 = acc.lowerBound(e - win); val i1 = acc.lowerBound(e)
            if (i1 - i0 >= 20) {
                var s = 0.0; var s2 = 0.0
                for (i in i0 until i1) {
                    val m = sqrt((acc.x[i] * acc.x[i] + acc.y[i] * acc.y[i] + acc.z[i] * acc.z[i]).toDouble()); s += m; s2 += m * m
                }
                val c = (i1 - i0).toDouble()
                cands += Cand(e, sqrt(maxOf(0.0, s2 / c - (s / c) * (s / c))))
            }
            e -= 100_000_000L
        }
        if (cands.isEmpty()) return fail("no data before launch")
        val minStd = cands.minOf { it.std }
        if (minStd > 1.0) return fail("never still before launch: std %.2f".format(minStd))
        val wEnd = cands.first { it.std <= maxOf(1.5 * minStd, minStd + 0.05) }.end
        val wStart = wEnd - win
        val g0 = mean(acc, wStart, wEnd) ?: return fail("still window: no accel")
        val bias = mean(gyro, wStart, wEnd) ?: return fail("still window: no gyro")
        val gn = norm(g0); if (gn < 7.0 || gn > 12.5) return fail("gravity %.2f".format(gn))
        val gu = doubleArrayOf(g0[0] / gn, g0[1] / gn, g0[2] / gn)

        // 2. Horizontal acceleration in the still-window frame, gravity removed with gyro-tracked orientation.
        val i0 = acc.lowerBound(wEnd)
        val m = acc.n - i0
        if (m < 100) return fail("too little data after launch")
        val s = DoubleArray(m) { (acc.t[i0 + it] - wEnd) / 1e9 }
        val hx = DoubleArray(m); val hy = DoubleArray(m); val hz = DoubleArray(m)
        val r = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        var gj = gyro.lowerBound(wEnd); var gPrev = wEnd
        for (k in 0 until m) {
            val ta = acc.t[i0 + k]
            while (gj < gyro.n && gyro.t[gj] <= ta) {
                val dt = (gyro.t[gj] - gPrev) / 1e9
                if (dt > 0 && dt < 0.1) rotStep(r, gyro.x[gj] - bias[0], gyro.y[gj] - bias[1], gyro.z[gj] - bias[2], dt)
                gPrev = gyro.t[gj]; gj++
            }
            val ax = acc.x[i0 + k].toDouble(); val ay = acc.y[i0 + k].toDouble(); val az = acc.z[i0 + k].toDouble()
            val wx = r[0] * ax + r[1] * ay + r[2] * az - g0[0]
            val wy = r[3] * ax + r[4] * ay + r[5] * az - g0[1]
            val wz = r[6] * ax + r[7] * ay + r[8] * az - g0[2]
            val d = wx * gu[0] + wy * gu[1] + wz * gu[2]
            hx[k] = wx - d * gu[0]; hy[k] = wy - d * gu[1]; hz[k] = wz - d * gu[2]
        }

        // 3. Forward axis from the launch, then the raw speed curve V.
        val sl = (launch - wEnd) / 1e9
        var fx = 0.0; var fy = 0.0; var fz = 0.0; var fc = 0
        for (k in 0 until m) if (s[k] >= sl && s[k] <= sl + 2.5) { fx += hx[k]; fy += hy[k]; fz += hz[k]; fc++ }
        if (fc < 20) return fail("no samples in launch window")
        val fn = sqrt(fx * fx + fy * fy + fz * fz) / fc
        if (fn < 0.5) return fail("no clear launch: %.2f m/s²".format(fn))
        val fl = fn * fc
        fx /= fl; fy /= fl; fz /= fl
        val af = DoubleArray(m) { hx[it] * fx + hy[it] * fy + hz[it] * fz }
        val v = DoubleArray(m)
        for (k in 1 until m) v[k] = v[k - 1] + (af[k - 1] + af[k]) / 2 * (s[k] - s[k - 1])

        // First motion.
        var k0 = -1
        for (k in 1 until m) if (v[k] >= MOVE_MS) { k0 = k; break }
        if (k0 < 0 || s[k0] > sl + 3.0) return fail("no motion near launch")
        val t0s = s[k0 - 1] + (MOVE_MS - v[k0 - 1]) / (v[k0] - v[k0 - 1]) * (s[k0] - s[k0 - 1])

        fun vAt(x: Double): Double {
            if (x <= s[0]) return 0.0
            if (x >= s[m - 1]) return v[m - 1]
            var lo = 0; var hi = m - 1
            while (hi - lo > 1) { val mid = (lo + hi) ushr 1; if (s[mid] <= x) lo = mid else hi = mid }
            return v[lo] + (v[hi] - v[lo]) * (x - s[lo]) / (s[hi] - s[lo])
        }

        // 4. GNSS fit: v_gnss(t) = V(t − L) + drift(t − L), drift a polynomial in time since launch with no constant
        // term (the IMU curve is exact at the start). The start anchor is what makes L identifiable.
        val used = fixes.filter { f ->
            val x = (f.t - wEnd) / 1e9
            x > t0s && x <= s[m - 1] && f.speed > 2.5f && (f.speedAcc <= 0f || f.speedAcc < 2f)
        }.map { (it.t - wEnd) / 1e9 to it.speed.toDouble() }
        if (used.size < 4) return fail("only ${used.size} usable fixes")
        val deg = if (used.last().first - t0s > 15) 3 else 2
        var bestL = 0.0; var bestC = DoubleArray(deg); var bestRss = Double.MAX_VALUE
        for (li in 0..150) {
            val lag = li * 0.01
            val ata = Array(deg) { DoubleArray(deg) }; val atb = DoubleArray(deg)
            val rows = used.map { (x, yv) ->
                val tau = maxOf(0.0, x - lag - t0s)
                DoubleArray(deg) { p -> Math.pow(tau, p + 1.0) } to yv - vAt(x - lag)
            }
            for ((row, r) in rows) for (i in 0 until deg) { atb[i] += row[i] * r; for (j in 0 until deg) ata[i][j] += row[i] * row[j] }
            val c = solveLinear(ata, atb) ?: continue
            var rss = 0.0
            for ((row, r) in rows) { var p = 0.0; for (i in 0 until deg) p += row[i] * c[i]; rss += (r - p) * (r - p) }
            if (rss < bestRss) { bestRss = rss; bestL = lag; bestC = c }
        }
        val rms = sqrt(maxOf(0.0, bestRss) / used.size)
        fun drift(x: Double): Double { val tau = maxOf(0.0, x - t0s); var p = 0.0; for (i in bestC.indices) p += bestC[i] * Math.pow(tau, i + 1.0); return p }
        val driftEnd = drift(used.last().first - bestL)
        val vEnd = vAt(used.last().first - bestL)
        if (rms > 1.0 || abs(driftEnd) > 0.15 * vEnd + 0.5)
            return fail("bad GNSS fit: rms %.2f drift %.2f m/s lag %.2f".format(rms, driftEnd, bestL))

        // 5. Checkpoints on the fused curve.
        val speedMarks = cfg.speedMarks()
        val distMarks = cfg.distMarks() + if (cfg.kind == 1) listOf(cfg.dist) else emptyList()
        val target = if (cfg.kind == 0) "${cfg.end}" else "${cfg.dist}m"
        val splits = ArrayList<PerfSplit>()
        var tStart = t0s; var base = 0.0; var started = !rollout
        var dist = 0.0
        var prevS = t0s; var prevU = MOVE_MS
        var end: PerfSplit? = null
        // 100 ms moving average of forward acceleration for the peak.
        var peak = 0.0; var wSum = 0.0; var wLo = k0
        for (k in k0 until m) {
            val u = v[k] + drift(s[k])
            val dt = s[k] - prevS
            val d1 = dist + (prevU + u) / 2 * dt
            wSum += af[k]
            while (s[k] - s[wLo] > 0.1) { wSum -= af[wLo]; wLo++ }
            peak = maxOf(peak, wSum / (k - wLo + 1) / G)
            if (!started && d1 >= ROLLOUT_M) {
                val tau = (ROLLOUT_M - dist) / (d1 - dist).coerceAtLeast(1e-9) * dt
                tStart = prevS + tau; base = ROLLOUT_M; started = true
            }
            if (started) {
                for (mk in speedMarks) {
                    val ms = mk / 3.6
                    if (prevU < ms && u >= ms && splits.none { it.name == "$mk" }) {
                        val tau = (ms - prevU) / (u - prevU) * dt
                        splits += PerfSplit("$mk", prevS + tau - tStart, mk.toDouble(), dist + (prevU + ms) / 2 * tau - base)
                    }
                }
                for (dm in distMarks) {
                    if (dist - base < dm && d1 - base >= dm && splits.none { it.name == "${dm}m" }) {
                        val tau = (dm + base - dist) / (d1 - dist).coerceAtLeast(1e-9) * dt
                        splits += PerfSplit("${dm}m", prevS + tau - tStart, (prevU + (u - prevU) * tau / dt) * 3.6, dm.toDouble())
                    }
                }
                end = splits.firstOrNull { it.name == target }
            }
            dist = d1; prevS = s[k]; prevU = u
            if (end != null) break
        }
        val fin = end ?: return fail("target not reached on fused curve")
        return FusionResult(wEnd + (tStart * 1e9).toLong(), fin.seconds, fin.meters, fin.kmh,
            splits.filter { it.name != target }.sortedBy { it.seconds }, peak, bestL, driftEnd, rms, used.size)
    }

    /** Gaussian elimination with partial pivoting; null if singular. */
    private fun solveLinear(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { i -> a[i].copyOf(n + 1).also { it[n] = b[i] } }
        for (c in 0 until n) {
            val p = (c until n).maxBy { abs(m[it][c]) }
            if (abs(m[p][c]) < 1e-12) return null
            val tmp = m[c]; m[c] = m[p]; m[p] = tmp
            for (r in 0 until n) if (r != c) {
                val f = m[r][c] / m[c][c]
                for (k in c..n) m[r][k] -= f * m[c][k]
            }
        }
        return DoubleArray(n) { m[it][n] / m[it][it] }
    }

    private fun mean(sm: Samples, from: Long, to: Long): DoubleArray? {
        val i0 = sm.lowerBound(from); val i1 = sm.lowerBound(to)
        if (i1 - i0 < 10) return null
        var a = 0.0; var b = 0.0; var c = 0.0
        for (i in i0 until i1) { a += sm.x[i]; b += sm.y[i]; c += sm.z[i] }
        val k = (i1 - i0).toDouble()
        return doubleArrayOf(a / k, b / k, c / k)
    }

    private fun norm(v: DoubleArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    /** r ← r · exp([ω·dt]×): r maps the current device frame to the reference frame. */
    internal fun rotStep(r: DoubleArray, wx: Double, wy: Double, wz: Double, dt: Double) {
        val ax = wx * dt; val ay = wy * dt; val az = wz * dt
        val th = sqrt(ax * ax + ay * ay + az * az)
        if (th < 1e-12) return
        val x = ax / th; val y = ay / th; val z = az / th
        val c = cos(th); val sn = sin(th); val cc = 1 - c
        val q = doubleArrayOf(
            c + x * x * cc, x * y * cc - z * sn, x * z * cc + y * sn,
            y * x * cc + z * sn, c + y * y * cc, y * z * cc - x * sn,
            z * x * cc - y * sn, z * y * cc + x * sn, c + z * z * cc)
        val o = r.copyOf()
        for (i in 0..2) for (j in 0..2) r[i * 3 + j] = o[i * 3] * q[j] + o[i * 3 + 1] * q[3 + j] + o[i * 3 + 2] * q[6 + j]
    }
}
