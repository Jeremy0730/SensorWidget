package com.lonny.sensorwidget

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Dev tool: replays a recorded walk (env WAYLOG = one way-*.csv) through the attitude (with gap bridging) and the
 * step logic (system detector + our own detector when it is quiet), and prints per time window: compass north in the
 * attitude's frame (must stay put: a jump is a lost turn), and steps from each source. Skipped without WAYLOG.
 */
class WayReturnReplayTest {
    @Test
    fun replay() {
        val path = System.getenv("WAYLOG")
        assumeTrue(path != null)
        val rows = File(path!!).readLines().map { it.split(',') }
        val t0 = rows.first()[1].toLong()
        fun sec(ns: Long) = (ns - t0) / 1e9

        val att = GyroAttitude()
        val m = FloatArray(9)
        val hist = MotionHistory()
        var lastStepNs = 0L; var lastSysNs = 0L; var lastPoll = 0L
        val sys = HashMap<Int, Int>(); val own = HashMap<Int, Int>()
        val north = HashMap<Int, MutableList<Double>>()
        val bin = 15
        fun step(t: Long, bucket: HashMap<Int, Int>) { lastStepNs = t; bucket.merge((sec(t) / bin).toInt(), 1, Int::plus) }

        for (r in rows) {
            when (r[0]) {
                "Q" -> att.reference(floatArrayOf(r[3].toFloat(), r[4].toFloat(), r[5].toFloat(), r[6].toFloat()), r[2].toLong())
                "W" -> att.gyro(r[2].toLong(), r[3].toDouble(), r[4].toDouble(), r[5].toDouble())
                "A" -> {
                    val t = r[2].toLong()
                    hist.addAccel(t, r[3].toDouble())
                    if (t - lastPoll > 500_000_000L) {
                        lastPoll = t
                        if (t - lastSysNs >= WayStepFill.SYSTEM_QUIET_NS) {
                            val from = maxOf(lastStepNs, t - 8_000_000_000L)
                            val (ts, av) = hist.accelSamples(from - 600_000_000L, t)
                            for (p in WayStepFill.ownSteps(ts, av, if (lastStepNs >= from) lastStepNs else 0L, t)) step(p.t, own)
                        }
                    }
                }
                "S", "SF" -> if (r[0] == "S") {
                    // System steps as the detector reported them (filled ones were the app's own recovery).
                    val t = r[2].toLong()
                    lastSysNs = t
                    if (lastStepNs == 0L || t - lastStepNs >= 330_000_000L) step(t, sys)
                }
                "MAG" -> if (att.ready && r.size >= 6) {
                    att.matrix(m)
                    val mx = r[3].toDouble(); val my = r[4].toDouble(); val mz = r[5].toDouble()
                    val wx = m[0] * mx + m[1] * my + m[2] * mz; val wy = m[3] * mx + m[4] * my + m[5] * mz
                    if (sqrt(mx * mx + my * my + mz * mz) in 38.0..52.0)
                        north.getOrPut((sec(r[2].toLong()) / bin).toInt()) { ArrayList() } += Math.toDegrees(atan2(wx, wy))
                }
            }
        }
        println("gaps bridged: ${att.gaps}, last ${"%.1f".format(att.lastGapS)} s, ${"%.0f".format(att.lastGapDeg)}°")
        println("  t     north-in-frame   sys  own")
        val keys = (north.keys + sys.keys + own.keys).toSortedSet()
        for (k in keys) {
            val n = north[k]?.let { l ->
                var s = 0.0; var c = 0.0; l.forEach { s += kotlin.math.sin(Math.toRadians(it)); c += kotlin.math.cos(Math.toRadians(it)) }
                "%7.0f".format(Math.toDegrees(atan2(s, c)))
            } ?: "      -"
            println("%4d   %s          %4d %4d".format(k * bin, n, sys[k] ?: 0, own[k] ?: 0))
        }
        println("total sys=${sys.values.sum()} own=${own.values.sum()}")
    }
}
