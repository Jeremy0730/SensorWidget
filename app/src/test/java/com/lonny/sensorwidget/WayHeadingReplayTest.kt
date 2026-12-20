package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Developer tool: walking direction from the raw sensor streams of a recorded walk (WAYLOG=way-*.csv, log FORMAT ≥ 2),
 * compared with the GNSS course. WAYSEGS="name:from-to,..." (seconds from the log start) picks straight stretches.
 * For each, prints drift (°/min) and scatter of: the app's old per-step heading, and the new one
 * ([GyroAttitude] + [WalkDirection] + [GripAngle]). The mean offset should also agree between segments walked with
 * different grips, if the grip angle is learned. Without WAYSEGS: every straight 10 s of the walk (GNSS course
 * steady), and how the offset between our heading and the GNSS course wanders over the walk (what the filter has to
 * absorb without GPS). Events are replayed in the order they were logged, so sensor batching is reproduced.
 * Skipped when WAYLOG is not set.
 */
class WayHeadingReplayTest {
    @Test fun replay() {
        val path = System.getenv("WAYLOG") ?: return
        val segs = (System.getenv("WAYSEGS") ?: "").split(',').filter { it.isNotBlank() }.map { s ->
            val (n, r) = s.split(':'); val (a, b) = r.split('-'); Triple(n, a.toDouble(), b.toDouble())
        }
        val rows = File(path).readLines().map { it.split(',') }
        val t0 = rows.first()[1].toLong()
        fun T(ns: String) = (ns.toLong() - t0) / 1e9

        // GNSS course while really moving.
        // GR: type, write time, fix time, lat, lon, accuracy, altitude, bearing, speed, ...
        val gps = rows.filter { it[0] == "GR" && it[7] != "NaN" && it[8] != "NaN" && it[8].toDouble() > 0.9 && it[5].toDouble() <= 15 }
            .map { T(it[2]) to it[7].toDouble() }
        fun course(t: Double): Double? {
            val near = gps.filter { kotlin.math.abs(it.first - t) <= 1.5 }
            if (near.isEmpty()) return null
            return WayMath.bearing(near.sumOf { sin(Math.toRadians(it.second)) }, near.sumOf { cos(Math.toRadians(it.second)) })
        }

        // Direction of the GNSS displacement over t ± 5 s (works when the reported course does not, e.g. slow walking).
        val fixes = rows.filter { it[0] == "GR" && it[5].toDouble() <= 15 }.map { Triple(T(it[2]), it[3].toDouble(), it[4].toDouble()) }
        fun moved(t: Double): String {
            val a = fixes.lastOrNull { it.first <= t - 5 } ?: return "-"; val b = fixes.firstOrNull { it.first >= t + 5 } ?: return "-"
            val dx = (b.third - a.third) * 111320 * cos(Math.toRadians(a.second)); val dy = (b.second - a.second) * 110540
            return if (kotlin.math.hypot(dx, dy) < 6) "-" else "%.0f".format(WayMath.bearing(dx, dy))
        }
        val att = GyroAttitude(); val dir = WalkDirection(); val grip = GripAngle()
        val m = FloatArray(9); var haveM = false
        val axis = WalkAxis(110)
        var viewing = false
        val hist = MotionHistory(4000)
        val newPts = ArrayList<Pair<Double, Double>>(); val oldPts = ArrayList<Pair<Double, Double>>()
        var lastStep = -1L
        // WAYTRACE="from-to" (s): every 0.5 s, the replayed heading, pointing, up vector, re-grip flag and GNSS course.
        val trace = System.getenv("WAYTRACE")?.split('-')?.map { it.toDouble() }
        var nextTrace = trace?.get(0) ?: Double.MAX_VALUE
        var stepsSince = 0
        val attHist = AttitudeHistory(); val stepDir = StepDirection(); val relock = GripRelock()
        val useRelock = System.getenv("WAYRELOCK") != "0"; var relocks = 0
        for (r in rows) when (r[0]) {
            "Q" -> att.reference(floatArrayOf(r[3].toFloat(), r[4].toFloat(), r[5].toFloat(), r[6].toFloat()), r[2].toLong())
            "W" -> {
                att.gyro(r[2].toLong(), r[3].toDouble(), r[4].toDouble(), r[5].toDouble())
                if (att.ready) {
                    att.matrix(m); haveM = true; attHist.add(r[2].toLong(), m)
                    val h = dir.update(r[2].toLong(), m)
                    if (viewing) grip.viewing(h, dir.pointing)
                    if (!h.isNaN()) hist.addHeading(r[2].toLong(), h)
                    val ts = T(r[2])
                    if (trace != null && ts >= nextTrace && ts <= trace[1]) {
                        nextTrace += 0.5
                        println("  t=%.1f head=%.0f point=%.0f up=(%.2f,%.2f,%.2f) regrip=%s grip=%.0f gyro=%.2f steps=%d gps=%s".format(
                            ts, h, dir.pointing, m[6], m[7], m[8], dir.regripping, grip.value,
                            sqrt(r[3].toDouble().let { it * it } + r[4].toDouble().let { it * it } + r[5].toDouble().let { it * it }),
                            stepsSince, course(ts)?.let { "%.0f".format(it) } ?: "-"))
                        stepsSince = 0
                    }
                }
            }
            "V" -> if (r[3] == "view") viewing = r[4] == "1"
            "A" -> if (haveM && r.size > 8) {
                val lx = r[6].toDouble(); val ly = r[7].toDouble(); val lz = r[8].toDouble()
                val q = attHist.at(r[2].toLong())
                if (q != null) {
                    val wx = q[0] * lx + q[1] * ly + q[2] * lz; val wy = q[3] * lx + q[4] * ly + q[5] * lz
                    axis.add(wx, wy); stepDir.add(r[2].toLong(), wx, wy, q[6] * lx + q[7] * ly + q[8] * lz)
                }
            }
            "S", "SF", "SO" -> {
                stepsSince++
                val t = r[2].toLong()
                oldPts += T(r[2]) to (r[4].toDouble() + (r.getOrNull(11)?.toDoubleOrNull() ?: 0.0))
                val prevT = if (lastStep > 0 && t - lastStep < 2_000_000_000L) lastStep else t - 600_000_000L
                lastStep = t
                stepDir.step(t)
                val h0 = hist.headingAt(prevT); val h1 = hist.headingAt(t); val hm = hist.headingAt((prevT + t) / 2)
                if (h0 != null && h1 != null && hm != null) {
                    val turn = h1 - h0
                    if (kotlin.math.abs(turn) > 20) axis.clear()
                    val ax = if (r[0] == "S") axis.axis() else null
                    if (ax != null && kotlin.math.abs(turn) < 10) grip.axis(hm, ax.first, ax.second)
                    val est = if (kotlin.math.abs(turn) < 10) stepDir.estimate(t) else null
                    if (viewing) relock.clear()
                    else if (useRelock && est != null && est.quality >= GripRelock.MIN_QUALITY)
                        relock.offer(t, WayMath.angleDiff(hm + grip.value, est.bearing))?.let { mv ->
                            relocks++
                            println("  GFIX at %.1f s: grip %.0f° → %.0f°, offset to GNSS displacement %s → %s".format(T(r[2]), grip.value, grip.value + mv,
                                moved(T(r[2])).toDoubleOrNull()?.let { "%+.0f".format(WayMath.angleDiff(hm + grip.value, it)) } ?: "-",
                                moved(T(r[2])).toDoubleOrNull()?.let { "%+.0f".format(WayMath.angleDiff(hm + grip.value + mv, it)) } ?: "-"))
                            grip.set(grip.value + mv)
                        }
                    newPts += T(r[2]) to (hm + grip.value)
                }
            }
        }
        println("=== ${File(path).name}")
        for ((name, a, b) in segs) {
            for ((label, pts) in listOf("old" to oldPts, "new" to newPts)) {
                val e = ArrayList<Pair<Double, Double>>(); var prev: Double? = null
                for ((t, h) in pts) {
                    if (t < a || t > b) continue
                    val c = course(t) ?: continue
                    var d = WayMath.angleDiff(c, h)
                    prev?.let { p -> d = p + WayMath.angleDiff(p, d) }
                    e += t to d; prev = d
                }
                if (e.size < 10) { println("  $name $label: too few points"); continue }
                val n = e.size; val mt = e.sumOf { it.first } / n; val me = e.sumOf { it.second } / n
                val sl = e.sumOf { (it.first - mt) * (it.second - me) } / e.sumOf { (it.first - mt) * (it.first - mt) }
                val sd = sqrt(e.sumOf { val r0 = it.second - me - sl * (it.first - mt); r0 * r0 } / n)
                val off = Math.toDegrees(atan2(e.sumOf { sin(Math.toRadians(it.second)) }, e.sumOf { cos(Math.toRadians(it.second)) }))
                println("  %-7s %-3s drift %+7.1f°/min  scatter %5.1f°  mean offset %+6.1f°  (%d steps)".format(name, label, sl * 60, sd, off, n))
            }
        }
        println("  grip angle at the end: ${"%.1f".format(grip.value)}°, gaps bridged: ${att.gaps}, relocks: $relocks")
        if (segs.isEmpty()) auto(gps, oldPts, newPts)
    }

