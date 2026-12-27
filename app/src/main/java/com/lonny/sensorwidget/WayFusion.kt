package com.lonny.sensorwidget

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pedestrian dead-reckoning extended Kalman filter (pure, unit-tested).
 *
 * State: position x (east, m), y (north, m), heading bias b (rad) and step-length scale s.
 *   step:  x += s·L·sin(h + b),  y += s·L·cos(h + b)    (h = measured walking bearing, L = measured step length)
 * GPS observes (x, y); because successive fixes are linked through the motion model, the filter also learns b and
 * s while outdoors (the classic PDR/GNSS integration), and keeps using them indoors where there is no GPS.
 * Compass, building-grid, route and landmark information enter as observations of b or of (x, y).
 */
class PdrEkf(x0: Double = 0.0, y0: Double = 0.0) {
    val v = doubleArrayOf(x0, y0, 0.0, 1.0)
    val p = arrayOf(
        doubleArrayOf(0.25, 0.0, 0.0, 0.0),
        doubleArrayOf(0.0, 0.25, 0.0, 0.0),
        doubleArrayOf(0.0, 0.0, sq(Math.toRadians(8.0)), 0.0),
        doubleArrayOf(0.0, 0.0, 0.0, sq(0.08)),
    )
    var x get() = v[0]; set(value) { v[0] = value }
    var y get() = v[1]; set(value) { v[1] = value }
    val biasDeg get() = Math.toDegrees(v[2])
    val scale get() = v[3]
    val posSigma get() = sqrt(max(p[0][0], p[1][1]))
    val biasSigmaDeg get() = Math.toDegrees(sqrt(p[2][2]))
    private var rejects = 0
    /** The last GPS fix agreed with the filter (within 2σ): the position was right up to that point. */
    var lastAgreed = false; private set

    enum class Gps { ACCEPTED, REJECTED, RESET }

    /** Propagate one step of measured length [len] along bearing [headingDeg] (without the bias). */
    fun step(len: Double, headingDeg: Double, posNoise: Double = 0.08, biasNoiseDeg: Double = 0.25, scaleNoise: Double = 0.002) {
        val psi = Math.toRadians(headingDeg) + v[2]
        val s = v[3]
        v[0] += s * len * sin(psi); v[1] += s * len * cos(psi)
        // F = I + J, J only in rows 0,1 / columns 2,3.
        val j02 = s * len * cos(psi); val j03 = len * sin(psi)
        val j12 = -s * len * sin(psi); val j13 = len * cos(psi)
        val f = arrayOf(
            doubleArrayOf(1.0, 0.0, j02, j03),
            doubleArrayOf(0.0, 1.0, j12, j13),
            doubleArrayOf(0.0, 0.0, 1.0, 0.0),
            doubleArrayOf(0.0, 0.0, 0.0, 1.0),
        )
        val fp = mul(f, p); val n = mulT(fp, f)
        n[0][0] += sq(posNoise); n[1][1] += sq(posNoise)
        n[2][2] += sq(Math.toRadians(biasNoiseDeg)); n[3][3] += sq(scaleNoise)
        set(n)
    }

    /**
     * GPS position fix (local metres) with reported accuracy [acc]. Gated by Mahalanobis distance; several
     * consecutive rejections mean the dead reckoning (not GPS) is wrong, so the position is reset onto GPS.
     */
    fun gps(zx: Double, zy: Double, acc: Double): Gps {
        // Tuned on recorded walks: phone grip angle wanders ±20°, so GPS has to be able to steer firmly.
        val sigma = max(acc, 3.0) * 0.7
        val r = sq(sigma)
        val nx = zx - v[0]; val ny = zy - v[1]
        val s00 = p[0][0] + r; val s01 = p[0][1]; val s11 = p[1][1] + r
        val det = s00 * s11 - s01 * s01
        val d2 = (nx * nx * s11 - 2 * nx * ny * s01 + ny * ny * s00) / det
        lastAgreed = d2 <= 4.0
        if (d2 > 16.0) {
            if (++rejects >= 4) {
                rejects = 0
                reset(zx, zy, r)
                p[2][2] = max(p[2][2], sq(Math.toRadians(25.0))); p[3][3] = max(p[3][3], sq(0.1))
                return Gps.RESET
            }
            return Gps.REJECTED
        }
        rejects = 0
        // Heading bias and step scale are slow quantities: no single fix may move them far.
        val b0 = v[2]; val s0 = v[3]
        correct2(nx, ny, r, r)
        v[2] = b0 + (v[2] - b0).coerceIn(-MAX_BIAS_STEP, MAX_BIAS_STEP)
        v[3] = s0 + (v[3] - s0).coerceIn(-MAX_SCALE_STEP, MAX_SCALE_STEP)
        return Gps.ACCEPTED
    }

