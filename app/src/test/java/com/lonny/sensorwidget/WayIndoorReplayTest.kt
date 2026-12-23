package com.lonny.sensorwidget

import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Developer tool: how good is dead reckoning when there is no GPS (car parks)? Recorded walks (WAYLOGS=a.csv,b.csv)
 * are replayed from the raw sensors with GPS withheld, under several ways of correcting the heading. GNSS serves only
 * as the truth. Per variant: the error of the shape over windows of ~300 m (best rotation removed: a constant
 * heading error does not matter for finding back, a changing one does), and the distance between start and end, which
 * is the closure error for walks that returned. Skipped when WAYLOGS is not set.
 */
class WayIndoorReplayTest {
    private class Step(val t: Long, val len: Double, val head: Double, val grip: Double, val turn: Double, val est: Double = Double.NaN, val q: Double = 0.0, val lin: Double = 0.0)
    private class Mag(val t: Long, val measured: Double)
    private class Variant(val name: String, val noise: Double, val mag: Double?, val grid: Double?, val grip: Boolean = true, val freeze: Boolean = false, val gapCheck: Boolean = false)

    @Test fun replay() {
        val files = System.getenv("WAYLOGS")?.split(',') ?: return
        val variants = listOf(
            Variant("raw", 0.0, null, null),
            Variant("raw, no grip", 0.0, null, null, grip = false),
            Variant("now: mag15 grid4 noise.8", 0.8, 15.0, 4.0),
            Variant("now + compass check after gaps", 0.8, 15.0, 4.0, gapCheck = true),
            Variant("mag15 noise.8", 0.8, 15.0, null),
            Variant("grid4 noise.8", 0.8, null, 4.0),
            Variant("mag15 noise.1", 0.1, 15.0, null),
            Variant("mag40 noise.05", 0.05, 40.0, null),
            Variant("grid4 noise.1", 0.1, null, 4.0),
            Variant("grid10 noise.1", 0.1, null, 10.0),
            Variant("mag40 grid10 noise.05", 0.05, 40.0, 10.0),
        )
        // WAYBIAS: gyro bias: none, mag (learned on the way), warm (the same, starting with what the last mag run learned),
        // carry (from one log to the next, as the app does; logs of one phone in order).
        for (f in files) for (b in (System.getenv("WAYBIAS") ?: "none").split(';')) one(File(f), variants, b)
    }

    private var learned: DoubleArray? = null