    /** Offset (GNSS course − heading) in every straight 10 s window, for the app's own heading and the replayed one. */
    private fun auto(gps: List<Pair<Double, Double>>, oldPts: List<Pair<Double, Double>>, newPts: List<Pair<Double, Double>>) {
        fun circ(v: List<Double>) = WayMath.bearing(v.sumOf { sin(Math.toRadians(it)) }, v.sumOf { cos(Math.toRadians(it)) })
        val end = gps.lastOrNull()?.first ?: return
        val rows = ArrayList<Triple<Double, Double, Double>>()
        var a = 0.0
        while (a < end) {
            val g = gps.filter { it.first >= a && it.first < a + 10 }.map { it.second }
            val o = oldPts.filter { it.first >= a && it.first < a + 10 }.map { it.second }
            val n = newPts.filter { it.first >= a && it.first < a + 10 }.map { it.second }
            if (g.size >= 6 && o.size >= 8 && n.size >= 8) {
                val c = circ(g)
                if (g.all { kotlin.math.abs(WayMath.angleDiff(c, it)) < 15 })
                    rows += Triple(a, WayMath.angleDiff(circ(o), c), WayMath.angleDiff(circ(n), c))
            }
            a += 10
        }
        for ((label, sel) in listOf<Pair<String, (Triple<Double, Double, Double>) -> Double>>("app" to { it.second }, "new" to { it.third })) {
            // Unwrapped series; its wander is what the filter's bias must follow.
            val v = ArrayList<Double>(); for (r in rows) { val x = sel(r); v += if (v.isEmpty()) x else v.last() + WayMath.angleDiff(v.last(), x) }
            val steps = v.zipWithNext { p, q -> kotlin.math.abs(q - p) }.sorted()
            val med = v.sorted()[v.size / 2]
            val dev = v.map { kotlin.math.abs(it - med) }.sorted()
            println("  %-3s %d windows: range %.0f°..%.0f°, |off − median| p50 %.1f° p90 %.1f°; change between windows p50 %.1f° p90 %.1f° max %.1f°".format(
                label, v.size, v.min(), v.max(), dev[dev.size / 2], dev[dev.size * 9 / 10], steps[steps.size / 2], steps[steps.size * 9 / 10], steps.last()))
            println("      every ~5 min: " + rows.indices.filter { it % 30 == 0 || System.getenv("WAYALL") != null }.joinToString(" ") { "%.0fs:%+.0f".format(rows[it].first, v[it]) })
        }
    }
}