    /**
     * Direct position observation (landmark, route) with standard deviation [sigma] metres. Not gated.
     * [updateScale] false (route snapping) zeroes the stride-scale Kalman gain so the snap cannot drag s.
     */
    fun position(zx: Double, zy: Double, sigma: Double, updateScale: Boolean = true) =
        correct2(zx - v[0], zy - v[1], sq(sigma), sq(sigma), updateScale)

    /** Gently move the stride scale toward a scale learned from confirmed junctions. */
    fun nudgeScale(target: Double, weight: Double = 0.35) {
        val t = target.coerceIn(0.6, 1.5)
        val w = weight.coerceIn(0.0, 1.0)
        v[3] = (v[3] + w * (t - v[3])).coerceIn(0.6, 1.5)
    }

    /**
     * Bounded position observation for Wi‑Fi / loop-closure anchors. Rejects when the innovation exceeds
     * [maxInnovM] (or ~4σ of the filter's own position uncertainty, whichever is larger), so a bad match
     * cannot yank the track across the building.
     */
    fun positionBounded(zx: Double, zy: Double, sigma: Double, maxInnovM: Double = 25.0): Boolean {
        val dx = zx - v[0]; val dy = zy - v[1]
        val innov = sqrt(dx * dx + dy * dy)
        val allow = max(maxInnovM, 4.0 * posSigma)
        if (innov > allow) return false
        position(zx, zy, sigma)
        return true
    }

    /**
     * Observation of the heading bias: [innovDeg] = how much the walking bearing should rotate (clockwise +),
     * i.e. measured minus predicted. Rejected if implausible given both uncertainties (3 σ). Returns true if used.
     */
    fun heading(innovDeg: Double, sigmaDeg: Double): Boolean {
        val nu = Math.toRadians(innovDeg)
        val r = sq(Math.toRadians(sigmaDeg))
        val s = p[2][2] + r
        if (nu * nu > 9 * s) return false
        val k = DoubleArray(4) { p[it][2] / s }
        for (i in 0..3) v[i] += k[i] * nu
        val n = Array(4) { i -> DoubleArray(4) { j -> p[i][j] - k[i] * p[2][j] } }
        set(n); clamp()
        return true
    }

    /** Replace the heading bias (e.g. switching between hand-held and pocket), clearing its correlations. */
    fun setBias(deg: Double, sigmaDeg: Double) {
        v[2] = Math.toRadians(deg)
        for (i in 0..3) { p[i][2] = 0.0; p[2][i] = 0.0 }
        p[2][2] = sq(Math.toRadians(sigmaDeg))
    }

    fun reset(px: Double, py: Double, variance: Double) {
        v[0] = px; v[1] = py
        for (i in 0..3) { p[0][i] = 0.0; p[i][0] = 0.0; p[1][i] = 0.0; p[i][1] = 0.0 }
        p[0][0] = variance; p[1][1] = variance
    }

    /** The whole frame was rotated clockwise by [deg] (e.g. first compass alignment): rotate the position block. */
    fun rotate(deg: Double) {
        val r = Math.toRadians(deg); val c = cos(r); val s = sin(r)
        val t = arrayOf(doubleArrayOf(c, s, 0.0, 0.0), doubleArrayOf(-s, c, 0.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, 0.0, 1.0))
        val nx = c * v[0] + s * v[1]; val ny = -s * v[0] + c * v[1]
        v[0] = nx; v[1] = ny
        set(mulT(mul(t, p), t))
    }

    fun save(): DoubleArray = doubleArrayOf(v[0], v[1], v[2], v[3], p[0][0], p[1][1], p[2][2], p[3][3])
    fun load(a: DoubleArray) {
        for (i in 0..3) v[i] = a[i]
        for (i in 0..3) for (j in 0..3) p[i][j] = if (i == j) a[4 + i] else 0.0
    }