    private fun one(file: File, variants: List<Variant>, learn: String) {
        val rows = file.readLines().map { it.split(',') }
        val steps = ArrayList<Step>(); val mags = ArrayList<Mag>()
        val att = GyroAttitude(bridgeTurn = System.getenv("WAYNOBRIDGE") == null); val dir = WalkDirection(); val grip = GripAngle(); val axis = WalkAxis(110)
        val attHist = AttitudeHistory(); val stepDir = StepDirection(); val relock = GripRelock()
        val bias = GyroBias().apply { if (learn == "warm" || learn == "carry") learned?.let { load(it) } }; val biasLog = ArrayList<String>(); val t00 = rows.first()[1].toLong()
        var upN = 0; val allMags = ArrayList<Mag>(); var lastMagT = 0L;         var gapsSeen = 0; val frozen = ArrayList<Long>(); var tickT = 0L; var lastW = 0L; var restFrom = 0L; val rest = DoubleArray(4); val rests = ArrayList<String>()
        val hist = MotionHistory(4000); val m = FloatArray(9)
        var viewing = false; var have = false; var last = -1L; var lastMag = 0L
        fun stepAt(t: Long, len: Double, system: Boolean) {
            val prev = if (last > 0 && t - last < 2_000_000_000L) last else t - 600_000_000L
            last = t; stepDir.step(t)
            val h0 = hist.headingAt(prev); val h1 = hist.headingAt(t); val hm = hist.headingAt((prev + t) / 2)
            if (h0 != null && h1 != null && hm != null) {
                val turn = h1 - h0
                if (abs(turn) > 20) axis.clear()
                val ax = if (system) axis.axis() else null
                if (ax != null && abs(turn) < 10) grip.axis(hm, ax.first, ax.second)
                val est = if (abs(turn) < 10) stepDir.estimate(t) else null
                if (viewing) relock.clear()
                else if (est != null && est.quality >= GripRelock.MIN_QUALITY)
                    relock.offer(t, WayMath.angleDiff(hm + grip.value, est.bearing))?.let { grip.set(grip.value + it) }
                steps += Step(t, len, hm, grip.value, turn, est?.bearing ?: Double.NaN, est?.quality ?: 0.0, est?.linearity ?: 0.0)
            }
        }
        // Walks recorded before the app had its own step detector: fill in what the system one missed, as the app does now.
        val sys = ArrayList<Pair<Long, Double>>(); var qn = 0
        val fill = rows.none { it[0] == "SO" }; val k = rows.first()[2].toDouble(); var polled = 0L; var filled = 0
        // WAYDUMP=dir: heading error samples with how long each device axis pointed up, to tell a gyro bias from other causes.
        val tilt = ArrayList<DoubleArray>(); val iu = DoubleArray(3); var tiltT = 0L
        for (r in rows) when (r[0]) {
            "Q" -> {
                val q = floatArrayOf(r[3].toFloat(), r[4].toFloat(), r[5].toFloat(), r[6].toFloat())
                att.reference(q, r[2].toLong())
                if (System.getenv("WAYUP") != null && frozen.isNotEmpty() && r[2].toLong() - frozen.last() in -2_000_000_000L..8_000_000_000L && ++upN % 10 == 0) {
                    val (x, y, z, w) = q.map { it.toDouble() }
                    val ru = doubleArrayOf(2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y))
                    val om = FloatArray(9); att.matrix(om)
                    val dot = ru[0] * om[6] + ru[1] * om[7] + ru[2] * om[8]
                    println("      up %+.1f s after gap: ref vs ours %.0f°, ref up %.2f %.2f %.2f, q %.3f %.3f %.3f %.3f".format((r[2].toLong() - frozen.last()) / 1e9, Math.toDegrees(acos(dot.coerceIn(-1.0, 1.0))), ru[0], ru[1], ru[2], x, y, z, w))
                }
                if (have && ++qn % 25 == 0) attHist.at(r[2].toLong())?.let { o ->
                    // Yaw of the system's attitude relative to ours, from the best-conditioned pair of axes.
                    val (x, y, z, w) = q.map { it.toDouble() }
                    val g = doubleArrayOf(1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w), 2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w))
                    val c = (0..2).sumOf { g[it] * o[it] + g[it + 3] * o[it + 3] }; val sn = (0..2).sumOf { g[it + 3] * o[it] - g[it] * o[it + 3] }
                    sys += Pair(r[2].toLong(), -Math.toDegrees(atan2(sn, c)))
                }
            }
            "W" -> {
                val t = r[2].toLong()
                lastW = t; if (restFrom != 0L) { for (i in 0..2) rest[i] += r[3 + i].toDouble(); rest[3] += 1.0 }
                val b = DoubleArray(3) { Math.toRadians(bias.applied[it]) }
                att.gyro(t, r[3].toDouble() - b[0], r[4].toDouble() - b[1], r[5].toDouble() - b[2])
                if (att.gapsSeen != gapsSeen) { gapsSeen = att.gapsSeen; if (att.lastGapS >= 2) frozen += att.lastGapToNs }
                if (att.ready) {
                    att.matrix(m); have = true; attHist.add(t, m)
                    if (tickT != 0L) bias.tick((t - tickT) / 1e9, m[6].toDouble(), m[7].toDouble(), m[8].toDouble()); tickT = t
                    if (biasLog.size <= (t - t00) / 300_000_000_000L) biasLog += (0..2).joinToString("/") { "%+.1f".format(bias.applied[it] * 60) } + "(%+.1f±%.1f)".format(bias.value[2] * 60, bias.sigma(2))
                    if (tiltT != 0L && t - tiltT < 100_000_000L) for (i in 0..2) iu[i] += m[6 + i] * (t - tiltT) / 1e9
                    tiltT = t
                    if (tilt.isEmpty() || t - tilt.last()[0] > 1e9) tilt += doubleArrayOf(t.toDouble(), iu[0], iu[1], iu[2], if (viewing) 1.0 else 0.0)
                    val h = dir.update(t, m)
                    if (viewing) grip.viewing(h, dir.pointing)
                    if (!h.isNaN()) hist.addHeading(t, h)
                }
            }
            "V" -> if (r[3] == "view") viewing = r[4] == "1" else if (r[3] == "still") {
                if (r[4] == "1") { rest.fill(0.0); restFrom = lastW }
                else if (restFrom != 0L) {
                    if (learn != "none" && rest[3] > 0) {
                        val (x, y, z) = (0..2).map { Math.toDegrees(rest[it] / rest[3]) }
                        if (bias.still(x, y, z, (lastW - restFrom) / 1e9)) rests += "%.0fs:%+.1f/%+.1f/%+.1f".format((lastW - restFrom) / 1e9, x * 60, y * 60, z * 60)
                    }
                    restFrom = 0L
                }
            }
            "A" -> if (have && r.size > 8) attHist.at(r[2].toLong())?.let { q ->
                val lx = r[6].toDouble(); val ly = r[7].toDouble(); val lz = r[8].toDouble()
                val wx = q[0] * lx + q[1] * ly + q[2] * lz; val wy = q[3] * lx + q[4] * ly + q[5] * lz
                hist.addAccel(r[2].toLong(), q[6] * lx + q[7] * ly + q[8] * lz)
                val now = r[2].toLong()
                if (fill && now - polled > 500_000_000L) {
                    polled = now
                    if (now - last >= WayStepFill.SYSTEM_QUIET_NS) {
                        val from = maxOf(last, now - 8_000_000_000L)
                        val (ts, av) = hist.accelSamples(from - 600_000_000L, now)
                        for (p in WayStepFill.ownSteps(ts, av, if (last >= from) last else 0L, now)) { filled++; stepAt(p.t, WayMath.stepLength(k, p.max, p.min), false) }
                    }
                }
                axis.add(wx, wy); stepDir.add(r[2].toLong(), wx, wy, q[6] * lx + q[7] * ly + q[8] * lz)
            }
            "MAG" -> if (have && (r[6] == "1" || r[6] == "true") && attHist.at(r[2].toLong()) != null && run {
                val q = attHist.at(r[2].toLong())!!; val x = r[3].toDouble(); val y = r[4].toDouble(); val z = r[5].toDouble()
                allMags += Mag(r[2].toLong(), -WayMath.bearing(q[0] * x + q[1] * y + q[2] * z, q[3] * x + q[4] * y + q[5] * z)); false }) {} else if (have && System.getenv("WAYMAGT") != null && (r[6] == "1" || r[6] == "true") && r[2].toLong() - lastMagT > 2_000_000_000L) attHist.at(r[2].toLong())?.let { q ->
                lastMagT = r[2].toLong(); val x = r[3].toDouble(); val y = r[4].toDouble(); val z = r[5].toDouble()
                val sec = (lastMagT - t00) / 1e9
                if (sec in System.getenv("WAYMAGT")!!.split("-").let { it[0].toDouble()..it[1].toDouble() })
                    println("    mag %.0f s: north-in-gyro %.0f  view %s  gyro gaps %d".format(sec, -WayMath.bearing(q[0] * x + q[1] * y + q[2] * z, q[3] * x + q[4] * y + q[5] * z), viewing, att.gaps))
            } else if (have && viewing && (r[6] == "1" || r[6] == "true") && r[2].toLong() - lastMag > 2_000_000_000L) attHist.at(r[2].toLong())?.let { q ->
                lastMag = r[2].toLong()
                val x = r[3].toDouble(); val y = r[4].toDouble(); val z = r[5].toDouble()
                if (learn != "none") bias.north(lastMag, -WayMath.bearing(q[0] * x + q[1] * y + q[2] * z, q[3] * x + q[4] * y + q[5] * z))
                mags += Mag(lastMag, -WayMath.bearing(q[0] * x + q[1] * y + q[2] * z, q[3] * x + q[4] * y + q[5] * z))
            }
            "S", "SF", "SO" -> stepAt(r[2].toLong(), r[3].toDouble(), r[0] == "S")
        }
        val gr = rows.filter { it[0] == "GR" && it[5].toDouble() <= 12 }
        val la0 = gr.firstOrNull()?.get(3)?.toDouble() ?: 0.0; val lo0 = gr.firstOrNull()?.get(4)?.toDouble() ?: 0.0
        val truth = gr.map { Triple(it[2].toLong(), (it[4].toDouble() - lo0) * 111320 * cos(Math.toRadians(la0)), (it[3].toDouble() - la0) * 110540) }
        if (learn == "mag" || learn == "carry") learned = bias.save()
        val walked = steps.sumOf { it.len }
        println("=== [bias: $learn] z every 5 min ${biasLog.joinToString(" ")} end %+.1f±%.1f, at rest ${rests.take(12)} (${rests.size})".format(bias.value[2] * 60, bias.sigma(2)) + "\n    ${file.name}: ${steps.size} steps ($filled filled in), %.0f m of %.0f m by GNSS, ${mags.size} compass readings, ${truth.size} good fixes, ${att.gaps} gaps, GNSS start-end %s m".format(walked, gnssLength(truth),
            if (truth.size < 2) "-" else "%.0f".format(hypot(truth.last().second - truth.first().second, truth.last().third - truth.first().third))))
        // Where the heading error comes from: per 3 min, the direction walked by GNSS minus ours (without corrections),
        // and what the compass said the correction should be.
        if (truth.size > 100) {
            val f0 = mags.firstOrNull()?.measured ?: 0.0; val t0 = steps.first().t
            fun med(v: List<Double>): String { if (v.size < 8) return "-"; val c = Math.toDegrees(atan2(v.sumOf { sin(Math.toRadians(it)) }, v.sumOf { cos(Math.toRadians(it)) }))
                return "%+.0f".format(c + v.map { WayMath.angleDiff(c, it) }.sorted()[v.size / 2]) }
            val line = ArrayList<String>(); val extra = ArrayList<String>()
            for (w in 0..60) {
                val a = t0 + w * 180_000_000_000L; val b = a + 180_000_000_000L
                val own = ArrayList<Double>()
                for (s in steps) if (s.t in a until b) {
                    val p = truth.lastOrNull { it.first <= s.t - 4_000_000_000L } ?: continue; val q = truth.firstOrNull { it.first >= s.t + 4_000_000_000L } ?: continue
                    if (q.first - p.first < 12_000_000_000L && hypot(q.second - p.second, q.third - p.third) > 6)
                        own += WayMath.angleDiff(s.head + s.grip + f0, WayMath.bearing(q.second - p.second, q.third - p.third))
                }
                val gl = gnssLength(truth.filter { it.first in a until b }); val sl = steps.filter { it.t in a until b }.sumOf { it.len }
                if (own.isNotEmpty()) extra += "${w * 3}min:%s/%.2f".format(med(sys.filter { it.first in a until b }.map { it.second }), gl / sl)
                if (own.isNotEmpty()) line += "${w * 3}min:${med(own)}/${med(mags.filter { it.t in a until b }.map { WayMath.angleDiff(f0, it.measured) })}"
            }
            System.getenv("WAYDUMP")?.let { d ->
                File(d, "err-" + file.name).printWriter().use { w ->
                    fun line(kind: String, t: Long, e: Double) = tilt.lastOrNull { it[0] <= t }?.let { u -> w.println("$kind,${(t - t0) / 1e9},$e,${u[1]},${u[2]},${u[3]},${u[4]}") }
                    for (s in steps) {
                        val p = truth.lastOrNull { it.first <= s.t - 4_000_000_000L } ?: continue; val q = truth.firstOrNull { it.first >= s.t + 4_000_000_000L } ?: continue
                        if (q.first - p.first < 12_000_000_000L && hypot(q.second - p.second, q.third - p.third) > 6 && abs(s.turn) < 10)
                            line("g", s.t, WayMath.angleDiff(s.head + s.grip + f0, WayMath.bearing(q.second - p.second, q.third - p.third)))
                    }
                    for (z in mags) line("m", z.t, WayMath.angleDiff(f0, z.measured))
                }
            }
            println("  heading error/compass: " + line.joinToString(" "))
            // How good the direction from acceleration alone is, per 3 min: median error, share within 45°, share
            // reversed (axis right, sign wrong), for steps with a clear estimate; and the same for ours.
            val accLine = ArrayList<String>()
            for (w in 0..60) {
                val a = t0 + w * 180_000_000_000L; val b = a + 180_000_000_000L
                val e = ArrayList<Double>(); val o = ArrayList<Double>()
                for (s in steps) if (s.t in a until b && abs(s.turn) < 10) {
                    val p = truth.lastOrNull { it.first <= s.t - 4_000_000_000L } ?: continue; val q = truth.firstOrNull { it.first >= s.t + 4_000_000_000L } ?: continue
                    if (q.first - p.first >= 12_000_000_000L || hypot(q.second - p.second, q.third - p.third) <= 6) continue
                    val c = WayMath.bearing(q.second - p.second, q.third - p.third)
                    o += abs(WayMath.angleDiff(s.head + s.grip + f0, c))
                    if (!s.est.isNaN() && s.q >= (System.getenv("WAYQ")?.toDouble() ?: 0.4)) e += abs(WayMath.angleDiff(s.est + f0, c))
                }
                if (o.size >= 20) accLine += "${w * 3}min:" + (if (e.size < 5) "-" else "%.0f°/%.0f%%/%.0f%%(%d)".format(e.sorted()[e.size / 2], 100.0 * e.count { it < 45 } / e.size, 100.0 * e.count { it > 135 } / e.size, e.size)) +
                    " ours %.0f°/%.0f%%".format(o.sorted()[o.size / 2], 100.0 * o.count { it < 45 } / o.size)
            }
            println("  accel-only direction (median, <45°, reversed) vs ours: " + accLine.joinToString("  "))
            println("  system attitude yaw vs ours / GNSS-to-step length: " + extra.joinToString(" "))
        }
        for (v in variants) {
            val ekf = PdrEkf(); val grid = GridHeading(); val recent = ArrayDeque<Double>()
            val frame = mags.firstOrNull()?.measured ?: 0.0; var mi = 0 // the app turns what came before into this frame too
            val path = ArrayList<Triple<Long, Double, Double>>(); var lo = 0.0; var hi = 0.0
            var frame2 = frame; var fi = 0; var pending = false; val check = GapCheck(); var ai = 0
            val vh = ArrayList<Pair<Long, Double>>()
            for (s in steps) {
                // As the app does after being frozen: the next compass reading sets the heading.
                while (v.freeze && fi < frozen.size && frozen[fi] <= s.t) { fi++; pending = true }
                while (v.gapCheck && fi < frozen.size && frozen[fi] <= s.t) check.start(frozen[fi++], 3_000_000_000L)
                while (v.gapCheck && ai < allMags.size && allMags[ai].t <= s.t) {
                    val z = allMags[ai++]
                    check.offer(z.t, WayMath.angleDiff(frame2 + ekf.biasDeg, z.measured).also { if (check.active && System.getenv("WAYGC") != null) println("      gc %.0f s %+.0f".format((z.t - steps.first().t) / 1e9, it)) })?.let { d -> if (true) { println("    gap check at %.0f s: %+.0f".format((z.t - steps.first().t) / 1e9, d)); frame2 += d } }
                }
                while (mi < mags.size && mags[mi].t <= s.t) {
                    val z = mags[mi++].measured
                    if (pending) { println("    freeze: frame %.0f -> %.0f at %.0f s".format(frame2, z - ekf.biasDeg, (mags[mi - 1].t - steps.first().t) / 1e9)); frame2 = z - ekf.biasDeg; pending = false; continue }
                    if (v.mag != null && ekf.biasSigmaDeg > (if (v.noise < 0.5) 0.0 else 3.0)) ekf.heading(WayMath.angleDiff(frame2 + ekf.biasDeg, z), v.mag)
                }
                val raw = s.head + (if (v.grip) s.grip else 0.0) + frame2
                ekf.step(s.len, raw, biasNoiseDeg = v.noise)
                val b = raw + ekf.biasDeg
                recent.addLast(b); while (recent.size > 6) recent.removeFirst()
                if (v.grid != null && recent.size >= 5 && recent.all { abs(WayMath.angleDiff(recent.first(), it)) < 8 }) {
                    grid.add(b, s.len); grid.snap(b)?.let { ekf.heading(it, v.grid) }
                }
                lo = minOf(lo, ekf.biasDeg); hi = maxOf(hi, ekf.biasDeg)
                if (v.gapCheck || v.name.startsWith("now:")) { vh += Pair(s.t, raw + ekf.biasDeg) }
                path += Triple(s.t, ekf.x, ekf.y)
            }
            if (vh.isNotEmpty() && truth.size > 100) println("    heading error ${v.name}: " + (0..16).mapNotNull { w ->
                val a0 = steps.first().t + w * 180_000_000_000L
                val e = vh.filter { it.first in a0 until a0 + 180_000_000_000L }.mapNotNull { (t, h) ->
                    val p = truth.lastOrNull { it.first <= t - 4_000_000_000L } ?: return@mapNotNull null; val q = truth.firstOrNull { it.first >= t + 4_000_000_000L } ?: return@mapNotNull null
                    if (q.first - p.first < 12_000_000_000L && hypot(q.second - p.second, q.third - p.third) > 6) WayMath.angleDiff(WayMath.bearing(q.second - p.second, q.third - p.third), h) else null }
                if (e.size < 8) null else "${w * 3}:%+.0f".format(e.sorted()[e.size / 2]) }.joinToString(" "))
            println("  %-26s start-end %4.0f m (truth there: ${truthEnd(truth, steps.last().t)}), bias %4.0f..%3.0f°, 300 m windows: %s".format(v.name, hypot(path.last().second, path.last().third), lo, hi, windows(path, truth)))
        }
    }

    private fun gnssLength(truth: List<Triple<Long, Double, Double>>): Double {
        var s = 0.0; var l = truth.firstOrNull() ?: return 0.0
        for (p in truth) { val d = hypot(p.second - l.second, p.third - l.third); if (d >= 8) { s += d; l = p } }
        return s
    }

    private fun truthEnd(truth: List<Triple<Long, Double, Double>>, t: Long) =
        truth.lastOrNull { it.first <= t }?.let { e -> "%.0f m".format(hypot(e.second - truth[0].second, e.third - truth[0].third)) } ?: "-"

    /** RMS distance to the GNSS track in windows of ~300 m after the best rotation + shift: median and worst. */
    private fun windows(path: List<Triple<Long, Double, Double>>, truth: List<Triple<Long, Double, Double>>): String {
        val pairs = ArrayList<DoubleArray>(); var i = 0; var cum = 0.0
        for (g in truth) {
            while (i < path.size - 1 && path[i + 1].first <= g.first) { i++; cum += hypot(path[i].second - path[i - 1].second, path[i].third - path[i - 1].third) }
            if (abs(path[i].first - g.first) < 3_000_000_000L) pairs += doubleArrayOf(cum, path[i].second, path[i].third, g.second, g.third)
        }
        val out = ArrayList<Double>(); var from = 0.0
        while (pairs.isNotEmpty() && from + 300 <= pairs.last()[0] + 1) {
            val w = pairs.filter { it[0] >= from && it[0] < from + 300 }; from += 100
            if (w.size < 40) continue
            val c = DoubleArray(5) { k -> w.sumOf { it[k] } / w.size }
            var a = 0.0; var b = 0.0
            for (p in w) { val x = p[1] - c[1]; val y = p[2] - c[2]; val u = p[3] - c[3]; val z = p[4] - c[4]; a += x * u + y * z; b += x * z - y * u }
            val th = atan2(b, a)
            out += sqrt(w.sumOf { p ->
                val x = p[1] - c[1]; val y = p[2] - c[2]
                val ex = cos(th) * x - sin(th) * y - (p[3] - c[3]); val ey = sin(th) * x + cos(th) * y - (p[4] - c[4]); ex * ex + ey * ey
            } / w.size)
        }
        if (out.isEmpty()) return "-"
        out.sort()
        return "p50 %.1f m, p90 %.1f m, max %.1f m (%d)".format(out[out.size / 2], out[out.size * 9 / 10], out.last(), out.size)
    }
}