    private fun correct2(nx: Double, ny: Double, r0: Double, r1: Double, updateScale: Boolean = true) {
        val s00 = p[0][0] + r0; val s01 = p[0][1]; val s10 = p[1][0]; val s11 = p[1][1] + r1
        val det = s00 * s11 - s01 * s10
        val i00 = s11 / det; val i01 = -s01 / det; val i10 = -s10 / det; val i11 = s00 / det
        // K = P Hᵀ S⁻¹, with H = [I 0].
        val k = Array(4) { i -> doubleArrayOf(p[i][0] * i00 + p[i][1] * i10, p[i][0] * i01 + p[i][1] * i11) }
        if (!updateScale) { k[3][0] = 0.0; k[3][1] = 0.0 }
        for (i in 0..3) v[i] += k[i][0] * nx + k[i][1] * ny
        val n = Array(4) { i -> DoubleArray(4) { j -> p[i][j] - k[i][0] * p[0][j] - k[i][1] * p[1][j] } }
        set(n); clamp()
    }

    private fun clamp() {
        v[3] = v[3].coerceIn(0.6, 1.5)
        while (v[2] > Math.PI) v[2] -= 2 * Math.PI
        while (v[2] < -Math.PI) v[2] += 2 * Math.PI
    }

    private fun set(n: Array<DoubleArray>) {
        for (i in 0..3) for (j in 0..3) p[i][j] = (n[i][j] + n[j][i]) / 2
        for (i in 0..3) if (p[i][i] < 1e-12) p[i][i] = 1e-12
    }

    private companion object {
        val MAX_BIAS_STEP = Math.toRadians(2.0)
        const val MAX_SCALE_STEP = 0.01
        fun sq(a: Double) = a * a
        fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) = Array(4) { i -> DoubleArray(4) { j -> (0..3).sumOf { a[i][it] * b[it][j] } } }
        /** a · bᵀ */
        fun mulT(a: Array<DoubleArray>, b: Array<DoubleArray>) = Array(4) { i -> DoubleArray(4) { j -> (0..3).sumOf { a[i][it] * b[j][it] } } }
    }
}

/**
 * Lift rides from vertical acceleration (no barometer). A real ride has a strict physical signature, which is what
 * separates it from a hand moving the phone:
 *  1. one acceleration pulse (≥ 0.4 s) and, later, one opposite pulse of about the same area (the car stops: the
 *     velocity gained must be given back),
 *  2. nothing else significant in between (lifts cruise smoothly), no steps, the phone not swinging,
 *  3. a plausible top speed (0.4–8 m/s) and height (2.5–150 m) whose sign matches the first pulse.
 * Height = ∫∫a dt² with the zero-velocity update (car at rest before and after) removing linear bias.
 */
object WayLift {
    const val HZ = 50
    const val PER_FLOOR = 3.8

    data class Pulse(val start: Int, val end: Int, val area: Double)

    /** Significant pulses in [a] (50 Hz): runs of |smoothed a| > 0.12 lasting ≥ 0.4 s with |∫a| ≥ 0.25 m/s. */
    fun pulses(a: DoubleArray): List<Pulse> {
        val w = HZ / 5 // 0.2 s moving average
        val sm = DoubleArray(a.size) { i ->
            var s = 0.0; var n = 0
            for (k in maxOf(0, i - w / 2)..minOf(a.size - 1, i + w / 2)) { s += a[k]; n++ }
            s / n
        }
        val out = ArrayList<Pulse>()
        var i = 0
        while (i < sm.size) {
            if (abs(sm[i]) <= 0.12) { i++; continue }
            val sign = if (sm[i] > 0) 1 else -1
            val st = i
            var gap = 0; var j = i
            while (j < sm.size) {
                if (sm[j] * sign > 0.12) gap = 0 else if (++gap > HZ * 3 / 10) break
                j++
            }
            val en = j - gap
            var area = 0.0
            for (k in st until en) area += a[k] / HZ
            if (en - st >= HZ * 2 / 5 && abs(area) >= 0.25) out += Pulse(st, en, area)
            i = maxOf(j, i + 1)
        }
        return out
    }

    /** Height of a lift ride (m, up +) if [a] (vertical acceleration at 50 Hz, ride plus margins) is one; else null. */
    fun evaluate(a: DoubleArray): Double? {
        if (a.size < HZ * 2) return null
        val ps = pulses(a)
        if (ps.size != 2) return null
        val (p1, p2) = ps
        if (p1.area * p2.area >= 0) return null
        val v1 = abs(p1.area); val v2 = abs(p2.area)
        if (v1 !in 0.4..8.0 || v2 !in 0.4..8.0) return null
        if (abs(p1.area + p2.area) > 0.35 * max(v1, v2)) return null
        val h = WayMath.liftHeight(a, 1.0 / HZ)
        if (abs(h) !in 2.5..150.0 || h * p1.area <= 0) return null
        // The height cannot exceed top speed × ride time.
        val ride = (p2.end - p1.start).toDouble() / HZ
        if (abs(h) > max(v1, v2) * ride * 1.15) return null
        return h
    }

    fun floors(h: Double): Int = WayMath.floorsFor(h, PER_FLOOR).coerceIn(-25, 25)
}

object WayYaw {
    /**
     * Change of heading (degrees, clockwise +) between two device→world rotation matrices (row-major 3×3), counting
     * only rotation about the vertical axis. The world-frame increment is Δ = R_now · R_prevᵀ; its rotation about z
     * is (Δ₁₀ − Δ₀₁)/2 = sin θ. Swinging the phone with the arm turns it about a horizontal axis, which contributes
     * nothing here, so this tracks turns of the body however the phone is carried.
     */
    fun increment(prev: FloatArray, now: FloatArray): Double {
        var d10 = 0.0; var d01 = 0.0; var d00 = 0.0; var d11 = 0.0
        for (k in 0..2) {
            d10 += now[3 + k] * prev[k].toDouble()
            d01 += now[k] * prev[3 + k].toDouble()
            d00 += now[k] * prev[k].toDouble()
            d11 += now[3 + k] * prev[3 + k].toDouble()
        }
        // atan2 of the z-rotation's sine and cosine parts (exact for pure z rotations, robust for mixed ones).
        return -Math.toDegrees(kotlin.math.atan2((d10 - d01) / 2, (d00 + d11) / 2))
    }
}

/**
 * Recent heading and vertical-acceleration history by sensor timestamp (ns). Step detectors often deliver steps
 * late and in bursts (several steps confirmed at once); each step must use the heading and the acceleration of
 * the moment it actually happened, or corners get smeared.
 */
class MotionHistory(private val capacity: Int = 1500) {
    private val ht = LongArray(capacity); private val hv = DoubleArray(capacity); private var hn = 0; private var hs = 0
    private val at = LongArray(capacity); private val av = DoubleArray(capacity); private var an = 0; private var asStart = 0

    /** [heading] must be continuous (not wrapped to 0..360) so it can be interpolated. */
    fun addHeading(t: Long, heading: Double) {
        val i = (hs + hn) % capacity
        ht[i] = t; hv[i] = heading
        if (hn < capacity) hn++ else hs = (hs + 1) % capacity
    }

    fun addAccel(t: Long, a: Double) {
        val i = (asStart + an) % capacity
        at[i] = t; av[i] = a
        if (an < capacity) an++ else asStart = (asStart + 1) % capacity
    }

    fun headingAt(t: Long): Double? {
        if (hn == 0) return null
        fun idx(k: Int) = (hs + k) % capacity
        if (t <= ht[idx(0)]) return hv[idx(0)]
        if (t >= ht[idx(hn - 1)]) return hv[idx(hn - 1)]
        var lo = 0; var hi = hn - 1
        while (hi - lo > 1) { val m = (lo + hi) / 2; if (ht[idx(m)] <= t) lo = m else hi = m }
        val t0 = ht[idx(lo)]; val t1 = ht[idx(hi)]
        val f = if (t1 > t0) (t - t0).toDouble() / (t1 - t0) else 0.0
        return hv[idx(lo)] + (hv[idx(hi)] - hv[idx(lo)]) * f
    }

    /** Vertical acceleration samples with timestamp in (from, to], oldest first. */
    fun accelSamples(from: Long, to: Long): Pair<LongArray, DoubleArray> {
        val t = ArrayList<Long>(); val v = ArrayList<Double>()
        for (k in 0 until an) { val i = (asStart + k) % capacity; if (at[i] > from && at[i] <= to) { t += at[i]; v += av[i] } }
        return t.toLongArray() to v.toDoubleArray()
    }

    /** (max, min) of vertical acceleration with timestamp in (from, to], or null if no samples. */
    fun accelRange(from: Long, to: Long): Pair<Double, Double>? {
        var mx = Double.NEGATIVE_INFINITY; var mn = Double.POSITIVE_INFINITY; var any = false
        for (k in 0 until an) {
            val i = (asStart + k) % capacity
            if (at[i] > from && at[i] <= to) { any = true; if (av[i] > mx) mx = av[i]; if (av[i] < mn) mn = av[i] }
        }
        return if (any) mx to mn else null
    }
}

/**
 * Finds steps the system step detector missed. Android step detectors typically stay silent for the first several
 * steps (until they are sure you are walking) and during tight turns, and do not report those steps later. When the
 * system step arrives after such a gap, the vertical acceleration of the gap is searched for the same walking
 * rhythm: peaks (≥ 0.9 m/s², ≥ 1.6 m/s² above the neighbouring valley) every 0.33–1.3 s, forming one unbroken
 * chain that leads into the system's step. Isolated bumps (picking the phone up) do not form such a chain.
 */
object WayStepFill {
    data class Peak(val t: Long, val max: Double, val min: Double)

    fun peaks(t: LongArray, a: DoubleArray): List<Peak> {
        val n = a.size
        if (n < 10) return emptyList()
        val sm = DoubleArray(n) { i -> var s = 0.0; var c = 0; for (k in maxOf(0, i - 2)..minOf(n - 1, i + 2)) { s += a[k]; c++ }; s / c }
        val out = ArrayList<Peak>()
        val win = 250_000_000L
        for (i in 1 until n - 1) {
            if (sm[i] < 0.9 || sm[i] < sm[i - 1] || sm[i] < sm[i + 1]) continue
            var isMax = true; var valley = Double.POSITIVE_INFINITY
            var k = i - 1
            while (k >= 0 && t[i] - t[k] <= 500_000_000L) { if (t[i] - t[k] <= win && sm[k] > sm[i]) isMax = false; valley = minOf(valley, sm[k]); k-- }
            k = i + 1
            while (k < n && t[k] - t[i] <= 500_000_000L) { if (t[k] - t[i] <= win && sm[k] > sm[i]) isMax = false; valley = minOf(valley, sm[k]); k++ }
            if (!isMax || sm[i] - valley < 1.6) continue
            if (out.isNotEmpty() && t[i] - out.last().t < 330_000_000L) {
                if (sm[i] > out.last().max) out[out.size - 1] = Peak(t[i], sm[i], valley)
                continue
            }
            out += Peak(t[i], sm[i], valley)
        }
        return out
    }

    /**
     * Missed steps in (from, stepT): the chain of rhythmic peaks that ends just before the system's step at [stepT]
     * (which itself is not included), never before [from].
     */
    fun fill(t: LongArray, a: DoubleArray, from: Long, stepT: Long): List<Peak> {
        val ps = peaks(t, a).filter { it.t > from + 300_000_000L && it.t < stepT - 300_000_000L }
        if (ps.isEmpty()) return emptyList()
        if (stepT - ps.last().t > 1_300_000_000L) return emptyList()
        val chain = ArrayList<Peak>(); chain += ps.last()
        for (i in ps.size - 2 downTo 0) {
            if (chain.last().t - ps[i].t > 1_300_000_000L) break
            chain += ps[i]
        }
        // A real walk shows at least two rhythmic steps before the system notices; a lone bump is not a step.
        return if (chain.size >= 2) chain.reversed() else emptyList()
    }

    /**
     * Steps from the acceleration alone, for when the system detector has gone quiet although the walker keeps going
     * (a recorded walk: 140 s and ~240 steps without one system step, phone held flat in front, after a pause).
     * Peaks in (after, until − 0.5 s] (the last half second cannot be judged yet) that form rhythmic chains. A chain
     * that carries on from the step at [after] counts from its first peak; a new one only once it has [minChain] peaks,
     * so handling the phone while standing does not walk anywhere. An unfinished chain waits for the next call.
     */
    fun ownSteps(t: LongArray, a: DoubleArray, after: Long, until: Long, minChain: Int = 4): List<Peak> {
        val ps = peaks(t, a).filter { it.t > after + 300_000_000L && it.t <= until - 500_000_000L }
        val out = ArrayList<Peak>()
        var chain = ArrayList<Peak>(); var linked = after > 0; var prev = after
        for (p in ps) {
            if (p.t - prev > 1_300_000_000L) {
                if (linked || chain.size >= minChain) out += chain
                chain = ArrayList(); linked = false
            }
            chain += p; prev = p.t
        }
        if (linked || chain.size >= minChain) out += chain
        return out
    }

    /** Quiet this long, the system detector is presumed stuck (it reports each step within ~0.5 s when it works). */
    const val SYSTEM_QUIET_NS = 2_000_000_000L
}

/**
 * Step length that copes with real-life walking: shuffles, hesitation and turning on the spot.
 *  - Weinberg base K·Δa^¼ (Δa = vertical acceleration swing within the step),
 *  - a weak step (swing well below your recent normal steps) is a short one: × (Δa / 0.75·typical)^0.7, ≥ 0.3,
 *  - a step taken while turning (body heading change across the step) mostly pivots: × (1 − |turn|/150°), ≥ 0.35.
 * "Typical" is the median swing of recent ordinary steps, so it adapts to how the phone is held.
 */
object WayStep {
    fun length(k: Double, swing: Double?, typicalSwing: Double, turnDeg: Double): Double {
        val turn = (1 - abs(turnDeg) / 150).coerceIn(0.35, 1.0)
        if (swing == null || swing <= 0) return (k * Math.pow(typicalSwing, 0.25) * 0.8 * turn).coerceIn(0.12, 1.2)
        val amp = Math.pow((swing / (0.75 * typicalSwing)).coerceIn(0.3, 1.0), 0.7)
        return (k * Math.pow(swing, 0.25) * amp * turn).coerceIn(0.12, 1.2)
    }
}

/** Running median of the acceleration swing of ordinary (not weak, not turning) steps. */
class SwingMedian(private val default: Double = 7.0, private val size: Int = 10) {
    private val v = ArrayDeque<Double>()
    fun median(): Double = if (v.size < 4) default else v.sorted()[v.size / 2]
    fun offer(swing: Double, turnDeg: Double) {
        if (abs(turnDeg) > 10 || swing < 0.75 * median()) return
        v.addLast(swing); while (v.size > size) v.removeFirst()
    }
}

/**
 * Walking direction from horizontal acceleration. Each step pushes the phone forward and back along the walking
 * direction, so the principal axis of the horizontal (world-frame) acceleration over the last couple of steps
 * points along it, whatever angle the phone is held at. The axis is ambiguous by 180°, so callers pick the end
 * nearest their current estimate. [linearity] = λ₁/λ₂ says how clear the axis is.
 */
class WalkAxis(private val capacity: Int = 80) {
    private val xs = DoubleArray(capacity); private val ys = DoubleArray(capacity); private var n = 0; private var start = 0

    fun add(wx: Double, wy: Double) {
        val i = (start + n) % capacity
        xs[i] = wx; ys[i] = wy
        if (n < capacity) n++ else start = (start + 1) % capacity
    }

    fun clear() { n = 0; start = 0 }

    /** (axis bearing in [0,180), linearity) of the samples so far, or null if too few. */
    fun axis(): Pair<Double, Double>? {
        if (n < 20) return null
        var mx = 0.0; var my = 0.0
        for (k in 0 until n) { val i = (start + k) % capacity; mx += xs[i]; my += ys[i] }
        mx /= n; my /= n
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (k in 0 until n) { val i = (start + k) % capacity; val dx = xs[i] - mx; val dy = ys[i] - my; sxx += dx * dx; syy += dy * dy; sxy += dx * dy }
        val tr = sxx + syy; val det = sxx * syy - sxy * sxy
        val disc = sqrt(max(0.0, tr * tr / 4 - det))
        val l1 = tr / 2 + disc; val l2 = max(1e-9, tr / 2 - disc)
        // Eigenvector angle from the x (east) axis, converted to a bearing (from north, clockwise).
        val theta = 0.5 * kotlin.math.atan2(2 * sxy, sxx - syy)
        val bearing = ((90 - Math.toDegrees(theta)) % 180 + 180) % 180
        return bearing to l1 / l2
    }

    companion object {
        /** The end of [axis] (deg, mod 180) closest to [current] (deg). */
        fun nearest(axis: Double, current: Double): Double =
            if (abs(WayMath.angleDiff(current, axis)) <= 90) axis else axis + 180
    }
}
